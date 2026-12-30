package io.github.airajena.prahari.core.decision;

import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.decision.SplitPayees.Parts;
import io.github.airajena.prahari.core.decision.SplitPayees.Slice;
import io.github.airajena.prahari.core.decision.SplitPayees.Sum;
import io.github.airajena.prahari.core.shard.Shard;
import io.github.airajena.prahari.core.shard.ShardGroup;
import io.github.airajena.prahari.core.shard.ShardRequest;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;

/**
 * Tells every part of a split payee what the other parts have counted (03 §14.2). So each part has the sums of
 * the whole payee, only a few milliseconds late, and a payment has to ask only one of them.
 *
 * <p>Asking all parts for every payment would be of no use: a payment reads before it adds, so every shard would
 * again get a message for every payment.
 *
 * <p>What is told goes through the shard's queue and into the journal like a payment. That keeps the shard's
 * order of events complete, and a replay gives the same counters.
 */
final class PayeeMerger implements AutoCloseable {

    /** How late a part may be, plus the time a message takes. */
    static final long INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(10);

    private static final long LAST_WAIT_NANOS = TimeUnit.SECONDS.toNanos(5);

    /** One part of one payee, and what it does not know yet. */
    private static final class Target {
        final Parts payee;
        final int part;
        /** In a fixed order, so that a simulated run can be repeated. */
        final Map<Slice, Sum> missing = new TreeMap<>((a, b) -> a.bucket() != b.bucket()
                ? Long.compare(a.bucket(), b.bucket())
                : a.checkpoint().compareTo(b.checkpoint()));

        Target(Parts payee, int part) {
            this.payee = payee;
            this.part = part;
        }
    }

    private record Sent(
            Target target, Slice slice, Sum sum, ShardRequest message, long receiveMicros, long ruleSetVersion) {}

    private final ShardGroup shards;
    private final JournalQueue journal;
    private final Sequencer sequencer;
    private final Supplier<ActiveRules> rules;
    private final List<Target> targets = new ArrayList<>();
    private final List<Sent> unanswered = new LinkedList<>();
    private volatile boolean running;
    private Thread thread;

    PayeeMerger(
            SplitPayees payees,
            ShardGroup shards,
            JournalQueue journal,
            Sequencer sequencer,
            Supplier<ActiveRules> rules) {
        this.shards = shards;
        this.journal = journal;
        this.sequencer = sequencer;
        this.rules = rules;
        for (Parts payee : payees.all()) {
            for (int part = 0; part < payee.count(); part++) {
                targets.add(new Target(payee, part));
            }
        }
    }

    void start() {
        if (!targets.isEmpty()) {
            running = true;
            thread = Thread.ofPlatform().name("prahari-merge").daemon(true).start(() -> {
                while (running) {
                    step();
                    LockSupport.parkNanos(INTERVAL_NANOS);
                }
            });
        }
    }

    /**
     * Does one round: journals what the shards have answered and sends what is new. Never waits.
     *
     * @return {@code false} if every part knows everything
     */
    boolean step() {
        for (Iterator<Sent> i = unanswered.iterator(); i.hasNext(); ) {
            Sent sent = i.next();
            if (sent.message().isDone()) {
                i.remove();
                answered(sent);
            }
        }
        for (Target from : targets) {
            Map<Slice, Sum> counted = from.payee.take(from.part);
            for (Target to : targets) {
                if (to.payee == from.payee && to != from) {
                    counted.forEach((slice, sum) -> to.missing.merge(slice, sum, Sum::plus));
                }
            }
        }
        boolean knowsAll = true;
        for (Target to : targets) {
            knowsAll &= send(to);
        }
        return !(knowsAll && unanswered.isEmpty());
    }

    /** Sends all that is missing. What the shard or the journal has no room for stays for the next round. */
    private boolean send(Target to) {
        Iterator<Map.Entry<Slice, Sum>> missing = to.missing.entrySet().iterator();
        while (missing.hasNext()) {
            if (!journal.reserve()) {
                return false;
            }
            Map.Entry<Slice, Sum> next = missing.next();
            Sum sum = next.getValue();
            ActiveRules now = rules.get();
            long version = now.ruleSet().version();
            ShardRequest message = new ShardRequest(version, now.layout(), false)
                    .events(sum.newestMicros(), next.getKey().checkpoint(), sum.count(), sum.amountPaise())
                    .addKey(EntityType.PAYEE, to.payee.keyHash(to.part));
            long receiveMicros = sequencer.clock().nowMicros();
            if (!shards.shard(to.part).offer(message)) {
                journal.cancel();
                return false;
            }
            unanswered.add(new Sent(to, next.getKey(), sum, message, receiveMicros, version));
            missing.remove();
        }
        return true;
    }

    private void answered(Sent sent) {
        ShardRequest.Reply reply = sent.message().reply();
        if (reply == ShardRequest.Reply.ERROR) {
            journal.cancel(); // no counter changed
            sent.target().missing.merge(sent.slice(), sent.sum(), Sum::plus);
            return;
        }
        ShardTouch.Key key =
                new ShardTouch.Key(EntityType.PAYEE, sent.target().payee.keyHash(sent.target().part));
        long shardSeq = reply == ShardRequest.Reply.OK ? sent.message().shardSeq() : ShardTouch.UNKNOWN_SEQ;
        journal.publish(new PayeeMergeRecord(
                sequencer.next(),
                sent.receiveMicros(),
                sent.ruleSetVersion(),
                sent.sum().newestMicros(),
                sent.slice().checkpoint(),
                sent.sum().count(),
                sent.sum().amountPaise(),
                new ShardTouch(sent.target().part, shardSeq, List.of(key)),
                System.nanoTime()));
    }

    /** Finishes what is under way. Call it when no more payments come, and before the shards are closed. */
    @Override
    public void close() {
        if (thread == null) {
            return;
        }
        running = false;
        LockSupport.unpark(thread);
        try {
            thread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        long deadline = System.nanoTime() + LAST_WAIT_NANOS;
        while (step() && !anyShardStopped() && System.nanoTime() < deadline) {
            LockSupport.parkNanos(100_000);
        }
    }

    private boolean anyShardStopped() {
        for (int i = 0; i < shards.size(); i++) {
            Shard shard = shards.shard(i);
            if (shard.isStopped()) {
                return true;
            }
        }
        return false;
    }
}
