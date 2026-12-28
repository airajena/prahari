package io.github.airajena.prahari.sim;

import java.io.BufferedReader;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.ZoneOffset;
import org.postgresql.PGConnection;
import org.postgresql.copy.CopyIn;

/** Puts the profile files of {@link OutputFiles} into Prahari's Postgres as a new profile version (10 §8.2). */
public final class ProfileImport {

    private static final int CHUNK_CHARS = 1 << 16;

    private ProfileImport() {}

    /**
     * Loads {@code users.csv} and {@code payees.csv}. Everything happens in one transaction, so a failure
     * leaves nothing behind.
     *
     * @return the new profile version, ready for a reload
     */
    public static long load(String jdbcUrl, String user, String password, Path dir) throws SQLException, IOException {
        try (Connection connection = DriverManager.getConnection(jdbcUrl, user, password)) {
            connection.setAutoCommit(false);
            long version = newVersion(connection);
            long users = copy(connection, "profiles_user", version, dir.resolve("users.csv"));
            long payees = copy(connection, "profiles_payee", version, dir.resolve("payees.csv"));
            try (PreparedStatement ready = connection.prepareStatement("UPDATE profile_loads SET status = 'READY',"
                    + " user_count = ?, payee_count = ?, ready_at = clock_timestamp() WHERE profile_version = ?")) {
                ready.setLong(1, users);
                ready.setLong(2, payees);
                ready.setLong(3, version);
                ready.executeUpdate();
            }
            connection.commit();
            return version;
        }
    }

    private static long newVersion(Connection connection) throws SQLException {
        try (PreparedStatement insert =
                connection.prepareStatement("INSERT INTO profile_loads (status, source, as_of_date)"
                        + " VALUES ('WRITING', 'simulator', ?) RETURNING profile_version")) {
            // Profiles describe days that are over, so the newest one can be yesterday.
            insert.setObject(1, LocalDate.now(ZoneOffset.UTC).minusDays(1));
            try (ResultSet row = insert.executeQuery()) {
                row.next();
                return row.getLong(1);
            }
        }
    }

    /** Streams a CSV file with COPY, putting the version in front of every line. */
    private static long copy(Connection connection, String table, long version, Path file)
            throws SQLException, IOException {
        try (BufferedReader lines = Files.newBufferedReader(file)) {
            String columns = lines.readLine();
            if (columns == null || !columns.matches("[a-z0-9_,]+")) {
                throw new IOException(file + " does not start with column names");
            }
            CopyIn copy = connection
                    .unwrap(PGConnection.class)
                    .getCopyAPI()
                    .copyIn("COPY " + table + " (profile_version," + columns + ") FROM STDIN (FORMAT csv)");
            try {
                StringBuilder chunk = new StringBuilder(CHUNK_CHARS + 1_024);
                for (String line = lines.readLine(); line != null; line = lines.readLine()) {
                    chunk.append(version).append(',').append(line).append('\n');
                    if (chunk.length() >= CHUNK_CHARS) {
                        send(copy, chunk);
                    }
                }
                send(copy, chunk);
                return copy.endCopy();
            } finally {
                if (copy.isActive()) {
                    copy.cancelCopy();
                }
            }
        }
    }

    private static void send(CopyIn copy, StringBuilder chunk) throws SQLException {
        byte[] bytes = chunk.toString().getBytes(StandardCharsets.UTF_8);
        copy.writeToCopy(bytes, 0, bytes.length);
        chunk.setLength(0);
    }

    /**
     * Asks Prahari to switch to the newest profile version.
     *
     * @return its answer
     * @throws IOException if it refuses
     */
    public static String reload(URI admin, String apiKey) throws IOException, InterruptedException {
        try (HttpClient http = HttpClient.newHttpClient()) {
            HttpResponse<String> answer = http.send(
                    HttpRequest.newBuilder(admin.resolve("/api/v1/profiles/reload"))
                            .header("X-Api-Key", apiKey)
                            .POST(HttpRequest.BodyPublishers.noBody())
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            if (answer.statusCode() != 200) {
                throw new IOException("Prahari answered " + answer.statusCode() + ": " + answer.body());
            }
            return answer.body();
        }
    }
}
