package io.github.airajena.prahari.server;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicInteger;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * One real Postgres for all tests of a JVM. Every test gets an empty database of its own in it.
 *
 * <p>It runs in a container. Where Docker is missing, {@code PRAHARI_TEST_DB_URL} can name an empty Postgres 17 that
 * runs already, such as {@code jdbc:postgresql://127.0.0.1:15432/postgres}, with a superuser "prahari".
 */
public final class TestDatabase {

    /** The same image as in deploy/docker-compose.yml: other builds know other time zone names. */
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17");

    private static final String SERVER;
    static final String USER;
    static final String PASSWORD;

    private static final AtomicInteger NUMBER = new AtomicInteger();

    static {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        String existing = System.getenv("PRAHARI_TEST_DB_URL");
        if (existing == null) {
            POSTGRES.start(); // removed by Testcontainers when the JVM ends
            SERVER = POSTGRES.getJdbcUrl();
            USER = POSTGRES.getUsername();
            PASSWORD = POSTGRES.getPassword();
        } else {
            SERVER = existing;
            USER = "prahari";
            PASSWORD = "prahari";
        }
    }

    private final String url;

    public TestDatabase() {
        String name = "test" + ProcessHandle.current().pid() + "_" + NUMBER.incrementAndGet();
        run(SERVER, "CREATE DATABASE " + name);
        url = SERVER.replaceFirst("/[^/?]*(?=\\?|$)", "/" + name);
    }

    /** The container, for tests that stop it for a moment. */
    static PostgreSQLContainer container() {
        assumeTrue(POSTGRES.isRunning(), "needs Postgres in a container");
        return POSTGRES;
    }

    public String url() {
        return url;
    }

    public Connection connect() throws SQLException {
        return DriverManager.getConnection(url, USER, PASSWORD);
    }

    public void run(String sql) {
        run(url, sql);
    }

    public String value(String sql) {
        try (Connection connection = connect();
                Statement statement = connection.createStatement();
                var rows = statement.executeQuery(sql)) {
            return rows.next() ? rows.getString(1) : null;
        } catch (SQLException e) {
            throw new IllegalStateException(sql, e);
        }
    }

    private static void run(String url, String sql) {
        try (Connection connection = DriverManager.getConnection(url, USER, PASSWORD);
                Statement statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (SQLException e) {
            throw new IllegalStateException(sql, e);
        }
    }

    /** Adds a complete profile version with users U1.. and payees P1.., and returns its number. */
    public long addProfiles(int users, int payees, long averagePaise) {
        String version = value("INSERT INTO profile_loads (status, source, as_of_date, user_count, payee_count)"
                + " VALUES ('READY', 'test', '2026-12-24', " + users + ", " + payees + ") RETURNING profile_version");
        run("INSERT INTO profiles_user SELECT " + version + ", 'U' || n, 100, 7, " + averagePaise + ", "
                + 2 * averagePaise + " FROM generate_series(1, " + users + ") n");
        run("INSERT INTO profiles_payee SELECT " + version + ", 'P' || n, 50, 9, n % 2 = 0 FROM generate_series(1, "
                + payees + ") n");
        return Long.parseLong(version);
    }
}
