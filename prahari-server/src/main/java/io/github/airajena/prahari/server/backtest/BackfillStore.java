package io.github.airajena.prahari.server.backtest;

import io.github.airajena.prahari.core.counter.CounterSpec;
import io.github.airajena.prahari.server.backtest.BackfillJob.Status;
import io.github.airajena.prahari.server.rules.ColdCounters;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Backfill jobs in Postgres (06 §2.6). The table is also the queue, so waiting jobs survive a restart. */
@Repository
class BackfillStore {

    private static final int MAX_WAITING = 10;

    private final JdbcClient jdbc;
    private final ColdCounters counters;

    BackfillStore(JdbcClient jdbc, ColdCounters counters) {
        this.jdbc = jdbc;
        this.counters = counters;
    }

    /** Adds a job, or returns nothing if too many are waiting already. */
    @Transactional
    public Optional<BackfillJob> add(String ruleId, List<CounterSpec> cold, String by) {
        // Or two requests at the same moment could both take the last place.
        jdbc.sql("LOCK TABLE backfill_jobs IN SHARE ROW EXCLUSIVE MODE").update();
        int waiting = jdbc.sql("SELECT count(*) FROM backfill_jobs WHERE status = 'QUEUED'")
                .query(Integer.class)
                .single();
        if (waiting >= MAX_WAITING) {
            return Optional.empty();
        }
        return jdbc.sql(
                        "INSERT INTO backfill_jobs (rule_id, counters, requested_by) VALUES (?, ?::jsonb, ?) RETURNING *")
                .params(ruleId, counters.write(cold), by)
                .query(this::job)
                .optional();
    }

    Optional<BackfillJob> find(long id) {
        return jdbc.sql("SELECT * FROM backfill_jobs WHERE job_id = ?")
                .param(id)
                .query(this::job)
                .optional();
    }

    /** Takes the job that has waited longest. */
    Optional<BackfillJob> startNext() {
        return jdbc.sql("""
                        UPDATE backfill_jobs SET status = 'RUNNING', started_at = clock_timestamp()
                        WHERE status = 'QUEUED' AND job_id =
                            (SELECT min(job_id) FROM backfill_jobs WHERE status = 'QUEUED')
                        RETURNING *""").query(this::job).optional();
    }

    void succeeded(long id, long recordsRead, long keysFilled) {
        jdbc.sql("UPDATE backfill_jobs SET status = 'SUCCEEDED', finished_at = clock_timestamp(),"
                        + " records_read = ?, keys_filled = ? WHERE job_id = ?")
                .params(recordsRead, keysFilled, id)
                .update();
    }

    void failed(long id, String why) {
        jdbc.sql("UPDATE backfill_jobs SET status = 'FAILED', finished_at = clock_timestamp(), error_message = ?"
                        + " WHERE job_id = ?")
                .params(why, id)
                .update();
    }

    /** A job that ran when the process ended begins again: it does not matter what it had done already. */
    int repeatInterrupted() {
        return jdbc.sql("UPDATE backfill_jobs SET status = 'QUEUED', started_at = NULL WHERE status = 'RUNNING'")
                .update();
    }

    private BackfillJob job(ResultSet row, int number) throws SQLException {
        return new BackfillJob(
                row.getLong("job_id"),
                row.getString("rule_id"),
                counters.read(row.getString("counters")),
                Status.valueOf(row.getString("status")),
                row.getLong("records_read"),
                row.getLong("keys_filled"),
                row.getString("error_message"),
                row.getString("requested_by"),
                BacktestStore.instant(row, "started_at"),
                BacktestStore.instant(row, "finished_at"));
    }
}
