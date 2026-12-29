package io.github.airajena.prahari.server;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.airajena.prahari.core.decision.DecisionAction;
import io.github.airajena.prahari.core.journal.JournalReader;
import io.github.airajena.prahari.core.journal.JournaledDecision;
import io.github.airajena.prahari.core.replay.ReplayCheck;
import io.github.airajena.prahari.core.replay.RuleSetHistory;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.sim.ProfileImport;
import io.github.airajena.prahari.sim.RuleImport;
import io.github.airajena.prahari.sim.SimulatorCli;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Postgres, the server and the simulator together, as in the README (08 TS-14, short version). */
class EndToEndTest {

    @TempDir
    Path temp;

    @Test
    void theSimulatorRunsAgainstARealServer() throws Exception {
        TestDatabase database = new TestDatabase();
        Path data = temp.resolve("data");
        String seconds = System.getProperty("prahari.e2e.seconds", "8");
        RuleSet rules;
        try (TestServer server = TestServer.start(database, data, "--prahari.warm-up-requests=5000")) {
            assertThat(RuleImport.publish(server.uri(), TestServer.KEY)).isEqualTo(10);
            assertThat(RuleImport.publish(server.uri(), TestServer.KEY))
                    .as("they are there already")
                    .isZero();
            rules = server.engine().ruleSet();
            assertThat(rules.version()).isEqualTo(2);

            Path profiles = temp.resolve("profiles");
            SimulatorCli.main(
                    new String[] {"profiles", "--seed", "42", "--users", "2000", "--out", profiles.toString()});
            ProfileImport.load(
                    database.url(), TestDatabase.POSTGRES.getUsername(), TestDatabase.POSTGRES.getPassword(), profiles);
            ProfileImport.reload(server.uri(), TestServer.KEY);

            SimulatorCli.main(new String[] {
                "run",
                "--seed",
                "42",
                "--users",
                "2000",
                "--rate",
                "300",
                "--duration",
                seconds + "s",
                "--mix",
                "card_testing=5",
                "--target",
                server.target(),
                "--out",
                temp.resolve("run").toString(),
                "--labels-dir",
                temp.resolve("labels").toString()
            });
        }

        Map<String, JournaledDecision> decided = new HashMap<>();
        new JournalReader(data.resolve("journal"))
                .read((JournaledDecision d) -> decided.put(d.request().requestId(), d));
        List<String> labels = Files.readAllLines(only("labels", "labels-"));
        Set<String> secrets = new HashSet<>(Set.of("FRAUD"));
        Set<String> sent = new HashSet<>();
        Set<String> cardTests = new HashSet<>();
        for (String row : labels.subList(1, labels.size())) {
            String[] cells = row.split(",", -1);
            sent.add(cells[0]);
            secrets.add(cells[2]);
            if (cells[2].equals("CARD_TESTING")) {
                cardTests.add(cells[0]);
            }
        }
        assertThat(sent).hasSize(300 * Integer.parseInt(seconds));
        assertThat(decided.keySet()).as("every request was decided, once").isEqualTo(sent);
        assertThat(cardTests)
                .as("card tests stopped")
                .anyMatch(id -> decided.get(id).action() != DecisionAction.ALLOW);
        assertThat(decided.values()).allMatch(d -> d.ruleSetVersion() == 2 && d.profileVersion() == 1);
        assertThat(Files.readString(only("labels", "run-")))
                .contains("\"target\": \"127.0.0.1:", "\"ruleSetVersionAtStart\": 2", "\"errors\": 0");

        try (Stream<Path> files = Files.list(data.resolve("journal"))) {
            for (Path file : files.toList()) {
                String bytes = Files.readString(file, StandardCharsets.ISO_8859_1);
                assertThat(secrets).as("labels stay with the simulator").noneMatch(bytes::contains);
            }
        }
        ReplayCheck.Report replay = ReplayCheck.run(data.resolve("journal"), RuleSetHistory.of(rules));
        assertThat(replay.isComplete()).as(replay.toString()).isTrue();
    }

    private Path only(String folder, String prefix) throws Exception {
        try (Stream<Path> files = Files.list(temp.resolve(folder))) {
            return files.filter(f -> f.getFileName().toString().startsWith(prefix))
                    .toList()
                    .getFirst();
        }
    }
}
