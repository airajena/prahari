package io.github.airajena.prahari.sim;

import io.github.airajena.prahari.core.profile.PayeeProfile;
import io.github.airajena.prahari.core.profile.ProfileSet;
import io.github.airajena.prahari.core.profile.UserProfile;
import io.github.airajena.prahari.sim.traffic.Label;
import io.github.airajena.prahari.sim.traffic.Population;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** The CSV files of the simulator. Lines end with {@code \n} everywhere, so equal runs give equal bytes. */
final class OutputFiles {

    private OutputFiles() {}

    /** The truth, one row per request (06 §7). */
    static final class Labels implements AutoCloseable {

        private final Writer out;

        /** @throws java.nio.file.FileAlreadyExistsException rather than overwrite another run's labels */
        Labels(Path file) throws IOException {
            out = create(file);
            out.write("request_id,label,scenario,actor_id,step\n");
        }

        void write(String requestId, Label label) throws IOException {
            out.write(requestId);
            out.write(label.scenario().isFraud() ? ",FRAUD," : ",HONEST,");
            out.write(label.scenario().name());
            out.write(',');
            out.write(label.actorId());
            out.write(',');
            out.write(label.step() == 0 ? "" : Integer.toString(label.step()));
            out.write('\n');
        }

        @Override
        public void close() throws IOException {
            out.close();
        }
    }

    /** Writes {@code users.csv} and {@code payees.csv}, with the column names of the tables in 06 §3. */
    static void writeProfiles(Population population, Path dir) throws IOException {
        Files.createDirectories(dir);
        try (Writer users = create(dir.resolve("users.csv"));
                Writer payees = create(dir.resolve("payees.csv"))) {
            users.write("user_id,account_age_days,txn_count_30d,avg_amount_30d_paise,max_amount_30d_paise\n");
            population.forEachUser((id, p) -> write(
                    users,
                    id + "," + p.accountAgeDays() + "," + p.txnCount30d() + "," + p.avgAmount30dPaise() + ","
                            + p.maxAmount30dPaise() + "\n"));
            payees.write("payee_id,account_age_days,distinct_payers_30d,is_merchant\n");
            population.forEachPayee((id, p) -> write(
                    payees, id + "," + p.accountAgeDays() + "," + p.distinctPayers30d() + "," + p.merchant() + "\n"));
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    /** Reads what {@link #writeProfiles} wrote. */
    static ProfileSet readProfiles(Path dir, long version) throws IOException {
        Map<String, UserProfile> users = new HashMap<>();
        for (String[] row : rows(dir.resolve("users.csv"))) {
            users.put(
                    row[0],
                    new UserProfile(
                            Long.parseLong(row[1]),
                            Long.parseLong(row[2]),
                            Long.parseLong(row[3]),
                            Long.parseLong(row[4])));
        }
        Map<String, PayeeProfile> payees = new HashMap<>();
        for (String[] row : rows(dir.resolve("payees.csv"))) {
            payees.put(
                    row[0],
                    new PayeeProfile(Long.parseLong(row[1]), Long.parseLong(row[2]), Boolean.parseBoolean(row[3])));
        }
        return new ProfileSet(version, users, payees);
    }

    private static List<String[]> rows(Path file) throws IOException {
        try (Stream<String> lines = Files.lines(file)) {
            return lines.skip(1).map(line -> line.split(",")).toList();
        }
    }

    private static void write(Writer out, String line) {
        try {
            out.write(line);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static BufferedWriter create(Path file) throws IOException {
        return Files.newBufferedWriter(file, StandardOpenOption.CREATE_NEW);
    }
}
