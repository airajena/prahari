package io.github.airajena.prahari.server.outcomes;

import io.github.airajena.prahari.core.counter.EntityType;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** The table {@code blocklist_entries} (06 §2.6). */
@Repository
class BlocklistStore {

    /** @param removedAt {@code null} while it is on the list */
    record Row(long entryId, EntityType kind, String id, String requestId, Instant addedAt, Instant removedAt) {}

    private static final String SELECT =
            "SELECT entry_id, kind, entity_id, request_id, added_at, removed_at FROM blocklist_entries ";
    private static final String RETURNING = " RETURNING entry_id, kind, entity_id, request_id, added_at, removed_at";

    private final JdbcClient jdbc;

    BlocklistStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** All that are on the list, and all that were on it after {@code since}. */
    List<Row> since(Instant since) {
        return jdbc.sql(SELECT + "WHERE removed_at IS NULL OR removed_at > ? ORDER BY entry_id")
                .param(time(since))
                .query(BlocklistStore::row)
                .list();
    }

    /** Returns nothing if it is on the list already, or if this request put it there before. */
    Optional<Row> add(EntityType kind, String id, String requestId, Instant at) {
        return jdbc.sql("INSERT INTO blocklist_entries (kind, entity_id, request_id, added_at) VALUES (?, ?, ?, ?)"
                        + " ON CONFLICT DO NOTHING" + RETURNING)
                .params(kind.name(), id, requestId, time(at))
                .query(BlocklistStore::row)
                .optional();
    }

    /** The newest entries on the list that are older than {@code before}. {@code null} means any. */
    List<Row> active(EntityType kind, String id, long before, int limit) {
        return jdbc.sql(SELECT + """
                        WHERE removed_at IS NULL AND entry_id < :before
                          AND (:kind::text IS NULL OR kind = :kind) AND (:id::text IS NULL OR entity_id = :id)
                        ORDER BY entry_id DESC LIMIT :limit""")
                .param("before", before)
                .param("kind", kind == null ? null : kind.name())
                .param("id", id)
                .param("limit", limit)
                .query(BlocklistStore::row)
                .list();
    }

    /** Returns nothing if there is no such entry on the list. */
    Optional<Row> remove(long entryId, String by, Instant at) {
        return jdbc.sql("UPDATE blocklist_entries SET removed_at = greatest(?, added_at), removed_by = ?"
                        + " WHERE entry_id = ? AND removed_at IS NULL" + RETURNING)
                .params(time(at), by, entryId)
                .query(BlocklistStore::row)
                .optional();
    }

    private static OffsetDateTime time(Instant at) {
        return at.atOffset(ZoneOffset.UTC);
    }

    private static Row row(ResultSet row, int number) throws SQLException {
        OffsetDateTime removed = row.getObject(6, OffsetDateTime.class);
        return new Row(
                row.getLong(1),
                EntityType.valueOf(row.getString(2)),
                row.getString(3),
                row.getString(4),
                row.getObject(5, OffsetDateTime.class).toInstant(),
                removed == null ? null : removed.toInstant());
    }
}
