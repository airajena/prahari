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
import io.github.airajena.prahari.sim.StandardRules;
import io.github.airajena.prahari.sim.loadgen.Answer;
import io.github.airajena.prahari.sim.traffic.Population;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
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
    private final JvmWatch jvm;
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
                defaults.journalCapacity());
        RuleSet rules = StandardRules.compile(1);
        ProfileSet profiles = population.profileSet(1);
        Path recoverFrom = options.path("recover-from");
        if (recoverFrom == null) {
            engine = new DecisionEngine(
                    config, rules, profiles, new Sequencer(new MonotonicClock(0), 0), FaultHooks.NONE);
        } else {
            engine = Recovery.run(recoverFrom, RuleSetHistory.of(rules))
                    .engine(config, rules, profiles, FaultHooks.NONE);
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
        engine.start();
        journal.start();
        int publishEvery = options.number("publish-every-millis", 0);
        publisher =
                publishEvery == 0 ? null : Thread.ofPlatform().name("publisher").start(() -> publish(publishEvery));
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
        notes.putAll(journalWatch.notes());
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
        engine.close();
        journal.close();
        jvm.close();
        try (Stream<Path> files = Files.list(journalDir)) {
            for (Path file : files.toList()) {
                Files.delete(file);
            }
        }
        Files.delete(journalDir);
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
