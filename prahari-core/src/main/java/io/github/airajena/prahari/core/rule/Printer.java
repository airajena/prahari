package io.github.airajena.prahari.core.rule;

import java.util.stream.Collectors;

/**
 * Prints a syntax tree back as condition text, with every binary operation in parentheses, so the
 * grouping the parser chose is visible. Parsing the printed text gives the same tree again (test
 * plan TS-03-B).
 */
final class Printer {

    private Printer() {}

    static String print(Node node) {
        return switch (node) {
            case Node.Binary b -> "(" + print(b.left()) + " " + b.op().text() + " " + print(b.right()) + ")";
            case Node.Unary u -> u.op().text() + print(u.operand());
            case Node.Number n -> n.text();
            case Node.Text t -> quote(t.value());
            case Node.Bool b -> Boolean.toString(b.value());
            case Node.DurationValue d -> d.text();
            case Node.FieldRef f -> f.name();
            case Node.Call c ->
                c.name() + "(" + c.args().stream().map(Node.Arg::text).collect(Collectors.joining(", ")) + ")";
            case Node.InList in ->
                "(" + print(in.value()) + " in ["
                        + in.items().stream().map(Printer::print).collect(Collectors.joining(", ")) + "])";
        };
    }

    static String quote(String value) {
        return '"' + value.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
    }
}
