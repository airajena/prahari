package io.github.airajena.prahari.core.decision;

import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.profile.ProfileSet;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.core.shard.ShardGroup;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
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
    private final JournalQueue journal;
    private final IdempotencyCache idempotency;
    private volatile boolean started;
    private volatile boolean closed;

    private final LongAdder replays = new LongAdder();
    private final LongAdder conflicts = new LongAdder();
    private final LongAdder unrecorded = new LongAdder();

    public DecisionEngine(
            EngineConfig config, RuleSet ruleSet, ProfileSet profiles, Sequencer sequencer, FaultHooks hooks) {
        ActiveRules first = new ActiveRules(ruleSet);
        this.rules = new AtomicReference<>(first);
        this.profiles = new AtomicReference<>(Objects.requireNonNull(profiles, "profiles"));
        this.sequencer = Objects.requireNonNull(sequencer, "sequencer");
        this.shards = new ShardGroup(
                config.shardCount(), first.layout(), config.queueType(), config.shardQueueCapacity(), hooks);
        this.journal = new JournalQueue(config.queueType(), config.journalCapacity(), hooks);
        this.idempotency = new IdempotencyCache(sequencer.clock());
    }

    /** Starts the shard threads. A single-threaded test skips this and steps the shards itself. */
    public void start() {
        shards.start();
        started = true;
    }

    /**
     * Decides one request. Returns within the rule set's time limit, with a fallback if need be.
     *
     * @throws IdempotencyConflictException if the {@code requestId} was used for a different request
     */
    public Decision decide(DecisionRequest request) {
        long startNanos = System.nanoTime();
        long fingerprint = request.fingerprint();
        IdempotencyCache.Claim mine = new IdempotencyCache.Claim(fingerprint, new CompletableFuture<>());
        IdempotencyCache.Claim earlier = idempotency.claim(request.requestId(), mine);
        if (earlier != null) {
            if (earlier.fingerprint() != fingerprint) {
                conflicts.increment();
                throw new IdempotencyConflictException(request.requestId());
            }
            replays.increment();
            return earlier.decision().join().asReplay();
        }

        PendingDecision pending = begin(request, fingerprint, startNanos);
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
                unrecorded.increment();
            }
            Decision decision = pending.decide();
            mine.decision().complete(decision);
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
            mine.decision().completeExceptionally(e);
            if (!mayHaveCounted) {
                idempotency.release(request.requestId(), mine);
            }
            throw e;
        }
    }

    /**
     * Stamps a request and reads the current rules and profiles, for a test that wants to run the
     * remaining steps itself. Skips the idempotency check.
     */
    public PendingDecision begin(DecisionRequest request) {
        return begin(request, request.fingerprint(), System.nanoTime());
    }

    private PendingDecision begin(DecisionRequest request, long fingerprint, long startNanos) {
        return new PendingDecision(
                request, fingerprint, startNanos, sequencer, rules.get(), profiles.get(), shards, journal);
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
        shards.close();
    }

    public JournalQueue journal() {
        return journal;
    }

    public ShardGroup shards() {
        return shards;
    }

    /** Repeated requests answered from the idempotency cache. */
    public long idempotentReplays() {
        return replays.sum();
    }

    /** Requests refused because their ID was used for different details. */
    public long idempotencyConflicts() {
        return conflicts.sum();
    }

    /** IDs forgotten early because the cache was full. Should always be 0. */
    public long idempotencySizeEvictions() {
        return idempotency.sizeEvictions();
    }

    /** Overload fallbacks with no journal record, because the journal had no room. */
    public long unrecordedOverloads() {
        return unrecorded.sum();
    }
}
