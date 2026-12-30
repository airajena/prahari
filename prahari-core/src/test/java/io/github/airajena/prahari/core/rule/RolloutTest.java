package io.github.airajena.prahari.core.rule;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.data.Offset.offset;

import io.github.airajena.prahari.core.Checkpoint;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Who a rollout covers and what a segment may say (TS-17a). */
class RolloutTest {

    private static final int USERS = 100_000;

    private final RuleCompiler compiler = new RuleCompiler();

    private CompileResult withSegment(Checkpoint checkpoint, String condition, String segment) {
        return compiler.compile(
                new RuleDefinition("TEST_RULE", checkpoint, condition, RuleAction.BLOCK, RuleMode.LIVE, "test")
                        .with(new Rollout(100, segment)));
    }

    private CompileResult withSegment(String segment) {
        return withSegment(Checkpoint.PAYMENT, "txn.amount > 100", segment);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 10, 50, 99})
    void coversTheAskedShareOfPayers(int percent) {
        Rollout rollout = new Rollout(percent, null);
        long in = IntStream.range(0, USERS)
                .filter(i -> rollout.isLiveFor("MULE_MANY_PAYERS", "U" + i))
                .count();
        assertThat(100.0 * in / USERS).isEqualTo(percent, offset(1.0));
    }

    @Test
    void noneAtZeroAndAllAtAHundred() {
        assertThat(IntStream.range(0, USERS).mapToObj(i -> "U" + i))
                .noneMatch(user -> new Rollout(0, null).isLiveFor("A_RULE", user))
                .allMatch(user -> new Rollout(100, null).isLiveFor("A_RULE", user));
    }

    @Test
    void aHigherPercentageOnlyAddsPayers() {
        for (int i = 0; i < 1_000; i++) {
            boolean before = false;
            for (int percent = 0; percent <= 100; percent++) {
                boolean now = new Rollout(percent, null).isLiveFor("A_RULE", "U" + i);
                assertThat(now || !before).as("U%d at %d%%", i, percent).isTrue();
                before = now;
            }
        }
    }

    @Test
    void twoRulesCoverDifferentPayers() {
        Rollout tenth = new Rollout(10, null);
        long both = IntStream.range(0, USERS)
                .filter(i -> tenth.isLiveFor("A_RULE", "U" + i) && tenth.isLiveFor("B_RULE", "U" + i))
                .count();
        assertThat(100.0 * both / USERS).as("a tenth of a tenth").isEqualTo(1.0, offset(0.3));
    }

    /** A replay works these out again years later, so another hash must fail here. */
    @Test
    void theHashNeverChanges() {
        assertThat(List.of(
                        Rollout.bucket("MULE_MANY_PAYERS", "U1001"),
                        Rollout.bucket("MULE_MANY_PAYERS", "U1002"),
                        Rollout.bucket("ATO_NEW_DEVICE_NEW_PAYEE", "U1001"),
                        Rollout.bucket("ATO_NEW_DEVICE_NEW_PAYEE", "\u0909\u092a")))
                .containsExactly(66, 81, 26, 68);
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 101})
    void refusesOtherPercentages(int percent) {
        assertThatThrownBy(() -> new Rollout(percent, null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aSegmentIsPartOfTheRule() {
        CompiledRule rule =
                withSegment("payee.is_new && txn.merchant_category == \"\"").compiled();
        assertThat(rule.plan().requestFields())
                .as("fields of the condition and of the segment")
                .containsExactly(
                        FeatureField.TXN_AMOUNT, FeatureField.TXN_MERCHANT_CATEGORY, FeatureField.PAYEE_IS_NEW);
        assertThat(rule.warnings()).isEmpty();

        Facts facts = rule.slots().newFacts();
        facts.setLong(rule.slots().slotOf(new Fact.Field(FeatureField.TXN_AMOUNT)), 20_000);
        facts.setString(rule.slots().slotOf(new Fact.Field(FeatureField.TXN_MERCHANT_CATEGORY)), "");
        assertThat(rule.evaluate(facts)).as("outside").isEqualTo(RuleResult.NO_MATCH);
        facts.setBool(rule.slots().slotOf(new Fact.Field(FeatureField.PAYEE_IS_NEW)), true);
        assertThat(rule.evaluate(facts)).as("inside").isEqualTo(RuleResult.MATCH);
    }

    @Test
    void outsideItsSegmentARuleCannotFail() {
        String overflows = "txn.amount * 1000000000000 > 1";
        CompiledRule everywhere =
                withSegment(Checkpoint.PAYMENT, overflows, null).compiled();
        CompiledRule inSegment =
                withSegment(Checkpoint.PAYMENT, overflows, "txn.amount < 100").compiled();
        Facts facts = inSegment.slots().newFacts();
        facts.setLong(inSegment.slots().slotOf(new Fact.Field(FeatureField.TXN_AMOUNT)), 1_000_000_000);
        assertThat(everywhere.evaluate(facts)).isEqualTo(RuleResult.ERROR);
        assertThat(inSegment.evaluate(facts)).isEqualTo(RuleResult.NO_MATCH);
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            quoteCharacter = '`',
            value = {
                "count(user, 1h) > 3 | 1 | a segment can only use fields of the request, not count()",
                "device.is_new && profile.user.exists | 18 | not 'profile.user.exists'",
                "!payee.blocklisted | 2 | not 'payee.blocklisted'",
                "txn.amount | 1 | the segment must be true or false (Boolean), but this expression is Money",
                "42 | 1 | the segment must be true or false (Boolean), but this expression is a number",
                "1 / 0 > 1 | 5 | division by zero",
                "txn.amount > | 13 | expected a value",
                "txn.amonut > 1 | 1 | unknown field 'txn.amonut'"
            })
    void saysWhatIsWrongWithASegment(String segment, int column, String message) {
        CompileResult result = withSegment(segment);
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.diagnostics()).singleElement().satisfies(d -> {
            assertThat(d.field()).isEqualTo("segment");
            assertThat(d.hasPosition()).isTrue();
            assertThat(d.column()).isEqualTo(column);
            assertThat(d.message()).contains(message);
        });
        assertThat(result.format())
                .startsWith("TEST_RULE:segment:1:" + column + ": error: ")
                .contains("| " + segment);
    }

    @Test
    void anAddedPayeeHasNoAmountInItsSegmentEither() {
        assertThat(withSegment(Checkpoint.ADD_PAYEE, "device.is_new", "txn.amount > 1")
                        .format())
                .contains("not available at checkpoint ADD_PAYEE");
    }

    @Test
    void reportsBothTexts() {
        assertThat(withSegment(Checkpoint.PAYMENT, "txn.amount >", "count(user, 1h) > 1")
                        .diagnostics())
                .extracting(Diagnostic::field)
                .containsExactly(null, "segment");
    }

    @Test
    void limitsASegmentLikeACondition() {
        assertThat(withSegment("true" + " ".repeat(RuleCompiler.MAX_CONDITION_LENGTH))
                        .format())
                .contains("segment is too long");
        assertThat(withSegment(String.join(
                                " || ",
                                Arrays.stream(new String[RuleCompiler.MAX_NODES])
                                        .map(_ -> "payee.is_new")
                                        .toList()))
                        .format())
                .contains("segment is too complex");
    }

    @Test
    void warnsAboutASegmentThatNeverChanges() {
        CompileResult result = withSegment("1 > 2");
        assertThat(result.isSuccess()).isTrue();
        assertThat(result.compiled().warnings()).singleElement().satisfies(d -> {
            assertThat(d.field()).isEqualTo("segment");
            assertThat(d.message()).startsWith("segment is always false");
        });
    }
}
