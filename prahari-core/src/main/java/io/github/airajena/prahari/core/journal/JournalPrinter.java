package io.github.airajena.prahari.core.journal;

import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.github.airajena.prahari.core.decision.Fallback;
import io.github.airajena.prahari.core.decision.ShardTouch;
import io.github.airajena.prahari.core.rule.RuleSet;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.TreeMap;
import java.util.stream.Collectors;

/** Prints a journaled decision for people. */
public final class JournalPrinter {

    private JournalPrinter() {}

    /** @param rules the rule set the decision used, or {@code null} to print numbers instead of names */
    public static String print(JournaledDecision d, RuleSet rules) {
        if (rules != null && rules.version() != d.ruleSetVersion()) {
            throw new IllegalArgumentException(
                    "decision used rule set " + d.ruleSetVersion() + ", not " + rules.version());
        }
        List<String> ruleIds = rules == null ? null : rules.ruleIds();
        List<String> features = rules == null ? null : rules.features().names();
        DecisionRequest r = d.request();
        StringBuilder out = new StringBuilder();
        line(out, "decision", "d-" + d.sequence() + "  " + d.action());
        if (d.fallback() != Fallback.NONE) {
            line(out, "fallback", d.fallback().name());
        }
        line(out, "reasons", names(d.reasons(), ruleIds, "rule"));
        line(out, "shadow", names(d.shadowMatches(), ruleIds, "rule"));
        if (d.ruleError()) {
            line(out, "rule error", "at least one rule failed on these facts");
        }
        line(out, "request", r.requestId() + "  " + r.checkpoint());
        line(
                out,
                "received",
                Instant.EPOCH.plus(d.receiveMicros(), ChronoUnit.MICROS).toString());
        line(
                out,
                "who",
                "user=" + r.userId() + (r.deviceId().isEmpty() ? "" : " device=" + r.deviceId())
                        + (r.deviceIsNew() ? " (new)" : "") + " payee=" + r.payeeId()
                        + (r.payeeIsNew() ? " (new)" : ""));
        line(
                out,
                "amount",
                "₹" + r.amountPaise() / 100 + "." + String.format("%02d", r.amountPaise() % 100)
                        + (r.merchantCategory().isEmpty() ? "" : "  category=" + r.merchantCategory()));
        if (!r.metadata().isEmpty()) {
            line(out, "metadata", new TreeMap<>(r.metadata()).toString());
        }
        line(out, "versions", "rule set " + d.ruleSetVersion() + ", profiles " + d.profileVersion());
        line(out, "timing", d.latencyMicros() + " µs, of which " + d.gatherMicros() + " µs waiting for shards");
        for (JournaledFact fact : d.facts()) {
            String value =
                    fact.type() == JournaledFact.Type.BOOL ? String.valueOf(fact.value() != 0) : "" + fact.value();
            line(
                    out,
                    "fact",
                    name(fact.featureId(), features, "feature") + " = " + value
                            + (fact.saturated() ? " (saturated)" : "") + (fact.defaulted() ? " (default)" : ""));
        }
        for (ShardTouch touch : d.shardTouches()) {
            line(
                    out,
                    "shard " + touch.shardId(),
                    (touch.shardSeq() == ShardTouch.UNKNOWN_SEQ ? "event number unknown" : "event " + touch.shardSeq())
                            + ", keys "
                            + touch.keys().stream()
                                    .map(k -> k.entity() + ":" + Long.toHexString(k.keyHash()))
                                    .collect(Collectors.joining(" ")));
        }
        return out.toString();
    }

    private static void line(StringBuilder out, String label, String text) {
        out.append(String.format("%-11s %s%n", label, text));
    }

    private static String names(List<Integer> positions, List<String> names, String what) {
        return positions.isEmpty()
                ? "(none)"
                : positions.stream().map(p -> name(p, names, what)).collect(Collectors.joining(", "));
    }

    private static String name(int position, List<String> names, String what) {
        return names == null ? what + " #" + position : names.get(position);
    }
}
