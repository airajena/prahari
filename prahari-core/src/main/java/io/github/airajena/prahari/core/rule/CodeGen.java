package io.github.airajena.prahari.core.rule;

import java.util.Set;
import org.agrona.collections.LongHashSet;

/**
 * Stage 4: turns a checked tree into a tree of small lambda objects (spec §9.4).
 *
 * <p>Each node becomes one lambda that calls its children's lambdas. Constants, slot numbers and
 * list sets are captured once here, so evaluating reads arrays and does arithmetic, nothing more.
 * No rule text is read per request and no bytecode is generated; the JIT inlines small lambda trees
 * well.
 */
final class CodeGen {

    @FunctionalInterface
    interface BoolNode {
        boolean eval(Facts f);
    }

    @FunctionalInterface
    interface LongNode {
        long eval(Facts f);
    }

    @FunctionalInterface
    interface StrNode {
        String eval(Facts f);
    }

    private CodeGen() {}

    static BoolNode bool(Expr e) {
        return switch (e) {
            case Expr.Const c -> {
                boolean value = c.value() != 0;
                yield f -> value;
            }
            case Expr.Slot s -> {
                int slot = s.slot();
                yield f -> f.getBool(slot);
            }
            case Expr.Not n -> {
                BoolNode x = bool(n.operand());
                yield f -> !x.eval(f);
            }
            case Expr.And a -> {
                BoolNode l = bool(a.left());
                BoolNode r = bool(a.right());
                yield f -> l.eval(f) && r.eval(f); // Java's && short-circuits, as the spec requires (§6.2)
            }
            case Expr.Or o -> {
                BoolNode l = bool(o.left());
                BoolNode r = bool(o.right());
                yield f -> l.eval(f) || r.eval(f);
            }
            case Expr.Compare c -> compare(c);
            case Expr.BoolEq b -> {
                BoolNode l = bool(b.left());
                BoolNode r = bool(b.right());
                yield b.negate() ? f -> l.eval(f) != r.eval(f) : f -> l.eval(f) == r.eval(f);
            }
            case Expr.StrEq s -> {
                StrNode l = str(s.left());
                StrNode r = str(s.right());
                yield s.negate()
                        ? f -> !l.eval(f).equals(r.eval(f))
                        : f -> l.eval(f).equals(r.eval(f));
            }
            case Expr.InLongs in -> {
                LongNode value = lng(in.value());
                LongHashSet set = new LongHashSet(in.items().length);
                for (long item : in.items()) {
                    set.add(item);
                }
                yield f -> set.contains(value.eval(f));
            }
            case Expr.InStrings in -> {
                StrNode value = str(in.value());
                Set<String> set = Set.copyOf(in.items());
                yield f -> set.contains(value.eval(f));
            }
            default -> throw new IllegalArgumentException("not a Boolean expression: " + e);
        };
    }

    private static BoolNode compare(Expr.Compare c) {
        LongNode l = lng(c.left());
        LongNode r = lng(c.right());
        return switch (c.op()) {
            case EQ -> f -> l.eval(f) == r.eval(f);
            case NE -> f -> l.eval(f) != r.eval(f);
            case LT -> f -> l.eval(f) < r.eval(f);
            case LE -> f -> l.eval(f) <= r.eval(f);
            case GT -> f -> l.eval(f) > r.eval(f);
            case GE -> f -> l.eval(f) >= r.eval(f);
        };
    }

    static LongNode lng(Expr e) {
        return switch (e) {
            case Expr.Const c -> {
                long value = c.value();
                yield f -> value;
            }
            case Expr.Slot s -> {
                int slot = s.slot();
                yield f -> f.getLong(slot);
            }
            case Expr.Neg n -> {
                LongNode x = lng(n.operand());
                yield f -> RuleMath.neg(x.eval(f));
            }
            case Expr.Arith a -> {
                LongNode l = lng(a.left());
                LongNode r = lng(a.right());
                yield switch (a.op()) {
                    case ADD -> f -> RuleMath.add(l.eval(f), r.eval(f));
                    case SUB -> f -> RuleMath.sub(l.eval(f), r.eval(f));
                    case MUL -> f -> RuleMath.mul(l.eval(f), r.eval(f));
                    case DIV -> f -> RuleMath.div(l.eval(f), r.eval(f));
                };
            }
            case Expr.ScaleMul m -> {
                LongNode x = lng(m.value());
                long factor = m.scaledFactor();
                yield f -> RuleMath.scale(x.eval(f), factor);
            }
            default -> throw new IllegalArgumentException("not a number expression: " + e);
        };
    }

    static StrNode str(Expr e) {
        return switch (e) {
            case Expr.StrConst s -> {
                String value = s.value();
                yield f -> value;
            }
            case Expr.StrSlot s -> {
                int slot = s.slot();
                yield f -> f.getString(slot);
            }
            default -> throw new IllegalArgumentException("not a String expression: " + e);
        };
    }
}
