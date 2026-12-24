package io.github.airajena.prahari.core.shard;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.counter.EntityType;
import java.util.Objects;
import java.util.concurrent.locks.LockSupport;

/**
 * One "read then add" message to one shard, and the shard's reply in the same object.
 *
 * <p>A decision sends one request to each shard it touches. A request carries every key of that
 * decision that lives in the shard (at most one per entity type) and the event they share. The
 * shard reads all their counters as they were before the event, adds the event, stamps the reply
 * with its {@code shardSeq}, and marks the request done.
 *
 * <p><b>Threads.</b> The caller fills the request, offers it, then waits with {@link #await}. The
 * shard thread writes the reply fields, then sets the volatile {@code done} flag. Reading {@code
 * done == true} therefore guarantees the caller sees every reply field. A request may be reused
 * with {@link #event} once it is done; never while a shard may still hold it.
 *
 * <p>The object owns its arrays, so the shard writes replies without allocating (NFR-7).
 */
public final class ShardRequest {

    /** At most one key per entity type: user, device, payee, pair. */
    public static final int MAX_KEYS = EntityType.values().length;

    private static final int AWAIT_SPINS = 128;

    private final EntityType[] entities = new EntityType[MAX_KEYS];
    private final long[] keyHashes = new long[MAX_KEYS];
    private final long[][] values;
    private final long[] saturatedMasks = new long[MAX_KEYS];
    private int keyCount;

    private long eventMicros;
    private Checkpoint checkpoint = Checkpoint.PAYMENT;
    private long amountPaise;
    private long payerHash;

    private int shardId = -1;
    private long shardSeq = -1;
    private volatile boolean done;
    private volatile Thread waiter;

    /** @param valuesPerKey room for this many counter values per key, see {@link CounterLayout#maxSpecsPerEntity} */
    public ShardRequest(int valuesPerKey) {
        this.values = new long[MAX_KEYS][valuesPerKey];
    }

    /**
     * Starts a new event, clearing keys and the previous reply.
     *
     * @param eventMicros the decision's receive time, epoch microseconds
     * @param payerHash the payer's key hash, added to distinct-payer counters
     */
    public ShardRequest event(long eventMicros, Checkpoint checkpoint, long amountPaise, long payerHash) {
        this.eventMicros = eventMicros;
        this.checkpoint = Objects.requireNonNull(checkpoint, "checkpoint");
        this.amountPaise = amountPaise;
        this.payerHash = payerHash;
        this.keyCount = 0;
        this.shardId = -1;
        this.shardSeq = -1;
        this.done = false;
        return this;
    }

    public ShardRequest addKey(EntityType entity, long keyHash) {
        if (keyCount == MAX_KEYS) {
            throw new IllegalStateException("a request holds at most " + MAX_KEYS + " keys");
        }
        entities[keyCount] = Objects.requireNonNull(entity, "entity");
        keyHashes[keyCount] = keyHash;
        keyCount++;
        return this;
    }

    // ---- caller side: waiting and reading the reply ----

    public boolean isDone() {
        return done;
    }

    /**
     * Waits until the shard has replied or the deadline passes. Spins briefly, then parks. Safe on
     * virtual threads.
     *
     * @param deadlineNanos a {@link System#nanoTime()} value
     * @return {@code true} if the reply arrived in time
     */
    public boolean await(long deadlineNanos) {
        for (int i = 0; i < AWAIT_SPINS; i++) {
            if (done) {
                return true;
            }
            Thread.onSpinWait();
        }
        waiter = Thread.currentThread();
        try {
            while (!done) {
                long left = deadlineNanos - System.nanoTime();
                if (left <= 0) {
                    return false;
                }
                LockSupport.parkNanos(this, left);
            }
            return true;
        } finally {
            waiter = null;
        }
    }

    /** The value of counter {@code spec} of key {@code key}, before this event. Valid once done. */
    public long value(int key, int spec) {
        return values[key][spec];
    }

    /** Whether distinct counter {@code spec} of key {@code key} hit its cap (FR-21). Valid once done. */
    public boolean saturated(int key, int spec) {
        return (saturatedMasks[key] & (1L << spec)) != 0;
    }

    public int shardId() {
        return shardId;
    }

    /** The shard's sequence number for this event, or -1 before the reply. */
    public long shardSeq() {
        return shardSeq;
    }

    public int keyCount() {
        return keyCount;
    }

    public EntityType entity(int key) {
        return entities[key];
    }

    public long keyHash(int key) {
        return keyHashes[key];
    }

    public long eventMicros() {
        return eventMicros;
    }

    public Checkpoint checkpoint() {
        return checkpoint;
    }

    public long amountPaise() {
        return amountPaise;
    }

    public long payerHash() {
        return payerHash;
    }

    int valuesPerKey() {
        return values[0].length;
    }

    // ---- shard side ----

    long[] valuesOut(int key) {
        return values[key];
    }

    void saturatedMask(int key, long mask) {
        saturatedMasks[key] = mask;
    }

    /** Publishes the reply. Called once, by the thread that applied the event. */
    void complete(int shardId, long shardSeq) {
        this.shardId = shardId;
        this.shardSeq = shardSeq;
        done = true; // volatile write: publishes every reply field written before it
        Thread w = waiter;
        if (w != null) {
            LockSupport.unpark(w);
        }
    }
}
