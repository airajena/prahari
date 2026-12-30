package io.github.airajena.prahari.core.decision;

import io.github.airajena.prahari.core.counter.CounterTable;
import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.profile.PayeeProfile;
import io.github.airajena.prahari.core.profile.ProfileSet;
import io.github.airajena.prahari.core.profile.UserProfile;
import io.github.airajena.prahari.core.rule.Facts;
import io.github.airajena.prahari.core.shard.ShardGroup;
import io.github.airajena.prahari.core.shard.ShardRequest;
import java.util.ArrayList;
import java.util.List;

/**
 * One request on its way to a decision, as separate steps: {@link #reserve}, {@link #scatter},
 * {@link #gather}, {@link #decide}, {@link #record}.
 *
 * <p>{@link DecisionEngine#decide} runs them in order. A test can call them one at a time, mixed with
 * shard steps of its choosing, to reproduce any interleaving on one thread (08 D-12). After a step
 * returns {@code false}, go straight to {@code decide}, which then gives the fallback.
 *
 * <p>The rule set and profiles are read once, when this object is created, and used to the end, so a
 * decision can never mix two versions (FR-5, FR-23). Used by one thread at a time.
 */
public final class PendingDecision {

    private final DecisionRequest request;
    private final long fingerprint;
    private final long startNanos;
    private final long sequence;
    private final long receiveMicros;
    private final ActiveRules active;
    private final ActiveRules.Plan plan;
    private final ProfileSet profiles;
    private final ShardGroup shards;
    /** {@code null} for nearly every payee. */
    private final SplitPayees.Parts payeeParts;

    private final JournalQueue journal;

    private final ShardRequest[] sent = new ShardRequest[ShardRequest.MAX_KEYS];
    private final int[] sentTo = new int[ShardRequest.MAX_KEYS];
    private int messages;
    private int accepted;

    private final ShardRequest[] replyOf = new ShardRequest[EntityType.values().length];
    private final int[] keyIndexOf = new int[EntityType.values().length];

    private boolean reserved;
    private boolean addressed;
    private Fallback fallback = Fallback.NONE;
    private long gatherMicros;
    private long latencyNanos;
    private Decision decision;
    private Facts facts;
    private boolean userProfileMissing;
    private boolean payeeProfileMissing;
    private Verdict verdict;

    PendingDecision(
            DecisionRequest request,
            long fingerprint,
            long startNanos,
            Sequencer sequencer,
            ActiveRules active,
            ProfileSet profiles,
            ShardGroup shards,
            SplitPayees splitPayees,
            JournalQueue journal) {
        this.request = request;
        this.fingerprint = fingerprint;
        this.startNanos = startNanos;
        this.sequence = sequencer.next();
        this.receiveMicros = sequencer.clock().nowMicros();
        this.active = active;
        this.plan = active.plan(request.checkpoint());
        this.profiles = profiles;
        this.shards = shards;
        this.payeeParts = splitPayees.find(request.payeeId());
        this.journal = journal;
    }

    /** Reserves room for this decision's journal record. {@code false}: the journal is full. */
    public boolean reserve() {
        reserved = journal.reserve();
        if (!reserved) {
            fallback = Fallback.FALLBACK_OVERLOAD;
        }
        return reserved;
    }

    /**
     * Sends one "read, then add" message to each shard that owns a key of this request, without
     * waiting. {@code false}: a shard had no room. Shards that already accepted theirs still count
     * the attempt, and the record will say so.
     */
    public boolean scatter() {
        while (!allSent()) {
            if (!sendNext()) {
                return false;
            }
        }
        return true;
    }

    /** {@code true} if every shard has its message. */
    public boolean allSent() {
        return addressed && accepted == messages;
    }

    /** Sends the message for one shard. {@code false}: it had no room, so stop sending. */
    public boolean sendNext() {
        if (!addressed) {
            addressMessages();
        }
        if (accepted < messages && !shards.shard(sentTo[accepted]).offer(sent[accepted])) {
            fallback = Fallback.FALLBACK_OVERLOAD;
            return false;
        }
        accepted = Math.min(accepted + 1, messages);
        return true;
    }

    private void addressMessages() {
        if (!reserved) {
            throw new IllegalStateException("reserve a journal slot before touching counters");
        }
        addressed = true;
        long payerHash = request.keyHash(EntityType.USER);
        for (EntityType entity : plan.entities()) {
            long keyHash = switch (entity) {
                case USER -> payerHash;
                case PAYEE ->
                    payeeParts == null ? request.keyHash(entity) : payeeParts.keyHash(payeeParts.partOf(payerHash));
                case DEVICE, PAIR -> request.keyHash(entity);
            };
            ShardRequest message =
                    messageTo(shards.shardOf(keyHash), payeeParts == null ? payerHash : CounterTable.MANY_PAYERS);
            replyOf[entity.ordinal()] = message;
            keyIndexOf[entity.ordinal()] = message.keyCount();
            message.addKey(entity, keyHash, nameOf(entity));
        }
    }

    private String nameOf(EntityType entity) {
        return switch (entity) {
            case USER -> request.userId();
            case DEVICE -> request.deviceId();
            case PAYEE -> request.payeeId();
            case PAIR -> null; // never more often than its user
        };
    }

    private ShardRequest messageTo(int shard, long payerHash) {
        for (int i = 0; i < messages; i++) {
            if (sentTo[i] == shard) {
                return sent[i];
            }
        }
        ShardRequest message = new ShardRequest(active.ruleSet().version(), active.layout())
                .event(receiveMicros, request.checkpoint(), request.amountPaise(), payerHash);
        sent[messages] = message;
        sentTo[messages] = shard;
        messages++;
        return message;
    }

    /**
     * Waits for every shard's reply. {@code false}: the deadline passed first, or a shard could not
     * process the message.
     *
     * @param deadlineNanos a {@link System#nanoTime()} value
     */
    public boolean gather(long deadlineNanos) {
        long from = System.nanoTime();
        for (int i = 0; i < accepted && fallback == Fallback.NONE; i++) {
            if (!sent[i].await(deadlineNanos)) {
                fallback = Fallback.FALLBACK_TIMEOUT;
                countLateReplies(i);
            } else if (sent[i].reply() != ShardRequest.Reply.OK) {
                fallback = Fallback.FALLBACK_OVERLOAD;
            }
        }
        gatherMicros = (System.nanoTime() - from) / 1_000;
        return fallback == Fallback.NONE;
    }

    private void countLateReplies(int from) {
        for (int i = from; i < accepted; i++) {
            if (!sent[i].isDone()) {
                shards.shard(sentTo[i]).stats().replyWasLate();
            }
        }
    }

    /** Runs the rules on the gathered facts, or applies the fallback if an earlier step failed. */
    public Decision decide() {
        if (decision != null) {
            throw new IllegalStateException("already decided");
        }
        if (fallback != Fallback.NONE) {
            verdict = active.fallback(request, fallback);
        } else {
            facts = gatherFacts();
            verdict = active.evaluate(request.checkpoint(), facts);
        }
        decision = new Decision(
                sequence,
                verdict.action(),
                verdict.reasons(),
                active.ruleSet().version(),
                profiles.version(),
                fallback,
                false);
        latencyNanos = System.nanoTime() - startNanos;
        return decision;
    }

    private Facts gatherFacts() {
        Facts out = active.ruleSet().newFacts();
        for (ActiveRules.CounterRead read : plan.counters()) {
            ShardRequest reply = replyOf[read.entity().ordinal()];
            int key = keyIndexOf[read.entity().ordinal()];
            if (read.valueSlot() >= 0) {
                out.setLong(read.valueSlot(), reply.value(key, read.spec()));
            }
            if (read.saturatedSlot() >= 0) {
                out.setBool(read.saturatedSlot(), reply.saturated(key, read.spec()));
            }
        }
        UserProfile knownUser = profiles.users().get(request.userId());
        PayeeProfile knownPayee = profiles.payees().get(request.payeeId());
        userProfileMissing = knownUser == null;
        payeeProfileMissing = knownPayee == null;
        active.setRequestFacts(request, out);
        for (ActiveRules.FieldRead read : plan.profileFields()) {
            ActiveRules.setProfileFact(read.field(), read.slot(), knownUser, knownPayee, out);
        }
        return out;
    }

    void countIn(DecisionStats stats) {
        stats.decided(request.checkpoint(), decision, verdict, latencyNanos);
        stats.profilesMissing(userProfileMissing, payeeProfileMissing);
    }

    /** {@code true} once every shard that accepted a message has answered, so {@link #record} may run. */
    public boolean repliesArrived() {
        for (int i = 0; i < accepted; i++) {
            if (!sent[i].isDone()) {
                return false;
            }
        }
        return true;
    }

    /** Waits for late replies, however long they take. Never on the caller's time. */
    void awaitReplies() {
        for (int i = 0; i < accepted; i++) {
            sent[i].awaitReply();
        }
    }

    /**
     * Hands the finished record to the journal, with the {@code shardSeq} of every shard that counted
     * this request. Does nothing if no slot was reserved: then no counter was touched either.
     */
    public void record() {
        if (!reserved) {
            return;
        }
        if (decision == null || !repliesArrived()) {
            throw new IllegalStateException("decide, then wait for every reply, before recording");
        }
        List<ShardTouch> touches = new ArrayList<>(accepted);
        for (int i = 0; i < accepted; i++) {
            ShardRequest message = sent[i];
            if (message.reply() == ShardRequest.Reply.ERROR) {
                continue; // refused before any counter changed
            }
            List<ShardTouch.Key> keys = new ArrayList<>(message.keyCount());
            for (int k = 0; k < message.keyCount(); k++) {
                keys.add(new ShardTouch.Key(message.entity(k), message.keyHash(k)));
            }
            boolean known = message.reply() == ShardRequest.Reply.OK;
            touches.add(new ShardTouch(sentTo[i], known ? message.shardSeq() : ShardTouch.UNKNOWN_SEQ, keys));
        }
        journal.publish(new DecisionRecord(
                request,
                fingerprint,
                receiveMicros,
                decision,
                active.ruleSet(),
                facts,
                verdict.shadowMatches(),
                verdict.ruleErrors(),
                userProfileMissing,
                payeeProfileMissing,
                touches,
                latencyNanos / 1_000,
                gatherMicros,
                System.nanoTime()));
        reserved = false;
        ShardRequest payee = replyOf[EntityType.PAYEE.ordinal()];
        if (payeeParts != null && payee != null && payee.reply() == ShardRequest.Reply.OK) {
            payeeParts.counted(payee.shardId(), receiveMicros, request.checkpoint(), request.amountPaise());
        }
    }

    /** Gives the journal slot back after an unexpected error. */
    void abandon() {
        if (reserved) {
            journal.cancel();
            reserved = false;
        }
    }

    /**
     * When to stop waiting for shards: after 90% of the time limit. A waiting thread often wakes a millisecond or
     * two late (09 §7.3), and the caller must have the fallback by the time limit.
     */
    long deadlineNanos() {
        return startNanos + active.ruleSet().config().timeLimit().toNanos() / 10 * 9;
    }
}
