package io.github.airajena.prahari.core.replay;

import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.decision.ActiveRules;
import io.github.airajena.prahari.core.decision.AnsweredRequest;
import io.github.airajena.prahari.core.decision.Decision;
import io.github.airajena.prahari.core.decision.DecisionEngine;
import io.github.airajena.prahari.core.decision.EngineConfig;
import io.github.airajena.prahari.core.decision.Fallback;
import io.github.airajena.prahari.core.decision.MonotonicClock;
import io.github.airajena.prahari.core.decision.ReceiveClock;
import io.github.airajena.prahari.core.decision.Sequencer;
import io.github.airajena.prahari.core.journal.JournalReader;
import io.github.airajena.prahari.core.journal.JournaledDecision;
import io.github.airajena.prahari.core.journal.JournaledEvent;
import io.github.airajena.prahari.core.journal.JournaledOutcome;
import io.github.airajena.prahari.core.profile.ProfileSet;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.core.shard.ShardGroup;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntConsumer;
import java.util.function.LongFunction;

/**
 * Brings an engine back after a restart (design doc §13): replays the last 24 hours of the journal into
 * its counters, remembers the answers of the last 10 minutes, and continues the clock and the sequence
 * numbers after the newest record. If there is a snapshot of every shard, it loads those and replays only what
 * came after them (FR-45).
 *
 * <p>It only reads. If the process dies meanwhile, the next start does the same again (FM-REC-1).
 */
public final class Recovery {

    /**
     * What was found in the journal.
     *
     * @param snapshots how many shards continued from a snapshot: all or none
     * @param snapshotProblems why snapshots were not used
     */
    public record Report(
            long decisions,
            int snapshots,
            List<String> snapshotProblems,
            long answersRemembered,
            long unknownRuleSets,
            long unknownShardSeqs,
            long duplicates,
            List<CounterReplay.Gap> gaps,
            List<JournalReader.Damage> damage,
            Duration took) {}

    /** As long as the idempotency cache remembers a request (FR-11). */
    private static final long ANSWERS_MICROS = Duration.ofMinutes(10).toNanos() / 1_000;

    /** From how long before the oldest snapshot the journal is read: enough for the answers, too. */
    private static final long BEFORE_SNAPSHOT_MICROS = ANSWERS_MICROS + ShardOrder.HORIZON_MICROS;

    private final RuleSetHistory history;
    private final Deque<AnsweredRequest> answered = new ArrayDeque<>();
    /** Per partition of the outcome feed, the last outcome that is counted. */
    private final Map<Integer, Long> outcomesRead = new HashMap<>();

    private long decisions;
    private long lastSequence;
    private long newestMicros;
    private ShardGroup counters;
    private Report report;

    private Recovery(RuleSetHistory history) {
        this.history = history;
    }

    /**
     * Reads the journal, and no snapshots. The new run's journal writer must not have started yet.
     *
     * @param history every rule set the journal may refer to
     */
    public static Recovery run(Path journalDir, RuleSetHistory history) throws IOException {
        return run(journalDir, null, history, percent -> {});
    }

    /**
     * @param snapshotDir where a snapshot writer keeps its files, or {@code null} to replay the whole day
     * @param progress hears how much of the journal is read, in percent, after each hourly file
     */
    public static Recovery run(Path journalDir, Path snapshotDir, RuleSetHistory history, IntConsumer progress)
            throws IOException {
        long from = System.nanoTime();
        JournalReader journal = new JournalReader(journalDir);
        SnapshotSet snapshots = new SnapshotSet(snapshotDir);
        while (true) {
            Recovery recovery = new Recovery(history);
            SnapshotSet.Loaded loaded = snapshots.load();
            try {
                recovery.read(journal, loaded, snapshots, from, progress);
                return recovery;
            } catch (SnapshotRejected e) {
                snapshots.reject(e); // with one less to try, so this ends
            }
        }
    }

    /** @param loaded where to continue, or {@code null} to replay the whole day */
    private void read(
            JournalReader journal,
            SnapshotSet.Loaded loaded,
            SnapshotSet snapshots,
            long startNanos,
            IntConsumer progress)
            throws IOException {
        List<CounterReplay.Gap> gaps = new ArrayList<>();
        List<JournalReader.Damage> damage = new ArrayList<>();
        CounterReplay.Listener listener = new CounterReplay.Listener() {
            @Override
            public void gap(CounterReplay.Gap gap) {
                if (gap.cause() != CounterReplay.GapCause.RANGE_START) {
                    gaps.add(gap);
                }
            }
        };
        CounterReplay replay = loaded == null
                ? new CounterReplay(history, listener)
                : new CounterReplay(history, listener, loaded.shards(), loaded.headers());
        JournalReader.Visitor visitor = new JournalReader.Visitor() {
            private int files;
            private int started;

            @Override
            public void files(int count) {
                files = count;
            }

            @Override
            public void olderFilesSkipped() {
                replay.olderFilesSkipped();
            }

            @Override
            public void segment(String file, long bootId, int shardCount) {
                progress.accept(100 * started++ / files);
                replay.segment(file, bootId, shardCount);
            }

            @Override
            public void decision(JournaledDecision decision) {
                decisions++;
                passed(decision);
                remember(decision);
                replay.decision(decision);
            }

            @Override
            public void other(JournaledEvent event) {
                passed(event);
                if (event instanceof JournaledOutcome outcome) {
                    outcomeRead(outcome.outcome().partition(), outcome.outcome().offset());
                }
                replay.other(event);
            }

            private void passed(JournaledEvent event) {
                lastSequence = Math.max(lastSequence, event.sequence());
                newestMicros = Math.max(newestMicros, event.receiveMicros());
            }

            @Override
            public void damage(JournalReader.Damage d) {
                damage.add(d);
            }
        };
        if (loaded == null) {
            journal.readLastDay(visitor);
        } else if (!journal.readFrom(loaded.oldestMicros() - BEFORE_SNAPSHOT_MICROS, visitor)) {
            throw new SnapshotRejected(
                    SnapshotRejected.ALL_SHARDS, "the snapshots are older than the last day of the journal");
        }
        replay.finish();
        progress.accept(100);
        counters = replay.shards();
        if (counters != null) { // a snapshot knows more than the part of the journal that was read
            long[] offsets = counters.feedOffsets();
            for (int partition = 0; partition < offsets.length; partition++) {
                outcomeRead(partition, offsets[partition]);
            }
        }
        report = new Report(
                decisions,
                loaded == null ? 0 : loaded.headers().size(),
                snapshots.problems(),
                answered.size(),
                replay.unknownRuleSets(),
                replay.unknownShardSeqs(),
                replay.duplicates(),
                List.copyOf(gaps),
                List.copyOf(damage),
                Duration.ofNanos(System.nanoTime() - startNanos));
    }

    private void outcomeRead(int partition, long offset) {
        if (offset >= 0) {
            outcomesRead.merge(partition, offset, Math::max);
        }
    }

    private void remember(JournaledDecision d) {
        List<String> reasons;
        if (d.fallback() == Fallback.NONE) {
            ActiveRules rules = history.exactly(d.ruleSetVersion());
            // Without its rule set, the answer is still right, but its reasons have no names any more.
            reasons = rules == null
                    ? List.of()
                    : d.reasons().stream().map(rules.ruleSet().ruleIds()::get).toList();
        } else {
            reasons = List.of(d.fallback().name());
        }
        answered.addLast(new AnsweredRequest(
                d.request().requestId(),
                d.fingerprint(),
                d.receiveMicros(),
                new Decision(
                        d.sequence(),
                        d.action(),
                        reasons,
                        d.ruleSetVersion(),
                        d.profileVersion(),
                        d.fallback(),
                        false)));
        while (newestMicros - answered.getFirst().receiveMicros() > ANSWERS_MICROS) {
            answered.removeFirst();
        }
    }

    public Report report() {
        return report;
    }

    /** The rebuilt counters. {@code null} if there is no journal. */
    ShardGroup counters() {
        return counters;
    }

    /** Per partition of the outcome feed, the last outcome that is in {@link #counters}. */
    Map<Integer, Long> outcomesRead() {
        return Map.copyOf(outcomesRead);
    }

    /** An engine that continues where the journal ends. It is not started yet. Call this once. */
    public DecisionEngine engine(EngineConfig config, RuleSet rules, ProfileSet profiles, FaultHooks hooks) {
        return engine(config, rules, profiles, hooks, MonotonicClock::new);
    }

    /** @param clockAfter gives a clock that starts after a receive time, or anywhere for 0 */
    public DecisionEngine engine(
            EngineConfig config,
            RuleSet rules,
            ProfileSet profiles,
            FaultHooks hooks,
            LongFunction<ReceiveClock> clockAfter) {
        Sequencer sequencer = new Sequencer(clockAfter.apply(newestMicros), lastSequence);
        DecisionEngine engine = new DecisionEngine(config, rules, profiles, sequencer, hooks);
        if (counters != null) {
            engine.restore(counters, answered, outcomesRead);
        }
        return engine;
    }
}
