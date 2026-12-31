package io.github.airajena.prahari.bench;

import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.decision.DecisionEngine;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.github.airajena.prahari.core.decision.EngineConfig;
import io.github.airajena.prahari.core.decision.MonotonicClock;
import io.github.airajena.prahari.core.decision.Sequencer;
import io.github.airajena.prahari.core.journal.JournalConfig;
import io.github.airajena.prahari.core.journal.JournalListener;
import io.github.airajena.prahari.core.journal.JournalWriter;
import io.github.airajena.prahari.core.profile.ProfileSet;
import io.github.airajena.prahari.core.queue.QueueType;
import io.github.airajena.prahari.core.replay.Recovery;
import io.github.airajena.prahari.core.replay.RuleSetHistory;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.core.shard.ShardGroup;
import io.github.airajena.prahari.core.snapshot.SnapshotHeader;
import io.github.airajena.prahari.core.snapshot.SnapshotListener;
import io.github.airajena.prahari.core.snapshot.SnapshotWriter;
import io.github.airajena.prahari.sim.StandardRules;
import io.github.airajena.prahari.sim.loadgen.Answer;
import io.github.airajena.prahari.sim.traffic.Population;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Stream;
import org.HdrHistogram.ConcurrentHistogram;
import org.HdrHistogram.Histogram;

/** The whole engine in this process, with a real journal, but without gRPC (09 §3.1). */
final class EngineTarget implements Target {

    private final DecisionEngine engine;
    private final JournalWriter journal;
    private final JournalWatch journalWatch = new JournalWatch();
    private final Path journalDir;
    private final SnapshotWatch snapshotWatch = new SnapshotWatch();
    private final SnapshotWriter snapshots;
    private final JvmWatch jvm;
    private final ShardWatch shardWatch;
    private final Thread publisher;
    private volatile boolean closing;
    private volatile Histogram inside = new ConcurrentHistogram(3);
    private final Histogram compile = new Histogram(3);

    EngineTarget(Options options, Population population) throws IOException {
        EngineConfig defaults = EngineConfig.defaults();
        EngineConfig config = new EngineConfig(
                options.number("shards", ShardGroup.defaultShardCount()),
                QueueType.valueOf(options.text("queue", QueueType.DEFAULT.name())),
                defaults.shardQueueCapacity(),
                defaults.journalCapacity(),
                Boolean.parseBoolean(options.text("split-hot", "false")) ? Set.of(LoadBenchmark.HOT_PAYEE) : Set.of());
        FaultHooks hooks = slower(options.number("shard-micros", 0));
        RuleSet rules = StandardRules.compile(1);
        ProfileSet profiles = population.profileSet(1);
        Path recoverFrom = options.path("recover-from");
        if (recoverFrom == null) {
            engine = new DecisionEngine(config, rules, profiles, new Sequencer(new MonotonicClock(0), 0), hooks);
        } else {
            engine = Recovery.run(recoverFrom, RuleSetHistory.of(rules)).engine(config, rules, profiles, hooks);
        }
        // Never in the project folder: that one may be synced to a cloud, which makes fsync slow.
        journalDir = Files.createTempDirectory("prahari-bench-journal");
        JournalConfig usual = JournalConfig.in(journalDir);
        journal = new JournalWriter(
                engine.journal(),
                new JournalConfig(
                        journalDir,
                        Duration.ofMillis(options.number(
                                "commit-millis", (int) usual.commitInterval().toMillis())),
                        options.number("commit-records", usual.commitRecords()),
                        usual.retention()),
                config.shardCount(),
                engine.nowMicros(),
                journalWatch);
        jvm = new JvmWatch(Boolean.parseBoolean(options.text("sample-allocations", "false")));
        int snapshotEvery = options.number("snapshot-every-millis", 0);
        snapshots = snapshotEvery == 0
                ? null
                : new SnapshotWriter(
                        engine.shards(),
                        journalDir.resolve("snapshots"),
                        Duration.ofMillis(snapshotEvery),
                        engine.nowMicros(),
                        snapshotWatch);
        engine.start();
        journal.start(engine.nowMicros());
        if (snapshots != null) {
            snapshots.start();
        }
        shardWatch = new ShardWatch(engine.shards());
        int publishEvery = options.number("publish-every-millis", 0);
        publisher =
                publishEvery == 0 ? null : Thread.ofPlatform().name("publisher").start(() -> publish(publishEvery));
    }

    /** Makes every message cost more, as if shards had more to do or the processor were slower. */
    private static FaultHooks slower(int micros) {
        if (micros == 0) {
            return FaultHooks.NONE;
        }
        return new FaultHooks() {
            @Override
            public void beforeShardApply(int shardId) {
                long until = System.nanoTime() + micros * 1_000L;
                while (System.nanoTime() < until) {
                    Thread.onSpinWait();
                }
            }
        };
    }

    private void publish(int everyMillis) {
        long next = System.nanoTime();
        for (long version = 2; !closing; version++) {
            long from = System.nanoTime();
            RuleSet rules = StandardRules.compile(version);
            engine.publish(rules);
            compile.recordValue(System.nanoTime() - from);
            next += Duration.ofMillis(everyMillis).toNanos();
            LockSupport.parkNanos(next - System.nanoTime());
        }
    }

    @Override
    public Answer answer(DecisionRequest request) {
        long from = System.nanoTime();
        try {
            return Answer.of(engine.decide(request));
        } finally {
            inside.recordValue(System.nanoTime() - from);
        }
    }

    @Override
    public void startMeasuring() {
        inside = new ConcurrentHistogram(3);
        journalWatch.startMeasuring();
        snapshotWatch.measuring = true;
        shardWatch.startMeasuring();
        jvm.startMeasuring();
    }

    @Override
    public Histogram inside() {
        return inside;
    }

    @Override
    public Map<String, String> notes() throws Exception {
        Map<String, String> notes = jvm.notes(inside.getTotalCount());
        long keys = 0;
        for (int i = 0; i < engine.shards().size(); i++) {
            keys += engine.shards().shard(i).stats().keys();
        }
        notes.put("keys", Long.toString(keys));
        notes.putAll(shardWatch.notes());
        notes.putAll(journalWatch.notes());
        if (snapshots != null) {
            notes.putAll(snapshotWatch.notes());
        }
        if (publisher != null) {
            closing = true;
            publisher.join();
            notes.put("publishes", Long.toString(compile.getTotalCount()));
            notes.put("compileP50Micros", Long.toString(compile.getValueAtPercentile(50) / 1_000));
        }
        return notes;
    }

    @Override
    public void close() throws IOException {
        closing = true;
        if (snapshots != null) {
            snapshots.close();
        }
        shardWatch.close();
        engine.close();
        journal.close();
        jvm.close();
        deleteAll(journalDir);
    }

    static void deleteAll(Path dir) throws IOException {
        try (Stream<Path> files = Files.walk(dir)) {
            for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(file);
            }
        }
    }

    /** How evenly the shards are loaded. */
    private static final class ShardWatch implements AutoCloseable {

        private final ShardGroup shards;
        private final Histogram longestQueue = new Histogram(3);
        private final long[] messagesBefore;
        private final long[] busyBefore;
        private long startNanos;
        private volatile boolean measuring;
        private volatile boolean closed;
        private final Thread thread;

        ShardWatch(ShardGroup shards) {
            this.shards = shards;
            this.messagesBefore = new long[shards.size()];
            this.busyBefore = new long[shards.size()];
            this.thread = Thread.ofPlatform().name("queue-watch").start(() -> {
                while (!closed) {
                    LockSupport.parkNanos(1_000_000);
                    if (measuring) {
                        int longest = 0;
                        for (int i = 0; i < shards.size(); i++) {
                            longest = Math.max(longest, shards.shard(i).queueSize());
                        }
                        longestQueue.recordValue(longest);
                    }
                }
            });
        }

        void startMeasuring() {
            for (int i = 0; i < shards.size(); i++) {
                messagesBefore[i] = shards.shard(i).stats().messages();
                busyBefore[i] = shards.shard(i).stats().serviceNanos().sum();
            }
            startNanos = System.nanoTime();
            measuring = true;
        }

        /** Stops measuring. */
        Map<String, String> notes() throws InterruptedException {
            double took = System.nanoTime() - startNanos;
            close();
            thread.join();
            long all = 0;
            long most = 0;
            double busiest = 0;
            for (int i = 0; i < shards.size(); i++) {
                long messages = shards.shard(i).stats().messages() - messagesBefore[i];
                all += messages;
                most = Math.max(most, messages);
                busiest = Math.max(
                        busiest, (shards.shard(i).stats().serviceNanos().sum() - busyBefore[i]) / took);
            }
            return Map.of(
                    "messagesPerSecond",
                    String.format(Locale.ROOT, "%.0f", all / took * 1e9),
                    "busiestShardPercentOfMessages",
                    String.format(Locale.ROOT, "%.1f", 100.0 * most / all),
                    "busiestShardPercentBusy",
                    String.format(Locale.ROOT, "%.1f", 100 * busiest),
                    "longestQueueP99",
                    Long.toString(longestQueue.getValueAtPercentile(99)),
                    "longestQueueMax",
                    Long.toString(longestQueue.getMaxValue()));
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    /** Counts what the snapshot thread reports. */
    private static final class SnapshotWatch implements SnapshotListener {

        private final Histogram pause = new ConcurrentHistogram(3);
        private final Histogram copy = new ConcurrentHistogram(3);
        private final Histogram whole = new ConcurrentHistogram(3);
        private final Histogram size = new ConcurrentHistogram(3);
        private volatile boolean measuring;

        @Override
        public void taken(SnapshotHeader header, long bytes, long copyNanos, long longestHoldNanos, long tookNanos) {
            if (measuring) {
                pause.recordValue(longestHoldNanos);
                copy.recordValue(copyNanos);
                whole.recordValue(tookNanos);
                size.recordValue(bytes);
            }
        }

        @Override
        public void failed(int shardId, Exception error) {
            throw new IllegalStateException("no snapshot of shard " + shardId, error);
        }

        Map<String, String> notes() {
            return Map.of(
                    "snapshots", Long.toString(whole.getTotalCount()),
                    "snapshotPauseP50Micros", Long.toString(pause.getValueAtPercentile(50) / 1_000),
                    "snapshotPauseMaxMicros", Long.toString(pause.getMaxValue() / 1_000),
                    "snapshotCopyP50Micros", Long.toString(copy.getValueAtPercentile(50) / 1_000),
                    "snapshotWholeP50Micros", Long.toString(whole.getValueAtPercentile(50) / 1_000),
                    "snapshotKiloBytes", Long.toString(size.getValueAtPercentile(50) >> 10));
        }
    }

    /** Counts what the journal thread reports. */
    private static final class JournalWatch implements JournalListener {

        private final Histogram fsync = new ConcurrentHistogram(3);
        private final Histogram delay = new ConcurrentHistogram(3);
        private volatile boolean measuring;
        private volatile long startNanos;

        void startMeasuring() {
            startNanos = System.nanoTime();
            measuring = true;
        }

        @Override
        public void committed(int records, long bytes, long syncNanos, long oldestWaitNanos) {
            if (measuring) {
                fsync.recordValue(syncNanos);
                delay.recordValue(oldestWaitNanos);
            }
        }

        Map<String, String> notes() {
            double seconds = (System.nanoTime() - startNanos) / 1e9;
            return Map.of(
                    "fsyncsPerSecond", String.format(Locale.ROOT, "%.0f", fsync.getTotalCount() / seconds),
                    "fsyncP50Micros", Long.toString(fsync.getValueAtPercentile(50) / 1_000),
                    "fsyncP99Micros", Long.toString(fsync.getValueAtPercentile(99) / 1_000),
                    "commitDelayP50Micros", Long.toString(delay.getValueAtPercentile(50) / 1_000),
                    "commitDelayP99Micros", Long.toString(delay.getValueAtPercentile(99) / 1_000));
        }
    }
}
