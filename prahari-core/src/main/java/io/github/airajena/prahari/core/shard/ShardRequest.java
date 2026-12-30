package io.github.airajena.prahari.core.shard;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.EventType;
import io.github.airajena.prahari.core.counter.CounterTable;
import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.counter.KeyHistory;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.locks.LockSupport;

/**
 * One "read then add" message to one shard, and the shard's reply in the same object.
 *
 * <p>A decision sends one request to each shard it touches. A request carries every key of that
 * decision that lives in the shard (at most one per entity type) and the event they share. The
 * shard reads all their counters as they were before the event, adds the event, stamps the reply
 * with its {@code shardSeq}, and marks the request done. Values come back in the order of the
 * request's own layout, whatever layout the shard is on by then.
 *
 * <p><b>Threads.</b> The caller fills the request, offers it, then waits with {@link #await}. The
 * shard thread writes the reply fields, then sets the volatile {@code reply}. Seeing a reply other than
 * {@code PENDING} therefore guarantees the caller sees every reply field. A request may be reused
 * with {@link #event} once it is done; never while a shard may still hold it.
 *
 * <p>The object owns its arrays, so the shard writes replies without allocating (NFR-7).
 */
public final class ShardRequest {

    /** At most one key per entity type: user, device, payee, pair. */
    public static final int MAX_KEYS = EntityType.values().length;

    /** How the shard answered. */
    public enum Reply {
        /** No answer yet. */
        PENDING,
        /** Counters were read and updated; values and {@code shardSeq} are valid. */
        OK,
        /** The message failed before touching any counter (FM-SHD-5). */
        ERROR,
        /** The shard thread died; whether the counters were updated is unknown (FM-SHD-1). */
        DEAD
    }

    static final int NO_FEED = -1;

    private static final int AWAIT_SPINS = 128;

    private final long layoutVersion;
    private final CounterLayout layout;
    private final boolean wantsValues;
    private final EntityType[] entities = new EntityType[MAX_KEYS];
    private final long[] keyHashes = new long[MAX_KEYS];
    private final String[] names = new String[MAX_KEYS];
    private final long[][] values;
    private final long[] saturatedMasks = new long[MAX_KEYS];
    private int keyCount;

    private long eventMicros;
    private EventType type = EventType.PAYMENT;
    private long count;
    private long amountPaise;
    private long payerHash;
    private KeyHistory history;
    private int feedPartition = NO_FEED;
    private long feedOffset;

    private int shardId = -1;
    private long shardSeq = -1;
    private volatile Reply reply = Reply.PENDING;
    private volatile Thread waiter;

    /**
     * @param layoutVersion the rule-set version the layout came from
     * @param layout the counters this request expects back
     */
    public ShardRequest(long layoutVersion, CounterLayout layout) {
        this(layoutVersion, layout, true);
    }

    /** @param wantsValues {@code false} to only add the event. The counters in the reply are then 0 */
    public ShardRequest(long layoutVersion, CounterLayout layout, boolean wantsValues) {
        this.wantsValues = wantsValues;
        this.layoutVersion = layoutVersion;
        this.layout = Objects.requireNonNull(layout, "layout");
        this.values = new long[MAX_KEYS][layout.maxSpecsPerEntity()];
    }

    /**
     * Starts a new event, clearing keys and the previous reply.
     *
     * @param eventMicros the decision's receive time, epoch microseconds
     * @param payerHash the payer's key hash, added to distinct-payer counters
     */
    public ShardRequest event(long eventMicros, Checkpoint checkpoint, long amountPaise, long payerHash) {
        return event(eventMicros, checkpoint.eventType(), amountPaise, payerHash);
    }

    private ShardRequest event(long eventMicros, EventType type, long amountPaise, long payerHash) {
        this.eventMicros = eventMicros;
        this.type = Objects.requireNonNull(type, "type");
        this.count = 1;
        this.amountPaise = amountPaise;
        this.payerHash = payerHash;
        this.history = null;
        this.feedPartition = NO_FEED;
        this.keyCount = 0;
        this.shardId = -1;
        this.shardSeq = -1;
        this.reply = Reply.PENDING;
        return this;
    }

    /** Starts a message that stands for several events of the same buckets, all of a payee with many payers. */
    public ShardRequest events(long newestMicros, EventType type, long count, long amountPaise) {
        event(newestMicros, type, amountPaise, CounterTable.MANY_PAYERS);
        this.count = count;
        return this;
    }

    /**
     * Starts a message about what became of a payment. It tells the shard, too, how far the feed was read, so
     * that this is always known together with the counters.
     */
    public ShardRequest outcome(long eventMicros, EventType type, long amountPaise, int partition, long offset) {
        event(eventMicros, type, amountPaise, CounterTable.MANY_PAYERS); // only requests count payers
        this.feedPartition = partition;
        this.feedOffset = offset;
        return this;
    }

    /** Starts a message that adds what a counter has missed. Its key must be added, too. */
    public ShardRequest history(KeyHistory missed) {
        event(missed.newestMicros(), missed.counter().event(), 0, CounterTable.MANY_PAYERS);
        this.history = missed;
        return this;
    }

    public ShardRequest addKey(EntityType entity, long keyHash) {
        return addKey(entity, keyHash, null);
    }

    /** @param name the key in readable form, for {@link HotKeys}. {@code null} if nobody needs to know */
    public ShardRequest addKey(EntityType entity, long keyHash, String name) {
        if (keyCount == MAX_KEYS) {
            throw new IllegalStateException("a request holds at most " + MAX_KEYS + " keys");
        }
        entities[keyCount] = Objects.requireNonNull(entity, "entity");
        keyHashes[keyCount] = keyHash;
        names[keyCount] = name;
        keyCount++;
        return this;
    }

    // ---- caller side: waiting and reading the reply ----

    /** {@code true} once the shard has answered, in any way. */
    public boolean isDone() {
        return reply != Reply.PENDING;
    }

    public Reply reply() {
        return reply;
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
            if (isDone()) {
                return true;
            }
            Thread.onSpinWait();
        }
        waiter = Thread.currentThread();
        try {
            while (!isDone()) {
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

    /** Waits until the shard has replied, however long that takes. Never call this on a caller's time. */
    public void awaitReply() {
        waiter = Thread.currentThread();
        try {
            while (!isDone()) {
                LockSupport.park(this);
            }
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

    String name(int key) {
        return names[key];
    }

    public long eventMicros() {
        return eventMicros;
    }

    public EventType type() {
        return type;
    }

    public long count() {
        return count;
    }

    public long amountPaise() {
        return amountPaise;
    }

    public long payerHash() {
        return payerHash;
    }

    /** What to add instead of an event, or {@code null}. */
    KeyHistory history() {
        return history;
    }

    /** The partition of the feed this comes from, or {@link #NO_FEED}. */
    int feedPartition() {
        return feedPartition;
    }

    long feedOffset() {
        return feedOffset;
    }

    long layoutVersion() {
        return layoutVersion;
    }

    CounterLayout layout() {
        return layout;
    }

    boolean wantsValues() {
        return wantsValues;
    }

    // ---- shard side ----

    long[] valuesOut(int key) {
        return values[key];
    }

    void saturatedMask(int key, long mask) {
        saturatedMasks[key] = mask;
    }

    void clearValues(int key) {
        Arrays.fill(values[key], 0);
        saturatedMasks[key] = 0;
    }

    /** Publishes a normal reply. Called once, by the thread that applied the event. */
    void complete(int shardId, long shardSeq) {
        this.shardSeq = shardSeq;
        answer(shardId, Reply.OK);
    }

    /** Publishes an answer without values: {@code ERROR} or {@code DEAD}. */
    void answer(int shardId, Reply answer) {
        this.shardId = shardId;
        reply = answer; // volatile write: publishes every reply field written before it
        Thread w = waiter;
        if (w != null) {
            LockSupport.unpark(w);
        }
    }
}
