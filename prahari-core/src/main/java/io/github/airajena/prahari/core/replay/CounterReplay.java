package io.github.airajena.prahari.core.replay;

import io.github.airajena.prahari.core.counter.CounterSpec;
import io.github.airajena.prahari.core.counter.CounterTable;
import io.github.airajena.prahari.core.decision.ActiveRules;
import io.github.airajena.prahari.core.decision.ShardTouch;
import io.github.airajena.prahari.core.journal.JournalReader;
import io.github.airajena.prahari.core.journal.JournaledDecision;
import io.github.airajena.prahari.core.journal.JournaledEvent;
import io.github.airajena.prahari.core.queue.QueueType;
import io.github.airajena.prahari.core.shard.CounterLayout;
import io.github.airajena.prahari.core.shard.ShardGroup;
import io.github.airajena.prahari.core.shard.ShardRequest;
import io.github.airajena.prahari.core.snapshot.SnapshotHeader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * Rebuilds the counters from a journal by repeating what each shard did, in the shard's own order
 * (ADR-007). Give it to a {@link JournalReader}, then call {@link #finish}.
 *
 * <p>It runs the same shard code as the live engine, on one thread. Boots are replayed one after the
 * other, each with the number of shards it had. When that number changes, keys move to their new shard.
 *
 * <p>It can also continue from snapshots. Then it leaves out what each shard's snapshot already contains, and
 * makes sure that nothing the snapshot contains is missing from the journal.
 */
public final class CounterReplay implements JournalReader.Visitor {

    /** Why numbers are missing from a shard's order. */
    public enum GapCause {
        /** Lost in the last moments before a crash. Counters after the restart never had them either. */
        CRASH,
        /** Lost by damage in the middle of the journal. The live counters did include them. */
        DAMAGE,
        /** Before the first event that was read of a shard: normal if the journal has older parts. */
        RANGE_START
    }

    /** {@code count} events of a shard, from {@code firstMissing} on, are not in the journal. */
    public record Gap(GapCause cause, int shardId, long firstMissing, long count) {}

    /** Follows a replay event by event. */
    public interface Listener {

        /** Only rebuilds the counters. */
        Listener NONE = new Listener() {};

        /**
         * {@code true} to get counter values in {@link #applied}. Reading them takes most of a replay's
         * time, so recovery does without.
         */
        default boolean readsCounters() {
            return false;
        }

        /**
         * One shard event was applied.
         *
         * @param rules the rule set the counters in the reply belong to
         * @param reply the keys of the event, with their counters as they were just before it, if {@link #readsCounters}
         * @param exact {@code false} if the live counters may have been different, because something they
         *     included is missing from the journal
         */
        default void applied(JournaledDecision decision, ActiveRules rules, ShardRequest reply, boolean exact) {}

        default void gap(Gap gap) {}
    }

    private final RuleSetHistory history;
    private final Listener listener;
    private final Predicate<CounterSpec> wanted;
    private ShardGroup shards;
    private final List<ShardOrder> orders = new ArrayList<>();

    /** By shard, until the replay has passed it. Empty without snapshots. */
    private final SnapshotHeader[] ahead;

    private int snapshotsAhead;
    private boolean beforeSnapshots;

    private boolean startsMidHistory;
    private boolean bootOpen;
    private long bootId;
    private long bootStartMicros;
    private boolean firstBoot = true;
    private boolean finishingBoot;
    private long inexactFromMicros = Long.MAX_VALUE;
    private long inexactUntilMicros = Long.MIN_VALUE;

    private ActiveRules requestRules;
    private ShardRequest request;

    private long newestMicros;
    private long unknownShardSeqs;
    private long unknownRuleSets;
    private long duplicates;

    public CounterReplay(RuleSetHistory history, Listener listener) {
        this(history, listener, _ -> true);
    }

    /** @param wanted the counters to rebuild. They get the same values as if all were rebuilt */
    CounterReplay(RuleSetHistory history, Listener listener, Predicate<CounterSpec> wanted) {
        this(history, listener, wanted, null, List.of());
    }

    /**
     * @param restored the counters that the snapshots show
     * @param snapshots one of every shard. Every event that is not in them must be read
     */
    CounterReplay(RuleSetHistory history, Listener listener, ShardGroup restored, List<SnapshotHeader> snapshots) {
        this(history, listener, _ -> true, restored, snapshots);
    }

    private CounterReplay(
            RuleSetHistory history,
            Listener listener,
            Predicate<CounterSpec> wanted,
            ShardGroup restored,
            List<SnapshotHeader> snapshots) {
        this.history = Objects.requireNonNull(history, "history");
        this.listener = Objects.requireNonNull(listener, "listener");
        this.wanted = wanted;
        this.shards = restored;
        this.ahead = snapshots.toArray(new SnapshotHeader[0]);
        this.snapshotsAhead = ahead.length;
    }

    @Override
    public void olderFilesSkipped() {
        startsMidHistory = true;
    }

    @Override
    public void segment(String file, long bootId, int shardCount) {
        if (bootOpen && bootId == this.bootId) {
            return;
        }
        finishBoot();
        this.bootId = bootId;
        beforeSnapshots = snapshotsAhead > 0
                && snapshotsAhead == ahead.length
                && Arrays.stream(ahead).noneMatch(s -> s.bootId() == bootId);
        if (beforeSnapshots) {
            return; // the snapshots have all of it, however many shards there were
        }
        if (snapshotsAhead > 0 && shardCount != shards.size()) {
            throw new SnapshotRejected(
                    SnapshotRejected.ALL_SHARDS, "the number of shards changed between two shards' snapshots");
        }
        if (shards == null) {
            shards = emptyShards(Math.max(1, shardCount));
        } else if (shardCount > 0 && shardCount != shards.size()) {
            ShardGroup resized = emptyShards(shardCount);
            resized.takeOver(shards);
            shards = resized;
        }
    }

    private static ShardGroup emptyShards(int count) {
        return new ShardGroup(count, new CounterLayout(List.of()), QueueType.DEFAULT, 2);
    }

    @Override
    public void decision(JournaledDecision decision) {
        event(decision);
    }

    @Override
    public void other(JournaledEvent event) {
        event(event);
    }

    private void event(JournaledEvent record) {
        long micros = record.receiveMicros();
        if (!bootOpen) {
            bootOpen = true;
            bootStartMicros = micros;
        }
        newestMicros = Math.max(newestMicros, micros);
        for (ShardTouch touch : record.shardTouches()) {
            if (isInOlderBootThanSnapshot(touch.shardId())) {
                continue;
            }
            if (touch.shardSeq() == ShardTouch.UNKNOWN_SEQ) {
                unknownShardSeqs++;
                continue;
            }
            while (orders.size() <= touch.shardId()) {
                orders.add(orderOf(orders.size()));
            }
            orders.get(touch.shardId()).add(new ShardOrder.Event(record, touch));
        }
        for (ShardOrder order : orders) {
            order.advance(newestMicros);
        }
    }

    private boolean isInOlderBootThanSnapshot(int shardId) {
        return beforeSnapshots || shardId < ahead.length && ahead[shardId] != null && ahead[shardId].bootId() != bootId;
    }

    private ShardOrder orderOf(int id) {
        long expectedFirst =
                id < shards.size() ? shards.shard(id).shardSeq() + 1 : Long.MAX_VALUE; // shard count unknown
        return new ShardOrder(bootStartMicros, expectedFirst, new Shard(id));
    }

    /** What to do with the ordered events of one shard of the current boot. */
    private final class Shard implements ShardOrder.Sink {
        private final int id;
        /** The last event that the shard's snapshot of this boot contains, or 0. */
        private final long inSnapshot;

        private boolean afterCrashGap;
        private boolean anyApplied;

        Shard(int id) {
            this.id = id;
            this.inSnapshot = id < ahead.length && ahead[id] != null ? ahead[id].shardSeq() : 0;
        }

        @Override
        public void apply(ShardOrder.Event event) {
            anyApplied = true;
            if (event.shardSeq() <= inSnapshot) {
                if (event.shardSeq() == inSnapshot) {
                    passed(id);
                }
                return;
            }
            if (ahead.length > id && ahead[id] != null) {
                throw notInJournal(id);
            }
            CounterReplay.this.apply(event, !afterCrashGap);
        }

        @Override
        public void gap(long firstMissing, ShardOrder.Event next) {
            long micros = next.record().receiveMicros();
            GapCause cause;
            boolean rangeStart =
                    !anyApplied || startsMidHistory && micros - bootStartMicros <= ShardOrder.HORIZON_MICROS;
            if (firstBoot && rangeStart) {
                cause = GapCause.RANGE_START;
                inexactFor(micros);
            } else if (finishingBoot) {
                cause = GapCause.CRASH;
                afterCrashGap = true;
            } else {
                cause = GapCause.DAMAGE;
                inexactFor(micros);
            }
            if (firstMissing <= inSnapshot && (finishingBoot || cause != GapCause.RANGE_START)) {
                throw notInJournal(id);
            }
            listener.gap(new Gap(cause, id, firstMissing, next.shardSeq() - firstMissing));
        }
    }

    private void passed(int shardId) {
        ahead[shardId] = null;
        snapshotsAhead--;
    }

    /**
     * A power loss can take the last events from the journal although a snapshot has them. Those decisions are
     * lost, and counting them would make every later replay of the journal differ.
     */
    private static SnapshotRejected notInJournal(int shardId) {
        return new SnapshotRejected(shardId, "contains events that the journal does not have");
    }

    /** The live counters contained something else than ours. That lasts until it leaves every window. */
    private void inexactFor(long micros) {
        if (micros > inexactUntilMicros) {
            // Events of one shard are not strictly sorted by time, so start a little earlier.
            inexactFromMicros = micros - ShardOrder.HORIZON_MICROS;
        }
        inexactUntilMicros = Math.max(inexactUntilMicros, micros + CounterTable.EVICT_AFTER_MICROS);
    }

    private boolean isInexact(long micros) {
        return micros >= inexactFromMicros && micros <= inexactUntilMicros;
    }

    private void apply(ShardOrder.Event event, boolean exact) {
        JournaledEvent record = event.record();
        long micros = record.receiveMicros();
        ActiveRules rules = history.exactly(record.ruleSetVersion());
        boolean known = rules != null;
        if (!known) {
            unknownRuleSets++;
            rules = history.nearest(record.ruleSetVersion());
            inexactFor(micros);
        }
        if (rules != requestRules) {
            requestRules = rules;
            CounterLayout layout = new CounterLayout(
                    rules.layout().specs().stream().filter(wanted).toList());
            request = new ShardRequest(rules.ruleSet().version(), layout, listener.readsCounters());
        }
        // All keys of the event are in one shard, unless a damaged file hid how many shards there were.
        List<ShardTouch.Key> keys = event.touch().keys();
        if (keys.isEmpty()) { // an outcome that no counter wants, but the shard remembers its place in the feed
            record.repeatIn(request, event.touch());
            shards.shard(event.touch().shardId() % shards.size()).replay(request, event.shardSeq());
        }
        long done = 0;
        for (int k = 0; k < keys.size(); k++) {
            if ((done & 1L << k) != 0) {
                continue;
            }
            int shard = shards.shardOf(keys.get(k).keyHash());
            record.repeatIn(request, event.touch());
            for (int other = k; other < keys.size(); other++) {
                ShardTouch.Key key = keys.get(other);
                if (shards.shardOf(key.keyHash()) == shard) {
                    request.addKey(key.entity(), key.keyHash());
                    done |= 1L << other;
                }
            }
            shards.shard(shard).replay(request, event.shardSeq());
            if (record instanceof JournaledDecision decision) {
                listener.applied(decision, rules, request, exact && known && !isInexact(micros));
            }
        }
    }

    private void finishBoot() {
        if (!bootOpen) {
            return;
        }
        finishingBoot = true;
        for (ShardOrder order : orders) {
            order.finish();
            duplicates += order.duplicates();
        }
        for (int id = 0; id < ahead.length; id++) {
            if (ahead[id] != null && ahead[id].bootId() == bootId) {
                throw notInJournal(id);
            }
        }
        orders.clear();
        finishingBoot = false;
        firstBoot = false;
        bootOpen = false;
    }

    /** Call once, after the last record. */
    public void finish() {
        finishBoot();
        for (int id = 0; id < ahead.length; id++) {
            if (ahead[id] != null) {
                throw notInJournal(id);
            }
        }
    }

    /** The rebuilt counters, for {@link ShardGroup#takeOver}. {@code null} if the journal had no files. */
    ShardGroup shards() {
        return shards;
    }

    /** Events not applied because their shard died before it could number them (FM-SHD-1). */
    public long unknownShardSeqs() {
        return unknownShardSeqs;
    }

    /** Events replayed with an older rule set, because their own is not known (FM-REC-4). */
    public long unknownRuleSets() {
        return unknownRuleSets;
    }

    /** Events found twice in the journal and applied once. */
    public long duplicates() {
        return duplicates;
    }
}
