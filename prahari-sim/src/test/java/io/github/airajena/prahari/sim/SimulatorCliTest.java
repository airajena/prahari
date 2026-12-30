package io.github.airajena.prahari.sim;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.airajena.prahari.sim.traffic.Scenario;
import io.github.airajena.prahari.sim.traffic.TrafficConfig;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SimulatorCliTest {

    private static SimulatorRun parse(String line) {
        return SimulatorCli.parseRun(SimulatorCli.options(line.split(" ")));
    }

    @Test
    void defaults() {
        SimulatorRun run = parse("run --seed 42");
        assertThat(run.mode()).isEqualTo(SimulatorRun.Mode.REALTIME);
        assertThat(run.config()).isEqualTo(TrafficConfig.of(42, 1_000, Duration.ofMinutes(10)));
        assertThat(run.users()).isEqualTo(200_000);
        assertThat(run.out()).isNull();
        assertThat(run.target()).isNull();
        assertThat(run.labelsDir()).isEqualTo(Path.of("data/sim"));
    }

    @Test
    void everyOption() {
        SimulatorRun run = parse("run --mode fast-forward --seed -7 --rate natural --duration 2d --users 5000"
                + " --mix ato=1.5,small_shop=0 --new-phones 0 --salary-day 1 --festival-day 2"
                + " --start 2027-03-31T10:00:00Z --out a --labels-dir b");
        assertThat(run.mode()).isEqualTo(SimulatorRun.Mode.FAST_FORWARD);
        assertThat(run.start()).isEqualTo(Instant.parse("2027-03-31T10:00:00Z"));
        assertThat(run.config().rate()).isEqualTo(TrafficConfig.NATURAL);
        assertThat(run.config().duration()).isEqualTo(Duration.ofDays(2));
        assertThat(run.config().mix())
                .containsEntry(Scenario.ACCOUNT_TAKEOVER, 1.5)
                .containsEntry(Scenario.SMALL_SHOP, 0.0)
                .containsEntry(Scenario.MONEY_MULE, 0.7);
        assertThat(run.config().festivalDay()).isEqualTo(2);
        assertThat(run.out()).isEqualTo(Path.of("a"));
        assertThat(run.labelsDir()).isEqualTo(Path.of("b"));
    }

    @Test
    void aRunningPrahariAsTarget() {
        assertThat(parse("run --seed 42 --target localhost:9090").target()).isEqualTo("localhost:9090");
    }

    @Test
    void outcomesForARunningPrahari() {
        SimulatorRun run = parse("run --seed 42 --target localhost:9090 --outcomes localhost:9092");
        assertThat(run.outcomes()).isEqualTo("localhost:9092");
        assertThat(run.reportDelay()).isEqualTo(Duration.ofSeconds(30));
        assertThat(parse("run --seed 42 --report-delay 3h").reportDelay()).isEqualTo(Duration.ofHours(3));
        assertThat(parse("run --seed 42").outcomes()).isNull();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "run",
                "run --seed",
                "run --seed x",
                "run --seed 1 --seed 2",
                "run --seed 1 --rate 0",
                "run --seed 1 --rate fast",
                "run --seed 1 --duration 10",
                "run --seed 1 --mode slow",
                "run --seed 1 --mix fraud=1",
                "run --seed 1 --mix =1",
                "run --seed 1 --mix ato=NaN",
                "run --seed 1 --salary-day 1",
                "run --seed 1 --start 2027-03-31T10:00:00Z",
                "run --seed 1 --target localhost",
                "run --seed 1 --target localhost:9090 --mode fast-forward",
                "run --seed 1 --outcomes localhost:9092",
                "run --seed 1 --target localhost:9090 --outcomes localhost",
                "run --seed 1 --report-delay soon",
                "run --seed 1 --tartget x"
            })
    void refusesMistakes(String line) {
        assertThatThrownBy(() -> parse(line)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void writesProfilesOnTheirOwn(@TempDir Path temp) throws Exception {
        SimulatorCli.main(new String[] {"profiles", "--seed", "1", "--users", "1000", "--out", temp.toString()});
        assertThat(Files.readAllLines(temp.resolve("users.csv")))
                .hasSize(1 + 1_000 + 100) // people, mules and new accounts
                .first()
                .isEqualTo("user_id,account_age_days,txn_count_30d,avg_amount_30d_paise,max_amount_30d_paise");
        assertThat(Files.readAllLines(temp.resolve("payees.csv")))
                .hasSize(1 + 1_000 + 100 + 50) // people, merchants and mules
                .first()
                .isEqualTo("payee_id,account_age_days,distinct_payers_30d,is_merchant");
    }
}
