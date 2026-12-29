package io.github.airajena.prahari.core.backtest;

import io.github.airajena.prahari.core.backtest.BacktestResult.Mode;
import io.github.airajena.prahari.core.backtest.BacktestResult.Outcome;
import io.github.airajena.prahari.core.backtest.BacktestResult.ScenarioCount;
import io.github.airajena.prahari.core.replay.NeverLiveCounters;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Collectors;

/** Prints a back-test as Markdown tables: which rule catches what, and whom it bothers (10 §11). */
public final class DetectionReport {

    private DetectionReport() {}

    /** @param rules a name for each candidate, in the order of the back-test */
    public static String markdown(Instant from, Instant to, List<String> rules, BacktestResult result) {
        StringBuilder out = new StringBuilder();
        out.append("# Detection report\n\n");
        line(out, "Requests from %s until %s: %,d. Replay mode: %s.", from, to, result.requests(), result.mode());
        if (result.labelled()) {
            line(
                    out,
                    "Fraud and honest are the labels of the simulator, so every percentage here is **on simulated"
                            + " traffic** and says nothing about real fraud.");
        }
        out.append('\n');
        if (result.labelled()) {
            detection(out, rules, result);
        } else {
            matches(out, rules, result);
        }
        notes(out, rules, result);
        return out.toString();
    }

    private static void detection(StringBuilder out, List<String> rules, BacktestResult result) {
        line(
                out,
                "| Rule | Requests matched | Fraud caught | Mostly from | Incidents of it caught | Honest affected"
                        + " | Mostly from |");
        line(out, "|---|---|---|---|---|---|---|");
        for (int i = 0; i < rules.size(); i++) {
            detection(out, "`" + rules.get(i) + "`", result.rules().get(i));
        }
        detection(out, "**All rules together**", result.together());
        out.append('\n');
        line(
                out,
                "Percentages of a rule are of the requests at its checkpoint. The last row counts each request once,"
                        + " even if several rules matched it.");
        out.append('\n');
        line(out, "| Scenario | Requests | Matched by any rule | Incidents | Caught |");
        line(out, "|---|---|---|---|---|");
        for (ScenarioCount s : result.together().scenarios()) {
            line(
                    out,
                    "| %s%s | %,d | %s | %s | %s |",
                    s.scenario(),
                    s.fraud() ? "" : " (honest)",
                    s.requests(),
                    share(s.matched(), s.requests()),
                    s.fraud() ? "%,d".formatted(s.incidents()) : "",
                    s.fraud() ? share(s.incidentsCaught(), s.incidents()) : "");
        }
        out.append('\n');
    }

    private static void detection(StringBuilder out, String name, Outcome rule) {
        line(
                out,
                "| %s | %,d | %s | %s | %s | %s | %s |",
                name,
                rule.matched(),
                share(rule.matched(true), rule.total(true)),
                biggest(rule, true).map(DetectionReport::matched).orElse(""),
                biggest(rule, true)
                        .map(s -> share(s.incidentsCaught(), s.incidents()))
                        .orElse(""),
                share(rule.matched(false), rule.total(false)),
                biggest(rule, false).map(DetectionReport::matched).orElse(""));
    }

    /** The scenario with the most matches. */
    private static Optional<ScenarioCount> biggest(Outcome rule, boolean fraud) {
        return rule.scenarios().stream()
                .filter(s -> s.fraud() == fraud && s.matched() > 0)
                .max(Comparator.comparingLong(ScenarioCount::matched));
    }

    private static String matched(ScenarioCount s) {
        return s.scenario() + " " + share(s.matched(), s.requests());
    }

    private static void matches(StringBuilder out, List<String> rules, BacktestResult result) {
        line(out, "| Rule | Requests at its checkpoint | Matched | Amount in ₹ |");
        line(out, "|---|---|---|---|");
        for (int i = 0; i < rules.size(); i++) {
            matches(out, "`" + rules.get(i) + "`", result.rules().get(i));
        }
        matches(out, "**All rules together**", result.together());
        out.append('\n');
    }

    private static void matches(StringBuilder out, String name, Outcome rule) {
        line(
                out,
                "| %s | %,d | %s | %,d |",
                name,
                rule.evaluated(),
                share(rule.matched(), rule.evaluated()),
                rule.matchedAmountPaise() / 100);
    }

    private static void notes(StringBuilder out, List<String> rules, BacktestResult result) {
        for (BacktestResult.Warning warning : result.warnings()) {
            line(out, "- **%s**: %s", warning.code(), warning.message());
        }
        for (int i = 0; i < rules.size(); i++) {
            Outcome rule = result.rules().get(i);
            if (rule.errors() > 0) {
                line(
                        out,
                        "- `%s` failed on %,d requests, for example by dividing by zero.",
                        rules.get(i),
                        rule.errors());
            }
            String rebuilt = rule.counters().stream()
                    .filter(counter -> !counter.live())
                    .map(counter -> "`" + counter.counter().ruleText() + "`")
                    .collect(Collectors.joining(", "));
            if (result.mode() == Mode.RECOMPUTE && !rebuilt.isEmpty()) {
                line(out, "- `%s` used counters that were %s: %s.", rules.get(i), NeverLiveCounters.LABEL, rebuilt);
            }
        }
    }

    private static String share(long part, long whole) {
        return whole == 0 ? "none" : String.format(Locale.ROOT, "%,d (%.2f%%)", part, 100.0 * part / whole);
    }

    private static void line(StringBuilder out, String format, Object... values) {
        out.append(String.format(Locale.ROOT, format, values)).append('\n');
    }
}
