package io.github.airajena.prahari.core.rule;

import java.util.List;

/**
 * A rule ready to run: its definition, its lambda tree, the facts it needs and any compile
 * warnings. Immutable and safe to share between request threads.
 */
public final class CompiledRule {

    private final RuleDefinition definition;
    private final Node syntaxTree;
    private final Expr checked;
    private final CodeGen.BoolNode condition;
    private final FeaturePlan plan;
    private final FactSlots slots;
    private final List<Diagnostic> warnings;

    CompiledRule(
            RuleDefinition definition,
            Node syntaxTree,
            Expr checked,
            CodeGen.BoolNode condition,
            FeaturePlan plan,
            FactSlots slots,
            List<Diagnostic> warnings) {
        this.definition = definition;
        this.syntaxTree = syntaxTree;
        this.checked = checked;
        this.condition = condition;
        this.plan = plan;
        this.slots = slots;
        this.warnings = List.copyOf(warnings);
    }

    /**
     * Evaluates the condition on one request's facts. Reads only; never writes the facts, never
     * allocates. Overflow or division by zero gives {@link RuleResult#ERROR} (spec §8.4).
     */
    public RuleResult evaluate(Facts facts) {
        try {
            return condition.eval(facts) ? RuleResult.MATCH : RuleResult.NO_MATCH;
        } catch (EvalError e) {
            return RuleResult.ERROR;
        }
    }

    public String id() {
        return definition.id();
    }

    public RuleDefinition definition() {
        return definition;
    }

    public FeaturePlan plan() {
        return plan;
    }

    /** Where this rule's facts live in {@link Facts}. Shared by every rule of one rule set. */
    public FactSlots slots() {
        return slots;
    }

    public List<Diagnostic> warnings() {
        return warnings;
    }

    /** The syntax tree printed with full parentheses, showing how the condition was grouped. */
    public String syntaxTree() {
        return Printer.print(syntaxTree);
    }

    /** The checked tree, with money in paise and factors as decimals. */
    public String checkedTree() {
        return Expr.print(checked);
    }

    Expr checked() {
        return checked;
    }
}
