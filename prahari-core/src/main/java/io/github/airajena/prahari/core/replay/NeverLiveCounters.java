package io.github.airajena.prahari.core.replay;

import io.github.airajena.prahari.core.EventType;
import io.github.airajena.prahari.core.counter.CounterSpec;
import io.github.airajena.prahari.core.counter.CounterTable;
import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.counter.KeyHashing;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.github.airajena.prahari.core.decision.OutcomeFeed;
import io.github.airajena.prahari.core.decision.PaymentOutcome;
import io.github.airajena.prahari.core.journal.JournalReader;
import io.github.airajena.prahari.core.journal.JournaledBackfill;
import io.github.airajena.prahari.core.journal.JournaledDecision;
import io.github.airajena.prahari.core.journal.JournaledEvent;
import io.github.airajena.prahari.core.journal.JournaledMerge;
import io.github.airajena.prahari.core.journal.JournaledOutcome;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;

/**
 * Builds counters that the live engine did not keep, so that a new rule can be tried on old traffic.
 *
 * <p>No shard ever ordered their events, so the global sequence number does. That gives the same result
 * every time, but no live decision ever saw these values. Reports must mark them {@link #LABEL}.
 *
 * <p>Never use this for counters the live engine did keep: near-simultaneous requests reach a shard in a
 * different order than they arrived in, so the values would not match (ADR-007). {@link CounterReplay}
 * is for those.
 */
public final class NeverLiveCounters implements JournalReader.Visitor {

    public static final String LABEL = "recomputed (not live)";

    /**
     * Once a record this much newer was read, no older one can follow. So whoever wants every decision up
     * to some moment must read this much further.
     */
    public static final long HORIZON_MICROS = ShardOrder.HORIZON_MICROS;

    /** A waiting record with its texts, facts and lists. */
    private static final long BYTES_PER_RECORD = 1_000;

    /** Receives every decision, in global sequence order. */
    @FunctionalInterface
    public interface Listener {
        void decision(JournaledDecision decision, NeverLiveCounters counters);
    }

    private final List<CounterSpec> specs;
    private final Listener listener;
    private final CounterTable[] tables = new CounterTable[EntityType.values().length];
    private final long[][] values = new long[EntityType.values().length][];
    private final long[] saturated = new long[EntityType.values().length];
    private final PriorityQueue<JournaledEvent> waiting =
            new PriorityQueue<>(Comparator.comparingLong(JournaledEvent::sequence));
    private long newestMicros;
    private long lastSequence = -1;
    private long skipped;

    public NeverLiveCounters(List<CounterSpec> specs, Listener listener) {
        this.specs = List.copyOf(specs);
        this.listener = listener;
        for (EntityType entity : EntityType.values()) {
            List<CounterSpec> mine = new ArrayList<>();
            specs.stream().filter(s -> s.entity() == entity).forEach(mine::add);
            if (!mine.isEmpty()) {
                tables[entity.ordinal()] = new CounterTable(entity, mine, 1 << 12);
                values[entity.ordinal()] = new long[mine.size()];
            }
        }
    }

    @Override
    public void decision(JournaledDecision decision) {
        add(decision);
    }

    @Override
    public void other(JournaledEvent event) {
        switch (event) {
            case JournaledOutcome outcome -> add(outcome);
            case JournaledMerge _, JournaledBackfill _ -> {} // tell about events that are counted here anyway
            case JournaledDecision decision -> add(decision);
        }
    }

    private void add(JournaledEvent event) {
        waiting.add(event);
        newestMicros = Math.max(newestMicros, event.receiveMicros());
        while (newestMicros - waiting.peek().receiveMicros() > ShardOrder.HORIZON_MICROS) {
            apply(waiting.poll());
        }
    }

    /** Call once, after the last record. */
    public void finish() {
        while (!waiting.isEmpty()) {
            apply(waiting.poll());
        }
    }

    private void apply(JournaledEvent event) {
        if (event.sequence() <= lastSequence) {
            skipped++;
            return;
        }
        lastSequence = event.sequence();
        switch (event) {
            case JournaledDecision decision -> apply(decision);
            case JournaledOutcome outcome -> apply(outcome);
            case JournaledMerge _, JournaledBackfill _ -> throw new IllegalStateException("never waits: " + event);
        }
    }

    private void apply(JournaledOutcome journaled) {
        PaymentOutcome outcome = journaled.outcome();
        if (OutcomeFeed.isTooOld(outcome.eventMicros(), journaled.receiveMicros())) {
            return;
        }
        for (EntityType entity : EntityType.values()) {
            CounterTable table = tables[entity.ordinal()];
            boolean known = entity != EntityType.DEVICE || !outcome.deviceId().isEmpty();
            if (table != null && known && table.specs().stream().anyMatch(spec -> spec.event() == outcome.type())) {
                table.add(
                        outcome.keyHash(entity),
                        outcome.eventMicros(),
                        outcome.type(),
                        outcome.amountPaise(),
                        CounterTable.MANY_PAYERS);
            }
        }
    }

    private void apply(JournaledDecision decision) {
        DecisionRequest request = decision.request();
        EventType type = request.checkpoint().eventType();
        // Rules saw many payers, so a new counter must too.
        long payer = decision.payeeIsSplit() ? CounterTable.MANY_PAYERS : KeyHashing.user(request.userId());
        for (EntityType entity : EntityType.values()) {
            CounterTable table = tables[entity.ordinal()];
            if (table != null) {
                saturated[entity.ordinal()] = table.readAndAdd(
                        request.keyHash(entity),
                        decision.receiveMicros(),
                        type,
                        request.amountPaise(),
                        payer,
                        values[entity.ordinal()]);
                table.sweep(4, newestMicros);
            }
        }
        listener.decision(decision, this);
    }

    /** The counter's value just before the current decision. Valid only inside the listener. */
    public long value(CounterSpec spec) {
        return values[spec.entity().ordinal()][indexOf(spec)];
    }

    /** Whether a distinct counter had hit its cap (FR-21). Valid only inside the listener. */
    public boolean saturated(CounterSpec spec) {
        return (saturated[spec.entity().ordinal()] & 1L << indexOf(spec)) != 0;
    }

    private int indexOf(CounterSpec spec) {
        CounterTable table = tables[spec.entity().ordinal()];
        int at = table == null ? -1 : table.specs().indexOf(spec);
        if (at < 0) {
            throw new IllegalArgumentException(spec + " is not one of " + specs);
        }
        return at;
    }

    /** About how much memory the counters and the waiting records take. */
    public long memoryBytes() {
        long bytes = waiting.size() * BYTES_PER_RECORD;
        for (CounterTable table : tables) {
            bytes += table == null ? 0 : table.memoryBytes();
        }
        return bytes;
    }

    /** Records found twice in the journal and counted once. */
    public long skipped() {
        return skipped;
    }
}
