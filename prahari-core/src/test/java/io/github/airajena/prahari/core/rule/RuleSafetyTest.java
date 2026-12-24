package io.github.airajena.prahari.core.rule;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.airajena.prahari.core.Checkpoint;
import java.lang.management.ManagementFactory;
import java.util.List;
import java.util.concurrent.TimeUnit;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * FR-30 and NFR-11: no input can crash, hang or escape the compiler, and evaluation only reads.
 *
 * <p>The fuzz properties throw random characters and random token sequences at the compiler; the
 * deterministic tests try the classic attacks on parsers (deep nesting, huge input) and inputs
 * that look like code in other expression languages.
 */
@Timeout(value = 2, unit = TimeUnit.MINUTES)
class RuleSafetyTest {

    private final RuleCompiler compiler = new RuleCompiler();

    private CompileResult compile(String condition) {
        return compiler.compile(new RuleDefinition(
                "FUZZ_RULE", Checkpoint.PAYMENT, condition, RuleAction.REVIEW, RuleMode.LIVE, "fuzz"));
    }

    /** The compiler must answer, never throw; a failure must be an error with a real position. */
    private void assertHandled(String condition) {
        CompileResult result = compile(condition);
        if (!result.isSuccess()) {
            assertThat(result.diagnostics()).anyMatch(Diagnostic::isError);
            assertThat(result.diagnostics()).allMatch(d -> d.line() >= 1 && d.column() >= 1);
            assertThat(result.format()).isNotBlank();
        }
    }

    @Property(tries = 3_000)
    void randomCharactersNeverCrashTheCompiler(@ForAll("characterSoup") String condition) {
        assertHandled(condition);
    }

    @Property(tries = 3_000)
    void randomTokenSequencesNeverCrashTheCompiler(@ForAll("tokenSoup") String condition) {
        assertHandled(condition);
    }

    @Provide
    Arbitrary<String> characterSoup() {
        return Arbitraries.strings()
                .withChars("txnamoucdevipsrly_.0123456789 \t\n()[],+-*/!<>=&|#\"\\@₹")
                .ofMaxLength(200);
    }

    @Provide
    Arbitrary<String> tokenSoup() {
        return Arbitraries.of(
                        "txn.amount",
                        "device.is_new",
                        "count",
                        "(",
                        ")",
                        "[",
                        "]",
                        ",",
                        "user",
                        "payee",
                        "1h",
                        "30m",
                        "&&",
                        "||",
                        "!",
                        "-",
                        "+",
                        "*",
                        "/",
                        "==",
                        "<",
                        ">=",
                        "in",
                        "true",
                        "5",
                        "1.5",
                        "99.505",
                        "\"P2P\"",
                        "PAYMENT",
                        "ADD_PAYEE",
                        "sum",
                        "distinct_payers",
                        "saturated",
                        "pair_count",
                        ".",
                        "#c\n",
                        "0",
                        "10_000")
                .list()
                .ofMaxSize(40)
                .map(tokens -> String.join(" ", tokens));
    }

    @ParameterizedTest
    @ValueSource(ints = {33, 1_000, 3_990, 100_000})
    void deepNestingIsAnErrorNotAStackOverflow(int depth) {
        for (String condition : List.of(
                "(".repeat(depth) + "true" + ")".repeat(depth),
                "!".repeat(depth) + "true",
                "-".repeat(depth) + "1 > 0",
                "(".repeat(depth),
                "txn.amount > " + "(".repeat(depth) + "1")) {
            CompileResult result = compile(condition);
            assertThat(result.isSuccess()).as("depth %d", depth).isFalse();
        }
    }

    @Test
    void longFlatChainsHitTheNodeLimitWithoutRecursionTrouble() {
        String chain = String.join(" && ", java.util.Collections.nCopies(400, "true"));
        CompileResult result = compile(chain);
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.format()).contains("nodes (the limit is 200)");
    }

    @Test
    void hugeInputIsRejectedBeforeParsing() {
        CompileResult result = compile("device.is_new || ".repeat(100_000) + "true");
        assertThat(result.format()).contains("condition is too long");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "T(java.lang.Runtime).getRuntime().exec('rm -rf /')",
                "java.lang.System.exit(0)",
                "txn.amount.getClass().forName('x')",
                "new java.io.File('/etc/passwd')",
                "#{T(java.lang.Runtime)}",
                "${jndi:ldap://example.invalid/x}",
                "@java.lang.Math@max(1, 2) > 0",
                "Runtime.getRuntime()",
                "txn['amount'] > 1",
                "x = 1",
                "while (true) {}",
                "eval(\"1\") > 0"
            })
    void codeFromOtherExpressionLanguagesIsRejected(String condition) {
        assertThat(compile(condition).isSuccess()).isFalse();
    }

    @Test
    void evaluationNeverWritesToFactsAndNeverAllocates() {
        CompiledRule rule = compile("""
                        (txn.amount > 1.5 * profile.user.avg_amount_30d || txn.merchant_category in ["P2P", "WALLET"])
                          && txn.amount in [1, 2, 5]
                          && sum(user, 1h) / count(user, 1h) < 50
                          && !saturated(payee, 1h)
                        """).compiled();
        FactSlots slots = rule.slots();
        Facts facts = slots.newFacts();
        int amount = slots.slotOf(new Fact.Field(FeatureField.TXN_AMOUNT));
        int category = slots.slotOf(new Fact.Field(FeatureField.TXN_MERCHANT_CATEGORY));
        facts.setLong(amount, 500);
        facts.setString(category, "P2P");
        List<Fact> all = slots.facts();
        long[] before = all.stream()
                .filter(f -> f.type() != RuleType.STRING)
                .mapToLong(f -> facts.getLong(slots.slotOf(f)))
                .toArray();

        // count is 0, so the division raises ERROR: that path must not allocate either.
        assertThat(rule.evaluate(facts)).isEqualTo(RuleResult.ERROR);

        com.sun.management.ThreadMXBean threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        threads.getCurrentThreadAllocatedBytes(); // the first call allocates inside the JDK; don't count it
        // Warm-up: one-time constant resolution and JIT tier changes allocate; steady state must not.
        for (int i = 0; i < 300_000; i++) {
            rule.evaluate(facts);
        }
        long start = threads.getCurrentThreadAllocatedBytes();
        for (int i = 0; i < 100_000; i++) {
            rule.evaluate(facts);
        }
        assertThat(threads.getCurrentThreadAllocatedBytes() - start)
                .as("bytes allocated by 100,000 evaluations")
                .isZero();

        long[] after = all.stream()
                .filter(f -> f.type() != RuleType.STRING)
                .mapToLong(f -> facts.getLong(slots.slotOf(f)))
                .toArray();
        assertThat(after).isEqualTo(before);
        assertThat(facts.getString(category)).isEqualTo("P2P");
    }
}
