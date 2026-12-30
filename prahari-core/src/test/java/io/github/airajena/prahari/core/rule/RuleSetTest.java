package io.github.airajena.prahari.core.rule;

import static io.github.airajena.prahari.core.counter.CounterKind.COUNT;
import static io.github.airajena.prahari.core.counter.CounterKind.DISTINCT;
import static io.github.airajena.prahari.core.counter.EntityType.PAYEE;
import static io.github.airajena.prahari.core.counter.EntityType.USER;
import static io.github.airajena.prahari.core.counter.Window.ONE_DAY;
import static io.github.airajena.prahari.core.counter.Window.ONE_HOUR;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.counter.CounterSpec;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class RuleSetTest {

    static RuleDefinition rule(String id, Checkpoint checkpoint, String condition, RuleMode mode) {
        return new RuleDefinition(id, checkpoint, condition, RuleAction.REVIEW, mode, "test rule " + id);
    }

    @Test
    void carriesTimeLimitAndFallbackThreshold() throws RuleSetException {
        RuleSetConfig config = new RuleSetConfig(Duration.ofMillis(35), 500_000);
        RuleSet set =
                RuleSet.compile(7, config, List.of(rule("A_RULE", Checkpoint.PAYMENT, "device.is_new", RuleMode.LIVE)));

        assertThat(set.version()).isEqualTo(7);
        assertThat(set.config().timeLimit()).isEqualTo(Duration.ofMillis(35));
        assertThat(set.config().fallbackThresholdPaise()).isEqualTo(500_000);
        assertThat(set.languageVersion()).isEqualTo(1);
        assertThat(RuleSetConfig.DEFAULTS).isEqualTo(new RuleSetConfig(Duration.ofMillis(20), 200_000));
    }

    @Test
    void mergesFeaturePlansWithReadAndAddLists() throws RuleSetException {
        // The example from spec §9.5: the 24 h ADD_PAYEE counter is read only by a PAYMENT rule,
        // yet ADD_PAYEE requests must still feed it.
        RuleSet set = RuleSet.compile(
                1,
                RuleSetConfig.DEFAULTS,
                List.of(
                        rule("ADD_PAYEE_SPREE", Checkpoint.ADD_PAYEE, "count(user, 1h) >= 5", RuleMode.LIVE),
                        rule(
                                "SPREE_THEN_BIG_PAYMENT",
                                Checkpoint.PAYMENT,
                                "count(user, 24h, ADD_PAYEE) >= 3 && txn.amount > 20000 && profile.user.exists",
                                RuleMode.SHADOW),
                        rule(
                                "MULE",
                                Checkpoint.PAYMENT,
                                "distinct_payers(payee, 1h) > 20 && !saturated(payee, 1h)",
                                RuleMode.LIVE)));

        CounterSpec addPayee1h = new CounterSpec(USER, COUNT, ONE_HOUR, Checkpoint.ADD_PAYEE);
        CounterSpec addPayee24h = new CounterSpec(USER, COUNT, ONE_DAY, Checkpoint.ADD_PAYEE);
        CounterSpec payers1h = new CounterSpec(PAYEE, DISTINCT, ONE_HOUR, Checkpoint.PAYMENT);

        CheckpointPlan addPayee = set.plan(Checkpoint.ADD_PAYEE);
        assertThat(addPayee.read()).containsExactly(addPayee1h);
        assertThat(addPayee.add()).containsExactly(addPayee1h, addPayee24h);

        CheckpointPlan payment = set.plan(Checkpoint.PAYMENT);
        assertThat(payment.read()).containsExactly(addPayee24h, payers1h);
        assertThat(payment.add()).containsExactly(payers1h);
        assertThat(payment.storedFields()).containsExactly(FeatureField.PROFILE_USER_EXISTS);
        assertThat(payment.requestFields()).containsExactly(FeatureField.TXN_AMOUNT);

        assertThat(set.counterLayout().specs()).containsExactly(addPayee1h, addPayee24h, payers1h);
    }

    @Test
    void onlyShadowAndLiveRulesRunSortedById() throws RuleSetException {
        RuleSet set = RuleSet.compile(
                1,
                RuleSetConfig.DEFAULTS,
                List.of(
                        rule("ZED", Checkpoint.PAYMENT, "device.is_new", RuleMode.LIVE),
                        rule("ALPHA", Checkpoint.PAYMENT, "payee.is_new", RuleMode.SHADOW),
                        rule("DRAFTY", Checkpoint.PAYMENT, "this would not even compile", RuleMode.DRAFT),
                        rule("OFF", Checkpoint.PAYMENT, "device.is_new", RuleMode.DISABLED)));

        assertThat(set.rules(Checkpoint.PAYMENT)).extracting(CompiledRule::id).containsExactly("ALPHA", "ZED");
        assertThat(set.rules(Checkpoint.ADD_PAYEE)).isEmpty();
    }

    @Test
    void allRulesShareOneFactsObject() throws RuleSetException {
        RuleSet set = RuleSet.compile(
                1,
                RuleSetConfig.DEFAULTS,
                List.of(
                        rule("BIG", Checkpoint.PAYMENT, "txn.amount > 100", RuleMode.LIVE),
                        rule("NEW_DEVICE_BIG", Checkpoint.PAYMENT, "device.is_new && txn.amount > 50", RuleMode.LIVE)));
        Facts facts = set.newFacts();
        facts.setLong(set.slots().slotOf(new Fact.Field(FeatureField.TXN_AMOUNT)), 10_001);
        facts.setBool(set.slots().slotOf(new Fact.Field(FeatureField.DEVICE_IS_NEW)), true);

        assertThat(set.rules(Checkpoint.PAYMENT))
                .extracting(r -> r.evaluate(facts))
                .containsExactly(RuleResult.MATCH, RuleResult.MATCH);
    }

    @Test
    void oneBadRuleFailsTheWholeSetAndListsEveryProblem() {
        assertThatThrownBy(() -> RuleSet.compile(
                        1,
                        RuleSetConfig.DEFAULTS,
                        List.of(
                                rule("GOOD", Checkpoint.PAYMENT, "device.is_new", RuleMode.LIVE),
                                rule("TYPO", Checkpoint.PAYMENT, "txn.amout > 1", RuleMode.LIVE),
                                rule("GOOD", Checkpoint.PAYMENT, "payee.is_new", RuleMode.SHADOW))))
                .isInstanceOf(RuleSetException.class)
                .satisfies(e -> assertThat(((RuleSetException) e).problems())
                        .containsExactly(
                                "GOOD: the rule ID appears more than once",
                                "TYPO:1:1: error: unknown field 'txn.amout'. Did you mean 'txn.amount'?\n"
                                        + "  1 | txn.amout > 1\n"
                                        + "    | ^^^^^^^^^"))
                .satisfies(e -> assertThat(((RuleSetException) e).failedRules())
                        .extracting(failed -> failed.rule().id())
                        .containsExactly("TYPO"));
    }

    @Test
    void enforcesTheLimitsOfRulesAndCounters() throws RuleSetException {
        List<RuleDefinition> tooMany = new ArrayList<>();
        for (int i = 0; i <= RuleSet.MAX_ACTIVE_RULES; i++) {
            tooMany.add(rule("R" + String.format("%04d", i), Checkpoint.PAYMENT, "device.is_new", RuleMode.LIVE));
        }
        assertThatThrownBy(() -> RuleSet.compile(1, RuleSetConfig.DEFAULTS, tooMany))
                .hasMessageContaining("501 SHADOW and LIVE rules (the limit is 500)");

        // Every counter of requests: count 18, sum 9, distinct 6, pair_count 6, pair_sum 3 = 42.
        List<RuleDefinition> counterHeavy = new ArrayList<>();
        int n = 0;
        for (String fn : List.of("count", "sum")) {
            for (String entity : List.of("user", "device", "payee")) {
                for (String window : List.of("1m", "1h", "24h")) {
                    for (String checkpoint : List.of("PAYMENT", "ADD_PAYEE")) {
                        if (fn.equals("sum") && checkpoint.equals("ADD_PAYEE")) {
                            continue;
                        }
                        counterHeavy.add(rule(
                                "C_" + String.format("%03d", n++),
                                Checkpoint.PAYMENT,
                                fn + "(" + entity + ", " + window + ", " + checkpoint + ") > 1",
                                RuleMode.LIVE));
                    }
                }
            }
        }
        for (String window : List.of("1m", "1h", "24h")) {
            for (String checkpoint : List.of("PAYMENT", "ADD_PAYEE")) {
                counterHeavy.add(rule(
                        "D_" + String.format("%03d", n++),
                        Checkpoint.PAYMENT,
                        "distinct_payers(payee, " + window + ", " + checkpoint + ") > 1",
                        RuleMode.LIVE));
                counterHeavy.add(rule(
                        "P_" + String.format("%03d", n++),
                        Checkpoint.PAYMENT,
                        "pair_count(user, payee, " + window + ", " + checkpoint + ") > 1",
                        RuleMode.LIVE));
            }
            counterHeavy.add(rule(
                    "Q_" + String.format("%03d", n++),
                    Checkpoint.PAYMENT,
                    "pair_sum(user, payee, " + window + ") > 1",
                    RuleMode.LIVE));
        }
        RuleSet all = RuleSet.compile(1, RuleSetConfig.DEFAULTS, counterHeavy);
        assertThat(all.counterLayout().specs()).hasSize(42);

        // With those of outcomes there are 42 + 27, so now there is a limit to run into.
        for (String fn : List.of("success_sum", "failed_count", "chargeback_count")) {
            for (String entity : List.of("user", "device", "payee")) {
                for (String window : List.of("1m", "1h", "24h")) {
                    counterHeavy.add(rule(
                            "O_" + String.format("%03d", n++),
                            Checkpoint.PAYMENT,
                            fn + "(" + entity + ", " + window + ") > 1",
                            RuleMode.LIVE));
                }
            }
        }
        assertThatThrownBy(() -> RuleSet.compile(1, RuleSetConfig.DEFAULTS, counterHeavy))
                .hasMessageContaining("69 different counters (the limit is 64)");
    }

    @Test
    void configRejectsNonsense() {
        assertThatThrownBy(() -> new RuleSetConfig(Duration.ZERO, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RuleSetConfig(Duration.ofMillis(5), -1))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
