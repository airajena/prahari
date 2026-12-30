package io.github.airajena.prahari.core.decision;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.profile.ProfileSet;
import io.github.airajena.prahari.core.queue.QueueType;
import io.github.airajena.prahari.core.rule.RuleAction;
import io.github.airajena.prahari.core.rule.RuleDefinition;
import io.github.airajena.prahari.core.rule.RuleMode;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.core.rule.RuleSetConfig;
import io.github.airajena.prahari.core.rule.RuleSetException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/** Builders shared by the decision tests. */
public final class Engines {

    public static final long T0 = 1_766_000_000_000_000L;

    /** So long that a test machine hiccup cannot cause a fallback by accident. */
    public static final RuleSetConfig PATIENT = new RuleSetConfig(Duration.ofSeconds(30), 200_000);

    private Engines() {}

    /** A receive clock that moves only when told to. */
    public static final class ManualClock implements ReceiveClock {
        private final AtomicLong micros = new AtomicLong(T0);

        @Override
        public long nowMicros() {
            return micros.get();
        }

        public void advance(Duration by) {
            micros.addAndGet(by.toNanos() / 1_000);
        }
    }

    public static RuleDefinition live(String id, String condition, RuleAction action) {
        return rule(id, Checkpoint.PAYMENT, condition, action, RuleMode.LIVE);
    }

    public static RuleDefinition rule(
            String id, Checkpoint checkpoint, String condition, RuleAction action, RuleMode mode) {
        return new RuleDefinition(id, checkpoint, condition, action, mode, "test rule");
    }

    public static RuleSet rules(long version, RuleSetConfig config, RuleDefinition... rules) {
        try {
            return RuleSet.compile(version, config, List.of(rules));
        } catch (RuleSetException e) {
            throw new AssertionError(e);
        }
    }

    public static DecisionEngine engine(RuleSet rules, ReceiveClock clock) {
        return engine(rules, clock, 64, 1_024, FaultHooks.NONE);
    }

    public static DecisionEngine engine(
            RuleSet rules, ReceiveClock clock, int shardQueue, int journalQueue, FaultHooks hooks) {
        return new DecisionEngine(
                new EngineConfig(4, QueueType.DEFAULT, shardQueue, journalQueue),
                rules,
                ProfileSet.EMPTY,
                new Sequencer(clock, 0),
                hooks);
    }

    public static DecisionRequest payment(String requestId, String user, String payee, long paise) {
        return new DecisionRequest(requestId, Checkpoint.PAYMENT, user, "D-" + user, payee, paise, "", false, false);
    }

    public static DecisionRequest addPayee(String requestId, String user, String payee) {
        return new DecisionRequest(requestId, Checkpoint.ADD_PAYEE, user, "D-" + user, payee, 0, "", false, false);
    }

    /** Runs all steps of one request on this thread, for an engine that was not started. */
    public static Decision step(DecisionEngine engine, DecisionRequest request) {
        PendingDecision pending = engine.begin(request);
        if (pending.reserve() && pending.scatter()) {
            runShards(engine);
            pending.gather(Long.MAX_VALUE / 2 + System.nanoTime() / 2);
        }
        Decision decision = pending.decide();
        runShards(engine);
        pending.record();
        return decision;
    }

    public static void runShards(DecisionEngine engine) {
        for (int i = 0; i < engine.shards().size(); i++) {
            while (engine.shards().shard(i).processOne()) {
                // until this shard's queue is empty
            }
        }
    }

    public static List<DecisionRecord> drain(DecisionEngine engine) {
        return drainAll(engine).stream()
                .filter(DecisionRecord.class::isInstance)
                .map(DecisionRecord.class::cast)
                .toList();
    }

    /** Also what is not a decision. */
    public static List<JournalRecord> drainAll(DecisionEngine engine) {
        List<JournalRecord> out = new ArrayList<>();
        JournalRecord record;
        while ((record = engine.journal().poll()) != null) {
            out.add(record);
        }
        return out;
    }
}
