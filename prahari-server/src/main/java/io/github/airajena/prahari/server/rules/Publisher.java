package io.github.airajena.prahari.server.rules;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.counter.CounterSpec;
import io.github.airajena.prahari.core.counter.Window;
import io.github.airajena.prahari.core.rule.CompiledRule;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.core.rule.RuleSetConfig;
import io.github.airajena.prahari.core.rule.RuleSetException;
import io.github.airajena.prahari.server.EngineHost;
import io.github.airajena.prahari.server.rules.RuleViews.Warning;
import io.github.airajena.prahari.server.web.ApiException;
import io.github.airajena.prahari.server.web.Checks;
import io.github.airajena.prahari.server.web.ErrorCode;
import io.github.airajena.prahari.server.web.ErrorDetail;
import io.github.airajena.prahari.server.web.Page;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Turns stored rules into the rule set that decides (design doc §10): compile everything or nothing,
 * save, then swap. "Active" always means what the engine runs, not the newest row in Postgres.
 */
@Service
public class Publisher {

    private static final Logger LOG = LoggerFactory.getLogger(Publisher.class);
    private static final int MAX_TIME_LIMIT_MILLIS = 200;

    /** A rule set with everything the API says about it. */
    record Published(RuleSetStore.Header header, RuleSet compiled, List<StoredRule> rules, List<Warning> warnings) {}

    private final RuleStore rules;
    private final RuleSetStore ruleSets;
    private final EngineHost host;

    /**
     * One publish at a time, from reading the rules until the swap. A database lock would not do: it ends
     * with the commit, so two publishes could still swap in the wrong order.
     */
    private final ReentrantLock publishing = new ReentrantLock(true);

    private final Map<String, Counter> publishes = new HashMap<>();
    private final Counter rollbacks;
    private volatile int coldCounters;

    /** The counters of the active rule set, and since when every rule set had them. */
    private volatile Map<CounterSpec, Instant> keptSince = Map.of();

    Publisher(RuleStore rules, RuleSetStore ruleSets, EngineHost host, MeterRegistry metrics) {
        this.rules = rules;
        this.ruleSets = ruleSets;
        this.host = host;
        for (String result : List.of("success", "compile_error", "invalid_config", "failed")) {
            publishes.put(result, metrics.counter("prahari.ruleset.publishes", "result", result));
        }
        this.rollbacks = metrics.counter("prahari.ruleset.rollbacks");
        Gauge.builder("prahari.ruleset.cold.counters", () -> coldCounters).register(metrics);
    }

    Published publish(RuleSetController.PublishRequest request, String by) {
        String result = "failed";
        try {
            Published done = tryPublish(request, by);
            result = "success";
            return done;
        } catch (ApiException e) {
            if (e.code() == ErrorCode.PUBLISH_FAILED) {
                result = "compile_error";
                List<String> broken = e.details().stream()
                        .map(ErrorDetail::ruleId)
                        .filter(Objects::nonNull)
                        .distinct()
                        .toList();
                LOG.atInfo()
                        .addKeyValue("rules", broken)
                        .addKeyValue("actor", by)
                        .log(
                                "ruleset_publish_rejected: {} problems, broken rules: {}, by {}",
                                e.details().size(),
                                broken,
                                by);
            } else if (e.code() == ErrorCode.VALIDATION_FAILED) {
                result = "invalid_config";
            }
            throw e;
        } finally {
            publishes.get(result).increment();
        }
    }

    private Published tryPublish(RuleSetController.PublishRequest request, String by) {
        check(request.config());
        new Checks().note("comment", request.comment()).done();
        publishing.lock();
        try {
            RuleSet active = active(request.expectedCurrentVersion());
            RuleSetConfig config = merge(request.config(), active.config());
            return activate(active, rules.active(), config, null, request.comment(), by);
        } finally {
            publishing.unlock();
        }
    }

    /** Publishes an exact copy of an earlier rule set under a new version (FR-35). */
    Published rollback(long version, RuleSetController.RollbackRequest request, String by) {
        new Checks().note("comment", request.comment()).done();
        publishing.lock();
        try {
            RuleSet active = active(request.expectedCurrentVersion());
            RuleSetConfig config = header(version).config();
            Published done = activate(active, ruleSets.rulesOf(version), config, version, request.comment(), by);
            rollbacks.increment();
            done.warnings()
                    .add(Warning.of(
                            "RULES_DIFFER_FROM_ACTIVE",
                            "The stored rules and modes did not change with this rollback. The next normal publish"
                                    + " will build from them again unless you edit them first."));
            return done;
        } finally {
            publishing.unlock();
        }
    }

    private RuleSet active(Long expected) {
        RuleSet active = host.engine().ruleSet();
        if (expected != null && expected != active.version()) {
            throw new ApiException(
                    ErrorCode.RULE_SET_CONFLICT,
                    "The active rule set is " + active.version() + ", not " + expected + ".");
        }
        return active;
    }

    private Published activate(
            RuleSet active, List<StoredRule> from, RuleSetConfig config, Long rollbackOf, String comment, String by) {
        // Postgres is ahead of the engine if an earlier commit worked but its answer got lost.
        long version = Math.max(ruleSets.newestVersion(), active.version()) + 1;
        RuleSet next = compile(version, config, from);
        RuleSetStore.Header saved = ruleSets.save(next, from, rollbackOf, comment, by);
        host.engine().publish(next);
        keptSince = stillKept(keptSince, next, Instant.now());
        List<Warning> warnings = coldCounters(active, next);
        int cold = warnings.size();
        coldCounters = cold;
        if (from.isEmpty()) {
            warnings.add(Warning.of("EMPTY_RULE_SET", "No rule is SHADOW or LIVE: every decision will be ALLOW."));
        }
        LOG.atInfo()
                .addKeyValue("ruleSetVersion", version)
                .addKeyValue("previousVersion", active.version())
                .addKeyValue("liveRules", saved.live())
                .addKeyValue("shadowRules", saved.shadow())
                .addKeyValue("actor", by)
                .log(
                        "{}: rule set {} replaces {}, {} live and {} shadow rules, by {}",
                        rollbackOf == null ? "ruleset_published" : "ruleset_rolled_back",
                        version,
                        active.version(),
                        saved.live(),
                        saved.shadow(),
                        by);
        if (cold > 0) {
            LOG.atWarn()
                    .addKeyValue("ruleSetVersion", version)
                    .addKeyValue("coldCounters", cold)
                    .log(
                            "ruleset_cold_counters: {} counters of rule set {} start at 0. Rules that read them see"
                                    + " too little for up to 24 hours",
                            cold,
                            version);
        }
        return new Published(saved, next, from, warnings);
    }

    private static RuleSet compile(long version, RuleSetConfig config, List<StoredRule> from) {
        try {
            return RuleSet.compile(
                    version, config, from.stream().map(StoredRule::definition).toList());
        } catch (RuleSetException e) {
            List<ErrorDetail> details = new ArrayList<>();
            e.limits().forEach(limit -> details.add(ErrorDetail.general(limit)));
            e.failedRules()
                    .forEach(failed -> failed.diagnostics().stream()
                            .filter(d -> d.isError())
                            .forEach(d -> details.add(ErrorDetail.of(failed.rule(), d))));
            throw new ApiException(
                    ErrorCode.PUBLISH_FAILED, "Nothing was published. Fix the problems in details first.", details);
        }
    }

    /** Counters that the shards have not kept so far start at 0, so rules that read them see too little. */
    private static List<Warning> coldCounters(RuleSet before, RuleSet after) {
        Set<CounterSpec> kept = new HashSet<>(before.counterLayout().specs());
        List<Warning> warnings = new ArrayList<>();
        for (CounterSpec counter : after.counterLayout().specs()) {
            if (kept.contains(counter)) {
                continue;
            }
            List<String> readers = new ArrayList<>();
            for (Checkpoint checkpoint : Checkpoint.values()) {
                for (CompiledRule rule : after.rules(checkpoint)) {
                    if (rule.plan().counters().contains(counter)) {
                        readers.add(rule.id());
                    }
                }
            }
            warnings.add(new Warning(
                    "COLD_COUNTER",
                    counter.ruleText()
                            + (counter.event().isOutcome() ? "" : " at " + counter.event())
                            + " was not kept before this publish. It starts at 0 and is fully warm after "
                            + words(counter.window()) + ".",
                    null,
                    null,
                    readers));
        }
        return warnings;
    }

    /** A counter that was gone in between starts again. */
    private static Map<CounterSpec, Instant> stillKept(Map<CounterSpec, Instant> before, RuleSet next, Instant now) {
        Map<CounterSpec, Instant> after = new HashMap<>();
        next.counterLayout().specs().forEach(counter -> after.put(counter, before.getOrDefault(counter, now)));
        return Map.copyOf(after);
    }

    /** Since when the shards keep this counter without a break, or {@code null} if they do not. */
    public Instant keptSince(CounterSpec counter) {
        return keptSince.get(counter);
    }

    private static String words(Window window) {
        return switch (window) {
            case ONE_MINUTE -> "1 minute";
            case ONE_HOUR -> "1 hour";
            case ONE_DAY -> "24 hours";
        };
    }

    private static void check(RuleSetController.ConfigRequest config) {
        if (config == null) {
            return;
        }
        Integer limit = config.timeLimitMs();
        Long threshold = config.fallbackThresholdPaise();
        new Checks()
                .require(
                        limit == null || (limit >= 1 && limit <= MAX_TIME_LIMIT_MILLIS),
                        "config.timeLimitMs",
                        "must be 1 to " + MAX_TIME_LIMIT_MILLIS)
                .require(threshold == null || threshold >= 0, "config.fallbackThresholdPaise", "must be 0 or more")
                .done();
    }

    /** What the request leaves out stays as it is. */
    private static RuleSetConfig merge(RuleSetController.ConfigRequest asked, RuleSetConfig active) {
        if (asked == null) {
            return active;
        }
        return new RuleSetConfig(
                asked.timeLimitMs() == null ? active.timeLimit() : Duration.ofMillis(asked.timeLimitMs()),
                asked.fallbackThresholdPaise() == null
                        ? active.fallbackThresholdPaise()
                        : asked.fallbackThresholdPaise());
    }

    long activeVersion() {
        return host.engine().ruleSet().version();
    }

    Published get(long version) {
        RuleSetStore.Header header = header(version);
        List<StoredRule> its = ruleSets.rulesOf(version);
        return new Published(header, compile(version, header.config(), its), its, List.of());
    }

    Page<RuleSetStore.Header> list(Integer limit, String cursor) {
        return ruleSets.list(Page.position(cursor, Long.MAX_VALUE, Long::parseLong), Page.limit(limit));
    }

    private RuleSetStore.Header header(long version) {
        return ruleSets.find(version)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "There is no rule set " + version + "."));
    }

    /**
     * Compiles every rule set that was ever published, oldest first. Recovery needs those that the journal
     * refers to; the last one becomes active. On the very first start this publishes an empty one.
     *
     * @throws IllegalStateException if the newest rule set cannot be used
     */
    public List<RuleSet> loadForStart(boolean hasJournal) {
        if (ruleSets.newestVersion() == 0) {
            if (hasJournal) {
                throw new IllegalStateException("There is a journal, but Postgres has no rule sets. Is this the right"
                        + " database for this data directory?");
            }
            LOG.info("first_start: publishing an empty rule set");
            ruleSets.save(
                    compile(1, RuleSetConfig.DEFAULTS, List.of()), List.of(), null, "First start: no rules", "prahari");
        }
        Loaded loaded = load();
        long newest = ruleSets.newestVersion();
        if (loaded.problems().containsKey(newest)) {
            throw new IllegalStateException("cannot use the newest rule set " + newest + ": "
                    + loaded.problems().get(newest));
        }
        Map<CounterSpec, Instant> kept = Map.of();
        for (RuleSet rules : loaded.usable()) {
            kept = stillKept(kept, rules, loaded.publishedAt().get(rules.version()));
        }
        keptSince = kept;
        return loaded.usable();
    }

    /** Every rule set that was ever published and can still be used, oldest first. */
    public List<RuleSet> published() {
        return load().usable();
    }

    /** @param problems why the others cannot be used, by version */
    private record Loaded(List<RuleSet> usable, Map<Long, Instant> publishedAt, Map<Long, String> problems) {}

    private Loaded load() {
        Map<Long, String> problems = new HashMap<>();
        List<RuleSetStore.Header> headers = ruleSets.all();
        List<RuleSet> compiled = new ArrayList<>();
        for (RuleSetStore.Header header : headers) {
            String problem = null;
            try {
                RuleSet rules = compile(header.version(), header.config(), ruleSets.rulesOf(header.version()));
                if (rules.features().names().equals(header.features())) {
                    compiled.add(rules);
                } else {
                    // The journal stores the position of a feature in this list, so it must never change.
                    problem = "its features are numbered differently now";
                }
            } catch (ApiException e) {
                problem = e.details().toString();
            }
            if (problem != null) {
                problems.put(header.version(), problem);
                LOG.error("ruleset_unusable: rule set {}: {}", header.version(), problem);
            }
        }
        return new Loaded(
                compiled,
                headers.stream()
                        .collect(Collectors.toMap(RuleSetStore.Header::version, RuleSetStore.Header::publishedAt)),
                problems);
    }
}
