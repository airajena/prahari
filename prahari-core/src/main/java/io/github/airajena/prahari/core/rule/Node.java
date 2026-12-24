package io.github.airajena.prahari.core.rule;

import java.math.BigDecimal;
import java.util.List;

/**
 * The syntax tree: what the parser builds, before any names or types are checked.
 *
 * <p>A sealed interface of records, so the type checker and printer can switch over every kind of
 * node and the Java compiler checks none is forgotten.
 */
sealed interface Node {

    Span span();

    /** {@code left op right} for every binary operator except {@code in}. */
    record Binary(Token op, Node left, Node right, Span span) implements Node {}

    /** {@code !operand} or {@code -operand}. */
    record Unary(Token op, Node operand, Span span) implements Node {}

    /** A number as written. Its type (Money, Integer or factor) is decided later from context. */
    record Number(String text, BigDecimal value, Span span) implements Node {}

    record Text(String value, Span span) implements Node {}

    record Bool(boolean value, Span span) implements Node {}

    /** A window like {@code 1h} where a value was expected; the type checker rejects it (TE-12). */
    record DurationValue(String text, Span span) implements Node {}

    /** A dotted name such as {@code txn.amount}. */
    record FieldRef(String name, Span span) implements Node {}

    /** A counter function call such as {@code count(user, 1h)}. */
    record Call(String name, Span nameSpan, List<Arg> args, Span span) implements Node {}

    /** One call argument: a bare name ({@code user}, {@code PAYMENT}) or a window ({@code 1h}). */
    record Arg(String text, boolean duration, Span span) {}

    /** {@code value in [items]}; every item is a {@link Number} or a {@link Text}. */
    record InList(Node value, Token in, List<Node> items, Span span) implements Node {}
}
