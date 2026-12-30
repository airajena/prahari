package io.github.airajena.prahari.core.backtest;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.backtest.BacktestResult.CounterSource;
import io.github.airajena.prahari.core.backtest.BacktestResult.Mode;
import io.github.airajena.prahari.core.backtest.BacktestResult.Outcome;
import io.github.airajena.prahari.core.backtest.BacktestResult.ScenarioCount;
import io.github.airajena.prahari.core.backtest.BacktestResult.Warning;
import io.github.airajena.prahari.core.counter.CounterSpec;
import io.github.airajena.prahari.core.decision.ActiveRules;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.github.airajena.prahari.core.decision.Fallback;
import io.github.airajena.prahari.core.journal.JournalReader;
import io.github.airajena.prahari.core.journal.JournaledDecision;
import io.github.airajena.prahari.core.journal.JournaledEvent;
import io.github.airajena.prahari.core.journal.JournaledFact;
import io.github.airajena.prahari.core.profile.Blocklist;
import io.github.airajena.prahari.core.profile.ProfileSet;
import io.github.airajena.prahari.core.replay.NeverLiveCounters;
import io.github.airajena.prahari.core.replay.RuleSetHistory;
import io.github.airajena.prahari.core.rule.CompiledRule;
import io.github.airajena.prahari.core.rule.Facts;
import io.github.airajena.prahari.core.rule.FeatureField;
import io.github.airajena.prahari.core.rule.FeatureTable;
import io.github.airajena.prahari.core.rule.RuleDefinition;
import io.github.airajena.prahari.core.rule.RuleMode;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.core.rule.RuleSetConfig;
import io.github.airajena.prahari.core.rule.RuleSetException;
import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongFunction;

/**
 * Answers "what would these rules have done?" for recorded traffic (design doc §8, FR-42).
 *
 * <p>For every decision in the range it needs the facts of that moment. They come from, in this order:
 *
 * <ol>
 *   <li>the journal record, which holds every counter and profile value that a rule read at the time;
 *   <li>for a profile field no rule read, the profile version the decision was made with, and for the
 *       blocklist, the entries of that moment;
 *   <li>for a counter that was not recorded in the whole range, {@link NeverLiveCounters}. No live
 *       decision ever saw these values, and the result says so.
 * </ol>
 *
 * <p>The first pass over the range finds out which counters are missing. If none are, it is also the last.
 * Otherwise a second one starts early enough to warm them up.
 *
 * <p>Runs on the calling thread, only reads files, and never touches a live shard.
 */
public final class Backtest {

    public static final int MAX_RULES = 50;
    public static final int MAX_SAMPLES = 20;

    private static final int RECORDS_PER_STEP = 1_024;
    private static final int NOT_RECORDED = -1;

    /**
     * What to test.
     *
     * @param from start of the range, inclusive
     * @param to its end, exclusive
     * @param candidates from {@link #candidates}
     * @param onlyRecordedFacts fail rather than rebuild a counter
     * @param published every rule set the journal may refer to
     * @param profiles finds a profile version, or gives {@code null} if it is gone. Called once per version
     * @param blocklist with the entries that were removed since
     * @param labels the truth about the requests, or {@code null}
     * @param maxBytes most memory that counters and labels may take (FM-BT-2)
     */
    public record Request(
            Path journal,
            Instant from,
            Instant to,
            RuleSet candidates,
            boolean onlyRecordedFacts,
            RuleSetHistory published,
            LongFunction<ProfileSet> profiles,
            Blocklist blocklist,
            Labels labels,
            long maxBytes) {}

    /** Hears how far the work is, about every 1,000 records. May sleep to slow it down, or throw to stop it. */
    @FunctionalInterface
    public interface Progress {
        void at(long recordsRead, int percent);
    }

    /** What rules of one rule set recorded at each checkpoint. */
    private record Recorded(int facts, int[] positions) {}

    private final Request request;
    private final Progress progress;
    private final ActiveRules candidates;
    private final long fromMicros;
    private final long toMicros;

    private final Set<Warning> warnings = new LinkedHashSet<>();
    private final Map<Long, Map<Checkpoint, Recorded>> recordedBy = new HashMap<>();
    private final Map<Long, ProfileSet> profiles = new HashMap<>();
    private long recordsRead;

    private Backtest(Request request, Progress progress) {
        this.request = request;
        this.progress = progress;
        this.candidates = new ActiveRules(request.candidates());
        this.fromMicros = ChronoUnit.MICROS.between(Instant.EPOCH, request.from());
        this.toMicros = ChronoUnit.MICROS.between(Instant.EPOCH, request.to());
    }

    /**
     * Compiles rules so that they can be tested together. The same rule may be in the list several times,
     * for example in two versions, so their IDs are replaced by their positions. A rule keeps its segment.
     * Its rollout percentage plays no part: the question is what it does once it is live for everyone.
     *
     * @throws RuleSetException if one does not compile, or together they need too many counters
     */
    public static RuleSet candidates(List<RuleDefinition> rules) throws RuleSetException {
        if (rules.isEmpty() || rules.size() > MAX_RULES) {
            throw new IllegalArgumentException("a back-test takes 1 to " + MAX_RULES + " rules");
        }
        List<RuleDefinition> renamed = new ArrayList<>();
        for (RuleDefinition rule : rules) {
            renamed.add(new RuleDefinition(
                    "RULE_%02d".formatted(renamed.size()),
                    rule.checkpoint(),
                    rule.condition(),
                    rule.action(),
                    RuleMode.LIVE,
                    "A candidate of a back-test.",
                    rule.rollout()));
        }
        return RuleSet.compile(0, RuleSetConfig.DEFAULTS, renamed);
    }

    /**
     * @throws BacktestException if it cannot be done
     * @throws IOException if the journal cannot be read
     */
    public static BacktestResult run(Request request, Progress progress) throws IOException {
        return new Backtest(request, progress).run();
    }

    private BacktestResult run() throws IOException {
        Pass first = new Pass(Map.of(), 0, 50);
        first.read(fromMicros);
        Map<Checkpoint, Set<CounterSpec>> missing = first.missing;
        Pass last = first;
        if (!missing.isEmpty()) {
            if (request.onlyRecordedFacts()) {
                throw new BacktestException("The journal does not have every fact these rules need. Not recorded in the"
                        + " whole range: " + missing + ". Use AUTO to rebuild them.");
            }
            long warmUp = missing.values().stream()
                    .flatMap(Collection::stream)
                    .mapToLong(counter -> counter.window().lengthMicros())
                    .max()
                    .orElseThrow();
            last = new Pass(missing, 50, 50);
            last.read(fromMicros - warmUp);
            checkWarmUp(fromMicros - warmUp);
        }
        checkFiles();
        return last.result();
    }

    private void checkWarmUp(long neededFrom) throws IOException {
        List<Instant> hours = new JournalReader(request.journal()).hours();
        Instant needed = at(neededFrom);
        if (!hours.isEmpty() && hours.getFirst().isAfter(needed)) {
            warn(
                    "COUNTERS_NOT_WARM",
                    "The journal starts at " + hours.getFirst() + ", but rebuilding the counters needs events from "
                            + needed + ". Counters start at 0 there, so rules may match too rarely at first.");
        }
    }

    /** A file someone deleted looks the same as an hour without requests, so this can only point at it (FM-JRN-6). */
    private void checkFiles() throws IOException {
        List<Instant> hours = new JournalReader(request.journal()).hours();
        List<Instant> without = new ArrayList<>();
        for (Instant hour = request.from().truncatedTo(ChronoUnit.HOURS);
                hour.isBefore(request.to());
                hour = hour.plus(Duration.ofHours(1))) {
            if (!hours.contains(hour)) {
                without.add(hour);
            }
        }
        if (!without.isEmpty()) {
            warn(
                    "NO_JOURNAL_FILE",
                    "There is no journal file for " + without.size() + " hour(s) of the range, the first one from "
                            + without.getFirst() + ". Either no request came then, or the file is gone.");
        }
    }

    private void warn(String code, String message) {
        warnings.add(new Warning(code, message));
    }

    private static Instant at(long micros) {
        return Instant.EPOCH.plus(micros, ChronoUnit.MICROS);
    }

    /** Where this rule set's records have the facts that the candidates read, in {@code readAt} order. */
    private Recorded recorded(JournaledDecision decision) {
        return recordedBy
                .computeIfAbsent(decision.ruleSetVersion(), this::recordedBy)
                .get(decision.request().checkpoint());
    }

    private Map<Checkpoint, Recorded> recordedBy(long version) {
        ActiveRules live = request.published().exactly(version);
        if (live == null) {
            warn(
                    "UNKNOWN_RULE_SET",
                    "Rule set " + version + " is not known any more, so nothing its decisions recorded can be used.");
        }
        Map<Checkpoint, Recorded> all = new EnumMap<>(Checkpoint.class);
        for (Checkpoint checkpoint : Checkpoint.values()) {
            List<Object> has = live == null
                    ? List.of()
                    : live.ruleSet().features().readAt(checkpoint).stream()
                            .map(Backtest::feature)
                            .toList();
            int[] positions = candidates.ruleSet().features().readAt(checkpoint).stream()
                    .mapToInt(entry -> has.indexOf(feature(entry)))
                    .toArray();
            all.put(checkpoint, new Recorded(has.size(), positions));
        }
        return all;
    }

    /** What a fact is, whatever its number in one rule set. */
    private static Object feature(FeatureTable.Entry entry) {
        return switch (entry) {
            case FeatureTable.Entry.Counter counter -> counter.spec();
            case FeatureTable.Entry.Stored stored -> stored.field();
        };
    }

    private ProfileSet profiles(long version) {
        return profiles.computeIfAbsent(version, _ -> {
            ProfileSet found = request.profiles().apply(version);
            if (found == null) {
                warn(
                        "PROFILES_GONE",
                        "Profile version " + version + " is not available any more. For fields that no live rule read,"
                                + " its users and payees count as having no profile.");
                return ProfileSet.EMPTY;
            }
            return found;
        });
    }

    /** Requests of one checkpoint, or of all, by scenario. */
    private static final class Traffic {
        private long evaluated;
        private final long[] byScenario;
        private final BitSet incidents = new BitSet();

        Traffic(int scenarios) {
            this.byScenario = new long[scenarios];
        }

        void add(long label) {
            evaluated++;
            if (label >= 0) {
                byScenario[Labels.scenario(label)]++;
                if (Labels.incident(label) >= 0) {
                    incidents.set(Labels.incident(label));
                }
            }
        }
    }

    /** What one rule matched. */
    private static final class Matches {
        private final Traffic traffic;
        private final List<String> samples = new ArrayList<>();
        private long amountPaise;
        private long errors;

        Matches(int scenarios) {
            this.traffic = new Traffic(scenarios);
        }

        void add(DecisionRequest request, long label) {
            traffic.add(label);
            amountPaise += request.amountPaise();
            if (samples.size() < MAX_SAMPLES) {
                samples.add(request.requestId());
            }
        }
    }

    /** One read of the journal. */
    private final class Pass implements JournalReader.Visitor {

        private final Map<Checkpoint, Set<CounterSpec>> rebuilt;
        private final Map<Checkpoint, Set<CounterSpec>> missing = new EnumMap<>(Checkpoint.class);
        private final NeverLiveCounters counters;
        private final int percentBefore;
        private final int percentShare;
        private long readFrom;

        private final Labels labels = request.labels();
        private final int scenarios = labels == null ? 0 : labels.scenarios().size();
        private final Facts facts = candidates.ruleSet().newFacts();
        private final Map<Checkpoint, Traffic> trafficAt = new EnumMap<>(Checkpoint.class);
        private final Traffic allTraffic = new Traffic(scenarios);
        private final List<Matches> matches = new ArrayList<>();
        private final Matches together = new Matches(scenarios);
        private long requests;
        private long fallbacks;
        private long damaged;

        /** @param rebuilt the counters to build from events, per checkpoint at which they are read */
        Pass(Map<Checkpoint, Set<CounterSpec>> rebuilt, int percentBefore, int percentShare) {
            this.rebuilt = rebuilt;
            this.percentBefore = percentBefore;
            this.percentShare = percentShare;
            Set<CounterSpec> all = new LinkedHashSet<>();
            rebuilt.values().forEach(all::addAll);
            this.counters = new NeverLiveCounters(List.copyOf(all), this::decided);
            for (Checkpoint checkpoint : Checkpoint.values()) {
                trafficAt.put(checkpoint, new Traffic(scenarios));
            }
            for (int i = 0; i < candidates.ruleSet().ruleIds().size(); i++) {
                matches.add(new Matches(scenarios));
            }
        }

        void read(long startMicros) throws IOException {
            readFrom = startMicros;
            try {
                new JournalReader(request.journal())
                        .readRange(startMicros, toMicros + NeverLiveCounters.HORIZON_MICROS, this);
            } catch (NoSuchFileException e) {
                throw new BacktestException("The journal file "
                        + Path.of(e.getFile()).getFileName() + " was deleted while the back-test was reading.");
            }
            counters.finish();
            progress.at(recordsRead, percentBefore + percentShare);
        }

        @Override
        public void damage(JournalReader.Damage damage) {
            if (damage.kind() == JournalReader.Damage.Kind.CORRUPTION) {
                damaged++;
            }
        }

        @Override
        public void other(JournaledEvent event) {
            counters.other(event);
        }

        @Override
        public void decision(JournaledDecision decision) {
            if (++recordsRead % RECORDS_PER_STEP == 0) {
                long bytes = counters.memoryBytes() + (labels == null ? 0 : labels.memoryBytes());
                if (bytes > request.maxBytes()) {
                    throw new BacktestException("This back-test needs more than the " + (request.maxBytes() >> 20)
                            + " MB of memory it may use. Choose a shorter range or fewer rules.");
                }
                double share = (double) (decision.receiveMicros() - readFrom) / (toMicros - readFrom);
                progress.at(recordsRead, percentBefore + (int) (percentShare * Math.clamp(share, 0, 1)));
            }
            counters.decision(decision);
        }

        /** One decision, exactly once and in global order, with the rebuilt counters as they were before it. */
        private void decided(JournaledDecision decision, NeverLiveCounters counters) {
            if (decision.receiveMicros() < fromMicros || decision.receiveMicros() >= toMicros) {
                return;
            }
            requests++;
            if (decision.fallback() != Fallback.NONE) {
                fallbacks++;
                return;
            }
            DecisionRequest asked = decision.request();
            if (!gatherFacts(decision)) {
                return;
            }
            long label = labels == null ? -1 : labels.of(asked.requestId());
            trafficAt.get(asked.checkpoint()).add(label);
            allTraffic.add(label);
            boolean any = false;
            for (CompiledRule rule : candidates.plan(asked.checkpoint()).rules()) {
                Matches its = matches.get(candidates.ruleSet().positionOf(rule.id()));
                switch (rule.evaluate(facts)) {
                    case NO_MATCH -> {}
                    case ERROR -> its.errors++;
                    case MATCH -> {
                        its.add(asked, label);
                        any = true;
                    }
                }
            }
            if (any) {
                together.add(asked, label);
            }
        }

        /** Returns {@code false} if a counter is missing. Then this pass only looks for more of them. */
        private boolean gatherFacts(JournaledDecision decision) {
            Checkpoint checkpoint = decision.request().checkpoint();
            Recorded recorded = recorded(decision);
            if (recorded.facts() != decision.facts().size()
                    && request.published().exactly(decision.ruleSetVersion()) != null) {
                throw new BacktestException("Decision " + decision.sequence() + " does not fit rule set "
                        + decision.ruleSetVersion() + ": it has "
                        + decision.facts().size() + " facts, not "
                        + recorded.facts() + ".");
            }
            facts.clear();
            candidates.setRequestFacts(decision.request(), facts);
            List<FeatureTable.Entry> wanted = candidates.ruleSet().features().readAt(checkpoint);
            for (int i = 0; i < wanted.size(); i++) {
                int position = recorded.positions()[i];
                JournaledFact fact =
                        position == NOT_RECORDED ? null : decision.facts().get(position);
                switch (wanted.get(i)) {
                    case FeatureTable.Entry.Counter counter -> {
                        CounterSpec spec = counter.spec();
                        if (rebuilt.getOrDefault(checkpoint, Set.of()).contains(spec)) {
                            set(counter, counters.value(spec), counters.saturated(spec));
                        } else if (fact != null) {
                            set(counter, fact.value(), fact.saturated());
                        } else {
                            missing.computeIfAbsent(checkpoint, _ -> new LinkedHashSet<>())
                                    .add(spec);
                        }
                    }
                    case FeatureTable.Entry.Stored stored -> {
                        if (fact != null) {
                            facts.setLong(stored.slot(), fact.value());
                        } else if (stored.field().source() == FeatureField.Source.BLOCKLIST) {
                            ActiveRules.setBlocklistFact(
                                    stored.field(),
                                    stored.slot(),
                                    decision.request(),
                                    decision.receiveMicros(),
                                    request.blocklist(),
                                    facts);
                        } else {
                            ProfileSet then = profiles(decision.profileVersion());
                            ActiveRules.setProfileFact(
                                    stored.field(),
                                    stored.slot(),
                                    then.users().get(decision.request().userId()),
                                    then.payees().get(decision.request().payeeId()),
                                    facts);
                        }
                    }
                }
            }
            return missing.isEmpty();
        }

        private void set(FeatureTable.Entry.Counter counter, long value, boolean saturated) {
            facts.setLong(counter.slot(), value);
            if (counter.saturatedSlot() >= 0) {
                facts.setBool(counter.saturatedSlot(), saturated);
            }
        }

        BacktestResult result() {
            if (requests == 0) {
                warn("NO_REQUESTS", "The journal has no requests in this range.");
            }
            if (fallbacks > 0) {
                warn(
                        "FALLBACKS_LEFT_OUT",
                        fallbacks + " requests got a fallback answer. No rule saw them and no facts were recorded, so"
                                + " they are in none of the numbers per rule.");
            }
            if (damaged > 0) {
                warn(
                        "JOURNAL_DAMAGED",
                        "The journal is damaged in " + damaged + " place(s). The decisions there are missing.");
            }
            long labelledRequests = 0;
            for (long count : allTraffic.byScenario) {
                labelledRequests += count;
            }
            boolean labelled = labelledRequests > 0;
            if (labels != null && labelledRequests < allTraffic.evaluated) {
                double share = 100.0 * (allTraffic.evaluated - labelledRequests) / allTraffic.evaluated;
                warn(
                        "UNLABELLED_REQUESTS",
                        labelled
                                ? "%.1f%% of the requests are not in the labels file. They count as neither fraud nor honest."
                                        .formatted(share)
                                : "No request of this range is in the labels file, so there are no fraud numbers.");
            }
            List<Outcome> rules = new ArrayList<>();
            for (int i = 0; i < matches.size(); i++) {
                CompiledRule rule = rule(i);
                Checkpoint checkpoint = rule.definition().checkpoint();
                List<CounterSource> sources = rule.plan().counters().stream()
                        .map(counter -> new CounterSource(
                                counter,
                                !rebuilt.getOrDefault(checkpoint, Set.of()).contains(counter)))
                        .toList();
                rules.add(outcome(trafficAt.get(checkpoint), matches.get(i), labelled, sources));
            }
            return new BacktestResult(
                    rebuilt.isEmpty() ? Mode.FACTS : Mode.RECOMPUTE,
                    requests,
                    fallbacks,
                    labelled,
                    rules,
                    outcome(allTraffic, together, labelled, List.of()),
                    List.copyOf(warnings));
        }

        private CompiledRule rule(int position) {
            String id = candidates.ruleSet().ruleIds().get(position);
            for (Checkpoint checkpoint : Checkpoint.values()) {
                for (CompiledRule rule : candidates.ruleSet().rules(checkpoint)) {
                    if (rule.id().equals(id)) {
                        return rule;
                    }
                }
            }
            throw new IllegalStateException(id + " is at no checkpoint");
        }

        private Outcome outcome(Traffic traffic, Matches matched, boolean labelled, List<CounterSource> sources) {
            List<ScenarioCount> counts = new ArrayList<>();
            for (int s = 0; labelled && s < scenarios; s++) {
                if (traffic.byScenario[s] > 0) {
                    counts.add(new ScenarioCount(
                            labels.scenarios().get(s).name(),
                            labels.scenarios().get(s).fraud(),
                            traffic.byScenario[s],
                            matched.traffic.byScenario[s],
                            incidents(traffic, s),
                            incidents(matched.traffic, s)));
                }
            }
            return new Outcome(
                    traffic.evaluated,
                    matched.traffic.evaluated,
                    matched.errors,
                    matched.amountPaise,
                    List.copyOf(counts),
                    sources,
                    List.copyOf(matched.samples));
        }

        private long incidents(Traffic traffic, int scenario) {
            return traffic.incidents.stream()
                    .filter(incident -> labels.scenarioOfIncident(incident) == scenario)
                    .count();
        }
    }
}
