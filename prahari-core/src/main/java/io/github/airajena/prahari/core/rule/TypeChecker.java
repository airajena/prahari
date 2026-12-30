package io.github.airajena.prahari.core.rule;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.counter.CounterSpec;
import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.counter.Window;
import io.github.airajena.prahari.core.rule.Expr.ArithOp;
import io.github.airajena.prahari.core.rule.Expr.CompareOp;
import io.github.airajena.prahari.core.rule.Token.Type;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/**
 * Stage 3: resolves names, checks types and converts literals, turning the syntax tree into a
 * checked {@link Expr} tree (spec §9.3).
 *
 * <p><b>Number literals have no type of their own.</b> {@code 10000} is rupees next to Money, a
 * count next to an Integer, and a factor when it has a decimal point and sits in a {@code *}. So the
 * checker keeps a literal as an exact {@link BigDecimal} ({@link Lit}) until it meets its neighbour,
 * and only then converts it. Literal-only arithmetic like {@code 2 * 3} is folded exactly while
 * waiting.
 *
 * <p>Unlike the parser, the checker keeps going after an error and reports up to {@link
 * #MAX_ERRORS}. A failed subtree becomes {@link Bad}, which never causes a second message.
 */
final class TypeChecker {

    static final int MAX_ERRORS = 20;

    private final Checkpoint checkpoint;
    private final FactSlots slots;
    private final boolean segment;
    private final List<Diagnostic> diagnostics = new ArrayList<>();
    private final Set<Fact> facts = new LinkedHashSet<>();
    private int errorCount;

    /** The result of checking one subtree. */
    private sealed interface Typed {
        Span span();
    }

    /** A checked expression. */
    private record Ok(Expr expr, Span span) implements Typed {
        RuleType type() {
            return expr.type();
        }
    }

    /** A number literal still waiting for its type; {@code decimal} if written with a decimal point. */
    private record Lit(BigDecimal value, String text, boolean decimal, Span span) implements Typed {}

    /** A subtree that already produced an error. */
    private record Bad(Span span) implements Typed {}

    TypeChecker(Checkpoint checkpoint, FactSlots slots) {
        this(checkpoint, slots, false);
    }

    private TypeChecker(Checkpoint checkpoint, FactSlots slots, boolean segment) {
        this.checkpoint = checkpoint;
        this.slots = slots;
        this.segment = segment;
    }

    /** Checks a segment, which may only read what the request itself says (spec §12.5). */
    static TypeChecker forSegment(Checkpoint checkpoint, FactSlots slots) {
        return new TypeChecker(checkpoint, slots, true);
    }

    /** What the checked text is called in messages. */
    String what() {
        return segment ? "segment" : "condition";
    }

    /** Checks a whole condition. Returns {@code null} if there were errors (see {@link #diagnostics()}). */
    Expr checkCondition(Node root) {
        Typed t = check(root);
        if (t instanceof Lit) {
            error(root.span(), "the " + what() + " must be true or false (Boolean), but this expression is a number");
        } else if (t instanceof Ok ok && ok.type() != RuleType.BOOLEAN) {
            error(
                    root.span(),
                    "the " + what() + " must be true or false (Boolean), but this expression is "
                            + ok.type().label());
        }
        return errorCount == 0 && t instanceof Ok ok ? ok.expr() : null;
    }

    List<Diagnostic> diagnostics() {
        return diagnostics;
    }

    /** Every fact the checked condition reads. */
    Set<Fact> facts() {
        return facts;
    }

    private Typed check(Node node) {
        return switch (node) {
            case Node.Number n -> new Lit(n.value(), n.text(), n.text().contains("."), n.span());
            case Node.Text t -> new Ok(new Expr.StrConst(t.value()), t.span());
            case Node.Bool b -> new Ok(new Expr.Const(RuleType.BOOLEAN, b.value() ? 1 : 0), b.span());
            case Node.DurationValue d ->
                error(
                        d.span(),
                        "a window like '" + d.text()
                                + "' can only be used inside a counter function, for example count(user, " + d.text()
                                + ")");
            case Node.FieldRef f -> field(f);
            case Node.Call c -> call(c);
            case Node.Unary u -> unary(u);
            case Node.Binary b -> binary(b);
            case Node.InList in -> inList(in);
        };
    }

    // ---- names ----

    private Typed field(Node.FieldRef ref) {
        FeatureField field = FeatureField.byName(ref.name());
        if (field == null) {
            return error(ref.span(), "unknown field '" + ref.name() + "'" + suggest(ref.name(), FeatureField.names()));
        }
        if (field.paymentOnly() && checkpoint != Checkpoint.PAYMENT) {
            return error(
                    ref.span(),
                    "field '" + ref.name() + "' is not available at checkpoint " + checkpoint
                            + " (it exists only for PAYMENT)");
        }
        if (segment && field.source() != FeatureField.Source.REQUEST) {
            return error(ref.span(), "a segment can only use fields of the request, not '" + ref.name() + "'");
        }
        return new Ok(read(new Fact.Field(field)), ref.span());
    }

    private Typed call(Node.Call call) {
        CounterFunction fn = CounterFunction.byName(call.name());
        if (fn == null) {
            return error(
                    call.nameSpan(),
                    "unknown function '" + call.name() + "'" + suggest(call.name(), CounterFunction.names()));
        }
        String name = fn.fnName + "()";
        if (segment) {
            return error(call.nameSpan(), "a segment can only use fields of the request, not " + name);
        }
        List<Node.Arg> args = call.args();
        int min = fn.minArgs();
        int max = fn.maxArgs();
        if (args.size() < min || args.size() > max) {
            return error(
                    call.nameSpan(),
                    name + " takes " + (min == max ? "" + min : min + " or " + max) + " arguments " + fn.signature()
                            + ", but found " + args.size());
        }

        EntityType entity;
        int next;
        if (fn.shape == CounterFunction.Shape.PAIR) {
            if (!expectName(args.get(0), "user", name, "first") || !expectName(args.get(1), "payee", name, "second")) {
                return new Bad(call.span());
            }
            entity = EntityType.PAIR;
            next = 2;
        } else {
            entity = entity(args.get(0), fn, name);
            if (entity == null) {
                return new Bad(call.span());
            }
            next = 1;
        }

        Window window = window(args.get(next), name, next + 1);
        if (window == null) {
            return new Bad(call.span());
        }

        if (fn.outcome != null) {
            return new Ok(read(new Fact.Counter(new CounterSpec(entity, fn.kind, window, fn.outcome))), call.span());
        }

        Checkpoint counted = checkpoint;
        boolean explicit = args.size() > next + 1;
        Span checkpointSpan = call.nameSpan();
        if (explicit) {
            Node.Arg arg = args.get(next + 1);
            counted = checkpointArg(arg);
            if (counted == null) {
                return new Bad(call.span());
            }
            checkpointSpan = arg.span();
        }
        if (fn.amountOnly && counted == Checkpoint.ADD_PAYEE) {
            return error(
                    checkpointSpan,
                    name + " cannot use checkpoint ADD_PAYEE, because ADD_PAYEE requests have no" + " amount"
                            + (explicit ? "" : ". To read payment totals here, add PAYMENT as the last argument"));
        }

        CounterSpec spec = new CounterSpec(entity, fn.kind, window, counted);
        Fact fact = fn.saturation ? new Fact.Saturated(spec) : new Fact.Counter(spec);
        return new Ok(read(fact), call.span());
    }

    private EntityType entity(Node.Arg arg, CounterFunction fn, String name) {
        if (arg.duration()) {
            error(
                    arg.span(),
                    "expected an entity (user, device or payee) as the first argument of " + name
                            + ", but found the window '" + arg.text() + "'");
            return null;
        }
        EntityType entity = switch (arg.text()) {
            case "user" -> EntityType.USER;
            case "device" -> EntityType.DEVICE;
            case "payee" -> EntityType.PAYEE;
            default -> null;
        };
        if (entity == null) {
            error(
                    arg.span(),
                    "unknown entity '" + arg.text() + "'. Use user, device or payee"
                            + suggest(arg.text(), List.of("user", "device", "payee")));
            return null;
        }
        if (!fn.entities().contains(entity)) {
            error(arg.span(), name + " only accepts the entity 'payee', but found '" + arg.text() + "'");
            return null;
        }
        return entity;
    }

    private boolean expectName(Node.Arg arg, String expected, String name, String position) {
        if (arg.duration() || !arg.text().equals(expected)) {
            error(
                    arg.span(),
                    name + " needs '" + expected + "' as its " + position + " argument, but found '" + arg.text()
                            + "'");
            return false;
        }
        return true;
    }

    private Window window(Node.Arg arg, String name, int position) {
        if (!arg.duration()) {
            error(
                    arg.span(),
                    "expected a window (1m, 1h or 24h) as argument " + position + " of " + name + ", but found '"
                            + arg.text() + "'");
            return null;
        }
        for (Window w : Window.values()) {
            if (w.label().equals(arg.text())) {
                return w;
            }
        }
        error(arg.span(), "window '" + arg.text() + "' is not allowed. Use 1m, 1h or 24h");
        return null;
    }

    private Checkpoint checkpointArg(Node.Arg arg) {
        if (!arg.duration()) {
            for (Checkpoint c : Checkpoint.values()) {
                if (c.name().equals(arg.text())) {
                    return c;
                }
            }
        }
        error(arg.span(), "unknown checkpoint '" + arg.text() + "'. Use PAYMENT or ADD_PAYEE");
        return null;
    }

    private Expr read(Fact fact) {
        facts.add(fact);
        int slot = slots.assign(fact);
        return fact.type() == RuleType.STRING ? new Expr.StrSlot(slot, fact) : new Expr.Slot(fact.type(), slot, fact);
    }

    // ---- operators ----

    private Typed unary(Node.Unary u) {
        Typed operand = check(u.operand());
        if (operand instanceof Bad) {
            return new Bad(u.span());
        }
        if (u.op().type() == Type.BANG) {
            if (operand instanceof Ok ok && ok.type() == RuleType.BOOLEAN) {
                return new Ok(new Expr.Not(ok.expr()), u.span());
            }
            return error(u.op().span(), "'!' needs a Boolean (true/false) value, but found " + describe(operand));
        }
        if (operand instanceof Lit lit) {
            String text = lit.text().startsWith("-") ? lit.text().substring(1) : "-" + lit.text();
            return new Lit(lit.value().negate(), text, lit.decimal(), u.span());
        }
        Ok ok = (Ok) operand;
        if (!ok.type().isNumeric()) {
            return error(
                    u.op().span(),
                    "'-' needs a Money or Integer value, but found " + ok.type().label());
        }
        return new Ok(new Expr.Neg(ok.type(), ok.expr()), u.span());
    }

    private Typed binary(Node.Binary b) {
        Typed left = check(b.left());
        Typed right = check(b.right());
        Token op = b.op();
        return switch (op.type()) {
            case AND, OR -> logic(op, left, right, b.span());
            case PLUS, MINUS -> additive(op, left, right, b.span());
            case STAR -> multiply(op, left, right, b.span());
            case SLASH -> divide(op, left, right, b.span());
            default -> compare(op, left, right, b.span());
        };
    }

    private Typed logic(Token op, Typed left, Typed right, Span span) {
        boolean ok = true;
        if (!(left instanceof Bad) && !isBoolean(left)) {
            error(
                    op.span(),
                    "'" + op.text() + "' needs Boolean (true/false) values on both sides, but the left side is "
                            + describe(left));
            ok = false;
        }
        if (!(right instanceof Bad) && !isBoolean(right)) {
            error(
                    op.span(),
                    "'" + op.text() + "' needs Boolean (true/false) values on both sides, but the right side is "
                            + describe(right));
            ok = false;
        }
        if (!ok || left instanceof Bad || right instanceof Bad) {
            return new Bad(span);
        }
        Expr l = ((Ok) left).expr();
        Expr r = ((Ok) right).expr();
        return new Ok(op.type() == Type.AND ? new Expr.And(l, r) : new Expr.Or(l, r), span);
    }

    private Typed additive(Token op, Typed left, Typed right, Span span) {
        if (left instanceof Bad || right instanceof Bad) {
            return new Bad(span);
        }
        if (left instanceof Lit a && right instanceof Lit b) {
            BigDecimal v = op.type() == Type.PLUS
                    ? a.value().add(b.value())
                    : a.value().subtract(b.value());
            return new Lit(v, v.toPlainString(), a.decimal() || b.decimal(), span);
        }
        RuleType type = numericSide(op, left, right);
        if (type == null) {
            return new Bad(span);
        }
        if (left instanceof Ok l && right instanceof Ok r && l.type() != r.type()) {
            String verb = op.type() == Type.PLUS ? "add" : "subtract";
            return error(
                    op.span(),
                    "cannot " + verb + " Money and Integer. Both sides of '" + op.text()
                            + "' must be Money, or both Integer");
        }
        Expr l = as(left, type);
        Expr r = as(right, type);
        if (l == null || r == null) {
            return new Bad(span);
        }
        return new Ok(new Expr.Arith(op.type() == Type.PLUS ? ArithOp.ADD : ArithOp.SUB, type, l, r), span);
    }

    private Typed multiply(Token op, Typed left, Typed right, Span span) {
        if (left instanceof Bad || right instanceof Bad) {
            return new Bad(span);
        }
        if (left instanceof Lit a && right instanceof Lit b) {
            BigDecimal v = a.value().multiply(b.value());
            return new Lit(v, v.toPlainString(), a.decimal() || b.decimal(), span);
        }
        if (numericSide(op, left, right) == null) {
            return new Bad(span);
        }
        if (left instanceof Lit || right instanceof Lit) {
            Lit lit = left instanceof Lit l ? l : (Lit) right;
            Ok value = left instanceof Ok l ? l : (Ok) right;
            if (lit.decimal()) {
                Long scaled = factor(lit);
                return scaled == null
                        ? new Bad(span)
                        : new Ok(new Expr.ScaleMul(value.type(), value.expr(), scaled), span);
            }
            Expr multiplier = as(lit, RuleType.INTEGER);
            return multiplier == null
                    ? new Bad(span)
                    : new Ok(new Expr.Arith(ArithOp.MUL, value.type(), value.expr(), multiplier), span);
        }
        Ok l = (Ok) left;
        Ok r = (Ok) right;
        if (l.type() == RuleType.MONEY && r.type() == RuleType.MONEY) {
            return error(
                    op.span(),
                    "cannot multiply Money by Money. Multiply Money by a number or a factor instead,"
                            + " for example: 1.5 * profile.user.avg_amount_30d");
        }
        RuleType type = l.type() == RuleType.MONEY || r.type() == RuleType.MONEY ? RuleType.MONEY : RuleType.INTEGER;
        return new Ok(new Expr.Arith(ArithOp.MUL, type, l.expr(), r.expr()), span);
    }

    private Typed divide(Token op, Typed left, Typed right, Span span) {
        if (left instanceof Bad || right instanceof Bad) {
            return new Bad(span);
        }
        if (right instanceof Lit divisor) {
            if (divisor.decimal()) {
                return error(
                        divisor.span(),
                        "cannot divide by a decimal number. Multiply by a factor instead, for"
                                + " example: txn.amount * 0.5");
            }
            if (divisor.value().signum() == 0) {
                return error(divisor.span(), "division by zero");
            }
            if (left instanceof Lit dividend) {
                if (!isWhole(dividend.value())) {
                    return error(dividend.span(), "Integer values are whole numbers, but found " + dividend.text());
                }
                BigDecimal v = dividend.value().divide(divisor.value(), 0, RoundingMode.HALF_UP);
                return new Lit(v, v.toPlainString(), false, span);
            }
            Ok value = (Ok) left;
            if (!value.type().isNumeric()) {
                return error(
                        op.span(),
                        "'/' needs Money or Integer values, but found "
                                + value.type().label());
            }
            Expr d = as(divisor, RuleType.INTEGER);
            return d == null ? new Bad(span) : new Ok(new Expr.Arith(ArithOp.DIV, value.type(), value.expr(), d), span);
        }
        Ok divisor = (Ok) right;
        if (divisor.type() == RuleType.MONEY) {
            if (left instanceof Lit || (left instanceof Ok l && l.type() == RuleType.MONEY)) {
                return error(
                        op.span(),
                        "cannot divide Money by Money. Write it as a multiplication instead, for"
                                + " example: txn.amount > 3 * profile.user.avg_amount_30d");
            }
            if (left instanceof Ok l && l.type() == RuleType.INTEGER) {
                return error(op.span(), "cannot divide an Integer by Money");
            }
        }
        RuleType type = numericSide(op, left, right);
        if (type == null) {
            return new Bad(span);
        }
        Expr l = left instanceof Lit lit ? as(lit, RuleType.INTEGER) : ((Ok) left).expr();
        if (l == null) {
            return new Bad(span);
        }
        return new Ok(new Expr.Arith(ArithOp.DIV, l.type(), l, divisor.expr()), span);
    }

    private Typed compare(Token op, Typed left, Typed right, Span span) {
        if (left instanceof Bad || right instanceof Bad) {
            return new Bad(span);
        }
        CompareOp cmp = compareOp(op.type());
        boolean ordering = cmp != CompareOp.EQ && cmp != CompareOp.NE;
        RuleType type;
        if (left instanceof Lit && right instanceof Lit) {
            type = RuleType.INTEGER;
        } else if (left instanceof Lit || right instanceof Lit) {
            Ok other = left instanceof Ok l ? l : (Ok) right;
            if (!other.type().isNumeric()) {
                return error(op.span(), cannotCompare(op, describe(left), describe(right), ordering));
            }
            type = other.type();
        } else {
            Ok l = (Ok) left;
            Ok r = (Ok) right;
            if (l.type() != r.type()) {
                return error(
                        op.span(), cannotCompare(op, l.type().label(), r.type().label(), ordering));
            }
            type = l.type();
            if (!type.isNumeric()) {
                if (ordering) {
                    return error(
                            op.span(),
                            "operator '" + op.text() + "' cannot order " + type.label() + " values. '" + op.text()
                                    + "' needs two Money values or two Integer values");
                }
                boolean negate = cmp == CompareOp.NE;
                Expr e = type == RuleType.BOOLEAN
                        ? new Expr.BoolEq(negate, l.expr(), r.expr())
                        : new Expr.StrEq(negate, l.expr(), r.expr());
                return new Ok(e, span);
            }
        }
        Expr l = as(left, type);
        Expr r = as(right, type);
        if (l == null || r == null) {
            return new Bad(span);
        }
        return new Ok(new Expr.Compare(cmp, l, r), span);
    }

    private Typed inList(Node.InList in) {
        Typed value = check(in.value());
        if (value instanceof Bad) {
            return new Bad(in.span());
        }
        Expr v = value instanceof Lit lit ? as(lit, RuleType.INTEGER) : ((Ok) value).expr();
        if (v == null) {
            return new Bad(in.span());
        }
        if (v.type() == RuleType.BOOLEAN) {
            return error(in.in().span(), "'in' does not work on Boolean values. Use '==' instead");
        }
        boolean failed = false;
        if (v.type() == RuleType.STRING) {
            Set<String> items = new LinkedHashSet<>();
            for (Node item : in.items()) {
                if (item instanceof Node.Text t) {
                    items.add(t.value());
                } else {
                    error(
                            item.span(),
                            "'in' list items must all be text in quotes, like the value on the left, but" + " found "
                                    + ((Node.Number) item).text());
                    failed = true;
                }
            }
            return failed ? new Bad(in.span()) : new Ok(new Expr.InStrings(v, List.copyOf(items)), in.span());
        }
        Set<Long> items = new TreeSet<>();
        for (Node item : in.items()) {
            if (item instanceof Node.Number n) {
                Expr c = as(new Lit(n.value(), n.text(), n.text().contains("."), n.span()), v.type());
                if (c == null) {
                    failed = true;
                } else {
                    items.add(((Expr.Const) c).value());
                }
            } else {
                error(
                        item.span(),
                        "'in' list items must all be numbers, like the value on the left, but found "
                                + Printer.quote(((Node.Text) item).value()));
                failed = true;
            }
        }
        if (failed) {
            return new Bad(in.span());
        }
        long[] values = items.stream().mapToLong(Long::longValue).toArray();
        return new Ok(new Expr.InLongs(v, values), in.span());
    }

    // ---- literals ----

    /** Converts a checked or literal side to {@code type}; returns {@code null} after reporting an error. */
    private Expr as(Typed t, RuleType type) {
        if (t instanceof Ok ok) {
            return ok.expr();
        }
        Lit lit = (Lit) t;
        return switch (type) {
            case MONEY -> {
                BigDecimal paise = lit.value().movePointRight(2);
                if (!isWhole(paise)) {
                    error(
                            lit.span(),
                            "money value " + lit.text() + " has more than 2 digits after the decimal point"
                                    + " (1 paisa is the smallest unit)");
                    yield null;
                }
                Long v = toLong(paise, lit, "money value " + lit.text());
                yield v == null ? null : new Expr.Const(RuleType.MONEY, v);
            }
            case INTEGER -> {
                if (!isWhole(lit.value())) {
                    error(lit.span(), "Integer values are whole numbers, but found " + lit.text());
                    yield null;
                }
                Long v = toLong(lit.value(), lit, "number " + lit.text());
                yield v == null ? null : new Expr.Const(RuleType.INTEGER, v);
            }
            default -> throw new IllegalArgumentException("literal cannot become " + type);
        };
    }

    private Long factor(Lit lit) {
        BigDecimal scaled = lit.value().movePointRight(4);
        if (!isWhole(scaled)) {
            error(lit.span(), "factor " + lit.text() + " has more than 4 digits after the decimal point");
            return null;
        }
        return toLong(scaled, lit, "factor " + lit.text());
    }

    private Long toLong(BigDecimal value, Lit lit, String what) {
        try {
            return value.longValueExact();
        } catch (ArithmeticException tooBig) {
            error(lit.span(), what + " is too large to compute");
            return null;
        }
    }

    // ---- helpers ----

    /**
     * For {@code + - * /}: both sides must be Money or Integer. Returns the type of the non-literal
     * side (there is at least one), or {@code null} after reporting an error.
     */
    private RuleType numericSide(Token op, Typed left, Typed right) {
        for (Typed side : List.of(left, right)) {
            if (side instanceof Ok ok && !ok.type().isNumeric()) {
                error(
                        op.span(),
                        "'" + op.text() + "' needs Money or Integer values, but found "
                                + ok.type().label());
                return null;
            }
        }
        return left instanceof Ok l ? l.type() : ((Ok) right).type();
    }

    private static String cannotCompare(Token op, String left, String right, boolean ordering) {
        String hint = ordering
                ? ". '" + op.text() + "' needs two Money values or two Integer values"
                : ". Both sides of '" + op.text() + "' must have the same type";
        return "operator '" + op.text() + "' cannot compare " + left + " with " + right + hint;
    }

    private static CompareOp compareOp(Type type) {
        return switch (type) {
            case EQ -> CompareOp.EQ;
            case NE -> CompareOp.NE;
            case LT -> CompareOp.LT;
            case LE -> CompareOp.LE;
            case GT -> CompareOp.GT;
            case GE -> CompareOp.GE;
            default -> throw new IllegalArgumentException("not a comparison: " + type);
        };
    }

    private static boolean isBoolean(Typed t) {
        return t instanceof Ok ok && ok.type() == RuleType.BOOLEAN;
    }

    private static String describe(Typed t) {
        return t instanceof Ok ok ? ok.type().label() : "a number";
    }

    private static boolean isWhole(BigDecimal v) {
        return v.signum() == 0 || v.stripTrailingZeros().scale() <= 0;
    }

    private Bad error(Span span, String message) {
        if (errorCount < MAX_ERRORS) {
            diagnostics.add(Diagnostic.error(span, message));
        }
        errorCount++;
        return new Bad(span);
    }

    /** ". Did you mean 'x'?" for the closest candidate within 2 edits, else "". */
    static String suggest(String name, List<String> candidates) {
        String best = null;
        int bestDistance = 3;
        for (String candidate : candidates) {
            int d = editDistance(name.toLowerCase(Locale.ROOT), candidate.toLowerCase(Locale.ROOT));
            if (d < bestDistance) {
                bestDistance = d;
                best = candidate;
            }
        }
        return best == null ? "" : ". Did you mean '" + best + "'?";
    }

    /** Levenshtein distance: the fewest single-character inserts, deletes or changes from a to b. */
    static int editDistance(String a, String b) {
        int[] prev = new int[b.length() + 1];
        int[] cur = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) {
            prev[j] = j;
        }
        for (int i = 1; i <= a.length(); i++) {
            cur[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int change = prev[j - 1] + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1);
                cur[j] = Math.min(change, Math.min(prev[j] + 1, cur[j - 1] + 1));
            }
            int[] t = prev;
            prev = cur;
            cur = t;
        }
        return prev[b.length()];
    }
}
