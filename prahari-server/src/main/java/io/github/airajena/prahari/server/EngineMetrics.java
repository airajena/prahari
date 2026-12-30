package io.github.airajena.prahari.server;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.decision.DecisionAction;
import io.github.airajena.prahari.core.decision.DecisionEngine;
import io.github.airajena.prahari.core.decision.DecisionStats;
import io.github.airajena.prahari.core.decision.Fallback;
import io.github.airajena.prahari.core.rule.CompiledRule;
import io.github.airajena.prahari.core.rule.RuleMode;
import io.github.airajena.prahari.core.shard.HotKey;
import io.github.airajena.prahari.core.shard.Shard;
import io.github.airajena.prahari.core.stats.Histogram;
import io.prometheus.metrics.model.registry.MultiCollector;
import io.prometheus.metrics.model.registry.PrometheusRegistry;
import io.prometheus.metrics.model.snapshots.ClassicHistogramBuckets;
import io.prometheus.metrics.model.snapshots.CounterSnapshot;
import io.prometheus.metrics.model.snapshots.CounterSnapshot.CounterDataPointSnapshot;
import io.prometheus.metrics.model.snapshots.GaugeSnapshot;
import io.prometheus.metrics.model.snapshots.GaugeSnapshot.GaugeDataPointSnapshot;
import io.prometheus.metrics.model.snapshots.HistogramSnapshot;
import io.prometheus.metrics.model.snapshots.HistogramSnapshot.HistogramDataPointSnapshot;
import io.prometheus.metrics.model.snapshots.Labels;
import io.prometheus.metrics.model.snapshots.MetricSnapshots;
import java.io.File;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.function.ToLongFunction;
import org.springframework.stereotype.Component;

/**
 * Shows Prometheus the numbers of the engine. The engine counts for itself, without any metrics library,
 * and this reads its counts when Prometheus asks (11 §2.5). So a decision never waits for metrics.
 *
 * <p>Everything else in the server uses Micrometer meters.
 */
@Component
class EngineMetrics implements MultiCollector {

    private static final int HOT_KEY_RANKS = 3;

    private final EngineHost host;

    EngineMetrics(EngineHost host, PrometheusRegistry registry) {
        this.host = host;
        registry.register(this);
    }

    @Override
    public MetricSnapshots collect() {
        MetricSnapshots.Builder all = MetricSnapshots.builder();
        if (host.isRunning()) {
            DecisionEngine engine = host.engine();
            decisions(engine.stats(), all);
            state(engine, all);
            shards(engine, all);
            journalFiles(all);
        }
        return all.build();
    }

    private static void decisions(DecisionStats stats, MetricSnapshots.Builder all) {
        var latency = HistogramSnapshot.builder()
                .name("prahari_engine_latency_seconds")
                .help("Time from a request's arrival in the engine to its decision");
        var decisions = CounterSnapshot.builder().name("prahari_decisions").help("Decisions, fallbacks included");
        var fallbacks = CounterSnapshot.builder().name("prahari_fallbacks").help("Decisions without rules");
        for (Checkpoint checkpoint : Checkpoint.values()) {
            latency.dataPoint(seconds(stats.latencyNanos(checkpoint))
                    .labels(Labels.of("checkpoint", checkpoint.name()))
                    .build());
            for (DecisionAction action : DecisionAction.values()) {
                decisions.dataPoint(point(
                        stats.decisions(checkpoint, action), "checkpoint", checkpoint.name(), "action", action.name()));
            }
            fallbacks.dataPoint(point(
                    stats.fallbacks(checkpoint, Fallback.FALLBACK_TIMEOUT),
                    "checkpoint",
                    checkpoint.name(),
                    "reason",
                    "timeout"));
            fallbacks.dataPoint(point(
                    stats.fallbacks(checkpoint, Fallback.FALLBACK_OVERLOAD),
                    "checkpoint",
                    checkpoint.name(),
                    "reason",
                    "overload"));
        }
        var matches = CounterSnapshot.builder().name("prahari_rule_matches").help("Decisions that a rule matched");
        stats.liveMatches().forEach((rule, n) -> matches.dataPoint(point(n, "rule_id", rule, "mode", "live")));
        stats.shadowMatches().forEach((rule, n) -> matches.dataPoint(point(n, "rule_id", rule, "mode", "shadow")));
        var errors = CounterSnapshot.builder().name("prahari_rule_errors").help("Rules that failed to evaluate");
        stats.ruleErrors().forEach((rule, n) -> errors.dataPoint(point(n, "rule_id", rule)));

        all.metricSnapshot(latency.build())
                .metricSnapshot(decisions.build())
                .metricSnapshot(fallbacks.build())
                .metricSnapshot(matches.build())
                .metricSnapshot(errors.build())
                .metricSnapshot(CounterSnapshot.builder()
                        .name("prahari_idempotency_hits")
                        .help("Repeated requests that got the answer of the first one")
                        .dataPoint(point(stats.repeatsAnswered(), "kind", "completed"))
                        .dataPoint(point(stats.repeatsWaiting(), "kind", "in_flight"))
                        .build())
                .metricSnapshot(CounterSnapshot.builder()
                        .name("prahari_profile_misses")
                        .help("Decisions for someone without a profile")
                        .dataPoint(point(stats.userProfileMisses(), "entity", "user"))
                        .dataPoint(point(stats.payeeProfileMisses(), "entity", "payee"))
                        .build())
                .metricSnapshot(counter(
                        "prahari_idempotency_conflicts",
                        "Requests refused because their ID was used for different details",
                        stats.conflicts()))
                .metricSnapshot(counter(
                        "prahari_journal_unrecorded",
                        "Overload fallbacks without a journal record, because the journal had no room",
                        stats.unrecorded()));
    }

    private static void state(DecisionEngine engine, MetricSnapshots.Builder all) {
        long wallMicros = ChronoUnit.MICROS.between(Instant.EPOCH, Instant.now());
        int live = 0;
        int shadow = 0;
        var rollouts = GaugeSnapshot.builder()
                .name("prahari_rule_rollout_percent")
                .help("For how many percent of the payers a live rule is live");
        for (Checkpoint checkpoint : Checkpoint.values()) {
            for (CompiledRule rule : engine.ruleSet().rules(checkpoint)) {
                if (rule.definition().mode() == RuleMode.SHADOW) {
                    shadow++;
                } else {
                    live++;
                    rollouts.dataPoint(level(rule.definition().rollout().percent(), "rule_id", rule.id()));
                }
            }
        }
        all.metricSnapshot(gauge(
                        "prahari_clock_skew_seconds",
                        "How far the receive clock is ahead of the wall clock",
                        (engine.nowMicros() - wallMicros) / 1e6))
                .metricSnapshot(gauge(
                        "prahari_idempotency_cache_entries",
                        "Requests whose answer is remembered",
                        engine.idempotencyEntries()))
                .metricSnapshot(counter(
                        "prahari_idempotency_size_evictions",
                        "Answers forgotten too early because there were too many",
                        engine.idempotencySizeEvictions()))
                .metricSnapshot(gauge(
                        "prahari_ruleset_version",
                        "The active rule set",
                        engine.ruleSet().version()))
                .metricSnapshot(GaugeSnapshot.builder()
                        .name("prahari_ruleset_rules")
                        .help("Rules in the active rule set")
                        .dataPoint(level(live, "mode", "live"))
                        .dataPoint(level(shadow, "mode", "shadow"))
                        .build())
                .metricSnapshot(rollouts.build())
                .metricSnapshot(gauge(
                        "prahari_profile_version",
                        "The active profile version, 0 for none",
                        engine.profiles().version()))
                .metricSnapshot(GaugeSnapshot.builder()
                        .name("prahari_profiles_loaded")
                        .help("Profiles in memory")
                        .dataPoint(level(engine.profiles().users().size(), "entity", "user"))
                        .dataPoint(level(engine.profiles().payees().size(), "entity", "payee"))
                        .build())
                .metricSnapshot(gauge(
                        "prahari_journal_queue_depth",
                        "Records waiting for the journal",
                        engine.journal().size()))
                .metricSnapshot(gauge(
                        "prahari_journal_queue_capacity",
                        "Records that may wait for the journal",
                        engine.journal().capacity()));
    }

    private static void shards(DecisionEngine engine, MetricSnapshots.Builder all) {
        Shard[] shards = new Shard[engine.shards().size()];
        Arrays.setAll(shards, engine.shards()::shard);

        var service = HistogramSnapshot.builder()
                .name("prahari_shard_service_seconds")
                .help("Time a shard needs for one message");
        for (Shard shard : shards) {
            service.dataPoint(
                    seconds(shard.stats().serviceNanos()).labels(label(shard)).build());
        }
        var alive = GaugeSnapshot.builder().name("prahari_shard_alive").help("0 if the shard died of a bug");
        var heartbeat = GaugeSnapshot.builder()
                .name("prahari_shard_heartbeat_age_seconds")
                .help("Time since the thread of the shard last gave a sign of life");
        for (Shard shard : shards) {
            alive.dataPoint(GaugeDataPointSnapshot.builder()
                    .value(shard.isAlive() ? 1 : 0)
                    .labels(label(shard))
                    .build());
            heartbeat.dataPoint(GaugeDataPointSnapshot.builder()
                    .value(shard.stats().silentNanos() / 1e9)
                    .labels(label(shard))
                    .build());
        }
        var drops = CounterSnapshot.builder()
                .name("prahari_counter_out_of_window_drops")
                .help("Events that a counter ignored because they were older than its window");
        for (Shard shard : shards) {
            drops.dataPoint(point(shard.stats().outOfWindowDrops(), "shard", Integer.toString(shard.id())));
        }
        var hot = GaugeSnapshot.builder()
                .name("prahari_hot_key_share")
                .help("Part of the shard's messages that its hottest keys take. GET /api/v1/hot-keys names them");
        for (Shard shard : shards) {
            List<HotKey> hottest = shard.stats().hottestKeys();
            for (int rank = 1; rank <= HOT_KEY_RANKS; rank++) {
                hot.dataPoint(level(
                        rank <= hottest.size() ? hottest.get(rank - 1).share() : 0,
                        "shard",
                        Integer.toString(shard.id()),
                        "rank",
                        Integer.toString(rank)));
            }
        }
        all.metricSnapshot(service.build())
                .metricSnapshot(hot.build())
                .metricSnapshot(alive.build())
                .metricSnapshot(heartbeat.build())
                .metricSnapshot(drops.build())
                .metricSnapshot(gauges(shards, "prahari_shard_queue_depth", "Messages waiting", Shard::queueSize))
                .metricSnapshot(
                        gauges(shards, "prahari_shard_queue_capacity", "Messages that may wait", Shard::queueCapacity))
                .metricSnapshot(gauges(
                        shards,
                        "prahari_shard_keys",
                        "Users, devices, payees and pairs with counters",
                        s -> s.stats().keys()))
                .metricSnapshot(gauges(
                        shards,
                        "prahari_shard_sequence",
                        "The last shardSeq",
                        s -> s.stats().sequence()))
                .metricSnapshot(counters(
                        shards,
                        "prahari_shard_messages",
                        "Messages handled",
                        s -> s.stats().messages()))
                .metricSnapshot(counters(
                        shards,
                        "prahari_shard_errors",
                        "Messages that failed",
                        s -> s.stats().errors()))
                .metricSnapshot(counters(
                        shards,
                        "prahari_late_shard_replies",
                        "Replies that were not there at the deadline",
                        s -> s.stats().lateReplies()))
                .metricSnapshot(counters(
                        shards,
                        "prahari_shard_evictions",
                        "Keys removed after 26 hours without an event",
                        s -> s.stats().evictions()))
                .metricSnapshot(counters(
                        shards,
                        "prahari_distinct_saturations",
                        "Values not counted because a distinct counter was full",
                        s -> s.stats().distinctSkips()))
                .metricSnapshot(counters(
                        shards,
                        "prahari_distinct_pool_misses",
                        "Sets for distinct counters that had to be created while running",
                        s -> s.stats().distinctPoolMisses()));
    }

    private void journalFiles(MetricSnapshots.Builder all) {
        File dir = host.journalDir().toFile();
        File[] files = dir.listFiles();
        long used = 0;
        for (File file : files == null ? new File[0] : files) {
            used += file.length(); // 0 if it was deleted meanwhile
        }
        all.metricSnapshot(gauge("prahari_journal_disk_used_bytes", "Size of all journal files", used))
                .metricSnapshot(
                        gauge("prahari_journal_disk_free_bytes", "Free space on that disk", dir.getUsableSpace()))
                .metricSnapshot(
                        gauge("prahari_journal_segments", "Number of journal files", files == null ? 0 : files.length));
    }

    private static Labels label(Shard shard) {
        return Labels.of("shard", Integer.toString(shard.id()));
    }

    private static CounterDataPointSnapshot point(long value, String... labels) {
        return CounterDataPointSnapshot.builder()
                .value(value)
                .labels(Labels.of(labels))
                .build();
    }

    private static GaugeDataPointSnapshot level(double value, String... labels) {
        return GaugeDataPointSnapshot.builder()
                .value(value)
                .labels(Labels.of(labels))
                .build();
    }

    private static CounterSnapshot counter(String name, String help, long value) {
        return CounterSnapshot.builder()
                .name(name)
                .help(help)
                .dataPoint(point(value))
                .build();
    }

    private static GaugeSnapshot gauge(String name, String help, double value) {
        return GaugeSnapshot.builder()
                .name(name)
                .help(help)
                .dataPoint(level(value))
                .build();
    }

    private static CounterSnapshot counters(Shard[] shards, String name, String help, ToLongFunction<Shard> value) {
        var all = CounterSnapshot.builder().name(name).help(help);
        for (Shard shard : shards) {
            all.dataPoint(point(value.applyAsLong(shard), "shard", Integer.toString(shard.id())));
        }
        return all.build();
    }

    private static GaugeSnapshot gauges(Shard[] shards, String name, String help, ToLongFunction<Shard> value) {
        var all = GaugeSnapshot.builder().name(name).help(help);
        for (Shard shard : shards) {
            all.dataPoint(level(value.applyAsLong(shard), "shard", Integer.toString(shard.id())));
        }
        return all.build();
    }

    private static HistogramDataPointSnapshot.Builder seconds(Histogram nanos) {
        long[] bounds = nanos.upperBounds();
        double[] upTo = new double[bounds.length + 1];
        for (int i = 0; i < bounds.length; i++) {
            upTo[i] = bounds[i] / 1e9;
        }
        upTo[bounds.length] = Double.POSITIVE_INFINITY;
        return HistogramDataPointSnapshot.builder()
                .classicHistogramBuckets(ClassicHistogramBuckets.of(upTo, nanos.counts()))
                .sum(nanos.sum() / 1e9);
    }
}
