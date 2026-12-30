package io.github.airajena.prahari.server.rules;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.rule.Rollout;
import io.github.airajena.prahari.core.rule.RuleAction;
import io.github.airajena.prahari.core.rule.RuleDefinition;
import io.github.airajena.prahari.core.rule.RuleMode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Reads and writes rules, their versions and their modes (06 §2). Versions are only ever added. */
@Repository
class RuleStore {

    private static final String RULE = """
            SELECT r.rule_id, r.created_at AS rule_created_at,
                   v.version_no, v.rule_version_id, v.checkpoint, v.condition, v.action, v.description,
                   v.rollout_percent, v.segment, v.created_at, v.created_by,
                   m.to_mode, m.changed_at
            FROM rules r
            JOIN rule_versions v ON v.rule_id = r.rule_id
            JOIN LATERAL (SELECT to_mode, changed_at FROM rule_mode_changes
                          WHERE rule_id = r.rule_id ORDER BY change_id DESC LIMIT 1) m ON true
            """;
    private static final String LATEST =
            " v.version_no = (SELECT max(version_no) FROM rule_versions WHERE rule_id = r.rule_id) ";

    /** A place in a list that is sorted by time, then by a second key. */
    record Position(OffsetDateTime at, String key) {
        private static final long YEAR_9999 = 253_402_300_799_000_000L;
        static final Position NEWEST = new Position(OffsetDateTime.MAX, "");

        static String of(Instant at, Object key) {
            return ChronoUnit.MICROS.between(Instant.EPOCH, at) + "|" + key;
        }

        static Position parse(String text) {
            String[] parts = text.split("\\|", 2);
            long micros = Long.parseLong(parts[0]);
            if (micros < 0 || micros > YEAR_9999 || parts[1].indexOf('\0') >= 0) {
                throw new IllegalArgumentException("Postgres could not store this");
            }
            Instant at = Instant.EPOCH.plus(micros, ChronoUnit.MICROS);
            return new Position(at.atOffset(ZoneOffset.UTC), parts[1]);
        }
    }

    /** One line of a rule's history: a new version ({@code version} is set) or a mode change. */
    record Event(
            long id,
            Instant at,
            String by,
            Integer version,
            String condition,
            String action,
            String description,
            Integer rolloutPercent,
            String segment,
            String fromMode,
            String toMode,
            String reason) {}

    private final JdbcClient jdbc;

    RuleStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Locks a rule until the end of the transaction, so that changes to it happen one after another. */
    boolean lock(String ruleId) {
        return jdbc.sql("SELECT 1 FROM rules WHERE rule_id = ? FOR UPDATE")
                .param(ruleId)
                .query(Integer.class)
                .optional()
                .isPresent();
    }

    /** @throws org.springframework.dao.DuplicateKeyException if the rule exists */
    void insertRule(String ruleId, String by) {
        jdbc.sql("INSERT INTO rules (rule_id, created_by) VALUES (?, ?)")
                .params(ruleId, by)
                .update();
    }

    void insertVersion(RuleDefinition rule, int version, String by) {
        jdbc.sql("""
                        INSERT INTO rule_versions
                            (rule_id, version_no, checkpoint, action, condition, description,
                             rollout_percent, segment, created_by)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(
                        rule.id(),
                        version,
                        rule.checkpoint().name(),
                        rule.action().name(),
                        rule.condition(),
                        rule.description(),
                        rule.rollout().percent(),
                        rule.rollout().segment(),
                        by)
                .update();
    }

    void insertMode(String ruleId, RuleMode from, RuleMode to, String reason, String by) {
        jdbc.sql("INSERT INTO rule_mode_changes (rule_id, from_mode, to_mode, reason, changed_by)"
                        + " VALUES (?, ?, ?, ?, ?)")
                .params(ruleId, from == null ? null : from.name(), to.name(), reason, by)
                .update();
    }

    Optional<StoredRule> latest(String ruleId) {
        return jdbc.sql(RULE + "WHERE r.rule_id = ? AND" + LATEST)
                .param(ruleId)
                .query(RuleStore::rule)
                .optional();
    }

    Optional<StoredRule> version(String ruleId, int version) {
        return jdbc.sql(RULE + "WHERE r.rule_id = ? AND v.version_no = ?")
                .params(ruleId, version)
                .query(RuleStore::rule)
                .optional();
    }

    /** The latest version of every rule that a publish would run. One statement, so one point in time. */
    List<StoredRule> active() {
        return jdbc.sql(RULE + "WHERE m.to_mode IN ('SHADOW', 'LIVE') AND" + LATEST)
                .query(RuleStore::rule)
                .list();
    }

    /** The latest version of each rule, newest rule first. */
    List<StoredRule> list(Collection<RuleMode> modes, Collection<Checkpoint> checkpoints, Position after, int rows) {
        return jdbc.sql(RULE + "WHERE" + LATEST + """
                        AND m.to_mode IN (:modes) AND v.checkpoint IN (:checkpoints)
                        AND (r.created_at < :at OR (r.created_at = :at AND r.rule_id > :key))
                        ORDER BY r.created_at DESC, r.rule_id LIMIT :rows""")
                .param("modes", modes.stream().map(Enum::name).toList())
                .param("checkpoints", checkpoints.stream().map(Enum::name).toList())
                .param("at", after.at())
                .param("key", after.key())
                .param("rows", rows)
                .query(RuleStore::rule)
                .list();
    }

    /**
     * Versions and mode changes, newest first. Event IDs are only there to give two events of the same
     * microsecond a fixed order: odd for mode changes, even for versions.
     */
    List<Event> history(String ruleId, Position after, int rows) {
        return jdbc.sql("""
                        SELECT * FROM (
                            SELECT 2 * rule_version_id AS id, created_at AS at, created_by AS by, version_no,
                                   condition, action, description, rollout_percent, segment,
                                   NULL AS from_mode, NULL AS to_mode, NULL AS reason
                            FROM rule_versions WHERE rule_id = :rule
                            UNION ALL
                            SELECT 2 * change_id + 1, changed_at, changed_by, NULL,
                                   NULL, NULL, NULL, NULL, NULL,
                                   from_mode, to_mode, reason
                            FROM rule_mode_changes WHERE rule_id = :rule) AS events
                        WHERE (at, id) < (:at, :id)
                        ORDER BY at DESC, id DESC LIMIT :rows""")
                .param("rule", ruleId)
                .param("at", after.at())
                .param("id", after.key().isEmpty() ? 0 : Long.parseLong(after.key()))
                .param("rows", rows)
                .query((row, n) -> new Event(
                        row.getLong("id"),
                        instant(row, "at"),
                        row.getString("by"),
                        row.getObject("version_no", Integer.class),
                        row.getString("condition"),
                        row.getString("action"),
                        row.getString("description"),
                        row.getObject("rollout_percent", Integer.class),
                        row.getString("segment"),
                        row.getString("from_mode"),
                        row.getString("to_mode"),
                        row.getString("reason")))
                .list();
    }

    static StoredRule rule(ResultSet row, int number) throws SQLException {
        return new StoredRule(
                row.getString("rule_id"),
                row.getInt("version_no"),
                row.getLong("rule_version_id"),
                Checkpoint.valueOf(row.getString("checkpoint")),
                row.getString("condition"),
                RuleAction.valueOf(row.getString("action")),
                row.getString("description"),
                new Rollout(row.getInt("rollout_percent"), row.getString("segment")),
                instant(row, "created_at"),
                row.getString("created_by"),
                RuleMode.valueOf(row.getString("to_mode")),
                instant(row, "changed_at"),
                instant(row, "rule_created_at"));
    }

    static Instant instant(ResultSet row, String column) throws SQLException {
        return row.getObject(column, OffsetDateTime.class).toInstant();
    }
}
