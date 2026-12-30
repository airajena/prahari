package io.github.airajena.prahari.core.replay;

import io.github.airajena.prahari.core.counter.CounterSpec;
import io.github.airajena.prahari.core.counter.CounterTable;
import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.counter.KeyHashing;
import io.github.airajena.prahari.core.counter.KeyHistory;
import io.github.airajena.prahari.core.decision.ActiveRules;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.github.airajena.prahari.core.decision.OutcomeFeed;
import io.github.airajena.prahari.core.decision.PaymentOutcome;
import io.github.airajena.prahari.core.decision.ShardTouch;
import io.github.airajena.prahari.core.journal.JournalReader;
import io.github.airajena.prahari.core.journal.JournaledBackfill;
import io.github.airajena.prahari.core.journal.JournaledDecision;
import io.github.airajena.prahari.core.journal.JournaledEvent;
import io.github.airajena.prahari.core.journal.JournaledMerge;
import io.github.airajena.prahari.core.journal.JournaledOutcome;
import io.github.airajena.prahari.core.shard.CounterLayout;
import io.github.airajena.prahari.core.shard.ShardGroup;
import io.github.airajena.prahari.core.shard.ShardRequest;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Finds out what new counters have missed (03 §14.4). Give it to a {@link JournalReader}, call {@link #finish}, then
 * {@link #forEachMissing}.
 *
 * <p>From the same records it builds the counters twice: once as if they had always been kept, and once as the
 * shards really counted them. The difference is what is missing. So nobody has to know at which event which shard
 * began to count, and it does not matter how often this runs or whether an earlier run stopped half-way: what is
 * already there is not missing.
 *
 * <p>The journal must have every event that a shard counted, or did not count, before it began with the new
 * counters. That is so once {@link #HORIZON_MICROS} have passed since the rule set was published. And it must be
 * read from the longest window plus {@link #HORIZON_MICROS} ago.
 */
public final class CounterBackfill implements JournalReader.Visitor {

    /** No record of an event comes later than this. */
    public static final long HORIZON_MICROS = ShardOrder.HORIZON_MICROS;

    /** A waiting record with its texts, facts and lists. */
    private static final long BYTES_PER_RECORD = 1_000;

    private final RuleSetHistory history;
    private final Function<String, long[]> payeeKeys;
    private final CounterReplay counted;
    private final CounterTable[] all = new CounterTable[EntityType.values().length];
    private final ShardRequest message = new ShardRequest(0, new CounterLayout(List.of()), false);
    private final PriorityQueue<JournaledEvent> waiting =
            new PriorityQueue<>(Comparator.comparingLong(JournaledEvent::sequence));
    private long newestMicros;
    private long lastSequence = -1;
    private long events;

    /**
     * @param history every rule set of the journal
     * @param counters the ones that are new
     * @param payeeKeys the keys that the shards now have for a payee: one, or one per part if it is split
     */
    public CounterBackfill(
            RuleSetHistory history, Collection<CounterSpec> counters, Function<String, long[]> payeeKeys) {
        this.history = history;
        this.payeeKeys = payeeKeys;
        this.counted = new CounterReplay(history, CounterReplay.Listener.NONE, Set.copyOf(counters)::contains);
        for (EntityType entity : EntityType.values()) {
            List<CounterSpec> mine =
                    counters.stream().filter(s -> s.entity() == entity).toList();
            if (!mine.isEmpty()) {
                all[entity.ordinal()] = new CounterTable(entity, mine, 1 << 10);
            }
        }
    }

    @Override
    public void olderFilesSkipped() {
        counted.olderFilesSkipped();
    }

    @Override
    public void segment(String file, long bootId, int shardCount) {
        counted.segment(file, bootId, shardCount);
    }

    @Override
    public void decision(JournaledDecision decision) {
        other(decision);
    }

    @Override
    public void other(JournaledEvent event) {
        counted.other(event);
        if (event instanceof JournaledBackfill) {
            return; // tells about events that are counted here anyway
        }
        // A record can be in the journal twice, but never far apart.
        waiting.add(event);
        newestMicros = Math.max(newestMicros, event.receiveMicros());
        while (newestMicros - waiting.peek().receiveMicros() > HORIZON_MICROS) {
            count(waiting.poll());
        }
    }

    /** Call once, after the last record. */
    public void finish() {
        counted.finish();
        while (!waiting.isEmpty()) {
            count(waiting.poll());
        }
    }

    private void count(JournaledEvent event) {
        if (event.sequence() <= lastSequence) {
            return;
        }
        lastSequence = event.sequence();
        events++;
        // What the shards did count they counted under these keys. An event without a number died with its shard.
        for (ShardTouch touch : event.shardTouches()) {
            if (touch.shardSeq() != ShardTouch.UNKNOWN_SEQ) {
                event.repeatIn(message, touch);
                touch.keys().forEach(key -> add(key.entity(), key.keyHash()));
            }
        }
        ActiveRules rules = history.nearest(event.ruleSetVersion());
        switch (event) {
            case JournaledDecision decision -> {
                DecisionRequest request = decision.request();
                List<EntityType> asked = rules.plan(request.checkpoint()).entities();
                message.event(
                        decision.receiveMicros(),
                        request.checkpoint(),
                        request.amountPaise(),
                        KeyHashing.user(request.userId()));
                for (EntityType entity : notIn(asked)) {
                    if (entity == EntityType.PAYEE) {
                        addToPayee(request.payeeId());
                    } else {
                        add(entity, request.keyHash(entity));
                    }
                }
            }
            case JournaledOutcome journaled -> {
                PaymentOutcome outcome = journaled.outcome();
                if (OutcomeFeed.isTooOld(outcome.eventMicros(), journaled.receiveMicros())) {
                    return;
                }
                message.outcome(outcome.eventMicros(), outcome.type(), outcome.amountPaise(), 0, 0);
                for (EntityType entity : notIn(rules.countedBy(outcome.type()))) {
                    if (entity == EntityType.PAYEE) {
                        addToPayee(outcome.payeeId());
                    } else if (entity != EntityType.DEVICE
                            || !outcome.deviceId().isEmpty()) {
                        add(entity, outcome.keyHash(entity));
                    }
                }
            }
            case JournaledMerge _ -> {} // was for one key, which it touched
            case JournaledBackfill _ -> throw new IllegalStateException("never waits");
        }
    }

    /** The keys that no shard was asked to count. If one was asked but did not count, it had no room for the event. */
    private List<EntityType> notIn(List<EntityType> asked) {
        return Arrays.stream(EntityType.values())
                .filter(entity -> all[entity.ordinal()] != null && !asked.contains(entity))
                .toList();
    }

    /** Every part of a split payee knows the sums of the whole payee. */
    private void addToPayee(String payeeId) {
        long[] keys = payeeKeys.apply(payeeId);
        for (long key : keys) {
            all[EntityType.PAYEE.ordinal()].add(
                    key,
                    message.eventMicros(),
                    message.type(),
                    message.count(),
                    message.amountPaise(),
                    keys.length > 1 ? CounterTable.MANY_PAYERS : message.payerHash());
        }
    }

    private void add(EntityType entity, long keyHash) {
        CounterTable table = all[entity.ordinal()];
        if (table != null) {
            table.add(
                    keyHash,
                    message.eventMicros(),
                    message.type(),
                    message.count(),
                    message.amountPaise(),
                    message.payerHash());
        }
    }

    /** Gives everything that the shards have not counted, key by key. Call it after {@link #finish}. */
    public void forEachMissing(Consumer<KeyHistory> out) {
        ShardGroup shards = counted.shards();
        for (CounterTable table : all) {
            if (table != null) {
                table.forEachMissing(
                        key -> shards == null ? null : shards.table(table.entity(), key), newestMicros, out);
            }
        }
    }

    /** How many different records were counted. */
    public long events() {
        return events;
    }

    /** About how much memory the counters and the waiting records take. */
    public long memoryBytes() {
        long bytes = 0;
        for (CounterTable table : all) {
            bytes += table == null ? 0 : table.memoryBytes();
        }
        return 2 * (bytes + waiting.size() * BYTES_PER_RECORD); // what the shards counted is never more
    }
}
