package io.github.airajena.prahari.core.replay;

import io.github.airajena.prahari.core.decision.ShardTouch;
import io.github.airajena.prahari.core.journal.JournaledDecision;
import java.util.Comparator;
import java.util.PriorityQueue;

/**
 * Puts one shard's events of one boot back in {@code shardSeq} order (06 §3.10).
 *
 * <p>The journal is in the order decisions finished, which is nearly but not quite the order the shard
 * applied them in. Events that come too early wait here for the ones before them.
 */
final class ShardOrder {

    /**
     * How long, in receive time, a missing event is waited for. A record is written once every shard it
     * touched has answered, and a shard silent for 10 s is declared dead, so none comes later than this.
     */
    static final long HORIZON_MICROS = 15_000_000;

    /** Memory limit: beyond this many waiting events, a missing one is given up early. */
    static final int MAX_WAITING = 131_072;

    /** Receives the events in order. */
    interface Sink {
        void apply(Event event);

        /** The numbers from {@code firstMissing} up to {@code next} are not in the journal. */
        void gap(long firstMissing, Event next);
    }

    record Event(JournaledDecision decision, ShardTouch touch) {
        long shardSeq() {
            return touch.shardSeq();
        }
    }

    private final PriorityQueue<Event> waiting = new PriorityQueue<>(Comparator.comparingLong(Event::shardSeq));
    private final Sink sink;
    private final long collectUntilMicros;
    private boolean started;
    private long next;
    private long duplicates;

    /**
     * @param startMicros receive time at which the boot's records start
     * @param expectedFirst the number after the shard's last one in the boot before. The shard may start
     *     lower: a restart forgets numbers older than a day
     */
    ShardOrder(long startMicros, long expectedFirst, Sink sink) {
        this.next = expectedFirst;
        this.collectUntilMicros = startMicros + HORIZON_MICROS;
        this.sink = sink;
    }

    void add(Event event) {
        if (started && event.shardSeq() == next) {
            apply(event);
        } else if (started && event.shardSeq() < next) {
            duplicates++;
        } else {
            waiting.add(event);
        }
    }

    /**
     * Applies what can be applied, given that the reader has reached {@code nowMicros}. Nothing is applied
     * in the first 15 seconds, because the shard's first event need not come first.
     */
    void advance(long nowMicros) {
        if (!started && (nowMicros > collectUntilMicros || waiting.size() > MAX_WAITING)) {
            start();
        }
        while (started && !waiting.isEmpty()) {
            Event head = waiting.peek();
            if (head.shardSeq() > next) {
                boolean giveUp =
                        nowMicros - head.decision().receiveMicros() > HORIZON_MICROS || waiting.size() > MAX_WAITING;
                if (!giveUp) {
                    return;
                }
                sink.gap(next, head);
                next = head.shardSeq();
            }
            applyHead();
        }
    }

    /** The boot is over: nothing missing can still come. */
    void finish() {
        if (!started) {
            start();
        }
        while (!waiting.isEmpty()) {
            Event head = waiting.peek();
            if (head.shardSeq() > next) {
                sink.gap(next, head);
                next = head.shardSeq();
            }
            applyHead();
        }
    }

    private void start() {
        if (!waiting.isEmpty()) {
            started = true;
            next = Math.min(next, waiting.peek().shardSeq());
        }
    }

    private void applyHead() {
        Event event = waiting.poll();
        if (event.shardSeq() < next) {
            duplicates++; // the writer repeats a batch when it cannot tell whether a failed sync kept it
        } else {
            apply(event);
        }
    }

    private void apply(Event event) {
        next = event.shardSeq() + 1;
        sink.apply(event);
    }

    /** Events that came twice. The second copy is ignored. */
    long duplicates() {
        return duplicates;
    }
}
