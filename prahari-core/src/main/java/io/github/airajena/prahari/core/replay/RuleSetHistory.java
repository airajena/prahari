package io.github.airajena.prahari.core.replay;

import io.github.airajena.prahari.core.decision.ActiveRules;
import io.github.airajena.prahari.core.rule.RuleSet;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Every rule set that was ever published, so replay can use the one each decision was made with. */
public final class RuleSetHistory {

    private final TreeMap<Long, ActiveRules> byVersion = new TreeMap<>();

    public RuleSetHistory(Collection<RuleSet> published) {
        if (published.isEmpty()) {
            throw new IllegalArgumentException("replay needs at least one rule set");
        }
        for (RuleSet rules : published) {
            if (byVersion.put(rules.version(), new ActiveRules(rules)) != null) {
                throw new IllegalArgumentException("two rule sets have version " + rules.version());
            }
        }
    }

    public static RuleSetHistory of(RuleSet... published) {
        return new RuleSetHistory(List.of(published));
    }

    /** Returns {@code null} if this version is not known. */
    public ActiveRules exactly(long version) {
        return byVersion.get(version);
    }

    /**
     * The rule set with this version or, if it is missing (FM-REC-4), the nearest older one. If all known
     * ones are newer, the oldest of them.
     */
    public ActiveRules nearest(long version) {
        Map.Entry<Long, ActiveRules> older = byVersion.floorEntry(version);
        return (older == null ? byVersion.firstEntry() : older).getValue();
    }
}
