package io.github.airajena.prahari.sim;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.airajena.prahari.core.decision.DecisionAction;
import io.github.airajena.prahari.core.journal.JournalReader;
import io.github.airajena.prahari.core.journal.JournaledDecision;
import io.github.airajena.prahari.core.replay.ReplayCheck;
import io.github.airajena.prahari.core.replay.RuleSetHistory;
import io.github.airajena.prahari.core.rule.RuleDefinition;
import io.github.airajena.prahari.core.rule.RuleMode;
import io.github.airajena.prahari.sim.SimulatorRun.Mode;
import io.github.airajena.prahari.sim.SimulatorRun.Result;
import io.github.airajena.prahari.sim.traffic.Scenario;
import io.github.airajena.prahari.sim.traffic.TrafficConfig;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SimulatorRunTest {

    private static final int USERS = 10_000;
    private static final TrafficConfig DAY = TrafficConfig.of(42, TrafficConfig.NATURAL, Duration.ofDays(1));
    private static final Instant START = Instant.parse("2027-03-31T10:00:00Z");

    @TempDir
    static Path temp;

    private static Result day;

    @BeforeAll
    static void simulateOneDay() throws Exception {
        day = run(Mode.FAST_FORWARD, DAY, START, "day");
    }

    private static Result run(Mode mode, TrafficConfig config, Instant start, String name) throws Exception {
        Path dir = temp.resolve(name);
        PrintStream silent = new PrintStream(new ByteArrayOutputStream(), false, StandardCharsets.UTF_8);
        return new SimulatorRun(
                        mode, null, config, USERS, start, dir, dir.resolve("labels"), null, Duration.ofSeconds(30))
                .execute(silent);
    }

    private static List<JournaledDecision> journal(Result run) throws IOException {
        List<JournaledDecision> all = new ArrayList<>();
        new JournalReader(run.out().resolve("journal")).read((JournaledDecision d) -> all.add(d));
        return all;
    }

    @Test
    void anotherRunWithTheSameSeedGivesTheSameLabelsRequestsAndDecisions() throws Exception {
        // Another day, but also on a full two hours, so the counter buckets line up the same way.
        Result again = run(Mode.FAST_FORWARD, DAY, START.plus(Duration.ofHours(70)), "again");

        assertThat(Files.mismatch(day.labels(), again.labels())).isEqualTo(-1);
        for (String file : List.of("users.csv", "payees.csv")) {
            assertThat(Files.mismatch(
                            day.out().resolve("profiles").resolve(file),
                            again.out().resolve("profiles").resolve(file)))
                    .isEqualTo(-1);
        }
        List<JournaledDecision> first = journal(day);
        List<JournaledDecision> second = journal(again);
        assertThat(second).hasSameSizeAs(first);
        for (int i = 0; i < first.size(); i++) {
            assertThat(second.get(i).request()).isEqualTo(first.get(i).request());
            assertThat(second.get(i).facts()).isEqualTo(first.get(i).facts());
            assertThat(second.get(i).action()).isEqualTo(first.get(i).action());
            assertThat(second.get(i).reasons()).isEqualTo(first.get(i).reasons());
        }
    }

    @Test
    void everyRequestHasOneLabelAndTheJournalKnowsNone() throws Exception {
        List<String> rows = Files.readAllLines(day.labels());
        assertThat(rows.getFirst()).isEqualTo("request_id,label,scenario,actor_id,step");
        Set<String> labelled = new HashSet<>();
        Set<String> secrets = new HashSet<>(Set.of("FRAUD"));
        for (Scenario scenario : Scenario.values()) {
            secrets.add(scenario.name());
        }
        for (String row : rows.subList(1, rows.size())) {
            String[] cells = row.split(",", -1);
            assertThat(cells).hasSize(5);
            assertThat(cells[1]).isEqualTo(Scenario.valueOf(cells[2]).isFraud() ? "FRAUD" : "HONEST");
            assertThat(cells[3].isEmpty()).isEqualTo(cells[1].equals("HONEST"));
            assertThat(cells[4].isEmpty()).isEqualTo(cells[1].equals("HONEST"));
            assertThat(labelled.add(cells[0])).isTrue();
            if (!cells[3].isEmpty()) {
                secrets.add(cells[3]);
            }
        }
        Set<String> decided = new HashSet<>();
        journal(day).forEach(d -> decided.add(d.request().requestId()));
        assertThat(decided).isEqualTo(labelled);

        try (Stream<Path> files = Files.list(day.out().resolve("journal"))) {
            for (Path file : files.toList()) {
                String bytes = Files.readString(file, StandardCharsets.ISO_8859_1);
                assertThat(secrets).noneMatch(bytes::contains);
            }
        }
    }

    @Test
    void theJournalReplaysExactly() throws Exception {
        ReplayCheck.Report report =
                ReplayCheck.run(day.out().resolve("journal"), RuleSetHistory.of(StandardRules.compile(1)));
        assertThat(report.isComplete()).as("%s", report).isTrue();
        assertThat(report.counterValues()).isGreaterThan(report.decisions());
    }

    @Test
    void theStandardRulesCatchSomethingInEveryFraudScenarioAndLetHonestPeoplePay() {
        for (Scenario scenario : Scenario.values()) {
            long all = day.outcomes().count(scenario);
            double stopped = all == 0 ? 0 : 1 - (double) day.outcomes().count(scenario, DecisionAction.ALLOW) / all;
            if (scenario.isFraud()) {
                assertThat(stopped).as("%s", scenario).isGreaterThan(0.15);
            } else if (scenario == Scenario.HONEST) {
                assertThat(stopped).isLessThan(0.001);
            }
        }
    }

    /** Two ways to count the same thing: from the answers of the run, and from its journal afterwards. */
    @Test
    void aBacktestOfTheLiveRulesFindsExactlyWhatWasStoppedInTheRun() throws Exception {
        List<RuleDefinition> live = StandardRules.DEFINITIONS.stream()
                .filter(rule -> rule.mode() == RuleMode.LIVE)
                .toList();
        String report = RunBacktest.report(day.out(), day.labels(), live);
        assertThat(report).contains("Replay mode: FACTS", "| `MULE_MANY_PAYERS` |", "**on simulated traffic**");
        for (Scenario scenario : Scenario.values()) {
            long all = day.outcomes().count(scenario);
            long stopped = all - day.outcomes().count(scenario, DecisionAction.ALLOW);
            if (all > 0) {
                assertThat(report)
                        .contains("| %s%s | %,d | %,d ("
                                .formatted(scenario, scenario.isFraud() ? "" : " (honest)", all, stopped));
            }
        }
    }

    @Test
    void aBacktestTakesRulesFromAFile() throws Exception {
        Path rules = temp.resolve("rules.txt");
        Files.writeString(rules, """
                # a comment

                MULE_15 PAYMENT REVIEW distinct_payers(payee, 1h) >= 15 && !profile.payee.is_merchant
                PHONES  PAYMENT BLOCK  count(device, 24h) >= 50 && profile.user.exists
                """);
        assertThat(RunBacktest.report(day.out(), day.labels(), RunBacktest.readRules(rules)))
                .contains("Replay mode: RECOMPUTE", "| `MULE_15` |")
                .contains("- `PHONES` used counters that were recomputed (not live): `count(device, 24h)`.");

        for (String bad :
                List.of("ONLY_AN_ID", "ID LOGIN REVIEW device.is_new", "ID PAYMENT REVIEW txn.amount >", "")) {
            Files.writeString(rules, bad);
            assertThatThrownBy(() -> RunBacktest.readRules(rules)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void describesTheRun() throws Exception {
        long requests = Files.readAllLines(day.labels()).size() - 1L;
        assertThat(Files.readString(day.runFile()))
                .contains("\"runId\": \"" + day.runId() + "\"", "\"seed\": 42", "\"rate\": \"natural\"")
                .contains("\"simulatedStart\": \"2027-03-31T10:00:00Z\"", "\"simulatedEnd\": \"2027-04-01T10:00:00Z\"")
                .contains("\"requests\": " + requests + ",");
        assertThat(day.labels()).hasFileName("labels-" + day.runId() + ".csv");
        assertThat(day.runFile()).hasFileName("run-" + day.runId() + ".json");
    }

    @Test
    void neverAddsToAnExistingJournal() {
        assertThatThrownBy(() -> run(Mode.FAST_FORWARD, DAY, START, "day"))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("already has a journal");
    }

    @Test
    void realTimeRunAnswersEveryRequestAndSavesLatencies() throws Exception {
        Result run = run(Mode.REALTIME, TrafficConfig.of(1, 500, Duration.ofSeconds(2)), null, "realtime");

        assertThat(run.outcomes().errors()).isZero();
        assertThat(journal(run)).hasSize(1_000);
        assertThat(Files.readAllLines(run.labels())).hasSize(1_001);
        assertThat(run.out().resolve("latency.hlog")).content().contains("HIST");
    }

    @Test
    void defaultStartIsOnAFullTwoHoursAndEndsBeforeNow() {
        Instant now = Instant.parse("2027-04-01T11:59:59Z");
        assertThat(SimulatorRun.defaultStart(now, Duration.ofDays(1))).isEqualTo("2027-03-31T10:00:00Z");
        assertThat(SimulatorRun.defaultStart(now, Duration.ofMinutes(10))).isEqualTo("2027-04-01T10:00:00Z");
    }
}
