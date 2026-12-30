package io.github.airajena.prahari.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.grpc.Grpc;
import io.grpc.InsecureChannelCredentials;
import io.grpc.ManagedChannel;
import io.grpc.StatusRuntimeException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import prahari.grpc.v1.DecideRequest;
import prahari.grpc.v1.DecisionServiceGrpc;

/** Reads the metrics like Prometheus does (NFR-10), and compares them with docs/11-observability.md. */
@ExtendWith(OutputCaptureExtension.class)
class MetricsTest {

    private static final Pattern SAMPLE = Pattern.compile("([a-z0-9_]+)(?:\\{(.*)})? (\\S+)");
    private static final Pattern LABEL = Pattern.compile("([a-z0-9_]+)=\"([^\"]*)\"");

    /** A row of a table in the document: name, type and labels. */
    private static final Pattern ROW = Pattern.compile("\\| `([a-z_]+)` \\| (\\w+) \\| ([^|]*) \\|.*");

    private static final Pattern DOCUMENTED_LABEL = Pattern.compile("`([a-z_]+)`(?: \\(([^)]*)\\))?");
    private static final Pattern QUOTED = Pattern.compile("`([A-Za-z_]+)`");

    @TempDir
    Path data;

    private TestServer server;
    private volatile FaultHooks hooks = FaultHooks.NONE;

    private void start(String... settings) {
        FaultHooks changeable = new FaultHooks() {
            @Override
            public void beforeShardApply(int shardId) {
                hooks.beforeShardApply(shardId);
            }
        };
        server = TestServer.start(new TestDatabase(), data, changeable, settings);
    }

    @AfterEach
    void stop() {
        hooks = FaultHooks.NONE;
        if (server != null) {
            server.close();
        }
    }

    /** What one request for the metrics returned. */
    private record Scrape(Map<String, String> types, Map<String, List<Sample>> samples) {

        record Sample(Map<String, String> labels, double value) {}

        static Scrape of(TestServer server) {
            var answer = server.send("GET", "/actuator/prometheus", null, null);
            assertThat(answer.status()).isEqualTo(200);
            Scrape scrape = new Scrape(new TreeMap<>(), new TreeMap<>());
            for (String line : answer.raw().body().lines().toList()) {
                if (line.startsWith("# TYPE ")) {
                    String[] words = line.split(" ");
                    scrape.types.put(words[2], words[3]);
                } else if (!line.startsWith("#")) {
                    Matcher sample = SAMPLE.matcher(line);
                    assertThat(sample.matches()).as(line).isTrue();
                    Map<String, String> labels = new TreeMap<>();
                    Matcher label = LABEL.matcher(sample.group(2) == null ? "" : sample.group(2));
                    while (label.find()) {
                        labels.put(label.group(1), label.group(2));
                    }
                    scrape.samples
                            .computeIfAbsent(sample.group(1), _ -> new ArrayList<>())
                            .add(new Sample(labels, Double.parseDouble(sample.group(3))));
                }
            }
            return scrape;
        }

        /** The sum of all samples that have these labels: {@code name, label, value, label, value, ...} */
        double value(String name, String... labels) {
            double total = 0;
            int found = 0;
            for (Sample sample : samples.getOrDefault(name, List.of())) {
                boolean fits = true;
                for (int i = 0; i < labels.length; i += 2) {
                    fits &= labels[i + 1].equals(sample.labels.get(labels[i]));
                }
                if (fits) {
                    found++;
                    total += sample.value;
                }
            }
            assertThat(found).as(name + " " + String.join(" ", labels)).isPositive();
            return total;
        }

        /** Those of Prahari. Java adds some of its own when the garbage collector runs for the first time. */
        Set<String> series() {
            Set<String> all = new TreeSet<>();
            samples.forEach((name, list) -> {
                if (name.startsWith("prahari_") || name.startsWith("http_")) {
                    list.forEach(sample -> all.add(name + sample.labels));
                }
            });
            return all;
        }
    }

    private static void await(String what, BooleanSupplier done) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!done.getAsBoolean()) {
            assertThat(System.nanoTime()).as("waiting for " + what).isLessThan(deadline);
            Thread.sleep(20);
        }
    }

    /** One rule of each mode, so that every metric about rules has something to show. */
    private void publishTwoRules() {
        server.rule("BIG", "txn.amount > 1000", "BLOCK", "LIVE");
        server.rule("SOME", "txn.amount > 500 && count(user, 1h) >= 0", "REVIEW", "SHADOW");
        server.publish();
    }

    @Test
    void theServerHasExactlyTheDocumentedMetrics() throws IOException {
        start();
        publishTwoRules();
        Scrape scrape = Scrape.of(server);
        scrape = Scrape.of(server); // the first one is a HTTP request, which now has metrics too

        List<String> wrong = new ArrayList<>();
        Set<String> documented = new TreeSet<>();
        String chapter = Files.readString(Path.of("..", "docs", "11-observability.md"));
        chapter = chapter.substring(chapter.indexOf("### 3.1 "), chapter.indexOf("### 3.6 "));
        for (String line : chapter.lines().toList()) {
            Matcher row = ROW.matcher(line);
            if (!row.matches()) {
                continue;
            }
            String name = row.group(1);
            documented.add(name);
            String type = scrape.types.get(name);
            if (!row.group(2).toLowerCase(java.util.Locale.ROOT).equals(type)) {
                wrong.add(name + " is a " + type + ", documented as " + row.group(2));
                continue;
            }
            List<Scrape.Sample> samples = scrape.samples.get(type.equals("histogram") ? name + "_count" : name);
            Set<String> labels = new TreeSet<>();
            Matcher label = DOCUMENTED_LABEL.matcher(row.group(3));
            while (label.find()) {
                String key = label.group(1);
                labels.add(key);
                String values = label.group(2) == null ? "" : label.group(2).split(";")[0];
                Matcher value = QUOTED.matcher(values);
                while (value.find()) {
                    String wanted = value.group(1);
                    if (samples.stream().noneMatch(s -> wanted.equals(s.labels().get(key)))) {
                        wrong.add(name + " has no " + key + "=" + wanted);
                    }
                }
            }
            for (Scrape.Sample sample : samples) {
                if (!sample.labels().keySet().equals(labels)) {
                    wrong.add(name + " has the labels " + sample.labels().keySet() + ", documented are " + labels);
                    break;
                }
            }
        }
        assertThat(documented).as("rows found in the document").hasSizeGreaterThan(50);
        for (String name : scrape.types.keySet()) {
            if (name.startsWith("prahari_") && !documented.contains(name.replaceFirst("_max$", ""))) {
                wrong.add(name + " is not documented");
            }
        }
        assertThat(wrong).isEmpty();
    }

    @Test
    void theNumbersAreRight() throws Exception {
        start("--prahari.snapshot-interval=100ms");
        server.post("/api/v1/profiles/reload", null).expect(200);
        publishTwoRules();
        server.post("/api/v1/rule-sets", "{\"config\": {\"timeLimitMs\": 0}}").expect(400);
        server.rule("BROKEN", "txn.amount > 1", "REVIEW", "SHADOW");
        server.post("/api/v1/rule-sets", "{\"expectedCurrentVersion\": 1}").expect(409);

        ManagedChannel channel = Grpc.newChannelBuilder(server.target(), InsecureChannelCredentials.create())
                .build();
        try {
            var prahari = DecisionServiceGrpc.newBlockingStub(channel);
            var _ = prahari.decide(payment("a", 10_000));
            var _ = prahari.decide(payment("b", 60_000));
            var _ = prahari.decide(payment("c", 200_000));
            var _ = prahari.decide(payment("c", 200_000));
            for (DecideRequest bad : List.of(payment("c", 1), payment("", 1))) {
                try {
                    var _ = prahari.decide(bad);
                } catch (StatusRuntimeException e) {
                    // counted below
                }
            }
        } finally {
            channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
        await("the journal", () -> Scrape.of(server).value("prahari_journal_records_written_total") == 3);
        await("the shards", () -> Scrape.of(server).value("prahari_shard_sequence") == 3);

        await(
                "a snapshot of the only shard with events",
                () -> Scrape.of(server).value("prahari_snapshots_total", "result", "written") >= 1);

        Scrape now = Scrape.of(server);
        assertThat(now.value("prahari_snapshots_total", "result", "failed")).isZero();
        assertThat(now.value("prahari_snapshot_bytes")).isPositive();
        assertThat(now.value("prahari_snapshot_pause_seconds_count")).isPositive();
        assertThat(now.value("prahari_decisions_total")).isEqualTo(3);
        assertThat(now.value("prahari_decisions_total", "checkpoint", "PAYMENT", "action", "BLOCK"))
                .isEqualTo(1);
        assertThat(now.value("prahari_decisions_total", "action", "ALLOW")).isEqualTo(2);
        assertThat(now.value("prahari_rule_matches_total", "rule_id", "BIG", "mode", "live"))
                .isEqualTo(1);
        assertThat(now.value("prahari_rule_matches_total", "rule_id", "SOME", "mode", "shadow"))
                .isEqualTo(2);
        assertThat(now.value("prahari_fallbacks_total")).isZero();
        assertThat(now.value("prahari_idempotency_hits_total", "kind", "completed"))
                .isEqualTo(1);
        assertThat(now.value("prahari_idempotency_conflicts_total")).isEqualTo(1);
        assertThat(now.value("prahari_idempotency_cache_entries")).isEqualTo(3);
        assertThat(now.value("prahari_decision_errors_total", "code", "ALREADY_EXISTS"))
                .isEqualTo(1);
        assertThat(now.value("prahari_decision_errors_total", "code", "INVALID_ARGUMENT"))
                .isEqualTo(1);
        assertThat(now.value("prahari_profile_misses_total", "entity", "user")).isEqualTo(3);

        assertThat(now.value("prahari_engine_latency_seconds_count")).isEqualTo(3);
        assertThat(now.value("prahari_decision_latency_seconds_count", "checkpoint", "PAYMENT"))
                .as("the repeat too")
                .isEqualTo(4);
        assertThat(now.value("prahari_decision_latency_seconds_sum"))
                .isGreaterThan(now.value("prahari_engine_latency_seconds_sum"));
        for (String name : List.of("prahari_engine_latency_seconds", "prahari_decision_latency_seconds")) {
            assertThat(now.samples.get(name + "_bucket").stream()
                            .filter(s -> "PAYMENT".equals(s.labels().get("checkpoint")))
                            .map(s -> s.labels().get("le")))
                    .as(name)
                    .containsExactly(
                            "5.0E-5", "1.0E-4", "2.5E-4", "5.0E-4", "0.001", "0.002", "0.005", "0.01", "0.02", "0.05",
                            "+Inf");
        }

        assertThat(now.value("prahari_shard_messages_total")).isEqualTo(3);
        assertThat(now.value("prahari_shard_service_seconds_count")).isEqualTo(3);
        assertThat(now.value("prahari_shard_keys")).isEqualTo(1);
        assertThat(now.value("prahari_shard_alive"))
                .isEqualTo(server.engine().shards().size());
        assertThat(now.value("prahari_shard_heartbeat_age_seconds")).isLessThan(5);
        assertThat(now.value("prahari_journal_bytes_written_total")).isPositive();
        assertThat(now.value("prahari_journal_fsync_seconds_count")).isBetween(1.0, 3.0);
        assertThat(now.value("prahari_journal_batch_records_sum")).isEqualTo(3);
        assertThat(now.value("prahari_journal_commit_delay_seconds_sum"))
                .isGreaterThanOrEqualTo(now.value("prahari_journal_fsync_seconds_sum"));
        assertThat(now.value("prahari_journal_segments")).isEqualTo(1);
        assertThat(now.value("prahari_journal_disk_used_bytes")).isPositive();
        assertThat(now.value("prahari_journal_disk_free_bytes")).isGreaterThan(1e6);

        assertThat(now.value("prahari_ruleset_version")).isEqualTo(2);
        assertThat(now.value("prahari_ruleset_rules", "mode", "live")).isEqualTo(1);
        assertThat(now.value("prahari_ruleset_rules", "mode", "shadow")).isEqualTo(1);
        assertThat(now.value("prahari_ruleset_publishes_total", "result", "success"))
                .isEqualTo(1);
        assertThat(now.value("prahari_ruleset_publishes_total", "result", "invalid_config"))
                .isEqualTo(1);
        assertThat(now.value("prahari_ruleset_publishes_total", "result", "failed"))
                .isEqualTo(1);
        assertThat(now.value("prahari_profile_reloads_total", "result", "success"))
                .isEqualTo(1);
        assertThat(now.value("prahari_clock_skew_seconds")).isCloseTo(0, within(5.0));
        assertThat(now.value("prahari_postgres_up")).isEqualTo(1);
        assertThat(now.value("prahari_recovery_in_progress")).isZero();
        assertThat(now.value("prahari_recovery_duration_seconds", "phase", "total"))
                .isGreaterThanOrEqualTo(now.value("prahari_recovery_duration_seconds", "phase", "rules"));
    }

    private static DecideRequest payment(String id, long paise) {
        return DecideRequest.newBuilder()
                .setRequestId(id)
                .setCheckpoint(prahari.grpc.v1.Checkpoint.CHECKPOINT_PAYMENT)
                .setUserId("U1")
                .setDeviceId("D1")
                .setPayeeId("P1")
                .setAmountPaise(paise)
                .build();
    }

    @Test
    void coldCountersRollbacksAndBacktests() throws Exception {
        start();
        Instant from = Instant.now();
        server.rule("FAST", "count(user, 1h) >= 3", "BLOCK", "LIVE");
        server.publish();
        assertThat(Scrape.of(server).value("prahari_ruleset_cold_counters")).isEqualTo(1);
        for (int i = 0; i < 20; i++) {
            server.pay("r" + i, "U1", "P1", 100);
        }
        server.post("/api/v1/rule-sets/1/rollback", "{}").expect(201);
        Thread.sleep(20); // the receive clock may be a little ahead of this one
        server.post("/api/v1/backtests", """
                {"from": "%s", "to": "%s", "rules": [{"ruleId": "FAST"}]}""".formatted(from, Instant.now())).expect(202);
        await(
                "the back-test",
                () -> Scrape.of(server).value("prahari_backtest_duration_seconds_count", "result", "success") == 1);
        Scrape now = Scrape.of(server);
        assertThat(now.value("prahari_backtest_records_replayed_total")).isEqualTo(20);
        assertThat(now.value("prahari_backtest_jobs", "state", "running")).isZero();
        assertThat(now.value("prahari_ruleset_rollbacks_total")).isEqualTo(1);
        assertThat(now.value("prahari_ruleset_cold_counters")).isZero();
        assertThat(now.value("prahari_ruleset_version")).isEqualTo(3);
        assertThat(now.value("prahari_rule_matches_total", "rule_id", "FAST"))
                .as("still there without the rule")
                .isEqualTo(17);
    }

    /** What the design doc §14.1 asks for: the rule inside and outside its rollout, side by side. */
    @Test
    void aRolloutShowsWhatTheRuleDoesInsideAndWhatItWouldDoOutside() {
        start();
        server.rule("HALF", "txn.amount > 1", "REVIEW", "LIVE");
        server.rollout("HALF", 1, 50, null).expect(200);
        server.publish();
        for (int i = 0; i < 60; i++) {
            server.pay("r" + i, "U" + i, "P1", 200);
        }
        Scrape now = Scrape.of(server);
        double live = now.value("prahari_rule_matches_total", "rule_id", "HALF", "mode", "live");
        assertThat(live).isBetween(10.0, 50.0);
        assertThat(now.value("prahari_rule_matches_total", "rule_id", "HALF", "mode", "shadow"))
                .isEqualTo(60 - live);
        assertThat(now.value("prahari_rule_rollout_percent", "rule_id", "HALF")).isEqualTo(50);
        server.mode("HALF", "SHADOW").expect(200);
        server.publish();
        assertThat(Scrape.of(server).samples).doesNotContainKey("prahari_rule_rollout_percent");
    }

    @Test
    void damageInTheJournalIsCountedAndLogged(CapturedOutput output) throws IOException {
        TestDatabase database = new TestDatabase();
        try (TestServer before = TestServer.start(database, data)) {
            before.rule("COUNTS", "count(user, 1h) >= 100", "BLOCK", "LIVE");
            before.publish();
            for (int i = 0; i < 30; i++) {
                before.pay("r" + i, "U1", "P1", 100);
            }
        }
        Path file;
        try (Stream<Path> files = Files.list(data.resolve("journal"))) {
            file = files.findFirst().orElseThrow();
        }
        byte[] journal = Files.readAllBytes(file);
        journal[journal.length / 2] ^= 1;
        Files.write(file, journal);
        Files.write(file, new byte[] {1, 2, 3, 4, 5}, StandardOpenOption.APPEND);

        server = TestServer.start(database, data);
        Scrape now = Scrape.of(server);
        assertThat(now.value("prahari_journal_corrupt_records_total", "kind", "mid_file"))
                .isEqualTo(1);
        assertThat(now.value("prahari_journal_corrupt_records_total", "kind", "torn_tail"))
                .isEqualTo(1);
        assertThat(now.value("prahari_journal_skipped_bytes_total")).isGreaterThan(5 + 50);
        assertThat(now.value("prahari_recompute_shard_gaps_total")).isEqualTo(1);
        assertThat(now.value("prahari_recovery_records_replayed")).isEqualTo(29);
        assertThat(output.getOut())
                .contains("\"event\":\"journal_corruption\"", "\"event\":\"journal_torn_tail_skipped\"")
                .contains("\"event\":\"counter_gap\"");
    }

    /** A label with a user, a payee or a request in it would make a new series for each (11 §2.3). */
    @Test
    void tenThousandUsersMakeNoNewSeriesAndNoLogLines(CapturedOutput output) {
        start();
        publishTwoRules();
        server.pay("first", "U0", "P0", 100);
        Scrape.of(server);
        Set<String> seriesBefore = Scrape.of(server).series();
        long linesBefore = output.toString().lines().count();
        for (int i = 0; i < 10_000; i++) {
            server.engine()
                    .decide(new DecisionRequest(
                            "many" + i,
                            i % 5 == 0 ? Checkpoint.ADD_PAYEE : Checkpoint.PAYMENT,
                            "user" + i,
                            "device" + i,
                            "payee" + i,
                            i % 5 == 0 ? 0 : 100L * i,
                            "",
                            false,
                            false));
        }
        Scrape after = Scrape.of(server);
        assertThat(after.value("prahari_decisions_total")).isEqualTo(10_001);
        assertThat(after.series()).hasSizeGreaterThan(200).isEqualTo(seriesBefore);
        assertThat(output.toString().lines().skip(linesBefore))
                .as("log lines")
                .allMatch(line -> line.contains("fallback_summary"))
                .hasSizeLessThan(5);
    }

    @Test
    void fallbacksAreCountedAndLoggedAsOneSummary(CapturedOutput output) throws Exception {
        start("--prahari.fallback-summary-interval=200ms");
        server.rule("COUNTS", "count(user, 1h) >= 100", "BLOCK", "LIVE");
        server.post("/api/v1/rule-sets", "{\"config\": {\"timeLimitMs\": 1}}").expect(201);
        hooks = new FaultHooks() {
            @Override
            public void beforeShardApply(int shardId) {
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        for (int i = 0; i < 30; i++) {
            server.pay("slow" + i, "U1", "P1", 100);
        }
        hooks = FaultHooks.NONE;
        Scrape now = Scrape.of(server);
        double fallbacks = now.value("prahari_fallbacks_total", "checkpoint", "PAYMENT", "reason", "timeout");
        assertThat(fallbacks).isGreaterThan(20);
        assertThat(now.value("prahari_late_shard_replies_total")).isEqualTo(fallbacks);
        assertThat(now.value("prahari_fallbacks_total", "reason", "overload")).isZero();

        await("all fallbacks in the log", () -> summedUp(output) == (long) fallbacks);
        Thread.sleep(500);
        assertThat(summedUp(output)).as("nothing is logged twice").isEqualTo((long) fallbacks);
        assertThat(summaries(output).count()).isLessThan(10);
    }

    private static Stream<String> summaries(CapturedOutput output) {
        return output.toString().lines().filter(line -> line.contains("\"event\":\"fallback_summary\""));
    }

    private static long summedUp(CapturedOutput output) {
        Pattern timeouts = Pattern.compile("\"timeouts\":(\\d+)");
        return summaries(output)
                .mapToLong(line -> {
                    Matcher number = timeouts.matcher(line);
                    assertThat(number.find()).as(line).isTrue();
                    return Long.parseLong(number.group(1));
                })
                .sum();
    }
}
