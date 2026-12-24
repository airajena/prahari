package io.github.airajena.prahari.core.rule;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Compiles rules: lexer, parser, type checker, code generator, feature plan (spec §9). Depends on
 * no framework and is safe to call from any thread.
 */
public final class RuleCompiler {

    /** The language version this compiler implements (spec §15). */
    public static final int LANGUAGE_VERSION = 1;

    public static final int MAX_CONDITION_LENGTH = 4_000;
    public static final int MAX_NODES = 200;
    public static final int MAX_COUNTERS_PER_RULE = 16;
    public static final int MAX_DESCRIPTION_LENGTH = 500;

    private static final Pattern ID = Pattern.compile("[A-Z][A-Z0-9_]{2,63}");
    private static final Facts NO_FACTS = new Facts(0, 0);

    /** Compiles one rule on its own, for example to validate it before saving. */
    public CompileResult compile(RuleDefinition rule) {
        return compile(rule, new FactSlots());
    }

    /** Compiles one rule, assigning its facts slots in {@code slots}, which a whole rule set shares. */
    CompileResult compile(RuleDefinition rule, FactSlots slots) {
        List<Diagnostic> diagnostics = new ArrayList<>(checkFields(rule));
        CompiledRule compiled = null;
        String condition = rule.condition();
        if (condition == null) {
            diagnostics.add(Diagnostic.field("condition", "is required"));
        } else if (condition.length() > MAX_CONDITION_LENGTH) {
            diagnostics.add(Diagnostic.limit("condition is too long: " + condition.length()
                    + " characters (the limit is " + MAX_CONDITION_LENGTH + ")"));
        } else {
            compiled = compileCondition(rule, condition, slots, diagnostics);
        }
        boolean failed = diagnostics.stream().anyMatch(Diagnostic::isError);
        return new CompileResult(rule, failed ? null : compiled, diagnostics);
    }

    private static CompiledRule compileCondition(
            RuleDefinition rule, String condition, FactSlots slots, List<Diagnostic> diagnostics) {
        Node tree;
        Parser parser = new Parser(condition);
        try {
            tree = parser.parse();
        } catch (CompileException e) {
            diagnostics.add(e.diagnostic());
            return null;
        }
        if (parser.nodeCount() > MAX_NODES) {
            diagnostics.add(Diagnostic.limit("condition is too complex: " + parser.nodeCount() + " nodes (the limit is "
                    + MAX_NODES + "). Split it into several rules"));
            return null;
        }

        TypeChecker checker = new TypeChecker(rule.checkpoint(), slots);
        Expr checked = checker.checkCondition(tree);
        diagnostics.addAll(checker.diagnostics());
        if (checked == null) {
            return null;
        }

        FeaturePlan plan = FeaturePlan.of(checker.facts());
        if (plan.counters().size() > MAX_COUNTERS_PER_RULE) {
            diagnostics.add(Diagnostic.limit("rule uses " + plan.counters().size()
                    + " different counters (the limit is " + MAX_COUNTERS_PER_RULE + "). Split it into several rules"));
            return null;
        }

        CodeGen.BoolNode node = CodeGen.bool(checked);
        List<Diagnostic> warnings = new ArrayList<>();
        if (checker.facts().isEmpty()) {
            // Reads no fact at all, so the answer never changes. Work it out now and say so (spec W1).
            try {
                warnings.add(Diagnostic.warning(
                        tree.span(),
                        "condition is always " + node.eval(NO_FACTS) + ". Did you mean to compare a field?"));
            } catch (EvalError e) {
                diagnostics.add(Diagnostic.error(
                        tree.span(), "this condition can never be computed: it overflows or" + " divides by zero"));
                return null;
            }
        }
        diagnostics.addAll(warnings);
        return new CompiledRule(rule, tree, checked, node, plan, slots, warnings);
    }

    private static List<Diagnostic> checkFields(RuleDefinition rule) {
        List<Diagnostic> problems = new ArrayList<>();
        String id = rule.id();
        if (id == null || !ID.matcher(id).matches()) {
            problems.add(Diagnostic.field(
                    "id",
                    "must be 3 to 64 characters: an uppercase letter, then uppercase" + " letters, digits or '_'"));
        } else if (id.startsWith("FALLBACK_")) {
            problems.add(Diagnostic.field(
                    "id", "must not start with FALLBACK_, which is reserved for fallback reason" + " codes"));
        }
        String description = rule.description();
        if (description == null || description.isBlank() || description.length() > MAX_DESCRIPTION_LENGTH) {
            problems.add(Diagnostic.field("description", "must be 1 to " + MAX_DESCRIPTION_LENGTH + " characters"));
        }
        return problems;
    }
}
