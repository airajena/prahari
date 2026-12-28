package io.github.airajena.prahari.server;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicInteger;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** One real Postgres for all tests of a JVM. Every test gets an empty database of its own in it. */
public final class TestDatabase {

    /** The same image as in deploy/docker-compose.yml: other builds know other time zone names. */
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17");

    private static final AtomicInteger NUMBER = new AtomicInteger();

    static {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        POSTGRES.start(); // removed by Testcontainers when the JVM ends
    }

    private final String url;

    public TestDatabase() {
        String name = "test" + NUMBER.incrementAndGet();
        run(POSTGRES.getJdbcUrl(), "CREATE DATABASE " + name);
        url = POSTGRES.getJdbcUrl().replaceFirst("/" + POSTGRES.getDatabaseName() + "(?=\\?|$)", "/" + name);
    }

    public String url() {
        return url;
    }

    public Connection connect() throws SQLException {
        return DriverManager.getConnection(url, POSTGRES.getUsername(), POSTGRES.getPassword());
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
        try (Connection connection = DriverManager.getConnection(url, POSTGRES.getUsername(), POSTGRES.getPassword());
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
