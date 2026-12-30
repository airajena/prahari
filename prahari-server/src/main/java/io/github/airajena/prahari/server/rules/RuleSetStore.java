package io.github.airajena.prahari.server.rules;

import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.core.rule.RuleSetConfig;
import io.github.airajena.prahari.server.web.Page;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** Reads and writes published rule sets (06 §2). A saved rule set never changes. */
@Repository
class RuleSetStore {

    /** A rule set without its rules. */
    record Header(
            long version,
            Instant publishedAt,
            String publishedBy,
            RuleSetConfig config,
            Long rollbackOf,
            List<String> features,
            int languageVersion,
            String comment,
            int live,
            int shadow) {}

    private static final String HEADER = """
            SELECT s.*,
                   (SELECT count(*) FROM rule_set_rules r
                    WHERE r.rule_set_version = s.rule_set_version AND r.mode = 'LIVE') AS live,
                   (SELECT count(*) FROM rule_set_rules r
                    WHERE r.rule_set_version = s.rule_set_version AND r.mode = 'SHADOW') AS shadow
            FROM rule_sets s
            """;

    private final JdbcClient jdbc;
    private final JsonMapper json;

    RuleSetStore(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /** The highest version, or 0 if nothing was ever published. */
    long newestVersion() {
        return jdbc.sql("SELECT coalesce(max(rule_set_version), 0) FROM rule_sets")
                .query(Long.class)
                .single();
    }

    /**
     * Saves a rule set, completely or not at all. If another process saved the same version first, the
     * primary key refuses it.
     */
    @Transactional
    public Header save(RuleSet rules, List<StoredRule> from, Long rollbackOf, String comment, String by) {
        jdbc.sql("""
                        INSERT INTO rule_sets (rule_set_version, published_by, time_limit_ms, fallback_threshold_paise,
                                               rollback_of, feature_table, language_version, note)
                        VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?)""")
                .params(
                        rules.version(),
                        by,
                        rules.config().timeLimit().toMillis(),
                        rules.config().fallbackThresholdPaise(),
                        rollbackOf,
                        json.writeValueAsString(rules.features().names()),
                        rules.languageVersion(),
                        comment)
                .update();
        for (StoredRule rule : from) {
            jdbc.sql("INSERT INTO rule_set_rules (rule_set_version, position, rule_version_id, mode)"
                            + " VALUES (?, ?, ?, ?)")
                    .params(
                            rules.version(),
                            rules.positionOf(rule.id()),
                            rule.versionId(),
                            rule.mode().name())
                    .update();
        }
        return find(rules.version()).orElseThrow();
    }

    Optional<Header> find(long version) {
        return jdbc.sql(HEADER + "WHERE s.rule_set_version = ?")
                .param(version)
                .query(this::header)
                .optional();
    }

    List<Header> all() {
        return jdbc.sql(HEADER + "ORDER BY s.rule_set_version")
                .query(this::header)
                .list();
    }

    /** Newest first. */
    Page<Header> list(Long before, int limit) {
        List<Header> rows = jdbc.sql(HEADER + "WHERE s.rule_set_version < ? ORDER BY s.rule_set_version DESC LIMIT ?")
                .params(before, limit + 1)
                .query(this::header)
                .list();
        return Page.of(rows, limit, header -> Long.toString(header.version()), header -> header);
    }

    /** The rules of a rule set, with the mode each had when it was published. */
    List<StoredRule> rulesOf(long version) {
        return jdbc.sql("""
                        SELECT v.rule_id, v.version_no, v.rule_version_id, v.checkpoint, v.condition, v.action,
                               v.description, v.rollout_percent, v.segment, v.created_at, v.created_by,
                               p.mode AS to_mode, s.published_at AS changed_at, v.created_at AS rule_created_at
                        FROM rule_set_rules p
                        JOIN rule_versions v USING (rule_version_id)
                        JOIN rule_sets s USING (rule_set_version)
                        WHERE p.rule_set_version = ? ORDER BY p.position""").param(version).query(RuleStore::rule).list();
    }

    private Header header(ResultSet row, int number) throws SQLException {
        return new Header(
                row.getLong("rule_set_version"),
                RuleStore.instant(row, "published_at"),
                row.getString("published_by"),
                new RuleSetConfig(
                        Duration.ofMillis(row.getInt("time_limit_ms")), row.getLong("fallback_threshold_paise")),
                row.getObject("rollback_of", Long.class),
                List.of(json.readValue(row.getString("feature_table"), String[].class)),
                row.getInt("language_version"),
                row.getString("note"),
                row.getInt("live"),
                row.getInt("shadow"));
    }
}
