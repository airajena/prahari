package io.github.airajena.prahari.bench;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.decision.DecisionEngine;
import io.github.airajena.prahari.core.decision.DecisionRecord;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.github.airajena.prahari.core.decision.EngineConfig;
import io.github.airajena.prahari.core.decision.JournalQueue;
import io.github.airajena.prahari.core.decision.MonotonicClock;
import io.github.airajena.prahari.core.decision.Sequencer;
import io.github.airajena.prahari.core.journal.JournalConfig;
import io.github.airajena.prahari.core.journal.JournalListener;
import io.github.airajena.prahari.core.journal.JournalWriter;
import io.github.airajena.prahari.core.profile.ProfileSet;
import io.github.airajena.prahari.core.queue.QueueType;
import io.github.airajena.prahari.core.rule.RuleAction;
import io.github.airajena.prahari.core.rule.RuleDefinition;
import io.github.airajena.prahari.core.rule.RuleMode;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.core.rule.RuleSetConfig;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

/**
 * Journal write throughput and fsync times on a real disk: at a fixed rate, as fast as possible, and
 * as fast as possible with one fsync per record to show what group commit buys.
 *
 * <p>Run with {@code ./gradlew :prahari-bench:journalBenchmark}. Takes about 40 seconds and writes to
 * the system's temporary directory, or to the directory given as argument.
 */
public final class JournalBenchmark {

    private static final int SECONDS = 8;
    private static final int WARM_UP_RECORDS = 200_000;

    private JournalBenchmark() {}

    public static void main(String[] args) throws Exception {
        Path base = args.length > 0 ? Path.of(args[0]) : Path.of(System.getProperty("java.io.tmpdir"));
        DecisionRecord typical = typicalRecord();
        System.out.println("Writing to " + base + " (" + Files.getFileStore(base) + ")");
        run(base, typical, "warm-up", 0, 256, WARM_UP_RECORDS);
        System.out.println();
        run(base, typical, "5,000/s", 5_000, 256, 5_000 * SECONDS);
        run(base, typical, "20,000/s", 20_000, 256, 20_000 * SECONDS);
        run(base, typical, "flat out", 0, 256, 1_500_000);
        run(base, typical, "fsync every record", 0, 1, 5_000);
    }

    private static void run(Path base, DecisionRecord typical, String name, int perSecond, int batch, int records)
            throws IOException {
        Path dir = Files.createTempDirectory(base, "prahari-journal-bench");
        long[] syncs = new long[records];
        long[] waits = new long[records];
        int[] commits = new int[1];
        long[] bytes = new long[1];
        JournalListener listener = new JournalListener() {
            @Override
            public void committed(int count, long size, long syncNanos, long oldestWaitNanos) {
                syncs[commits[0]] = syncNanos;
                waits[commits[0]++] = oldestWaitNanos;
                bytes[0] += size;
            }

            @Override
            public void writeFailed(IOException error) {
                throw new IllegalStateException(error);
            }
        };
        JournalQueue queue = new JournalQueue(QueueType.DEFAULT, 65_536, FaultHooks.NONE);
        JournalConfig config = new JournalConfig(dir, Duration.ofMillis(5), batch, Duration.ofDays(7));
        JournalWriter writer = new JournalWriter(queue, config, 6, 1, listener);
        writer.start(typical.receiveMicros());
        long start = System.nanoTime();
        for (int i = 0; i < records; i++) {
            if (perSecond > 0) {
                long due = start + i * 1_000_000_000L / perSecond;
                while (System.nanoTime() < due) {
                    Thread.onSpinWait();
                }
            }
            while (!queue.reserve()) {
                Thread.onSpinWait();
            }
            queue.publish(handedOffNow(typical));
        }
        writer.close();
        double seconds = (System.nanoTime() - start) / 1e9;
        long[] sync = Arrays.copyOf(syncs, commits[0]);
        long[] wait = Arrays.copyOf(waits, commits[0]);
        Arrays.sort(sync);
        Arrays.sort(wait);
        System.out.printf(
                "%-19s %,9.0f records/s %6.1f MB/s %4d bytes/record %6.1f records/fsync | fsync ms p50 %5.2f p99 %5.2f"
                        + " max %6.2f | hand-over to durable ms p50 %5.2f p99 %5.2f max %6.2f%n",
                name,
                records / seconds,
                bytes[0] / seconds / 1e6,
                bytes[0] / records,
                (double) records / commits[0],
                millis(sync, 0.5),
                millis(sync, 0.99),
                millis(sync, 1),
                millis(wait, 0.5),
                millis(wait, 0.99),
                millis(wait, 1));
        try (Stream<Path> files = Files.list(dir)) {
            for (Path file : files.toList()) {
                Files.delete(file);
            }
        }
        Files.delete(dir);
    }

    private static double millis(long[] sorted, double quantile) {
        return sorted[(int) Math.min(sorted.length - 1L, (long) (quantile * sorted.length))] / 1e6;
    }

    private static DecisionRecord handedOffNow(DecisionRecord r) {
        return new DecisionRecord(
                r.request(),
                r.fingerprint(),
                r.receiveMicros(),
                r.decision(),
                r.ruleSet(),
                r.facts(),
                r.shadowMatches(),
                r.ruleErrors(),
                r.userProfileMissing(),
                r.payeeProfileMissing(),
                r.shardTouches(),
                r.latencyMicros(),
                r.gatherMicros(),
                System.nanoTime());
    }

    /** One real decision with counters on every kind of key and several profile facts. */
    private static DecisionRecord typicalRecord() throws Exception {
        RuleSet rules = RuleSet.compile(
                1,
                RuleSetConfig.DEFAULTS,
                List.of(
                        rule("USER_COUNTS", "count(user, 1m) + count(user, 1h) + count(user, 24h) >= 0"),
                        rule("USER_SUMS", "sum(user, 1h) + sum(user, 24h) > 500000"),
                        rule("DEVICE", "count(device, 1h) + count(device, 24h) > 50"),
                        rule("PAYEE", "distinct_payers(payee, 1h) > 20 && count(payee, 1h) > 20"),
                        rule("PAIR", "pair_sum(user, payee, 24h) > 100000 || pair_count(user, payee, 24h) > 10"),
                        rule("PROFILE", "profile.user.txn_count_30d > 5 && !profile.payee.is_merchant"),
                        rule("PROFILE_2", "profile.payee.account_age_days < 0 && profile.user.exists")));
        try (DecisionEngine engine = new DecisionEngine(
                EngineConfig.defaults(),
                rules,
                ProfileSet.EMPTY,
                new Sequencer(new MonotonicClock(0), 0),
                FaultHooks.NONE)) {
            engine.start();
            DecisionRecord record;
            int attempt = 0;
            do {
                engine.decide(new DecisionRequest(
                        "3f1c9a52-7d1e-4b0a-9c55-0e6a1b2c3d" + attempt++ % 10 + attempt,
                        Checkpoint.PAYMENT,
                        "user-00012345",
                        "device-0098765",
                        "payee-0045678",
                        125_000,
                        "5411",
                        false,
                        false));
                while ((record = (DecisionRecord) engine.journal().poll()) == null) {
                    Thread.onSpinWait();
                }
            } while (record.facts() == null); // the very first call may time out while classes load
            return record;
        }
    }

    private static RuleDefinition rule(String id, String condition) {
        return new RuleDefinition(
                id, Checkpoint.PAYMENT, condition, RuleAction.REVIEW, RuleMode.LIVE, "benchmark rule");
    }
}
