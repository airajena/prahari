package io.github.airajena.prahari.core.replay;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.EventType;
import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.counter.CounterKind;
import io.github.airajena.prahari.core.counter.CounterSpec;
import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.counter.KeyHashing;
import io.github.airajena.prahari.core.counter.KeyHistory;
import io.github.airajena.prahari.core.counter.Window;
import io.github.airajena.prahari.core.decision.Decision;
import io.github.airajena.prahari.core.decision.DecisionAction;
import io.github.airajena.prahari.core.decision.DecisionEngine;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.github.airajena.prahari.core.decision.EngineConfig;
import io.github.airajena.prahari.core.decision.Fallback;
import io.github.airajena.prahari.core.decision.JournalQueue;
import io.github.airajena.prahari.core.decision.PaymentOutcome;
import io.github.airajena.prahari.core.decision.PendingDecision;
import io.github.airajena.prahari.core.decision.ReceiveClock;
import io.github.airajena.prahari.core.decision.ShardTouch;
import io.github.airajena.prahari.core.journal.JournalReader;
import io.github.airajena.prahari.core.journal.JournaledBackfill;
import io.github.airajena.prahari.core.journal.JournaledDecision;
import io.github.airajena.prahari.core.journal.JournaledEvent;
import io.github.airajena.prahari.core.journal.JournaledMerge;
import io.github.airajena.prahari.core.journal.JournaledOutcome;
import io.github.airajena.prahari.core.journal.TestJournal;
import io.github.airajena.prahari.core.profile.Blocklist;
import io.github.airajena.prahari.core.profile.ProfileSet;
import io.github.airajena.prahari.core.queue.QueueType;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.core.shard.CounterLayout;
import io.github.airajena.prahari.core.shard.ShardGroup;
import io.github.airajena.prahari.core.shard.ShardRequest;
import io.github.airajena.prahari.core.snapshot.SnapshotOutput;
import io.github.airajena.prahari.core.snapshot.TestSnapshots;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

/**
 * One seeded run of the whole engine on a single thread, with faults, checked against every invariant of
 * 08 §5.2 (TS-11, mode {@code DETERMINISTIC}).
 *
 * <p>The seed picks everything: traffic, rules, faults, and at every step which request, shard or journal
 * writer moves next. Threads and the wall clock play no part, so the same seed always gives exactly the
 * same run. The code being moved is the production code, not a model of it.
 */
final class Simulation {

    enum Fault {
        SLOW_SHARD,
        SHARD_DEATH,
        JOURNAL_STALL,
        DISK_TROUBLE,
        FULL_QUEUE,
        POWER_LOSS,
        TRUNCATION,
        DUPLICATE_REQUEST,
        RULE_PUBLISH,
        PROFILE_RELOAD,
        SHARD_COUNT_CHANGE
    }

    /** What happened in a run. {@code fingerprint} is equal for two runs that did the same steps. */
    record Stats(
            long steps,
            long evaluated,
            long repeats,
            long fallbacks,
            long restarts,
            long crashes,
            long lostRecords,
            long counterValues,
            long gaps,
            long merges,
            long snapshots,
            long snapshotRecoveries,
            long rejectedSnapshots,
            long outcomes,
            long outcomesReadAgain,
            long backfills,
            long histories,
            long fingerprint) {}

    private static final long TEN_MINUTES = 600_000_000L;
    private static final int MAX_ACTIVE = 24;
    private static final int TRACE_EVENTS = 50;
    private static final long NOBODY = 1;
    private static final List<EventType> OUTCOMES =
            Arrays.stream(EventType.values()).filter(EventType::isOutcome).toList();

    private enum Step {
        RESERVE,
        SEND,
        GATHER,
        DECIDE,
        RECORD
    }

    private static final class Active {
        final DecisionRequest request;
        final PendingDecision pending;
        final CompletableFuture<Decision> answer;
        final long ruleSetVersion;
        final long profileVersion;
        boolean reserved;
        Step next = Step.RESERVE;

        Active(DecisionRequest request, DecisionEngine.Admission admission, long ruleSetVersion, long profileVersion) {
            this.request = request;
            this.pending = admission.pending();
            this.answer = admission.answer();
            this.ruleSetVersion = ruleSetVersion;
            this.profileVersion = profileVersion;
        }
    }

    private record Known(DecisionRequest request, CompletableFuture<Decision> answer, long micros) {}

    private final long seed;
    private final int requests;
    private final Set<Fault> faults;
    private final Path dir;
    private final Path snapshotDir;
    private final Random random;
    private final List<RuleSet> versions;
    private final RuleSetHistory history;

    // the simulated world
    private final AtomicLong clock;
    private long nanos = 1;
    private DecisionEngine engine;
    private TestJournal journal;
    private int shardCount;
    private RuleSet rules;
    private ProfileSet profiles = SimRules.profiles(1);
    private final List<Active> active = new ArrayList<>();
    private int slowShard = -1;
    private long slowUntil;
    private long stalledUntil;
    private boolean diskTrouble;
    private int doomedShard = -1;
    private SnapshotOutput snapshot;
    private int snapshotShard;
    private long bootId;

    // the outcome feed: like a message broker, it keeps everything, and the engine says from where to go on
    private final List<List<PaymentOutcome>> feed = List.of(new ArrayList<>(), new ArrayList<>());
    private final int[] nextInFeed = new int[2];
    private PaymentOutcome underWay;
    private final List<Blocklist.Entry> blocked = new ArrayList<>();

    // a backfill of all counters, for those that came with the last rule sets
    private final Deque<KeyHistory> toBackfill = new ArrayDeque<>();
    private KeyHistory historyUnderWay;
    private long backfilledVersion;

    // what the checks expect
    private final Map<String, Known> known = new HashMap<>();
    private final List<String> knownIds = new ArrayList<>();
    private final List<Long> published = new ArrayList<>();
    private final Set<Long> journaledBefore = new HashSet<>();
    private final Map<Long, Decision> decided = new HashMap<>();

    // the story so far
    private final Deque<String> trace = new ArrayDeque<>();
    private long fingerprint = 1_125_899_906_842_597L;
    private long step;
    private int admitted;
    private long evaluated;
    private long repeats;
    private long fallbacks;
    private long restarts;
    private long crashes;
    private long lostRecords;
    private long merges;
    private long snapshots;
    private long snapshotRecoveries;
    private long rejectedSnapshots;
    private long outcomes;
    private long outcomesReadAgain;
    private long backfills;
    private long histories;
    private ReplayCheck.Report lastCheck;

    Simulation(long seed, int requests, Set<Fault> faults, Path dir) {
        this.seed = seed;
        this.requests = requests;
        this.faults = faults;
        this.dir = dir;
        this.snapshotDir = dir.resolve("snapshots");
        this.random = new Random(seed);
        this.versions = SimRules.versions(random);
        this.history = new RuleSetHistory(versions);
        this.rules = versions.getFirst();
        this.shardCount = 1 + random.nextInt(8);
        this.clock = new AtomicLong(1_766_000_000_000_000L + random.nextInt(2_000_000_000));
    }

    static Stats run(long seed, int requests, Set<Fault> faults, Path dir) {
        Simulation simulation = new Simulation(seed, requests, faults, dir);
        try {
            return simulation.run();
        } catch (Throwable t) {
            throw simulation.failure(t);
        }
    }

    private AssertionError failure(Throwable cause) {
        Path file = Path.of("build", "sim-failures", "0x%X.trace".formatted(seed));
        try {
            Files.createDirectories(file.getParent());
            Files.write(file, trace);
        } catch (IOException e) {
            cause.addSuppressed(e);
        }
        return new AssertionError(
                """
                SIMULATION FAILED
                  seed:   0x%X
                  mode:   DETERMINISTIC
                  step:   %,d
                  detail: %s
                  last %d events written to: %s
                Re-run with:
                  ./gradlew :prahari-core:simulate --args="--seed 0x%X --mode DETERMINISTIC --requests %d"
                """.formatted(seed, step, cause.getMessage(), trace.size(), file.toAbsolutePath(), seed, requests),
                cause);
    }

    private void log(String event) {
        String line = step + ": " + event;
        fingerprint = fingerprint * 31 + line.hashCode();
        trace.addLast(line);
        if (trace.size() > TRACE_EVENTS) {
            trace.removeFirst();
        }
    }

    // ---- the run ----

    private Stats run() throws IOException {
        boot(recover());
        while (admitted < requests || !active.isEmpty()) {
            step++;
            clock.addAndGet(random.nextInt(200));
            nanos += random.nextInt(200_000);
            int choice = random.nextInt(1_000);
            if (choice < 150) {
                admitOne();
            } else if (choice < 520) {
                moveOne();
            } else if (choice < 820) {
                stepShard(random.nextInt(shardCount));
            } else if (choice < 910) {
                stepJournal();
            } else if (choice < 980) {
                stepFeed();
            } else if (choice < 990) {
                if (engine.mergeSplitPayees()) {
                    log("merge");
                }
            } else if (choice < 996) {
                injectFault();
            } else if (choice == 999) {
                stepSnapshot();
            } else if (choice == 998) {
                startBackfill();
            } else if (choice < 997) {
                quiet();
                long jump = random.nextInt(4) == 0 ? random.nextLong(3 * 3_600_000_000L) : random.nextLong(90_000_000);
                clock.addAndGet(jump);
                log("time jumps by " + jump + " µs");
            }
            if (step % 4 == 0) {
                stepBackfill();
            }
        }
        for (int round = 0; feedHasMore(); round++) {
            expect(
                    round < 100 * requests,
                    "TS-17d",
                    "the outcomes do not get counted: " + Arrays.toString(nextInFeed) + ", dead shards: "
                            + anyShardIsDead() + ", waiting for the journal: "
                            + journalState());
            step++;
            stepFeed();
            journal.step();
            quiet();
        }
        quiet();
        shutDown();
        check();
        checkRecoveredCounters();
        return new Stats(
                step,
                evaluated,
                repeats,
                fallbacks,
                restarts,
                crashes,
                lostRecords,
                lastCheck.counterValues(),
                lastCheck.gaps().size(),
                merges,
                snapshots,
                snapshotRecoveries,
                rejectedSnapshots,
                outcomes,
                outcomesReadAgain,
                backfills,
                histories,
                fingerprint);
    }

    private boolean has(Fault fault) {
        return faults.contains(fault);
    }

    private Recovery recover() throws IOException {
        Recovery recovery = Recovery.run(dir, snapshotDir, history, percent -> {});
        snapshotRecoveries += recovery.report().snapshots() > 0 ? 1 : 0;
        rejectedSnapshots += recovery.report().snapshotProblems().size();
        return recovery;
    }

    /** Begins a snapshot of the next shard, or writes the one that the shard has finished meanwhile. */
    private void stepSnapshot() throws IOException {
        if (snapshot == null) {
            snapshotShard = (snapshotShard + 1) % shardCount;
            if (engine.shards().shard(snapshotShard).failure() == null) {
                snapshot = TestSnapshots.output(bootId, shardCount, snapshotShard);
                engine.shards().shard(snapshotShard).snapshot(snapshot);
                log("snapshot of shard " + snapshotShard);
            }
        } else if (snapshot.state() == SnapshotOutput.State.DONE || snapshot.state() == SnapshotOutput.State.ABORTED) {
            boolean written = TestSnapshots.write(snapshotDir, snapshot);
            snapshots += written ? 1 : 0;
            log("snapshot of shard " + snapshotShard + " written: " + written);
            snapshot = null;
        } else if (engine.shards().shard(snapshotShard).failure() != null) {
            snapshot = null;
        }
    }

    /** The records of all that was counted before the last publish must be on the disk first. */
    private void startBackfill() throws IOException {
        if (historyUnderWay != null || !toBackfill.isEmpty()) {
            return;
        }
        quiet();
        if (anyShardIsDead()) {
            return;
        }
        toBackfill.addAll(missing());
        backfilledVersion = rules.version();
        log("backfill of " + toBackfill.size() + " histories");
    }

    private List<KeyHistory> missing() throws IOException {
        while (engine.journal().size() > 0) {
            journal.step();
        }
        nanos += 1_000_000_000L;
        journal.step();
        CounterBackfill backfill =
                new CounterBackfill(history, rules.counterLayout().specs(), engine::payeeKeys);
        new JournalReader(dir).read(backfill);
        backfill.finish();
        List<KeyHistory> all = new ArrayList<>();
        backfill.forEachMissing(all::add);
        return all;
    }

    /** Payments, publishes, snapshots and crashes go on in between. */
    private void stepBackfill() throws IOException {
        if (historyUnderWay == null) {
            KeyHistory next = toBackfill.peek();
            if (next != null && engine.histories().begin(next)) {
                historyUnderWay = toBackfill.poll();
            }
        } else if (engine.histories().step()) {
            log("history of " + historyUnderWay + " is added");
            historyUnderWay = null;
            histories++;
            if (toBackfill.isEmpty() && rules.version() == backfilledVersion) {
                quiet();
                if (!anyShardIsDead()) {
                    backfills++;
                    List<KeyHistory> still = missing();
                    expect(still.isEmpty(), "TS-17f", "missing after a backfill: " + still);
                }
            }
        }
    }

    private void boot(Recovery recovery) throws IOException {
        snapshot = null;
        toBackfill.clear();
        historyUnderWay = null;
        int shardQueue = has(Fault.FULL_QUEUE) && random.nextInt(4) == 0 ? 2 << random.nextInt(3) : 1_024;
        int journalQueue = has(Fault.FULL_QUEUE) && random.nextInt(4) == 0 ? 8 << random.nextInt(3) : 1_024;
        FaultHooks hooks = new FaultHooks() {
            @Override
            public void beforeShardApply(int shardId) {
                if (shardId == doomedShard) {
                    throw new StackOverflowError("injected shard death");
                }
            }
        };
        doomedShard = -1;
        slowUntil = 0;
        stalledUntil = 0;
        diskTrouble = false;
        ReceiveClock receiveClock = clock::get;
        Set<String> split = switch (random.nextInt(3)) {
            case 0 -> Set.of();
            case 1 -> Set.of("P0");
            default -> Set.of("P0", "P1");
        };
        engine = recovery.engine(
                new EngineConfig(shardCount, QueueType.DEFAULT, shardQueue, journalQueue, split),
                rules,
                profiles,
                hooks,
                newest -> {
                    clock.set(Math.max(clock.get(), newest + 1));
                    return receiveClock;
                });
        blocked.forEach(engine.blocklist()::put);
        underWay = null;
        for (int partition = 0; partition < nextInFeed.length; partition++) {
            int next = (int) (engine.outcomes().positions().getOrDefault(partition, -1L) + 1);
            outcomesReadAgain += nextInFeed[partition] - next;
            nextInFeed[partition] = next;
        }
        bootId = clock.incrementAndGet();
        journal = new TestJournal(engine.journal(), dir, shardCount, bootId, () -> nanos);
        published.clear();
        log("boot with " + shardCount + " shards, queues " + shardQueue + "/" + journalQueue + ", rules v"
                + rules.version() + ", split " + split.size() + ", "
                + recovery.report().decisions() + " decisions recovered, "
                + recovery.report().snapshots() + " snapshots used, "
                + recovery.report().snapshotProblems());
    }

    private void admitOne() {
        if (active.size() >= MAX_ACTIVE || admitted >= requests) {
            return;
        }
        if (has(Fault.DUPLICATE_REQUEST) && !knownIds.isEmpty() && random.nextInt(8) == 0) {
            repeatOne();
            return;
        }
        DecisionRequest request = randomRequest("r" + admitted, random);
        admitted++;
        admit(request);
    }

    static DecisionRequest randomRequest(String id, Random random) {
        String user = "U" + random.nextInt(SimRules.USERS);
        String device = random.nextInt(5) == 0 ? "D-SHARED" : "D-" + user;
        String payee = "P" + random.nextInt(SimRules.PAYEES);
        boolean addPayee = random.nextInt(8) == 0;
        long paise = addPayee ? 0 : random.nextInt(4) == 0 ? 100 * random.nextInt(11) : random.nextInt(3_000_000);
        return new DecisionRequest(
                id,
                addPayee ? Checkpoint.ADD_PAYEE : Checkpoint.PAYMENT,
                user,
                device,
                payee,
                paise,
                random.nextInt(3) == 0 ? "WALLET" : "P2P",
                random.nextInt(10) == 0,
                random.nextInt(6) == 0);
    }

    private void admit(DecisionRequest request) {
        DecisionEngine.Admission admission = engine.admit(request);
        expect(!admission.isRepeat(), "TS-06", request.requestId() + " is new, but was treated as a repeat");
        evaluated++;
        active.add(new Active(request, admission, rules.version(), profiles.version()));
        known.put(request.requestId(), new Known(request, admission.answer(), clock.get()));
        knownIds.add(request.requestId());
        log("admit " + request.requestId() + " " + request.checkpoint() + " " + request.userId() + "->"
                + request.payeeId());
    }

    /** Sends an ID again: maybe while the first is still running, maybe after a restart. */
    private void repeatOne() {
        String id = knownIds.get(random.nextInt(knownIds.size()));
        Known first = known.get(id);
        long age = clock.get() - first.micros();
        if (Math.abs(age - TEN_MINUTES) < 1_000_000) {
            return; // too close to the edge to say which answer is right
        }
        if (age > TEN_MINUTES) {
            known.remove(id);
            knownIds.remove(id);
            admit(first.request());
            return;
        }
        DecisionEngine.Admission again = engine.admit(first.request());
        expect(again.isRepeat(), "TS-06", id + " was sent " + age + " µs ago, but was evaluated again");
        repeats++;
        log("repeat " + id);
        if (first.answer().isDone()) {
            expect(
                    first.answer().join().equals(again.answer().join()),
                    "TS-06",
                    "the repeat of " + id + " got " + again.answer().join() + " instead of "
                            + first.answer().join());
        } else {
            expect(first.answer() == again.answer(), "TS-06", "the repeat of " + id + " waits for something else");
        }
    }

    private boolean feedHasMore() {
        return underWay != null
                || nextInFeed[0] < feed.get(0).size()
                || nextInFeed[1] < feed.get(1).size();
    }

    /** What becomes of a payment is heard of soon, much later, or by a clock that runs ahead. */
    private void addOutcome(DecisionRequest request) {
        long late = switch (random.nextInt(8)) {
            case 0 -> random.nextLong(30 * 3_600_000_000L);
            case 1 -> -random.nextLong(60_000_000);
            default -> random.nextLong(600_000_000);
        };
        int partition = random.nextInt(feed.size());
        EventType type = OUTCOMES.get(random.nextInt(OUTCOMES.size()));
        List<PaymentOutcome> all = feed.get(partition);
        all.add(new PaymentOutcome(
                type,
                request.requestId(),
                request.userId(),
                random.nextInt(8) == 0 ? "" : request.deviceId(),
                request.payeeId(),
                request.amountPaise(),
                clock.get() - late,
                partition,
                all.size()));
    }

    /** Begins with the next outcome, or goes on with the one that is under way. */
    private void stepFeed() {
        if (underWay != null) {
            if (engine.outcomes().step()) {
                log("outcome " + underWay.partition() + "/" + underWay.offset() + " is counted");
                underWay = null;
            }
            return;
        }
        int partition = random.nextInt(feed.size());
        if (nextInFeed[partition] == feed.get(partition).size()) {
            return;
        }
        PaymentOutcome next = feed.get(partition).get(nextInFeed[partition]);
        if (next.type() == EventType.FRAUD_CONFIRMED && next.deviceId().startsWith("D-U")) {
            Blocklist.Entry entry = new Blocklist.Entry(
                    EntityType.DEVICE,
                    next.deviceId(),
                    clock.get(),
                    clock.get() + random.nextLong(TEN_MINUTES)); // or all requests would soon be blocked
            blocked.add(entry);
            engine.blocklist().put(entry);
        }
        if (engine.outcomes().begin(next)) {
            log("outcome " + next);
            nextInFeed[partition]++;
            outcomes++;
            underWay = next;
        }
    }

    private void moveOne() {
        if (!active.isEmpty()) {
            move(active.get(random.nextInt(active.size())), has(Fault.SLOW_SHARD) && random.nextInt(150) == 0);
        }
    }

    /** Moves a request by one step, if it can move. {@code timeUp}: its deadline passes now. */
    private void move(Active a, boolean timeUp) {
        PendingDecision p = a.pending;
        String id = a.request.requestId();
        switch (a.next) {
            case RESERVE -> {
                a.reserved = p.reserve();
                log("reserve " + id + " " + a.reserved);
                a.next = a.reserved ? Step.SEND : Step.DECIDE;
            }
            case SEND -> {
                boolean sent = p.sendNext();
                log("send " + id + " " + sent);
                a.next = !sent ? Step.DECIDE : p.allSent() ? Step.GATHER : Step.SEND;
            }
            case GATHER -> {
                if (p.repliesArrived() || timeUp) {
                    log("gather " + id + " " + p.gather(System.nanoTime()));
                    a.next = Step.DECIDE;
                }
            }
            case DECIDE -> {
                Decision decision = p.decide();
                a.answer.complete(decision);
                log("decide " + id + " " + decision);
                checkDecision(a, decision);
                if (a.request.checkpoint() == Checkpoint.PAYMENT && random.nextInt(3) == 0) {
                    addOutcome(a.request);
                }
                a.next = Step.RECORD;
            }
            case RECORD -> {
                if (p.repliesArrived()) {
                    p.record();
                    if (a.reserved) {
                        published.add(a.answer.join().decisionId());
                    }
                    log("record " + id);
                    active.remove(a);
                }
            }
        }
    }

    private void checkDecision(Active a, Decision d) {
        String id = a.request.requestId();
        decided.put(d.decisionId(), d);
        expect(
                d.ruleSetVersion() == a.ruleSetVersion && d.profileVersion() == a.profileVersion,
                "TS-05-A",
                id + " used other versions than were current when it arrived: " + d);
        expect(
                !d.reasons().contains(SimRules.MIXED_PROFILES),
                "TS-05-A",
                id + " read its two profiles from different versions");
        if (d.fallback() != Fallback.NONE) {
            fallbacks++;
            checkFallback(a.request, d);
        }
    }

    static void checkFallback(DecisionRequest request, Decision d) {
        boolean small = request.checkpoint() == Checkpoint.ADD_PAYEE || request.amountPaise() <= 200_000;
        expect(
                d.action() == (small ? DecisionAction.ALLOW : DecisionAction.REVIEW)
                        && d.reasons().equals(List.of(d.fallback().name())),
                "TS-01",
                request.requestId() + " got a wrong fallback: " + d);
    }

    private void stepShard(int shard) {
        if (shard == slowShard && step < slowUntil) {
            return;
        }
        if (engine.shards().shard(shard).step()) {
            log("shard " + shard + " answers");
        }
    }

    private void stepJournal() {
        if (step >= stalledUntil) {
            for (int i = random.nextInt(8); i >= 0; i--) {
                journal.step();
            }
        }
    }

    // ---- faults ----

    private void injectFault() throws IOException {
        if (faults.isEmpty()) {
            return;
        }
        List<Fault> possible = List.copyOf(EnumSet.copyOf(faults)); // in a fixed order
        Fault fault = possible.get(random.nextInt(possible.size()));
        switch (fault) {
            case SLOW_SHARD -> {
                slowShard = random.nextInt(shardCount);
                slowUntil = step + random.nextInt(500);
                log("shard " + slowShard + " is slow until step " + slowUntil);
            }
            case JOURNAL_STALL -> {
                stalledUntil = step + random.nextInt(500);
                log("journal stalls until step " + stalledUntil);
            }
            case DISK_TROUBLE -> {
                diskTrouble = !diskTrouble;
                boolean full = random.nextBoolean();
                journal.diskFull(diskTrouble && full);
                journal.syncFails(diskTrouble && !full);
                nanos += 1_000_000_000L; // let the writer's retry pause pass
                log("disk trouble: " + diskTrouble + ", full: " + full);
            }
            case RULE_PUBLISH -> {
                if (rules.version() < versions.size()) {
                    rules = versions.get((int) rules.version());
                    engine.publish(rules);
                    log("publish rules v" + rules.version());
                }
            }
            case PROFILE_RELOAD -> {
                profiles = SimRules.profiles(profiles.version() + 1);
                engine.publish(profiles);
                log("publish profiles v" + profiles.version());
            }
            case SHARD_DEATH -> {
                if (random.nextInt(4) == 0) {
                    killShard();
                }
            }
            case POWER_LOSS -> {
                if (random.nextInt(4) == 0) {
                    cutPower();
                }
            }
            case SHARD_COUNT_CHANGE -> {
                if (random.nextInt(4) == 0) {
                    quiet();
                    shutDown();
                    restart("restart");
                }
            }
            case FULL_QUEUE, TRUNCATION, DUPLICATE_REQUEST -> {} // part of other steps
        }
    }

    /** FM-SHD-1: the shard dies, waiting requests fall back, the journal is flushed, the process restarts. */
    private void killShard() throws IOException {
        doomedShard = random.nextInt(shardCount);
        log("shard " + doomedShard + " will die");
        for (int i = random.nextInt(60); i > 0; i--) {
            step++;
            admitOne();
            moveOne();
            stepShard(random.nextInt(shardCount));
        }
        quiet();
        shutDown();
        restart("restart after shard death");
    }

    private void cutPower() throws IOException {
        long durable = journal.durable();
        Map<Integer, Long> outcomesOnDisk = journal.outcomesOnDisk();
        journal.cutPower();
        crashes++;
        active.clear();
        boolean truncated = has(Fault.TRUNCATION) && random.nextInt(3) == 0;
        if (truncated) {
            TestJournal.truncateNewestFile(dir, random);
        }
        log("power loss" + (truncated ? ", and the newest file is cut" : ""));

        // TS-08-A: exactly the synced records are there. After a truncation, some of the last may be gone too.
        List<Long> kept = new ArrayList<>();
        long merges = readNew(kept);
        expect(
                kept.size() + merges <= durable && (truncated || kept.size() + merges == durable),
                "TS-08-A",
                durable + " records were durable, but the journal has " + kept.size() + " + " + merges);
        expect(
                kept.equals(published.subList(0, kept.size())),
                "TS-08-A",
                "the journal has other records than the first " + kept.size() + " handed over");
        lostRecords += published.size() - kept.size();
        restart("restart after power loss");
        if (!truncated) {
            outcomesOnDisk.forEach((partition, offset) -> expect(
                    nextInFeed[partition] > offset,
                    "TS-17d",
                    "outcome " + partition + "/" + offset + " was reported as safe, but is forgotten"));
        }
    }

    /** Adds the decisions that the journal got since the last boot, and returns how many other records it got. */
    private long readNew(List<Long> decisions) throws IOException {
        long[] others = new long[1];
        new JournalReader(dir).read(new JournalReader.Visitor() {
            @Override
            public void decision(JournaledDecision d) {
                if (!journaledBefore.contains(d.sequence())) {
                    decisions.add(d.sequence());
                }
            }

            @Override
            public void other(JournaledEvent event) {
                others[0] += journaledBefore.contains(event.sequence()) ? 0 : 1;
            }
        });
        return others[0];
    }

    private String journalState() {
        JournalQueue queue = engine.journal();
        return queue.unfinished() + " unfinished, " + queue.size() + " waiting, " + queue.freeSlots() + " of "
                + queue.capacity() + " free";
    }

    private boolean anyShardIsDead() {
        return IntStream.range(0, shardCount)
                .anyMatch(i -> engine.shards().shard(i).failure() != null);
    }

    /** Lets everything that is under way finish. */
    private void quiet() {
        slowUntil = 0;
        stalledUntil = 0;
        diskTrouble = false;
        journal.diskFull(false);
        journal.syncFails(false);
        nanos += 1_000_000_000L;
        while (!active.isEmpty() || underWay != null || historyUnderWay != null) {
            if (historyUnderWay != null && engine.histories().step()) {
                log("history of " + historyUnderWay + " is added");
                historyUnderWay = null;
                histories++;
            }
            if (underWay != null) {
                stepFeed();
            }
            for (Active a : List.copyOf(active)) {
                move(a, false);
            }
            for (int i = 0; i < shardCount; i++) {
                stepShard(i);
            }
            journal.step();
        }
        // A dead shard never takes its share, but every message that was sent must get an answer.
        for (int round = 0;
                engine.mergeSplitPayees()
                        && !(anyShardIsDead() && engine.journal().unfinished() == 0);
                round++) {
            expect(
                    round < 100_000,
                    "TS-17e",
                    "split payees never agree, with a dead shard: " + anyShardIsDead() + ", waiting for the journal: "
                            + journalState() + ", last errors: "
                            + IntStream.range(0, shardCount)
                                    .mapToObj(i -> engine.shards().shard(i).lastError())
                                    .toList());
            for (int i = 0; i < shardCount; i++) {
                stepShard(i);
            }
            journal.step();
        }
        for (int i = 0; engine.journal().unfinished() > 0; i++) {
            expect(i < 1_000_000, "TS-07", "the journal does not get empty");
            journal.step();
        }
        log("quiet");
    }

    private void shutDown() throws IOException {
        engine.close();
        journal.close();
        List<Long> kept = new ArrayList<>();
        long merged = readNew(kept);
        merges += merged;
        expect(
                kept.equals(published) && journal.durable() == published.size() + merged,
                "TS-08-A",
                published.size() + " decisions handed over, " + kept.size() + " and " + merged
                        + " merges in the journal, " + journal.durable() + " durable after a clean stop");
    }

    private void restart(String why) throws IOException {
        restarts++;
        check();
        if (has(Fault.SHARD_COUNT_CHANGE) && random.nextBoolean()) {
            shardCount = 1 + random.nextInt(8);
        }
        log(why);
        checkRecoveredCounters();
        // An answer that is not in the journal is forgotten: its request may be decided again.
        knownIds.removeIf(id -> {
            CompletableFuture<Decision> answer = known.get(id).answer();
            return !answer.isDone() || !journaledBefore.contains(answer.join().decisionId());
        });
        known.keySet().retainAll(new HashSet<>(knownIds));
        boot(recover());
    }

    // ---- checks on the journal ----

    private void check() throws IOException {
        lastCheck = ReplayCheck.run(dir, history);
        expect(
                lastCheck.decisionMismatches() == 0,
                "TS-04-A facts replay = live",
                lastCheck.details().toString());
        expect(
                lastCheck.counterMismatches() == 0,
                "TS-04-B recompute = live",
                lastCheck.details().toString());
        expect(
                lastCheck.gaps().stream().allMatch(g -> g.cause() != CounterReplay.GapCause.DAMAGE),
                "TS-04-B",
                "gaps that no crash explains: " + lastCheck.gaps());
        expect(crashes > 0 || lastCheck.gaps().isEmpty(), "TS-04-B", "gaps without a crash: " + lastCheck.gaps());
        expect(
                lastCheck.damage().stream().allMatch(d -> d.kind() == JournalReader.Damage.Kind.TORN_TAIL),
                "TS-08",
                "corruption: " + lastCheck.damage());

        journaledBefore.clear();
        Map<String, Long> lastEvaluation = new HashMap<>();
        new JournalReader(dir).read(new JournalReader.Visitor() {
            @Override
            public void decision(JournaledDecision d) {
                journaledBefore.add(d.sequence());
                String id = d.request().requestId();
                Long before = lastEvaluation.put(id, d.receiveMicros());
                expect(
                        before == null || d.receiveMicros() - before > TEN_MINUTES,
                        "TS-06",
                        id + " was evaluated twice within ten minutes");
                Decision live = decided.get(d.sequence());
                expect(
                        live.action() == d.action() && live.fallback() == d.fallback(),
                        "TS-08-A",
                        id + " got " + live + ", but the journal says " + d.action());
            }

            @Override
            public void other(JournaledEvent event) {
                journaledBefore.add(event.sequence());
            }
        });
    }

    /**
     * TS-08-B: reads every counter of a recovered engine and compares it with a plain count over the
     * journal's events. That count shares no code with the counters, only the rule which buckets are in a
     * window. It covers the counters that all rule sets keep.
     */
    private void checkRecoveredCounters() throws IOException {
        List<JournaledEvent> events = new ArrayList<>();
        new JournalReader(dir).read(new JournalReader.Visitor() {
            @Override
            public void decision(JournaledDecision d) {
                events.add(d);
            }

            @Override
            public void other(JournaledEvent event) {
                events.add(event);
            }
        });
        CounterReplay replay = new CounterReplay(history, CounterReplay.Listener.NONE);
        new JournalReader(dir).readLastDay(new JournalReader.Visitor() {
            @Override
            public void segment(String file, long bootId, int shards) {
                replay.segment(file, bootId, shards);
            }

            @Override
            public void decision(JournaledDecision d) {
                replay.decision(d);
            }

            @Override
            public void other(JournaledEvent event) {
                replay.other(event);
            }
        });
        replay.finish();
        if (events.isEmpty()) {
            return;
        }
        checkCounters(replay.shards(), events);
        checkCounters(recover().counters(), events);
        checkOutcomes(events);
    }

    /** TS-17d: the journal has every outcome of the feed exactly once, without a hole, and knows it. */
    private void checkOutcomes(List<JournaledEvent> events) throws IOException {
        List<List<Long>> offsets = List.of(new ArrayList<>(), new ArrayList<>());
        for (JournaledEvent event : events) {
            if (event instanceof JournaledOutcome o) {
                offsets.get(o.outcome().partition()).add(o.outcome().offset());
            }
        }
        Map<Integer, Long> positions = recover().outcomesRead();
        for (int partition = 0; partition < offsets.size(); partition++) {
            List<Long> its = offsets.get(partition);
            expect(
                    its.equals(LongStream.range(0, its.size()).boxed().toList()),
                    "TS-17d",
                    "the journal has these outcomes of partition " + partition + ": " + its);
            expect(
                    positions.getOrDefault(partition, -1L) == its.size() - 1,
                    "TS-17d",
                    "the journal has " + its.size() + " outcomes of partition " + partition + ", but recovery says "
                            + positions);
        }
    }

    private void checkCounters(ShardGroup recovered, List<JournaledEvent> events) {
        ShardGroup shards = new ShardGroup(shardCount, new CounterLayout(List.of()), QueueType.DEFAULT, 2);
        shards.takeOver(recovered);
        long now = clock.get();
        CounterLayout layout = new CounterLayout(SimRules.alwaysKept());
        ShardRequest probe = new ShardRequest(0, layout);
        Set<ShardTouch.Key> keys = new LinkedHashSet<>();
        events.forEach(e -> e.shardTouches().forEach(t -> keys.addAll(t.keys())));
        keys.add(new ShardTouch.Key(EntityType.USER, KeyHashing.user("NEVER-SEEN")));
        for (ShardTouch.Key key : keys) {
            List<CounterSpec> specs = layout.specsFor(key.entity());
            probe.event(now, Checkpoint.PAYMENT, 0, NOBODY).addKey(key.entity(), key.keyHash());
            shards.shard(shards.shardOf(key.keyHash())).replay(probe, 1);
            for (int i = 0; i < specs.size(); i++) {
                long expected = count(specs.get(i), key, now, events);
                expect(
                        probe.value(0, i) == expected,
                        "TS-08-B",
                        specs.get(i) + " of " + key + " is " + probe.value(0, i)
                                + " after recovery, but the journal has " + expected);
            }
        }
    }

    private static long count(CounterSpec spec, ShardTouch.Key key, long now, List<JournaledEvent> events) {
        long count = 0;
        long sum = 0;
        Set<String> payers = new HashSet<>();
        long oldest = spec.window().bucketOf(now) - Window.BUCKETS + 1;
        for (JournaledEvent event : events) {
            if (event.shardTouches().stream()
                    .noneMatch(t ->
                            t.shardSeq() != ShardTouch.UNKNOWN_SEQ && t.keys().contains(key))) {
                continue;
            }
            switch (event) {
                case JournaledDecision d -> {
                    if (d.request().checkpoint().eventType() == spec.event()
                            && spec.window().bucketOf(d.receiveMicros()) >= oldest) {
                        count++;
                        sum += d.request().amountPaise();
                        if (!d.payeeIsSplit()) {
                            payers.add(d.request().userId());
                        }
                    }
                }
                case JournaledMerge m -> {
                    if (m.type() == spec.event() && spec.window().bucketOf(m.eventMicros()) >= oldest) {
                        count += m.count();
                        sum += m.amountPaise();
                    }
                }
                case JournaledOutcome o -> {
                    if (o.outcome().type() == spec.event()
                            && spec.window().bucketOf(o.outcome().eventMicros()) >= oldest) {
                        count++;
                        sum += o.outcome().amountPaise();
                    }
                }
                case JournaledBackfill b ->
                    expect(!b.missed().counter().equals(spec), "TS-17f", "was always kept, but is backfilled: " + b);
            }
        }
        return spec.kind() == CounterKind.COUNT ? count : spec.kind() == CounterKind.SUM ? sum : payers.size();
    }

    private static void expect(boolean ok, String invariant, String detail) {
        if (!ok) {
            throw new AssertionError(invariant + ": " + detail);
        }
    }
}
