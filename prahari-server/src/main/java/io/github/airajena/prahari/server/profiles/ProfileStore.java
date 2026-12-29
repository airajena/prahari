package io.github.airajena.prahari.server.profiles;

import io.github.airajena.prahari.core.profile.PayeeProfile;
import io.github.airajena.prahari.core.profile.ProfileSet;
import io.github.airajena.prahari.core.profile.UserProfile;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Reads the profile versions that a batch job or the simulator wrote (06 §2.3). */
@Repository
class ProfileStore {

    /** A complete profile version and how many rows its writer says it has. */
    record Load(long version, int users, int payees) {}

    private static final int KEPT_VERSIONS = 7;
    private static final int FETCH_ROWS = 10_000;

    private final JdbcClient jdbc;
    private final JdbcTemplate streaming;

    ProfileStore(JdbcClient jdbc, JdbcTemplate template) {
        this.jdbc = jdbc;
        this.streaming = new JdbcTemplate(template.getDataSource());
        this.streaming.setFetchSize(FETCH_ROWS);
    }

    /** The version that was in use before the restart or, if there is none yet, the newest complete one. */
    Optional<Load> forStart() {
        return first(jdbc.sql("""
                SELECT profile_version, user_count, payee_count FROM profile_loads
                WHERE status IN ('ACTIVE', 'READY')
                ORDER BY status = 'ACTIVE' DESC, profile_version DESC LIMIT 1"""));
    }

    /**
     * The newest complete version after {@code version}. ACTIVE counts too: an earlier reload may have
     * marked it and then failed before the swap.
     */
    Optional<Load> newestAfter(long version) {
        return first(jdbc.sql("""
                SELECT profile_version, user_count, payee_count FROM profile_loads
                WHERE status IN ('ACTIVE', 'READY') AND profile_version > ?
                ORDER BY profile_version DESC LIMIT 1""").param(version));
    }

    /** A complete version, whether it is in use or not. */
    Optional<Load> find(long version) {
        return first(jdbc.sql("""
                SELECT profile_version, user_count, payee_count FROM profile_loads
                WHERE status IN ('ACTIVE', 'READY', 'RETIRED') AND profile_version = ?""").param(version));
    }

    private static Optional<Load> first(JdbcClient.StatementSpec query) {
        return query.query((row, n) -> new Load(row.getLong(1), row.getInt(2), row.getInt(3)))
                .optional();
    }

    /** Streams all rows of a version. In a transaction, because Postgres streams only inside one. */
    @Transactional(readOnly = true)
    public ProfileSet read(Load load) {
        Map<String, UserProfile> users = HashMap.newHashMap(load.users());
        streaming.query(
                "SELECT user_id, account_age_days, txn_count_30d, avg_amount_30d_paise, max_amount_30d_paise"
                        + " FROM profiles_user WHERE profile_version = ?",
                row -> {
                    users.put(
                            row.getString(1),
                            new UserProfile(row.getInt(2), row.getInt(3), row.getLong(4), row.getLong(5)));
                },
                load.version());
        Map<String, PayeeProfile> payees = HashMap.newHashMap(load.payees());
        streaming.query(
                "SELECT payee_id, account_age_days, distinct_payers_30d, is_merchant"
                        + " FROM profiles_payee WHERE profile_version = ?",
                row -> {
                    payees.put(row.getString(1), new PayeeProfile(row.getInt(2), row.getInt(3), row.getBoolean(4)));
                },
                load.version());
        return new ProfileSet(load.version(), users, payees);
    }

    @Transactional
    public void activate(long version) {
        jdbc.sql("UPDATE profile_loads SET status = 'RETIRED' WHERE status = 'ACTIVE' AND profile_version <> ?")
                .param(version)
                .update();
        jdbc.sql("UPDATE profile_loads SET status = 'ACTIVE', activated_at = clock_timestamp(), error_message = NULL"
                        + " WHERE profile_version = ?")
                .param(version)
                .update();
    }

    void noteError(long version, String message) {
        jdbc.sql("UPDATE profile_loads SET error_message = ? WHERE profile_version = ?")
                .params(message, version)
                .update();
    }

    /** Keeps the newest versions, enough for a back-test over the whole journal, and the active one. */
    int deleteOld() {
        return jdbc.sql("""
                        DELETE FROM profile_loads
                        WHERE status <> 'ACTIVE' AND profile_version NOT IN (
                            SELECT profile_version FROM profile_loads ORDER BY profile_version DESC LIMIT ?)""").param(KEPT_VERSIONS).update();
    }
}
