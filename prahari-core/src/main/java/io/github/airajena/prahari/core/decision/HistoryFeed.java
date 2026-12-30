package io.github.airajena.prahari.core.decision;

import io.github.airajena.prahari.core.counter.KeyHistory;
import io.github.airajena.prahari.core.shard.Shard;
import io.github.airajena.prahari.core.shard.ShardGroup;
import io.github.airajena.prahari.core.shard.ShardRequest;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Adds to the counters what they did not count before they were kept (03 §14.4). It goes through the queues of the
 * shards and into the journal like a payment, so a replay repeats it at the same place.
 *
 * <p>Takes one history after the other, and the next one only when the one before is on its way to the journal. So
 * however much there is to add, a payment never waits for more than one of them.
 *
 * <p>Not thread-safe: one thread at a time.
 */
public final class HistoryFeed {

    private static final long RETRY_NANOS = 100_000;

    private final ShardGroup shards;
    private final JournalQueue journal;
    private final Sequencer sequencer;
    private final Supplier<ActiveRules> rules;

    private KeyHistory missed;
    private final ShardRequest[] message = new ShardRequest[1];
    private long receiveMicros;
    private long ruleSetVersion;
    private boolean sent;
    private long added;

    HistoryFeed(ShardGroup shards, JournalQueue journal, Sequencer sequencer, Supplier<ActiveRules> rules) {
        this.shards = shards;
        this.journal = journal;
        this.sequencer = sequencer;
        this.rules = rules;
    }

    /**
     * Adds one history and gives it to the journal. Waits as long as the shard or the journal has no room.
     *
     * @return {@code false} if it was told to stop before anything was added, or if the shard is dead
     * @throws IllegalStateException if the shard could not add it
     */
    public boolean apply(KeyHistory next, BooleanSupplier stopped) {
        while (!begin(next)) {
            if (stopped.getAsBoolean() || shardOf(next).isStopped()) {
                return false;
            }
            LockSupport.parkNanos(RETRY_NANOS);
        }
        while (!step()) {
            if (sent) {
                message[0].awaitReply();
            } else {
                LockSupport.parkNanos(RETRY_NANOS); // a full queue
            }
        }
        return !shardOf(next).isStopped();
    }

    private Shard shardOf(KeyHistory history) {
        return shards.shard(shards.shardOf(history.keyHash()));
    }

    /**
     * Starts with a history.
     *
     * @return {@code false} if nothing happened: the journal has no room, or the shard is dead
     */
    public boolean begin(KeyHistory next) {
        if (missed != null) {
            throw new IllegalStateException("not done with " + missed);
        }
        if (shardOf(next).isStopped() || !journal.reserve()) {
            return false;
        }
        missed = next;
        receiveMicros = sequencer.clock().nowMicros();
        ActiveRules now = rules.get();
        ruleSetVersion = now.ruleSet().version();
        message[0] = new ShardRequest(ruleSetVersion, now.layout(), false)
                .history(next)
                .addKey(next.counter().entity(), next.keyHash());
        sent = false;
        return true;
    }

    /**
     * Does what is possible now, without waiting.
     *
     * @return {@code true} once the history is added and the journal has its record, or the shard is dead
     * @throws IllegalStateException if the shard could not add it
     */
    public boolean step() {
        if (!sent) {
            sent = shardOf(missed).offer(message[0]);
            if (!sent && shardOf(missed).isStopped()) {
                giveUp(); // it died just now, so its counters are gone anyway
                return true;
            }
        }
        if (!sent || !message[0].isDone()) {
            return false;
        }
        if (message[0].reply() == ShardRequest.Reply.ERROR) {
            String what = missed.counter().toString();
            giveUp();
            throw new IllegalStateException("a shard could not add the history of " + what);
        }
        journal.publish(new BackfillRecord(
                sequencer.next(),
                receiveMicros,
                ruleSetVersion,
                missed,
                ShardTouch.of(message, 1).getFirst(),
                System.nanoTime()));
        missed = null;
        added++;
        return true;
    }

    /** How many histories this process has added and given to the journal. */
    public long added() {
        return added;
    }

    private void giveUp() {
        journal.cancel();
        missed = null;
    }
}
