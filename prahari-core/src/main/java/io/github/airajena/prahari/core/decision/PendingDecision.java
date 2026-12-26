package io.github.airajena.prahari.core.decision;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.counter.KeyHashing;
import io.github.airajena.prahari.core.profile.PayeeProfile;
import io.github.airajena.prahari.core.profile.ProfileSet;
import io.github.airajena.prahari.core.profile.UserProfile;
import io.github.airajena.prahari.core.rule.CompiledRule;
import io.github.airajena.prahari.core.rule.Facts;
import io.github.airajena.prahari.core.rule.RuleMode;
import io.github.airajena.prahari.core.rule.RuleSetConfig;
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
    private final JournalQueue journal;

    private final ShardRequest[] sent = new ShardRequest[ShardRequest.MAX_KEYS];
    private final int[] sentTo = new int[ShardRequest.MAX_KEYS];
    private int messages;
    private int accepted;

    private final ShardRequest[] replyOf = new ShardRequest[EntityType.values().length];
    private final int[] keyIndexOf = new int[EntityType.values().length];

    private boolean reserved;
    private Fallback fallback = Fallback.NONE;
    private long gatherMicros;
    private long latencyMicros;
    private Decision decision;
    private Facts facts;
    private boolean userProfileMissing;
    private boolean payeeProfileMissing;
    private final List<String> shadowMatches = new ArrayList<>(0);
    private final List<String> ruleErrors = new ArrayList<>(0);

    PendingDecision(
            DecisionRequest request,
            long fingerprint,
            long startNanos,
            Sequencer sequencer,
            ActiveRules active,
            ProfileSet profiles,
            ShardGroup shards,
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
        if (!reserved) {
            throw new IllegalStateException("reserve a journal slot before touching counters");
        }
        long payerHash = KeyHashing.user(request.userId());
        for (EntityType entity : plan.entities()) {
            long keyHash = switch (entity) {
                case USER -> payerHash;
                case DEVICE -> KeyHashing.device(request.deviceId());
                case PAYEE -> KeyHashing.payee(request.payeeId());
                case PAIR -> KeyHashing.pair(request.userId(), request.payeeId());
            };
            ShardRequest message = messageTo(shards.shardOf(keyHash), payerHash);
            replyOf[entity.ordinal()] = message;
            keyIndexOf[entity.ordinal()] = message.keyCount();
            message.addKey(entity, keyHash);
        }
        while (accepted < messages) {
            if (!shards.shard(sentTo[accepted]).offer(sent[accepted])) {
                fallback = Fallback.FALLBACK_OVERLOAD;
                return false;
            }
            accepted++;
        }
        return true;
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
            } else if (sent[i].reply() != ShardRequest.Reply.OK) {
                fallback = Fallback.FALLBACK_OVERLOAD;
            }
        }
        gatherMicros = (System.nanoTime() - from) / 1_000;
        return fallback == Fallback.NONE;
    }

    /** Runs the rules on the gathered facts, or applies the fallback if an earlier step failed. */
    public Decision decide() {
        if (decision != null) {
            throw new IllegalStateException("already decided");
        }
        DecisionAction action = DecisionAction.ALLOW;
        List<String> reasons = new ArrayList<>();
        if (fallback != Fallback.NONE) {
            action = fallbackAction();
            reasons.add(fallback.name());
        } else {
            facts = gatherFacts();
            for (CompiledRule rule : plan.rules()) {
                switch (rule.evaluate(facts)) {
                    case NO_MATCH -> {}
                    case ERROR -> ruleErrors.add(rule.id());
                    case MATCH -> {
                        if (rule.definition().mode() == RuleMode.SHADOW) {
                            shadowMatches.add(rule.id());
                        } else {
                            if (reasons.isEmpty()) {
                                // rules are sorted strictest first, so the first match decides
                                action = DecisionAction.of(rule.definition().action());
                            }
                            reasons.add(rule.id());
                        }
                    }
                }
            }
        }
        decision = new Decision(
                sequence, action, reasons, active.ruleSet().version(), profiles.version(), fallback, false);
        latencyMicros = (System.nanoTime() - startNanos) / 1_000;
        return decision;
    }

    private DecisionAction fallbackAction() {
        RuleSetConfig config = active.ruleSet().config();
        boolean allow = request.checkpoint() == Checkpoint.ADD_PAYEE
                || request.amountPaise() <= config.fallbackThresholdPaise();
        return allow ? DecisionAction.ALLOW : DecisionAction.REVIEW;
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
        UserProfile user = knownUser == null ? UserProfile.MISSING : knownUser;
        PayeeProfile payee = knownPayee == null ? PayeeProfile.MISSING : knownPayee;
        for (ActiveRules.FieldRead read : plan.fields()) {
            int slot = read.slot();
            switch (read.field()) {
                case TXN_AMOUNT -> out.setLong(slot, request.amountPaise());
                case TXN_MERCHANT_CATEGORY -> out.setString(slot, request.merchantCategory());
                case DEVICE_IS_NEW -> out.setBool(slot, request.deviceIsNew());
                case PAYEE_IS_NEW -> out.setBool(slot, request.payeeIsNew());
                case PROFILE_USER_EXISTS -> out.setBool(slot, knownUser != null);
                case PROFILE_USER_ACCOUNT_AGE_DAYS -> out.setLong(slot, user.accountAgeDays());
                case PROFILE_USER_TXN_COUNT_30D -> out.setLong(slot, user.txnCount30d());
                case PROFILE_USER_AVG_AMOUNT_30D -> out.setLong(slot, user.avgAmount30dPaise());
                case PROFILE_USER_MAX_AMOUNT_30D -> out.setLong(slot, user.maxAmount30dPaise());
                case PROFILE_PAYEE_EXISTS -> out.setBool(slot, knownPayee != null);
                case PROFILE_PAYEE_ACCOUNT_AGE_DAYS -> out.setLong(slot, payee.accountAgeDays());
                case PROFILE_PAYEE_DISTINCT_PAYERS_30D -> out.setLong(slot, payee.distinctPayers30d());
                case PROFILE_PAYEE_IS_MERCHANT -> out.setBool(slot, payee.merchant());
                case DEVICE_BLOCKLISTED, PAYEE_BLOCKLISTED ->
                    throw new IllegalStateException(read.field() + " is not available yet");
            }
        }
        return out;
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
                shadowMatches,
                ruleErrors,
                userProfileMissing,
                payeeProfileMissing,
                touches,
                latencyMicros,
                gatherMicros,
                System.nanoTime()));
        reserved = false;
    }

    /** Gives the journal slot back after an unexpected error. */
    void abandon() {
        if (reserved) {
            journal.cancel();
            reserved = false;
        }
    }

    long deadlineNanos() {
        return startNanos + active.ruleSet().config().timeLimit().toNanos();
    }
}
