package io.github.airajena.prahari.core.replay;

import io.github.airajena.prahari.core.EventType;
import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.decision.Decision;
import io.github.airajena.prahari.core.decision.DecisionEngine;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.github.airajena.prahari.core.decision.EngineConfig;
import io.github.airajena.prahari.core.decision.Fallback;
import io.github.airajena.prahari.core.decision.PaymentOutcome;
import io.github.airajena.prahari.core.journal.JournalReader;
import io.github.airajena.prahari.core.journal.JournaledDecision;
import io.github.airajena.prahari.core.journal.JournaledEvent;
import io.github.airajena.prahari.core.journal.JournaledOutcome;
import io.github.airajena.prahari.core.journal.TestJournal;
import io.github.airajena.prahari.core.queue.QueueType;
import io.github.airajena.prahari.core.replay.Simulation.Fault;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.core.snapshot.SnapshotListener;
import io.github.airajena.prahari.core.snapshot.SnapshotWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

/**
 * One seeded run with real shard, request and journal threads (TS-04, and TS-11 mode {@code
 * REAL_THREADS}). The seed fixes traffic, rules and the choice of faults, but not how the threads
 * interleave, so a failing seed may need several tries to fail again.
 *
 * <p>Before each message goes to a shard, its request waits a random 0 to 200 µs. So requests reach the
 * shards in a very different order than they arrived in.
 */
final class ThreadedRun {

    private static final int ROUNDS = 3;
    private static final int MAX_OFFER_DELAY_NANOS = 200_000;
    private static final List<EventType> OUTCOMES =
            Arrays.stream(EventType.values()).filter(EventType::isOutcome).toList();

    /** @param rules the rule sets that were published, for more checks on the journal */
    record Result(int shards, int threads, ReplayCheck.Report check, List<RuleSet> rules) {}

    private final Set<Fault> faults;
    private final Path dir;
    private final Random random;
    private final List<RuleSet> versions;
    private final RuleSetHistory history;
    private final DecisionRequest[] requests;
    private final Decision[] answers;
    private final AtomicIntegerArray sends;
    private final AtomicLong jumped = new AtomicLong(1_766_000_000_000_000L);
    private final Object feeding = new Object();
    private volatile boolean aboutToJump;
    private final long startNanos = System.nanoTime();
    private int version = 1;
    private int profileVersion = 1;
    private int shardCount;

    private ThreadedRun(long seed, int count, Set<Fault> faults, Path dir) {
        this.faults = faults;
        this.dir = dir;
        this.random = new Random(seed);
        this.versions = SimRules.versions(random);
        this.history = new RuleSetHistory(versions);
        this.requests = new DecisionRequest[count];
        for (int i = 0; i < count; i++) {
            requests[i] = Simulation.randomRequest("r" + i, random);
        }
        this.answers = new Decision[count];
        this.sends = new AtomicIntegerArray(count);
        this.shardCount = 1 + random.nextInt(8);
    }

    static Result run(long seed, int requests, Set<Fault> faults, Path dir) throws Exception {
        return new ThreadedRun(seed, requests, faults, dir).run();
    }

    private long now() {
        return jumped.get() + (System.nanoTime() - startNanos) / 1_000;
    }

    private Result run() throws Exception {
        int threads = 1 + random.nextInt(64);
        int boots = faults.contains(Fault.POWER_LOSS) || faults.contains(Fault.SHARD_DEATH) ? 3 : 1;
        AtomicInteger nextRequest = new AtomicInteger();
        for (int boot = 0; boot < boots; boot++) {
            boolean lastBoot = boot == boots - 1;
            runBoot(threads, nextRequest, requests.length * (boot + 1) / boots, lastBoot);
            if (faults.contains(Fault.SHARD_COUNT_CHANGE)) {
                shardCount = 1 + random.nextInt(8);
            }
        }
        ReplayCheck.Report check = ReplayCheck.run(dir, history);
        checkAnswers();
        return new Result(shardCount, threads, check, versions.subList(0, version));
    }

    private void runBoot(int threads, AtomicInteger nextRequest, int until, boolean lastBoot) throws Exception {
        boolean small = faults.contains(Fault.FULL_QUEUE);
        int doomed = faults.contains(Fault.SHARD_DEATH) && !lastBoot ? random.nextInt(shardCount) : -1;
        AtomicInteger untilDeath = new AtomicInteger(random.nextInt(500));
        FaultHooks hooks = new FaultHooks() {
            @Override
            public void beforeShardOffer(int shardId) {
                long end = System.nanoTime() + ThreadLocalRandom.current().nextInt(MAX_OFFER_DELAY_NANOS);
                while (System.nanoTime() < end) {
                    Thread.onSpinWait();
                }
            }

            @Override
            public void beforeShardApply(int shardId) {
                if (shardId == doomed && untilDeath.decrementAndGet() < 0) {
                    throw new StackOverflowError("injected shard death");
                }
                if (faults.contains(Fault.SLOW_SHARD)
                        && ThreadLocalRandom.current().nextInt(400) == 0) {
                    LockSupport.parkNanos(30_000_000); // longer than the 20 ms time limit
                }
            }

            @Override
            public void beforeJournalTake() {
                if (faults.contains(Fault.JOURNAL_STALL)
                        && ThreadLocalRandom.current().nextInt(500) == 0) {
                    LockSupport.parkNanos(10_000_000);
                }
            }
        };
        DecisionEngine engine = Recovery.run(dir, dir.resolve("snapshots"), history, percent -> {})
                .engine(
                        new EngineConfig(
                                shardCount, QueueType.DEFAULT, small ? 4 : 1_024, small ? 32 : 4_096, Set.of("P0")),
                        versions.get(version - 1),
                        SimRules.profiles(profileVersion),
                        hooks,
                        newest -> this::now);
        long bootId = now();
        TestJournal journal = new TestJournal(engine.journal(), dir, shardCount, bootId, System::nanoTime);
        SnapshotWriter snapshots = new SnapshotWriter(
                engine.shards(), dir.resolve("snapshots"), Duration.ofMillis(5), bootId, SnapshotListener.NONE);
        engine.start();
        snapshots.start();
        journal.start(bootId);
        AtomicBoolean feedStops = new AtomicBoolean();
        Thread feed = Thread.ofPlatform().start(() -> feed(engine, feedStops));
        Thread backfill = Thread.ofPlatform().start(() -> backfill(engine, feedStops));

        boolean cutPower = faults.contains(Fault.POWER_LOSS) && !lastBoot;
        int from = nextRequest.get();
        for (int round = 1; round <= ROUNDS; round++) {
            int end = from + (until - from) * round / ROUNDS;
            try (ExecutorService callers = Executors.newFixedThreadPool(threads)) {
                List<Future<?>> done = new ArrayList<>();
                for (int t = 0; t < threads; t++) {
                    long seed = random.nextLong();
                    done.add(callers.submit(() -> send(engine, nextRequest, end, new Random(seed))));
                }
                publishSometimes(engine);
                if (cutPower && round == ROUNDS) {
                    LockSupport.parkNanos(random.nextInt(20_000_000));
                    journal.cutPower();
                }
                for (Future<?> f : done) {
                    f.get();
                }
            }
            nextRequest.set(end); // every thread took one number too many
            if (cutPower && round == ROUNDS) {
                feedStops.set(true);
                feed.join();
                backfill.join();
                snapshots.close();
                engine.shards().close();
                try {
                    journal.close();
                } catch (IOException e) {
                    // that is what losing power is about
                }
                return;
            }
            jumpAhead(engine);
        }
        feedStops.set(true);
        feed.join();
        backfill.join();
        snapshots.close();
        engine.close();
        journal.close();
    }

    /** Outcomes without end, from where the engine says. Many are late, some too late. */
    private void feed(DecisionEngine engine, AtomicBoolean stops) {
        Random mine = new Random(requests.length);
        long[] next = new long[2];
        for (int partition = 0; partition < next.length; partition++) {
            next[partition] = engine.outcomes().positions().getOrDefault(partition, -1L) + 1;
        }
        while (!stops.get()) {
            int partition = mine.nextInt(next.length);
            DecisionRequest paid = requests[mine.nextInt(requests.length)];
            long late = mine.nextInt(4) == 0 ? mine.nextLong(30 * 3_600_000_000L) : mine.nextInt(1_000_000);
            PaymentOutcome outcome = new PaymentOutcome(
                    OUTCOMES.get(mine.nextInt(OUTCOMES.size())),
                    paid.requestId(),
                    paid.userId(),
                    paid.deviceId(),
                    paid.payeeId(),
                    paid.amountPaise(),
                    now() - late,
                    partition,
                    next[partition]);
            synchronized (feeding) {
                // With a dead shard it would never begin, and never let go of the lock.
                if (engine.outcomes().apply(outcome, () -> stops.get() || aboutToJump)) {
                    next[partition]++;
                }
            }
            LockSupport.parkNanos(100_000);
        }
    }

    /**
     * Fills all counters again and again. It never waits until the journal has everything, so it may add too much.
     * That does not matter here: whatever it adds, a replay must give the same.
     */
    private void backfill(DecisionEngine engine, AtomicBoolean stops) {
        while (!stops.get()) {
            CounterBackfill backfill = new CounterBackfill(
                    history, engine.ruleSet().counterLayout().specs(), engine::payeeKeys);
            try {
                new JournalReader(dir).read(backfill);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            backfill.finish();
            backfill.forEachMissing(missed -> {
                synchronized (feeding) {
                    if (!stops.get()) {
                        engine.histories().apply(missed, () -> stops.get() || aboutToJump);
                    }
                }
            });
            LockSupport.parkNanos(5_000_000);
        }
    }

    private void send(DecisionEngine engine, AtomicInteger nextRequest, int end, Random mine) {
        int i;
        while ((i = nextRequest.getAndIncrement()) < end) {
            sends.incrementAndGet(i);
            Decision answer = engine.decide(requests[i]);
            answers[i] = answer;
            if (faults.contains(Fault.DUPLICATE_REQUEST) && mine.nextInt(8) == 0) {
                // Maybe one that another thread is deciding at this very moment. Not from before a time jump.
                int other = Math.max(end - (end / ROUNDS / 8), i - mine.nextInt(8));
                if (other <= i) {
                    engine.decide(requests[other]);
                }
            }
        }
    }

    private void publishSometimes(DecisionEngine engine) {
        if (faults.contains(Fault.RULE_PUBLISH) && version < versions.size()) {
            LockSupport.parkNanos(random.nextInt(5_000_000));
            engine.publish(versions.get(version++));
        }
        if (faults.contains(Fault.PROFILE_RELOAD)) {
            LockSupport.parkNanos(random.nextInt(5_000_000));
            engine.publish(SimRules.profiles(++profileVersion));
        }
    }

    /**
     * Hours without traffic. No event may be half done meanwhile: it would come hours late to the journal, which
     * a reader rightly takes for a lost one.
     */
    private void jumpAhead(DecisionEngine engine) {
        aboutToJump = true;
        synchronized (feeding) {
            aboutToJump = false;
            waitForJournal(engine);
            jumped.addAndGet(random.nextLong(3 * 3_600_000_000L));
            waitForJournal(engine); // a merge of a split payee may have begun just before the jump
        }
    }

    private static void waitForJournal(DecisionEngine engine) {
        long deadline = System.nanoTime() + 30_000_000_000L;
        while (engine.journal().unfinished() > 0) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("the journal does not get empty");
            }
            LockSupport.parkNanos(200_000);
        }
    }

    private void checkAnswers() throws IOException {
        Set<String> journaled = new HashSet<>();
        long[] nextInFeed = new long[2];
        new JournalReader(dir).read(new JournalReader.Visitor() {
            @Override
            public void decision(JournaledDecision d) {
                String id = d.request().requestId();
                if (!journaled.add(id)) {
                    throw new AssertionError("TS-06: " + id + " was evaluated twice");
                }
                Decision answer = answers[Integer.parseInt(id.substring(1))];
                if (answer.decisionId() != d.sequence() || answer.action() != d.action()) {
                    throw new AssertionError("TS-08-A: " + id + " got " + answer + ", the journal says " + d);
                }
            }

            @Override
            public void other(JournaledEvent event) {
                if (event instanceof JournaledOutcome o) {
                    long expected = nextInFeed[o.outcome().partition()]++;
                    if (o.outcome().offset() != expected) {
                        throw new AssertionError("TS-17d: outcome " + expected + " should follow, not " + o);
                    }
                }
            }
        });
        if (nextInFeed[0] + nextInFeed[1] == 0) {
            throw new AssertionError("TS-17d: the journal has no outcomes");
        }
        for (int i = 0; i < requests.length; i++) {
            Decision d = answers[i];
            if (d == null) {
                throw new AssertionError("TS-07: " + requests[i].requestId() + " got no answer");
            }
            if (d.fallback() != Fallback.NONE) {
                Simulation.checkFallback(requests[i], d);
            }
            if (d.reasons().contains(SimRules.MIXED_PROFILES)) {
                throw new AssertionError("TS-05-A: " + d + " mixed two profile versions");
            }
        }
    }
}
