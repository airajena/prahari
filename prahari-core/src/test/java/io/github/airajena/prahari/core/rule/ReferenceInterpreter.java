package io.github.airajena.prahari.core.rule;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;

/**
 * A deliberately slow, obvious evaluator for checked trees, used only to test the compiled lambdas
 * (test plan TS-03-A).
 *
 * <p>It does arithmetic in unbounded {@link BigInteger} and only then asks "does the result fit in
 * a long?", which is the language's definition of overflow. Division uses {@link BigDecimal} with
 * HALF_UP rounding, the textbook "nearest, halves away from zero". It shares no arithmetic code
 * with {@link RuleMath}, so a bug in one shows up as a disagreement.
 */
final class ReferenceInterpreter {

    private static final BigInteger MIN = BigInteger.valueOf(Long.MIN_VALUE);
    private static final BigInteger MAX = BigInteger.valueOf(Long.MAX_VALUE);

    private static final class Overflow extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    private ReferenceInterpreter() {}

    static RuleResult evaluate(Expr e, Facts f) {
        try {
            return bool(e, f) ? RuleResult.MATCH : RuleResult.NO_MATCH;
        } catch (Overflow o) {
            return RuleResult.ERROR;
        }
    }

    private static boolean bool(Expr e, Facts f) {
        return switch (e) {
            case Expr.Const c -> c.value() != 0;
            case Expr.Slot s -> f.getLong(s.slot()) != 0;
            case Expr.Not n -> !bool(n.operand(), f);
            case Expr.And a -> bool(a.left(), f) && bool(a.right(), f);
            case Expr.Or o -> bool(o.left(), f) || bool(o.right(), f);
            case Expr.Compare c -> {
                int cmp = num(c.left(), f).compareTo(num(c.right(), f));
                yield switch (c.op()) {
                    case EQ -> cmp == 0;
                    case NE -> cmp != 0;
                    case LT -> cmp < 0;
                    case LE -> cmp <= 0;
                    case GT -> cmp > 0;
                    case GE -> cmp >= 0;
                };
            }
            case Expr.BoolEq b -> (bool(b.left(), f) == bool(b.right(), f)) != b.negate();
            case Expr.StrEq s -> str(s.left(), f).equals(str(s.right(), f)) != s.negate();
            case Expr.InLongs in -> {
                BigInteger v = num(in.value(), f);
                boolean found = false;
                for (long item : in.items()) {
                    found |= v.equals(BigInteger.valueOf(item));
                }
                yield found;
            }
            case Expr.InStrings in -> in.items().contains(str(in.value(), f));
            default -> throw new IllegalArgumentException(e.toString());
        };
    }

    private static BigInteger num(Expr e, Facts f) {
        return switch (e) {
            case Expr.Const c -> BigInteger.valueOf(c.value());
            case Expr.Slot s -> BigInteger.valueOf(f.getLong(s.slot()));
            case Expr.Neg n -> fit(num(n.operand(), f).negate());
            case Expr.Arith a -> {
                BigInteger l = num(a.left(), f);
                BigInteger r = num(a.right(), f);
                yield switch (a.op()) {
                    case ADD -> fit(l.add(r));
                    case SUB -> fit(l.subtract(r));
                    case MUL -> fit(l.multiply(r));
                    case DIV -> divide(l, r);
                };
            }
            case Expr.ScaleMul m -> {
                BigInteger product = fit(num(m.value(), f).multiply(BigInteger.valueOf(m.scaledFactor())));
                yield divide(product, BigInteger.valueOf(10_000));
            }
            default -> throw new IllegalArgumentException(e.toString());
        };
    }

    private static BigInteger divide(BigInteger l, BigInteger r) {
        if (r.signum() == 0) {
            throw new Overflow();
        }
        return fit(new BigDecimal(l)
                .divide(new BigDecimal(r), 0, RoundingMode.HALF_UP)
                .toBigIntegerExact());
    }

    private static String str(Expr e, Facts f) {
        return switch (e) {
            case Expr.StrConst s -> s.value();
            case Expr.StrSlot s -> f.getString(s.slot());
            default -> throw new IllegalArgumentException(e.toString());
        };
    }

    private static BigInteger fit(BigInteger v) {
        if (v.compareTo(MIN) < 0 || v.compareTo(MAX) > 0) {
            throw new Overflow();
        }
        return v;
    }
}
