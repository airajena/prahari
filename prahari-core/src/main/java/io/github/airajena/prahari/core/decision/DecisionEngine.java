package io.github.airajena.prahari.core.decision;

import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.profile.Blocklist;
import io.github.airajena.prahari.core.profile.ProfileSet;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.core.shard.ShardGroup;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

/**
 * The engine: takes a request, gathers its counters from the shards, runs the rules and answers
 * within the time limit (design doc §3).
 *
 * <p>{@link #decide} may be called from any number of threads, normally one virtual thread per
 * request. Something must keep draining {@link #journal}; when it fills up, requests get the
 * overload fallback.
 */
public final class DecisionEngine implements AutoCloseable {

    private static final long CLOSE_WAIT_NANOS = TimeUnit.SECONDS.toNanos(10);

    private final AtomicReference<ActiveRules> rules;
    private final AtomicReference<ProfileSet> profiles;
    private final Sequencer sequencer;
    private final ShardGroup shards;
    private final SplitPayees splitPayees;
    private final PayeeMerger merger;
    private final OutcomeFeed outcomes;
    private final HistoryFeed histories;
    private final Blocklist blocklist = new Blocklist();
    private final JournalQueue journal;
    private final IdempotencyCache idempotency;
    private volatile boolean started;
    private volatile boolean closed;

    private final DecisionStats stats = new DecisionStats();

    public DecisionEngine(
            EngineConfig config, RuleSet ruleSet, ProfileSet profiles, Sequencer sequencer, FaultHooks hooks) {
        ActiveRules first = new ActiveRules(ruleSet);
        this.rules = new AtomicReference<>(first);
        this.profiles = new AtomicReference<>(Objects.requireNonNull(profiles, "profiles"));
        this.sequencer = Objects.requireNonNull(sequencer, "sequencer");
        this.shards = new ShardGroup(
                config.shardCount(), first.layout(), config.queueType(), config.shardQueueCapacity(), hooks);
        this.journal = new JournalQueue(config.queueType(), config.journalCapacity(), hooks);
        this.splitPayees = new SplitPayees(config.splitPayees(), config.shardCount());
        this.merger = new PayeeMerger(splitPayees, shards, journal, sequencer, rules::get);
        this.outcomes = new OutcomeFeed(shards, splitPayees, journal, sequencer, rules::get);
        this.histories = new HistoryFeed(shards, journal, sequencer, rules::get);
        this.idempotency = new IdempotencyCache(sequencer.clock());
        stats.rulesChanged(ruleSet);
    }

    /**
     * Continues where the last run of the process stopped. Call before {@link #start}.
     *
     * <p>The shards still switch to the current rule set's counters on their first message, as after a
     * publish, not here. A replay of the journal can see only messages, so doing it here could give other
     * values than a replay does.
     *
     * @param counters shards that replayed the journal; they must not be used again
     * @param answered requests answered in the last 10 minutes of that run, oldest first
     * @param outcomesRead per partition of the outcome feed, the last one that is counted
     */
    public void restore(ShardGroup counters, Iterable<AnsweredRequest> answered, Map<Integer, Long> outcomesRead) {
        long current = rules.get().ruleSet().version();
        if (counters.newestLayoutVersion() > current) {
            throw new IllegalArgumentException("the journal already used rule set " + counters.newestLayoutVersion()
                    + ", so the engine cannot start with the older " + current);
        }
        shards.takeOver(counters);
        answered.forEach(idempotency::restore);
        outcomes.restore(outcomesRead);
    }

    /** Starts the shard threads. A single-threaded test skips this and steps the shards itself. */
    public void start() {
        shards.start();
        merger.start();
        started = true;
    }

    /**
     * Decides one request. Returns within the rule set's time limit, with a fallback if need be.
     *
     * @throws IdempotencyConflictException if the {@code requestId} was used for a different request
     */
    public Decision decide(DecisionRequest request) {
        Admission admission = admit(request);
        if (admission.isRepeat()) {
            return admission.answer().join().asReplay();
        }
        PendingDecision pending = admission.pending();
        boolean mayHaveCounted = false;
        try {
            boolean hasSlot = pending.reserve();
            // Checked after reserving, and close() checks slots after setting the flag, so either this
            // request sees the engine closed or close() waits for this request.
            if (closed) {
                throw new IllegalStateException("engine is closed");
            }
            if (hasSlot) {
                mayHaveCounted = true;
                if (pending.scatter()) {
                    pending.gather(pending.deadlineNanos());
                }
            } else {
                stats.notRecorded();
            }
            Decision decision = pending.decide();
            admission.answer().complete(decision);
            pending.countIn(stats);
            if (pending.repliesArrived()) {
                pending.record();
            } else {
                Thread.ofVirtual().name("prahari-late-replies").start(() -> {
                    pending.awaitReplies();
                    pending.record();
                });
            }
            return decision;
        } catch (RuntimeException | Error e) {
            pending.abandon();
            admission.answer().completeExceptionally(e);
            if (!mayHaveCounted) {
                idempotency.release(request.requestId(), admission.answer());
            }
            throw e;
        }
    }

    /**
     * What the idempotency check says about a request.
     *
     * @param pending the decision to make, or {@code null} if this is a repeat
     * @param answer the decision, once it is made. Whoever makes it must complete this
     */
    public record Admission(PendingDecision pending, CompletableFuture<Decision> answer) {

        public boolean isRepeat() {
            return pending == null;
        }
    }

    /**
     * The first step of {@link #decide}: finds out whether this is a repeat and, if not, stamps the
     * request and reads the current rules and profiles. For a test that runs the other steps itself.
     *
     * @throws IdempotencyConflictException if the {@code requestId} was used for a different request
     */
    public Admission admit(DecisionRequest request) {
        long startNanos = System.nanoTime();
        IdempotencyCache.Claim mine = new IdempotencyCache.Claim(request.fingerprint());
        IdempotencyCache.Claim earlier = idempotency.claim(request.requestId(), mine);
        if (earlier == null) {
            return new Admission(begin(request, mine.fingerprint(), startNanos), mine.decision());
        }
        if (earlier.fingerprint() != mine.fingerprint()) {
            stats.conflicted();
            throw new IdempotencyConflictException(request.requestId());
        }
        stats.repeated(earlier.decision().isDone());
        return new Admission(null, earlier.decision());
    }

    /** Like {@link #admit}, but without the idempotency check. */
    public PendingDecision begin(DecisionRequest request) {
        return begin(request, request.fingerprint(), System.nanoTime());
    }

    private PendingDecision begin(DecisionRequest request, long fingerprint, long startNanos) {
        return new PendingDecision(
                request,
                fingerprint,
                startNanos,
                sequencer,
                rules.get(),
                profiles.get(),
                blocklist,
                shards,
                splitPayees,
                journal);
    }

    /**
     * Makes a rule set current. Every request that starts after this returns uses it or a newer one
     * (FR-34); requests already running finish with the one they started with. Shards switch their
     * counters when the first request with the new version reaches them.
     *
     * @throws IllegalArgumentException if the version is not higher than the current one
     */
    public synchronized void publish(RuleSet ruleSet) {
        requireNewer("rule set", ruleSet.version(), rules.get().ruleSet().version());
        stats.rulesChanged(ruleSet); // before anyone can decide with it
        rules.set(new ActiveRules(ruleSet));
    }

    /**
     * Makes a profile load current, all at once (FR-23).
     *
     * @throws IllegalArgumentException if the version is not higher than the current one
     */
    public synchronized void publish(ProfileSet loaded) {
        requireNewer("profile", loaded.version(), profiles.get().version());
        profiles.set(loaded);
    }

    private static void requireNewer(String what, long version, long current) {
        if (version <= current) {
            throw new IllegalArgumentException(what + " version " + version + " is not newer than " + current);
        }
    }

    /**
     * Stops taking requests, waits up to 10 seconds for running decisions to finish their records,
     * then stops the shards. Records still in {@link #journal} can be drained afterwards.
     */
    @Override
    public void close() {
        closed = true;
        long deadline = System.nanoTime() + CLOSE_WAIT_NANOS;
        while (started && journal.unfinished() > 0 && System.nanoTime() < deadline) {
            LockSupport.parkNanos(1_000_000);
        }
        merger.close();
        shards.close();
    }

    /**
     * Tells every part of a split payee what the others have counted. A thread does this every 10 ms; a
     * single-threaded test does it itself.
     *
     * @return {@code false} if every part knows everything
     */
    public boolean mergeSplitPayees() {
        return merger.step();
    }

    /** For the one thread that reads the outcome feed. Stop it before {@link #close}. */
    public OutcomeFeed outcomes() {
        return outcomes;
    }

    /** For the one thread that fills new counters. Stop it before {@link #close}. */
    public HistoryFeed histories() {
        return histories;
    }

    /** The keys that the shards count a payee under: one, or one per part if it is split. */
    public long[] payeeKeys(String payeeId) {
        return splitPayees.keysOf(payeeId);
    }

    /** Who is on it is up to the caller. At first it is empty. */
    public Blocklist blocklist() {
        return blocklist;
    }

    /** What requests that start now use. */
    public RuleSet ruleSet() {
        return rules.get().ruleSet();
    }

    /** What requests that start now use. */
    public ProfileSet profiles() {
        return profiles.get();
    }

    public JournalQueue journal() {
        return journal;
    }

    public ShardGroup shards() {
        return shards;
    }

    public DecisionStats stats() {
        return stats;
    }

    /** Receive time, in epoch microseconds. Never goes backwards, so it may differ from the wall clock. */
    public long nowMicros() {
        return sequencer.clock().nowMicros();
    }

    /** Requests that the idempotency cache remembers. */
    public int idempotencyEntries() {
        return idempotency.size();
    }

    /** IDs forgotten early because the cache was full. Should always be 0. */
    public long idempotencySizeEvictions() {
        return idempotency.sizeEvictions();
    }
}
