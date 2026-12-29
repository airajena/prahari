package io.github.airajena.prahari.server.backtest;

import io.github.airajena.prahari.core.backtest.BacktestResult;
import io.github.airajena.prahari.server.backtest.BacktestJob.Candidate;
import io.github.airajena.prahari.server.backtest.BacktestJob.Status;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** Back-test jobs in Postgres (06 §2.3). The table is also the queue, so waiting jobs survive a restart. */
@Repository
class BacktestStore {

    private static final int MAX_WAITING = 10;

    private final JdbcClient jdbc;
    private final JsonMapper json;

    BacktestStore(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /** What is new about a job that was just added. */
    record Queued(BacktestJob job, int position) {}

    /** Adds a job, or returns nothing if too many are waiting already. */
    @Transactional
    public Optional<Queued> add(
            Instant from, Instant to, List<Candidate> rules, boolean onlyRecordedFacts, String labelsFile, String by) {
        // Or two requests at the same moment could both take the last place.
        jdbc.sql("LOCK TABLE backtest_jobs IN SHARE ROW EXCLUSIVE MODE").update();
        int waiting = waiting();
        if (waiting >= MAX_WAITING) {
            return Optional.empty();
        }
        BacktestJob job = jdbc.sql("""
                        INSERT INTO backtest_jobs
                            (range_from, range_to, rules, only_recorded_facts, label_file, requested_by)
                        VALUES (?, ?, ?::jsonb, ?, ?, ?) RETURNING *""")
                .params(
                        from.atOffset(ZoneOffset.UTC),
                        to.atOffset(ZoneOffset.UTC),
                        json.writeValueAsString(rules),
                        onlyRecordedFacts,
                        labelsFile,
                        by)
                .query(this::job)
                .single();
        return Optional.of(new Queued(job, waiting + 1));
    }

    int waiting() {
        return jdbc.sql("SELECT count(*) FROM backtest_jobs WHERE status = 'QUEUED'")
                .query(Integer.class)
                .single();
    }

    Optional<BacktestJob> find(long id) {
        return jdbc.sql("SELECT * FROM backtest_jobs WHERE job_id = ?")
                .param(id)
                .query(this::job)
                .optional();
    }

    /** Only for a job that has succeeded. */
    BacktestResult result(long id) {
        return json.readValue(
                jdbc.sql("SELECT result FROM backtest_jobs WHERE job_id = ?")
                        .param(id)
                        .query(String.class)
                        .single(),
                BacktestResult.class);
    }

    /** Newest first. */
    List<BacktestJob> list(List<Status> statuses, long before, int rows) {
        return jdbc.sql("SELECT * FROM backtest_jobs WHERE status IN (:statuses) AND job_id < :before"
                        + " ORDER BY job_id DESC LIMIT :rows")
                .param("statuses", statuses.stream().map(Enum::name).toList())
                .param("before", before)
                .param("rows", rows)
                .query(this::job)
                .list();
    }

    /** Takes the job that has waited longest. */
    Optional<BacktestJob> startNext() {
        return jdbc.sql("""
                        UPDATE backtest_jobs SET status = 'RUNNING', started_at = clock_timestamp()
                        WHERE status = 'QUEUED' AND job_id =
                            (SELECT min(job_id) FROM backtest_jobs WHERE status = 'QUEUED')
                        RETURNING *""").query(this::job).optional();
    }

    /** Returns {@code false} if the job was cancelled. */
    boolean progress(long id, long recordsRead, int percent) {
        return jdbc.sql("UPDATE backtest_jobs SET records_read = ?, progress_pct = ?"
                                + " WHERE job_id = ? AND status = 'RUNNING'")
                        .params(recordsRead, percent, id)
                        .update()
                > 0;
    }

    /** Returns {@code false} if the job was cancelled in the last moment. */
    boolean succeeded(long id, long recordsRead, BacktestResult result) {
        return jdbc.sql("""
                                UPDATE backtest_jobs
                                SET status = 'SUCCEEDED', finished_at = clock_timestamp(), progress_pct = 100,
                                    records_read = ?, replay_mode = ?, result = ?::jsonb
                                WHERE job_id = ? AND status = 'RUNNING'""")
                        .params(recordsRead, result.mode().name(), json.writeValueAsString(result), id)
                        .update()
                > 0;
    }

    boolean failed(long id, String why) {
        return jdbc.sql("UPDATE backtest_jobs SET status = 'FAILED', finished_at = clock_timestamp(),"
                                + " error_message = ? WHERE job_id = ? AND status = 'RUNNING'")
                        .params(why, id)
                        .update()
                > 0;
    }

    /** Changes nothing if the job is over. A running one notices this at its next {@link #progress}. */
    void cancel(long id) {
        jdbc.sql("UPDATE backtest_jobs SET status = 'CANCELLED', finished_at = clock_timestamp()"
                        + " WHERE job_id = ? AND status IN ('QUEUED', 'RUNNING')")
                .param(id)
                .update();
    }

    /** Jobs that ran when the process ended will never finish (FM-BT-4). Returns how many there were. */
    int failInterrupted() {
        return jdbc.sql("UPDATE backtest_jobs SET status = 'FAILED', finished_at = clock_timestamp(),"
                        + " error_message = 'Interrupted by a restart of Prahari. Start it again.'"
                        + " WHERE status = 'RUNNING'")
                .update();
    }

    private BacktestJob job(ResultSet row, int number) throws SQLException {
        String mode = row.getString("replay_mode");
        return new BacktestJob(
                row.getLong("job_id"),
                Status.valueOf(row.getString("status")),
                instant(row, "range_from"),
                instant(row, "range_to"),
                List.of(json.readValue(row.getString("rules"), Candidate[].class)),
                row.getBoolean("only_recorded_facts"),
                row.getString("label_file"),
                row.getInt("progress_pct"),
                row.getLong("records_read"),
                mode == null ? null : BacktestResult.Mode.valueOf(mode),
                row.getString("error_message"),
                row.getString("requested_by"),
                instant(row, "created_at"),
                instant(row, "started_at"),
                instant(row, "finished_at"));
    }

    private static Instant instant(ResultSet row, String column) throws SQLException {
        OffsetDateTime time = row.getObject(column, OffsetDateTime.class);
        return time == null ? null : time.toInstant();
    }
}
