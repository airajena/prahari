package io.github.airajena.prahari.core.rule;

import java.math.BigDecimal;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

/**
 * The checked tree: what the type checker produces and the code generator consumes.
 *
 * <p>Every node has a type, names are resolved to fact slots, and number literals are already
 * converted (rupees to paise, factors scaled by 10,000). Nothing here can fail to type-check.
 */
sealed interface Expr {

    RuleType type();

    /** A Money, Integer or Boolean constant (Booleans as 0 or 1). */
    record Const(RuleType type, long value) implements Expr {}

    record StrConst(String value) implements Expr {
        @Override
        public RuleType type() {
            return RuleType.STRING;
        }
    }

    /** Reads a Money, Integer or Boolean fact from the {@code long[]} of {@link Facts}. */
    record Slot(RuleType type, int slot, Fact fact) implements Expr {}

    record StrSlot(int slot, Fact fact) implements Expr {
        @Override
        public RuleType type() {
            return RuleType.STRING;
        }
    }

    record Neg(RuleType type, Expr operand) implements Expr {}

    enum ArithOp {
        ADD("+"),
        SUB("-"),
        MUL("*"),
        DIV("/");

        final String symbol;

        ArithOp(String symbol) {
            this.symbol = symbol;
        }
    }

    /** Exact arithmetic; DIV rounds half away from zero (spec §5.4). */
    record Arith(ArithOp op, RuleType type, Expr left, Expr right) implements Expr {}

    /** {@code value × factor}, the factor stored scaled by 10,000 (spec §5.4). */
    record ScaleMul(RuleType type, Expr value, long scaledFactor) implements Expr {}

    enum CompareOp {
        EQ("=="),
        NE("!="),
        LT("<"),
        LE("<="),
        GT(">"),
        GE(">=");

        final String symbol;

        CompareOp(String symbol) {
            this.symbol = symbol;
        }
    }

    /** Compares two Money or two Integer values. */
    record Compare(CompareOp op, Expr left, Expr right) implements Expr {
        @Override
        public RuleType type() {
            return RuleType.BOOLEAN;
        }
    }

    record BoolEq(boolean negate, Expr left, Expr right) implements Expr {
        @Override
        public RuleType type() {
            return RuleType.BOOLEAN;
        }
    }

    record StrEq(boolean negate, Expr left, Expr right) implements Expr {
        @Override
        public RuleType type() {
            return RuleType.BOOLEAN;
        }
    }

    record Not(Expr operand) implements Expr {
        @Override
        public RuleType type() {
            return RuleType.BOOLEAN;
        }
    }

    record And(Expr left, Expr right) implements Expr {
        @Override
        public RuleType type() {
            return RuleType.BOOLEAN;
        }
    }

    record Or(Expr left, Expr right) implements Expr {
        @Override
        public RuleType type() {
            return RuleType.BOOLEAN;
        }
    }

    /** Membership in a fixed list of Money or Integer values (distinct, sorted). */
    record InLongs(Expr value, long[] items) implements Expr {
        @Override
        public RuleType type() {
            return RuleType.BOOLEAN;
        }
    }

    record InStrings(Expr value, List<String> items) implements Expr {
        @Override
        public RuleType type() {
            return RuleType.BOOLEAN;
        }
    }

    /**
     * Prints the checked tree with literals as the engine sees them: money in paise with a {@code p}
     * suffix, factors as decimals with an {@code f} suffix. Used by golden files.
     */
    static String print(Expr e) {
        return switch (e) {
            case Const c ->
                switch (c.type()) {
                    case MONEY -> c.value() + "p";
                    case BOOLEAN -> Boolean.toString(c.value() != 0);
                    default -> Long.toString(c.value());
                };
            case StrConst s -> Printer.quote(s.value());
            case Slot s -> s.fact().name();
            case StrSlot s -> s.fact().name();
            case Neg n -> "-" + print(n.operand());
            case Arith a -> "(" + print(a.left()) + " " + a.op().symbol + " " + print(a.right()) + ")";
            case ScaleMul m ->
                "(" + print(m.value()) + " * "
                        + BigDecimal.valueOf(m.scaledFactor(), 4)
                                .stripTrailingZeros()
                                .toPlainString() + "f)";
            case Compare c -> "(" + print(c.left()) + " " + c.op().symbol + " " + print(c.right()) + ")";
            case BoolEq b -> "(" + print(b.left()) + (b.negate() ? " != " : " == ") + print(b.right()) + ")";
            case StrEq s -> "(" + print(s.left()) + (s.negate() ? " != " : " == ") + print(s.right()) + ")";
            case Not n -> "!" + print(n.operand());
            case And a -> "(" + print(a.left()) + " && " + print(a.right()) + ")";
            case Or o -> "(" + print(o.left()) + " || " + print(o.right()) + ")";
            case InLongs in -> {
                String suffix = in.value().type() == RuleType.MONEY ? "p" : "";
                yield "(" + print(in.value()) + " in ["
                        + LongStream.of(in.items()).mapToObj(v -> v + suffix).collect(Collectors.joining(", ")) + "])";
            }
            case InStrings in ->
                "(" + print(in.value()) + " in ["
                        + in.items().stream().map(Printer::quote).collect(Collectors.joining(", ")) + "])";
        };
    }
}
