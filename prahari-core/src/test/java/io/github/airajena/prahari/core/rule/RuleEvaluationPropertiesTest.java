package io.github.airajena.prahari.core.rule;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.airajena.prahari.core.Checkpoint;
import java.util.Random;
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

    @Property(tries = 2_000)
    void compiledRulesAgreeWithTheReferenceAndPlansAreExact(@ForAll long seed) {
        Random random = new Random(seed);
        RuleGenerator gen = new RuleGenerator(random);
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
        assertThat(rule.plan().storedFields())
                .containsExactlyInAnyOrderElementsOf(
                        gen.fields(FeatureField.Source.PROFILE, FeatureField.Source.BLOCKLIST));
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
                case STRING ->
                    facts.setString(slot, RuleGenerator.STRINGS.get(random.nextInt(RuleGenerator.STRINGS.size())));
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
}
