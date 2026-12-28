package io.github.airajena.prahari.server;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.airajena.prahari.core.decision.Decision;
import io.github.airajena.prahari.core.decision.Fallback;
import io.github.airajena.prahari.sim.ProfileImport;
import io.github.airajena.prahari.sim.SimulatorCli;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.TimeZone;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

/** Profiles from Postgres (FR-22 to FR-25), P1 and P2 (05 §3.8). */
class ProfileReloadTest {

    @TempDir
    Path data;

    private final TestDatabase database = new TestDatabase();
    private TestServer server;

    @BeforeEach
    void start() {
        server = TestServer.start(database, data);
    }

    @AfterEach
    void stop() {
        server.close();
    }

    private JsonNode reload() {
        return server.post("/api/v1/profiles/reload", null).expect(200);
    }

    @Test
    void aReloadSwitchesToTheNewestVersion() {
        JsonNode none = server.get("/api/v1/profiles/version").expect(200);
        assertThat(none.toString()).isEqualTo("{\"profileVersion\":0,\"users\":0,\"payees\":0,\"loadedAt\":null}");
        server.rule("KNOWN_USER", "profile.user.exists && txn.amount > profile.user.max_amount_30d", "REVIEW", "LIVE");
        server.publish();
        assertThat(server.pay("r1", "U1", "P1", 100_000).profileVersion()).isZero();

        database.addProfiles(10, 5, 10_000);
        long second = database.addProfiles(20, 6, 20_000);
        assertThat(server.pay("r2", "U1", "P1", 100_000).profileVersion())
                .as("nothing changes before the reload")
                .isZero();

        JsonNode done = reload();
        assertThat(done.get("profileVersion").asLong()).isEqualTo(second);
        assertThat(done.get("previousVersion").asLong()).isZero();
        assertThat(done.get("users").asInt()).isEqualTo(20);
        assertThat(done.get("payees").asInt()).isEqualTo(6);
        assertThat(server.get("/api/v1/profiles/version").expect(200).get("loadedAt"))
                .isEqualTo(done.get("loadedAt"));
        Decision decision = server.pay("r3", "U1", "P1", 100_000);
        assertThat(decision.profileVersion()).isEqualTo(second);
        assertThat(decision.reasons()).containsExactly("KNOWN_USER");
        assertThat(server.pay("r4", "U21", "P1", 100_000).reasons())
                .as("no profile: defaults")
                .isEmpty();
        assertThat(database.value("SELECT string_agg(status, ',' ORDER BY profile_version) FROM profile_loads"))
                .isEqualTo("READY,ACTIVE");

        assertThat(reload().get("previousVersion").asLong())
                .as("a repeat changes nothing")
                .isEqualTo(second);
    }

    @Test
    void aVersionWithMissingRowsIsRefusedAndTheOldOneStays() {
        long good = database.addProfiles(10, 5, 10_000);
        reload();
        long bad = database.addProfiles(10, 5, 20_000);
        database.run("DELETE FROM profiles_payee WHERE payee_id = 'P5' AND profile_version = " + bad);

        server.post("/api/v1/profiles/reload", null).expectError(422, "PROFILES_REFUSED");
        assertThat(server.pay("r1", "U1", "P1", 100).profileVersion()).isEqualTo(good);
        assertThat(database.value(
                        "SELECT status || ' ' || error_message FROM profile_loads WHERE profile_version = " + bad))
                .startsWith("READY ")
                .contains("5 payees", "10 and 4");
        assertThat(database.value("SELECT profile_version FROM profile_loads WHERE status = 'ACTIVE'"))
                .isEqualTo(Long.toString(good));
    }

    @Test
    void aVersionThatIsStillBeingWrittenIsIgnored() {
        long good = database.addProfiles(10, 5, 10_000);
        long unfinished = database.addProfiles(3, 1, 10_000);
        database.run("UPDATE profile_loads SET status = 'WRITING' WHERE profile_version = " + unfinished);
        assertThat(reload().get("profileVersion").asLong()).isEqualTo(good);
    }

    @Test
    void aSecondReloadIsRefusedWhileOneRunsAndALostConnectionChangesNothing() throws Exception {
        long version = database.addProfiles(10, 5, 10_000);
        try (Connection blocker = database.connect();
                Statement statement = blocker.createStatement()) {
            blocker.setAutoCommit(false);
            statement.execute("LOCK TABLE profiles_payee IN ACCESS EXCLUSIVE MODE"); // stops the reload halfway
            var first = CompletableFuture.supplyAsync(() -> server.post("/api/v1/profiles/reload", null));
            String waiting = "SELECT pid FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND datname ="
                    + " current_database()";
            while (database.value(waiting) == null) {
                Thread.sleep(10);
            }
            server.post("/api/v1/profiles/reload", null).expectError(409, "RELOAD_IN_PROGRESS");
            database.run("SELECT pg_terminate_backend(" + database.value(waiting) + ")");
            first.get().expectError(503, "DEPENDENCY_UNAVAILABLE");
        }
        assertThat(server.pay("r1", "U1", "P1", 100).profileVersion()).isZero();
        assertThat(reload().get("profileVersion").asLong()).isEqualTo(version);
    }

    @Test
    void onlyTheNewestSevenVersionsAreKept() {
        for (int i = 0; i < 9; i++) {
            database.addProfiles(2, 1, 100);
        }
        reload();
        assertThat(database.value("SELECT min(profile_version) || '-' || max(profile_version) FROM profile_loads"))
                .isEqualTo("3-9");
        assertThat(database.value("SELECT count(*) FROM profiles_user")).isEqualTo("14");
    }

    /**
     * In every version the average and the maximum amount belong together. A decision that mixed two
     * versions would see a maximum that is not twice the average (FR-23).
     */
    @Test
    void decisionsNeverSeeAMixOfTwoVersions() throws Exception {
        server.rule(
                "MIXED",
                "profile.user.exists && profile.user.max_amount_30d != 2 * profile.user.avg_amount_30d",
                "BLOCK",
                "LIVE");
        server.publish();
        AtomicBoolean done = new AtomicBoolean();
        List<Decision> decisions = new ArrayList<>();
        var caller = CompletableFuture.runAsync(() -> {
            for (int i = 0; !done.get(); i++) {
                decisions.add(server.pay("r" + i, "U" + (1 + i % 500), "P1", 100));
            }
        });
        try {
            for (int i = 1; i <= 10; i++) {
                database.addProfiles(500, 5, 1_000L * i);
                reload();
            }
        } finally {
            done.set(true);
        }
        caller.get();
        List<Decision> ruled =
                decisions.stream().filter(d -> d.fallback() == Fallback.NONE).toList();
        assertThat(ruled).allSatisfy(d -> assertThat(d.reasons()).isEmpty());
        assertThat(ruled.stream().map(Decision::profileVersion).distinct().count())
                .isGreaterThan(5);
        assertThat(ruled.stream().map(Decision::profileVersion).toList()).isSorted();
    }

    @Test
    void theProfilesOfTheSimulatorCanBeImported(@TempDir Path out) throws Exception {
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Calcutta")); // a name that Postgres refuses
        SimulatorCli.main(new String[] {"profiles", "--seed", "42", "--users", "2000", "--out", out.toString()});
        long version = ProfileImport.load(
                database.url(), TestDatabase.POSTGRES.getUsername(), TestDatabase.POSTGRES.getPassword(), out);
        assertThat(ProfileImport.reload(server.uri(), TestServer.KEY)).contains("\"profileVersion\":" + version);

        List<String> users = Files.readAllLines(out.resolve("users.csv"));
        List<String> payees = Files.readAllLines(out.resolve("payees.csv"));
        var loaded = server.engine().profiles();
        assertThat(loaded.users()).hasSize(users.size() - 1);
        assertThat(loaded.payees()).hasSize(payees.size() - 1);
        for (String line : users.subList(1, users.size())) {
            String[] f = line.split(",");
            var user = loaded.users().get(f[0]);
            assertThat(String.join(
                            ",",
                            f[0],
                            "" + user.accountAgeDays(),
                            "" + user.txnCount30d(),
                            "" + user.avgAmount30dPaise(),
                            "" + user.maxAmount30dPaise()))
                    .isEqualTo(line);
        }
        for (String line : payees.subList(1, payees.size())) {
            String[] f = line.split(",");
            var payee = loaded.payees().get(f[0]);
            assertThat(String.join(
                            ",",
                            f[0],
                            "" + payee.accountAgeDays(),
                            "" + payee.distinctPayers30d(),
                            "" + payee.merchant()))
                    .isEqualTo(line);
        }
    }
}
