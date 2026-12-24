package io.github.airajena.prahari.core.rule;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.counter.CounterKind;
import io.github.airajena.prahari.core.counter.CounterSpec;
import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.counter.Window;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;

/**
 * Test plan TS-03 part 4. For thousands of random, well-typed conditions:
 *
 * <ul>
 *   <li><b>TS-03-A:</b> the compiled lambda tree and the slow {@link ReferenceInterpreter} give the
 *       same result (MATCH, NO_MATCH or ERROR) on random facts, including huge values that overflow;
 *   <li><b>TS-03-B:</b> printing the syntax tree and parsing it again gives the same tree;
 *   <li><b>TS-03-C:</b> the feature plan lists exactly the counters and fields the text mentions.
 * </ul>
 *
 * <p>Conditions come from a seeded generator that knows the type of everything it writes, so every
 * generated condition must compile. A failing seed reproduces exactly.
 */
class RuleEvaluationPropertiesTest {

    private static final List<String> STRINGS = List.of("", "P2P", "WALLET", "BILLS");

    @Property(tries = 2_000)
    void compiledRulesAgreeWithTheReferenceAndPlansAreExact(@ForAll long seed) {
        Random random = new Random(seed);
        Generator gen = new Generator(random);
        String condition = gen.bool(4);
        RuleDefinition def =
                new RuleDefinition("PROP_RULE", Checkpoint.PAYMENT, condition, RuleAction.REVIEW, RuleMode.LIVE, "p");
        CompileResult result = new RuleCompiler().compile(def);
        assertThat(result.isSuccess())
                .as("seed %d should compile:%n%s%n%s", seed, condition, result.format())
                .isTrue();
        CompiledRule rule = result.compiled();

        // TS-03-C: exactly the features the generator wrote, not one more, not one fewer.
        assertThat(rule.plan().counters()).containsExactlyInAnyOrderElementsOf(gen.counters);
        assertThat(rule.plan().profileFields())
                .containsExactlyInAnyOrderElementsOf(gen.fields(FeatureField.Source.PROFILE));
        assertThat(rule.plan().requestFields())
                .containsExactlyInAnyOrderElementsOf(gen.fields(FeatureField.Source.REQUEST));

        // TS-03-B: print → parse → print is stable.
        String printed = Printer.print(new Parser(condition).parse());
        assertThat(Printer.print(new Parser(printed).parse())).isEqualTo(printed);

        // TS-03-A: compiled = reference, on many random fact sets.
        for (int i = 0; i < 20; i++) {
            Facts facts = randomFacts(rule.slots(), random);
            assertThat(rule.evaluate(facts))
                    .as("seed %d, facts #%d:%n%s", seed, i, condition)
                    .isEqualTo(ReferenceInterpreter.evaluate(rule.checked(), facts));
        }
    }

    private static Facts randomFacts(FactSlots slots, Random random) {
        Facts facts = slots.newFacts();
        for (Fact fact : slots.facts()) {
            int slot = slots.slotOf(fact);
            switch (fact.type()) {
                case BOOLEAN -> facts.setBool(slot, random.nextBoolean());
                case STRING -> facts.setString(slot, STRINGS.get(random.nextInt(STRINGS.size())));
                default -> facts.setLong(slot, randomLong(random));
            }
        }
        return facts;
    }

    private static long randomLong(Random random) {
        return switch (random.nextInt(6)) {
            case 0 -> 0;
            case 1 -> random.nextInt(20);
            case 2 -> random.nextInt(10_000_000);
            case 3 -> Long.MAX_VALUE - random.nextInt(3);
            case 4 -> random.nextLong();
            default -> 3_037_000_499L + random.nextInt(3); // squares near the overflow line
        };
    }

    /** Writes random well-typed conditions and remembers which features it used. */
    static final class Generator {
        private final Random random;
        final Set<CounterSpec> counters = new HashSet<>();
        private final Set<FeatureField> fields = new HashSet<>();

        Generator(Random random) {
            this.random = random;
        }

        Set<FeatureField> fields(FeatureField.Source source) {
            Set<FeatureField> out = new TreeSet<>();
            fields.stream().filter(f -> f.source() == source).forEach(out::add);
            return out;
        }

        String bool(int depth) {
            if (depth <= 0 || random.nextInt(4) == 0) {
                return boolLeaf();
            }
            return switch (random.nextInt(7)) {
                case 0 -> "(" + bool(depth - 1) + " && " + bool(depth - 1) + ")";
                case 1 -> "(" + bool(depth - 1) + " || " + bool(depth - 1) + ")";
                case 2 -> "!" + bool(depth - 1);
                case 3 -> "(" + bool(depth - 1) + (random.nextBoolean() ? " == " : " != ") + bool(depth - 1) + ")";
                case 4 -> {
                    RuleType t = numericType();
                    yield "(" + listValue(t, depth - 1) + " in [" + literal(t) + ", " + literal(t) + "])";
                }
                default -> {
                    RuleType t = numericType();
                    String op = List.of("==", "!=", "<", "<=", ">", ">=").get(random.nextInt(6));
                    yield "(" + numFact(t, depth - 1) + " " + op + " " + num(t, depth - 1) + ")";
                }
            };
        }

        private String listValue(RuleType t, int depth) {
            return numFact(t, depth);
        }

        private String boolLeaf() {
            return switch (random.nextInt(5)) {
                case 0 ->
                    field(List.of(
                            FeatureField.DEVICE_IS_NEW,
                            FeatureField.PAYEE_IS_NEW,
                            FeatureField.PROFILE_USER_EXISTS,
                            FeatureField.PROFILE_PAYEE_EXISTS,
                            FeatureField.PROFILE_PAYEE_IS_MERCHANT));
                case 1 -> {
                    Window w = window();
                    Checkpoint c = checkpoint();
                    counters.add(new CounterSpec(EntityType.PAYEE, CounterKind.DISTINCT, w, c));
                    yield "saturated(payee, " + w.label() + ", " + c + ")";
                }
                case 2 -> random.nextBoolean() ? "true" : "false";
                case 3 -> {
                    fields.add(FeatureField.TXN_MERCHANT_CATEGORY);
                    yield "(txn.merchant_category in [\"P2P\", \"WALLET\"])";
                }
                default -> {
                    fields.add(FeatureField.TXN_MERCHANT_CATEGORY);
                    yield "(txn.merchant_category " + (random.nextBoolean() ? "==" : "!=") + " \""
                            + STRINGS.get(random.nextInt(STRINGS.size())) + "\")";
                }
            };
        }

        /** Any expression of type t: may be a bare literal. */
        private String num(RuleType t, int depth) {
            return random.nextInt(3) == 0 ? literal(t) : numFact(t, depth);
        }

        /** An expression of type t that reads at least one fact, so literals around it get their type from it. */
        private String numFact(RuleType t, int depth) {
            if (depth <= 0 || random.nextInt(3) == 0) {
                return numLeaf(t);
            }
            return switch (random.nextInt(6)) {
                case 0 -> "(" + numFact(t, depth - 1) + " + " + num(t, depth - 1) + ")";
                case 1 -> "(" + num(t, depth - 1) + " - " + numFact(t, depth - 1) + ")";
                case 2 -> "-" + numFact(t, depth - 1);
                case 3 -> "(" + numFact(t, depth - 1) + " * " + (random.nextInt(7) - 3) + ")";
                case 4 -> "(" + factor() + " * " + numFact(t, depth - 1) + ")";
                default ->
                    "(" + numFact(t, depth - 1) + " / "
                            + (random.nextBoolean() ? numFact(RuleType.INTEGER, depth - 1) : nonZero()) + ")";
            };
        }

        private String numLeaf(RuleType t) {
            if (random.nextBoolean() || counters.size() >= 12) { // stay under 16 counters per rule
                return t == RuleType.MONEY
                        ? field(List.of(
                                FeatureField.TXN_AMOUNT,
                                FeatureField.PROFILE_USER_AVG_AMOUNT_30D,
                                FeatureField.PROFILE_USER_MAX_AMOUNT_30D))
                        : field(List.of(
                                FeatureField.PROFILE_USER_ACCOUNT_AGE_DAYS,
                                FeatureField.PROFILE_USER_TXN_COUNT_30D,
                                FeatureField.PROFILE_PAYEE_ACCOUNT_AGE_DAYS,
                                FeatureField.PROFILE_PAYEE_DISTINCT_PAYERS_30D));
            }
            Window w = window();
            if (t == RuleType.MONEY) {
                boolean pair = random.nextBoolean();
                EntityType e = pair ? EntityType.PAIR : entity();
                counters.add(new CounterSpec(e, CounterKind.SUM, w, Checkpoint.PAYMENT));
                return pair ? "pair_sum(user, payee, " + w.label() + ")" : "sum(" + name(e) + ", " + w.label() + ")";
            }
            Checkpoint c = checkpoint();
            return switch (random.nextInt(3)) {
                case 0 -> {
                    counters.add(new CounterSpec(EntityType.PAIR, CounterKind.COUNT, w, c));
                    yield "pair_count(user, payee, " + w.label() + ", " + c + ")";
                }
                case 1 -> {
                    counters.add(new CounterSpec(EntityType.PAYEE, CounterKind.DISTINCT, w, c));
                    yield "distinct_payers(payee, " + w.label() + ", " + c + ")";
                }
                default -> {
                    EntityType e = entity();
                    counters.add(new CounterSpec(e, CounterKind.COUNT, w, c));
                    yield "count(" + name(e) + ", " + w.label() + ", " + c + ")";
                }
            };
        }

        private String field(List<FeatureField> choices) {
            FeatureField f = choices.get(random.nextInt(choices.size()));
            fields.add(f);
            return f.fieldName();
        }

        private String literal(RuleType t) {
            long whole = switch (random.nextInt(4)) {
                case 0 -> 0;
                case 1 -> random.nextInt(100);
                case 2 -> random.nextInt(1_000_000);
                default -> 92_233_720_368_547_758L; // ₹ this many is right at the paise limit
            };
            String sign = random.nextInt(5) == 0 ? "-" : "";
            if (t == RuleType.MONEY && whole < 1_000_000 && random.nextBoolean()) {
                return sign + whole + "." + String.format("%02d", random.nextInt(100));
            }
            return sign + whole;
        }

        private String factor() {
            return random.nextInt(4) + "." + random.nextInt(10_000);
        }

        private String nonZero() {
            return Integer.toString(1 + random.nextInt(9));
        }

        private RuleType numericType() {
            return random.nextBoolean() ? RuleType.MONEY : RuleType.INTEGER;
        }

        private Window window() {
            return Window.values()[random.nextInt(3)];
        }

        private Checkpoint checkpoint() {
            return Checkpoint.values()[random.nextInt(2)];
        }

        private EntityType entity() {
            return List.of(EntityType.USER, EntityType.DEVICE, EntityType.PAYEE).get(random.nextInt(3));
        }

        private static String name(EntityType e) {
            return e.name().toLowerCase(java.util.Locale.ROOT);
        }
    }
}
