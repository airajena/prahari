package io.github.airajena.prahari.sim;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.backtest.Backtest;
import io.github.airajena.prahari.core.backtest.BacktestResult;
import io.github.airajena.prahari.core.backtest.DetectionReport;
import io.github.airajena.prahari.core.backtest.Labels;
import io.github.airajena.prahari.core.journal.JournalReader;
import io.github.airajena.prahari.core.profile.Blocklist;
import io.github.airajena.prahari.core.profile.ProfileSet;
import io.github.airajena.prahari.core.replay.RuleSetHistory;
import io.github.airajena.prahari.core.rule.CompileResult;
import io.github.airajena.prahari.core.rule.RuleAction;
import io.github.airajena.prahari.core.rule.RuleCompiler;
import io.github.airajena.prahari.core.rule.RuleDefinition;
import io.github.airajena.prahari.core.rule.RuleMode;
import io.github.airajena.prahari.core.rule.RuleSetException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Tests rules on the journal of a run that had the engine in this process, and prints the detection report
 * (10 §11). A running Prahari does the same for its own journal: see its back-test API (05 §3.7).
 */
final class RunBacktest {

    private static final long MAX_BYTES = 1L << 30;

    private RunBacktest() {}

    /**
     * @param run the run's {@code --out} folder
     * @param labels its label file
     * @param rules what to test
     */
    static String report(Path run, Path labels, List<RuleDefinition> rules) throws IOException {
        Path journal = run.resolve("journal");
        List<Instant> hours = new JournalReader(journal).hours();
        if (hours.isEmpty()) {
            throw new IOException(journal + " has no journal. Runs with --target leave it with Prahari");
        }
        Instant from = hours.getFirst();
        Instant to = hours.getLast().plus(Duration.ofHours(1));
        ProfileSet profiles = OutputFiles.readProfiles(run.resolve("profiles"), SimulatorRun.PROFILE_VERSION);
        try {
            BacktestResult result = Backtest.run(
                    new Backtest.Request(
                            journal,
                            from,
                            to,
                            Backtest.candidates(rules),
                            false,
                            RuleSetHistory.of(StandardRules.compile(SimulatorRun.RULE_SET_VERSION)),
                            version -> version == profiles.version() ? profiles : null,
                            new Blocklist(), // the simulator has no confirmed frauds of its own
                            Labels.read(labels, MAX_BYTES),
                            MAX_BYTES),
                    (records, percent) -> {});
            return DetectionReport.markdown(
                    from, to, rules.stream().map(RuleDefinition::id).toList(), result);
        } catch (RuleSetException e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        }
    }

    /**
     * Reads one rule per line: {@code <ID> <checkpoint> <action> <condition>}. Lines that start with # are
     * comments.
     */
    static List<RuleDefinition> readRules(Path file) throws IOException {
        List<RuleDefinition> rules = new ArrayList<>();
        int number = 0;
        for (String line : Files.readAllLines(file)) {
            number++;
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] parts = line.strip().split("\\s+", 4);
            RuleDefinition rule;
            try {
                rule = new RuleDefinition(
                        parts[0],
                        Checkpoint.valueOf(parts[1]),
                        parts[3],
                        RuleAction.valueOf(parts[2]),
                        RuleMode.DRAFT,
                        "A candidate from " + file.getFileName());
            } catch (IllegalArgumentException | ArrayIndexOutOfBoundsException e) {
                throw new IllegalArgumentException(
                        file + " line " + number
                                + " must be: <ID> PAYMENT|ADD_PAYEE CHALLENGE|REVIEW|BLOCK <condition>",
                        e);
            }
            CompileResult compiled = new RuleCompiler().compile(rule);
            if (!compiled.isSuccess()) {
                throw new IllegalArgumentException(file + " line " + number + ":\n" + compiled.format());
            }
            rules.add(rule);
        }
        if (rules.isEmpty() || rules.size() > Backtest.MAX_RULES) {
            throw new IllegalArgumentException(file + " must have 1 to " + Backtest.MAX_RULES + " rules");
        }
        return rules;
    }
}
