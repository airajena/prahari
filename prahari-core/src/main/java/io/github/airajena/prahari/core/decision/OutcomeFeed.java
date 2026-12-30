package io.github.airajena.prahari.core.decision;

import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.counter.Window;
import io.github.airajena.prahari.core.shard.ShardGroup;
import io.github.airajena.prahari.core.shard.ShardRequest;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Counts what became of payments (03 §14.3). An outcome goes through the queues of the shards and into the
 * journal like a payment, so a replay repeats it at the same place.
 *
 * <p>Takes one outcome after the other, and the next one only when the one before is on its way to the journal.
 * So the journal never has an outcome without all those that came before it in the feed, and the newest one says
 * where to continue.
 *
 * <p>Not thread-safe: one thread reads the feed.
 */
public final class OutcomeFeed {

    private static final long RETRY_NANOS = 100_000;

    private final ShardGroup shards;
    private final SplitPayees splitPayees;
    private final JournalQueue journal;
    private final Sequencer sequencer;
    private final Supplier<ActiveRules> rules;
    private final Map<Integer, Long> positions = new HashMap<>();

    private PaymentOutcome outcome;
    private long receiveMicros;
    private long ruleSetVersion;
    private final ShardRequest[] messages = new ShardRequest[ShardRequest.MAX_KEYS];
    private final int[] shardOf = new int[ShardRequest.MAX_KEYS];
    private int count;
    private int accepted;
    private int payeePart;

    OutcomeFeed(
            ShardGroup shards,
            SplitPayees splitPayees,
            JournalQueue journal,
            Sequencer sequencer,
            Supplier<ActiveRules> rules) {
        this.shards = shards;
        this.splitPayees = splitPayees;
        this.journal = journal;
        this.sequencer = sequencer;
        this.rules = rules;
    }

    /** {@code true} if it is too old for every window. It is then only noted that it came (FR-55). */
    public static boolean isTooOld(long eventMicros, long receiveMicros) {
        return Window.ONE_DAY.bucketOf(eventMicros) <= Window.ONE_DAY.bucketOf(receiveMicros) - Window.BUCKETS;
    }

    /** Per partition, the last outcome that is counted. Only the thread that reads the feed may ask. */
    public Map<Integer, Long> positions() {
        return Map.copyOf(positions);
    }

    void restore(Map<Integer, Long> counted) {
        positions.putAll(counted);
    }

    /**
     * Counts an outcome and gives it to the journal. Waits as long as the shards or the journal have no room.
     *
     * @return {@code false} if it was told to stop before anything was counted
     */
    public boolean apply(PaymentOutcome next, BooleanSupplier stopped) {
        while (!begin(next)) {
            if (stopped.getAsBoolean()) {
                return false;
            }
            LockSupport.parkNanos(RETRY_NANOS);
        }
        while (!step()) {
            if (accepted < count) {
                LockSupport.parkNanos(RETRY_NANOS); // a full queue
            } else {
                for (int i = 0; i < count; i++) {
                    messages[i].awaitReply();
                }
            }
        }
        return true;
    }

    /**
     * Starts with an outcome.
     *
     * @return {@code false} if nothing happened: the journal has no room, or a shard is dead. After the restart
     *     that follows (FM-SHD-1), the feed gives this outcome again
     */
    public boolean begin(PaymentOutcome next) {
        if (outcome != null) {
            throw new IllegalStateException("not done with " + outcome);
        }
        if (anyShardStopped() || !journal.reserve()) {
            return false;
        }
        receiveMicros = sequencer.clock().nowMicros();
        outcome = next.notAfter(receiveMicros);
        ActiveRules now = rules.get();
        ruleSetVersion = now.ruleSet().version();
        count = 0;
        accepted = 0;
        payeePart = -1;
        long payerHash = outcome.keyHash(EntityType.USER);
        messageTo(shards.shardOf(payerHash), now); // even if there is nothing to count, for the position
        if (!isTooOld(outcome.eventMicros(), receiveMicros)) {
            for (EntityType entity : now.countedBy(outcome.type())) {
                String name = outcome.name(entity);
                if (name != null && name.isEmpty()) {
                    continue;
                }
                long keyHash = outcome.keyHash(entity);
                SplitPayees.Parts parts = entity == EntityType.PAYEE ? splitPayees.find(outcome.payeeId()) : null;
                if (parts != null) {
                    payeePart = parts.partOf(payerHash);
                    keyHash = parts.keyHash(payeePart);
                }
                messageTo(shards.shardOf(keyHash), now).addKey(entity, keyHash, name);
            }
        }
        return true;
    }

    private boolean anyShardStopped() {
        for (int i = 0; i < shards.size(); i++) {
            if (shards.shard(i).isStopped()) {
                return true;
            }
        }
        return false;
    }

    private ShardRequest messageTo(int shard, ActiveRules now) {
        for (int i = 0; i < count; i++) {
            if (shardOf[i] == shard) {
                return messages[i];
            }
        }
        messages[count] = new ShardRequest(ruleSetVersion, now.layout(), false)
                .outcome(
                        outcome.eventMicros(),
                        outcome.type(),
                        outcome.amountPaise(),
                        outcome.partition(),
                        outcome.offset());
        shardOf[count] = shard;
        return messages[count++];
    }

    /**
     * Does what is possible now, without waiting.
     *
     * @return {@code true} once the outcome is counted and the journal has its record
     */
    public boolean step() {
        while (accepted < count) {
            if (shards.shard(shardOf[accepted]).offer(messages[accepted])) {
                accepted++;
            } else if (shards.shard(shardOf[accepted]).isStopped()) {
                count--; // it died just now, so its counters are gone anyway
                messages[accepted] = messages[count];
                shardOf[accepted] = shardOf[count];
            } else {
                return false;
            }
        }
        for (int i = 0; i < count; i++) {
            if (!messages[i].isDone()) {
                return false;
            }
        }
        journal.publish(new OutcomeRecord(
                sequencer.next(),
                receiveMicros,
                ruleSetVersion,
                outcome,
                ShardTouch.of(messages, count),
                System.nanoTime()));
        for (int i = 0; i < count; i++) {
            if (shardOf[i] == payeePart && messages[i].reply() == ShardRequest.Reply.OK) {
                splitPayees
                        .find(outcome.payeeId())
                        .counted(payeePart, outcome.eventMicros(), outcome.type(), outcome.amountPaise());
            }
        }
        positions.put(outcome.partition(), outcome.offset());
        outcome = null;
        return true;
    }
}
