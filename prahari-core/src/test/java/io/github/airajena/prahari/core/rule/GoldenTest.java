package io.github.airajena.prahari.core.rule;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.airajena.prahari.core.Checkpoint;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/**
 * Golden tests (test plan TS-03 part 1): every {@code .rule} file in {@code rules/golden} is
 * compiled and the output compared with its {@code .expected} file.
 *
 * <p>A {@code .rule} file has optional headers, a {@code ---} line, then the condition exactly as
 * an analyst would write it (line numbers in messages count from the condition's first line):
 *
 * <pre>
 * id: ATO_X                      (default: &lt;rule&gt;)
 * checkpoint: ADD_PAYEE          (default: PAYMENT)
 * expect: MATCH txn.amount=1000001 device.is_new=true
 * ---
 * device.is_new &amp;&amp; txn.amount &gt; 10000
 * </pre>
 *
 * <p>For a valid rule the {@code .expected} file holds the printed syntax tree, the checked tree
 * and the feature plan, and each {@code expect} line is evaluated on its facts (unset facts take
 * their missing value). For an invalid rule it holds the exact error text.
 *
 * <p>After an intended change, regenerate with {@code ./gradlew :prahari-core:test -PupdateGolden}
 * and review the diff: the diff is the review.
 */
class GoldenTest {

    private static final Path DIR = Path.of("src/test/resources/rules/golden");
    private static final boolean UPDATE = Boolean.getBoolean("prahari.updateGolden");

    @TestFactory
    Stream<DynamicTest> goldenFiles() throws IOException {
        List<Path> files;
        try (Stream<Path> list = Files.list(DIR)) {
            files = list.filter(p -> p.toString().endsWith(".rule")).sorted().toList();
        }
        assertThat(files).as("golden files").hasSizeGreaterThan(50);
        return files.stream().map(f -> DynamicTest.dynamicTest(f.getFileName().toString(), () -> run(f)));
    }

    private static void run(Path ruleFile) throws IOException {
        String content = Files.readString(ruleFile, StandardCharsets.UTF_8);
        int split = content.indexOf("---\n");
        Map<String, String> headers = new HashMap<>();
        List<String> expects = new ArrayList<>();
        for (String line : content.substring(0, split).split("\n")) {
            if (line.isBlank()) {
                continue;
            }
            int colon = line.indexOf(':');
            String key = line.substring(0, colon).trim();
            String value = line.substring(colon + 1).trim();
            if (key.equals("expect")) {
                expects.add(value);
            } else {
                headers.put(key, value);
            }
        }
        String condition = content.substring(split + 4);
        if (condition.endsWith("\n")) {
            condition = condition.substring(0, condition.length() - 1);
        }
        RuleDefinition rule = new RuleDefinition(
                headers.getOrDefault("id", "GOLDEN"),
                Checkpoint.valueOf(headers.getOrDefault("checkpoint", "PAYMENT")),
                condition,
                RuleAction.REVIEW,
                RuleMode.LIVE,
                "golden test");

        CompileResult result = new RuleCompiler().compile(rule);
        String actual = render(result);

        Path expectedFile =
                ruleFile.resolveSibling(ruleFile.getFileName().toString().replace(".rule", ".expected"));
        if (UPDATE) {
            Files.writeString(expectedFile, actual, StandardCharsets.UTF_8);
        }
        assertThat(expectedFile)
                .as("missing %s: run with -PupdateGolden", expectedFile)
                .exists();
        assertThat(actual).isEqualTo(Files.readString(expectedFile, StandardCharsets.UTF_8));

        if (!expects.isEmpty()) {
            assertThat(result.isSuccess()).as("expect lines need a valid rule").isTrue();
        }
        for (String expect : expects) {
            String[] parts = expect.split("\\s+");
            Facts facts = facts(result.compiled(), parts);
            assertThat(result.compiled().evaluate(facts))
                    .as("%s: %s", ruleFile.getFileName(), expect)
                    .isEqualTo(RuleResult.valueOf(parts[0]));
        }
    }

    private static String render(CompileResult result) {
        StringBuilder out = new StringBuilder();
        if (result.isSuccess()) {
            CompiledRule r = result.compiled();
            out.append("syntax:  ").append(r.syntaxTree()).append('\n');
            out.append("checked: ").append(r.checkedTree()).append('\n');
            out.append("plan:    ").append(r.plan()).append('\n');
        }
        if (!result.diagnostics().isEmpty()) {
            out.append(result.format()).append('\n');
        }
        return out.toString();
    }

    /** Builds facts from {@code name=value} words; names are fact names without spaces. */
    private static Facts facts(CompiledRule rule, String[] parts) {
        Map<String, Fact> byName = new HashMap<>();
        for (Fact f : rule.slots().facts()) {
            byName.put(f.name().replace(" ", ""), f);
        }
        Facts facts = rule.slots().newFacts();
        for (int i = 1; i < parts.length; i++) {
            int eq = parts[i].indexOf('=');
            String name = parts[i].substring(0, eq);
            String value = parts[i].substring(eq + 1);
            Fact fact = byName.get(name);
            assertThat(fact)
                    .as("fact '%s' is not read by this rule; known: %s", name, byName.keySet())
                    .isNotNull();
            int slot = rule.slots().slotOf(fact);
            switch (fact.type()) {
                case BOOLEAN -> facts.setBool(slot, Boolean.parseBoolean(value));
                case STRING -> facts.setString(slot, value);
                default -> facts.setLong(slot, Long.parseLong(value));
            }
        }
        return facts;
    }
}
