package io.github.airajena.prahari.core.rule;

import io.github.airajena.prahari.core.rule.Token.Type;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * Stage 2: a hand-written recursive-descent parser, one method per grammar rule (spec §4.2).
 *
 * <p>Each method parses one precedence level and calls the next tighter level for its operands,
 * which is how precedence falls out: {@code parseAnd} asks {@code parseComparison} for each side,
 * so comparisons group before {@code &&}. Binary levels loop instead of recursing, so a long chain
 * like {@code a && b && c ...} can't overflow the stack; the only recursion is through {@code !},
 * unary minus and parentheses, and that is capped at {@link #MAX_DEPTH} levels.
 *
 * <p>The parser stops at the first syntax error: later messages after a syntax error are usually
 * noise.
 */
final class Parser {

    static final int MAX_DEPTH = 32;
    static final int MAX_LIST_ITEMS = 100;

    private final Lexer lexer;
    private Token current;
    private Token previous;
    private int depth;
    private int nodeCount;

    Parser(String condition) {
        this.lexer = new Lexer(condition);
    }

    /** Parses a whole condition. Throws {@link CompileException} at the first syntax error. */
    Node parse() {
        current = lexer.next();
        if (current.type() == Type.EOF) {
            throw error(current.span(), "the condition is empty");
        }
        Node node = parseOr();
        if (current.type() != Type.EOF) {
            throw error(current.span(), "unexpected " + current.describe() + " here. Did you forget '&&' or '||'?");
        }
        return node;
    }

    /** Syntax-tree nodes built, for the 200-node limit (spec §11.2). Items of an {@code in} list are not counted. */
    int nodeCount() {
        return nodeCount;
    }

    private Node parseOr() {
        Node left = parseAnd();
        while (at(Type.OR)) {
            Token op = advance();
            left = binary(op, left, parseAnd());
        }
        return left;
    }

    private Node parseAnd() {
        Node left = parseComparison();
        while (at(Type.AND)) {
            Token op = advance();
            left = binary(op, left, parseComparison());
        }
        return left;
    }

    private Node parseComparison() {
        Node left = parseAdditive();
        Node result;
        if (current.isComparison()) {
            Token op = advance();
            result = binary(op, left, parseAdditive());
        } else if (at(Type.IN)) {
            Token in = advance();
            List<Node> items = parseList();
            result = counted(new Node.InList(left, in, items, left.span().to(previous.span())));
        } else {
            return left;
        }
        if (current.isComparison() || at(Type.IN)) {
            throw error(current.span(), "comparisons cannot be chained. Use '&&' instead, for example: 1 < x && x < 5");
        }
        return result;
    }

    private Node parseAdditive() {
        Node left = parseMultiplicative();
        while (at(Type.PLUS) || at(Type.MINUS)) {
            Token op = advance();
            left = binary(op, left, parseMultiplicative());
        }
        return left;
    }

    private Node parseMultiplicative() {
        Node left = parseUnary();
        while (at(Type.STAR) || at(Type.SLASH)) {
            Token op = advance();
            left = binary(op, left, parseUnary());
        }
        return left;
    }

    private Node parseUnary() {
        if (at(Type.BANG) || at(Type.MINUS)) {
            Token op = advance();
            enter(op);
            Node operand = parseUnary();
            depth--;
            return counted(new Node.Unary(op, operand, op.span().to(operand.span())));
        }
        return parsePrimary();
    }

    private Node parsePrimary() {
        Token t = current;
        switch (t.type()) {
            case NUMBER -> {
                advance();
                return counted(new Node.Number(t.text(), number(t.text()), t.span()));
            }
            case STRING -> {
                advance();
                return counted(new Node.Text(t.text(), t.span()));
            }
            case TRUE, FALSE -> {
                advance();
                return counted(new Node.Bool(t.type() == Type.TRUE, t.span()));
            }
            case DURATION -> {
                advance();
                return counted(new Node.DurationValue(t.text(), t.span()));
            }
            case LPAREN -> {
                Token open = advance();
                enter(open);
                Node inner = parseOr();
                depth--;
                if (!at(Type.RPAREN)) {
                    throw error(
                            current.span(), "expected ')' to close '(' opened at " + where(open) + ", but " + found());
                }
                advance();
                return inner;
            }
            case IDENT -> {
                return parseName();
            }
            default -> {
                String after = previous == null ? "" : " after " + previous.describe();
                throw error(t.span(), "expected a value" + after + ", but " + found());
            }
        }
    }

    /** After a name: {@code (} means a call, {@code .} means a field, anything else is an error. */
    private Node parseName() {
        Token name = advance();
        if (at(Type.LPAREN)) {
            return parseCall(name);
        }
        if (at(Type.DOT)) {
            StringBuilder path = new StringBuilder(name.text());
            Span end = name.span();
            while (at(Type.DOT)) {
                advance();
                if (!at(Type.IDENT)) {
                    throw error(current.span(), "expected a name after '.', but " + found());
                }
                Token part = advance();
                path.append('.').append(part.text());
                end = part.span();
            }
            return counted(new Node.FieldRef(path.toString(), name.span().to(end)));
        }
        String lower = name.text().toLowerCase(java.util.Locale.ROOT);
        if (lower.equals("true") || lower.equals("false")) {
            throw error(
                    name.span(),
                    "unknown name '" + name.text() + "'. Did you mean '" + lower + "'? Keywords are lower case");
        }
        throw error(
                name.span(),
                "'" + name.text() + "' on its own is not a value. Use a field such as txn.amount"
                        + " or a call such as count(user, 1h)");
    }

    private Node parseCall(Token name) {
        Token open = advance();
        String fn = name.text() + "()";
        if (at(Type.RPAREN)) {
            throw error(current.span(), fn + " needs arguments, for example " + name.text() + "(user, 1h)");
        }
        List<Node.Arg> args = new ArrayList<>();
        while (true) {
            Token arg = current;
            if (arg.type() == Type.IDENT || arg.type() == Type.DURATION) {
                advance();
                args.add(new Node.Arg(arg.text(), arg.type() == Type.DURATION, arg.span()));
            } else if (arg.type() == Type.EOF) {
                throw error(
                        arg.span(),
                        "expected ')' to close the call to " + fn + " opened at " + where(open)
                                + ", but the condition ended");
            } else {
                String hint = arg.type() == Type.NUMBER ? ". Windows need a unit, for example 1h" : "";
                throw error(
                        arg.span(),
                        "expected an entity, window or checkpoint in the call to " + fn + ", but found "
                                + arg.describe() + hint);
            }
            if (at(Type.COMMA)) {
                advance();
            } else if (at(Type.RPAREN)) {
                Token close = advance();
                return counted(new Node.Call(
                        name.text(), name.span(), List.copyOf(args), name.span().to(close.span())));
            } else if (at(Type.EOF)) {
                throw error(
                        current.span(),
                        "expected ')' to close the call to " + fn + " opened at " + where(open)
                                + ", but the condition ended");
            } else {
                throw error(
                        current.span(),
                        "expected ',' or ')' in the call to " + fn + " opened at " + where(open) + ", but found "
                                + current.describe());
            }
        }
    }

    private List<Node> parseList() {
        if (!at(Type.LBRACKET)) {
            throw error(current.span(), "expected '[' after 'in', but " + found());
        }
        Token open = advance();
        if (at(Type.RBRACKET)) {
            throw error(current.span(), "an 'in' list needs at least one item");
        }
        List<Node> items = new ArrayList<>();
        while (true) {
            Node item;
            if (at(Type.MINUS)) {
                Token minus = advance();
                if (!at(Type.NUMBER)) {
                    throw error(current.span(), "expected a number after '-' in the list, but " + found());
                }
                Token n = advance();
                item = new Node.Number(
                        "-" + n.text(), number(n.text()).negate(), minus.span().to(n.span()));
            } else if (at(Type.NUMBER)) {
                Token n = advance();
                item = new Node.Number(n.text(), number(n.text()), n.span());
            } else if (at(Type.STRING)) {
                Token s = advance();
                item = new Node.Text(s.text(), s.span());
            } else {
                throw error(current.span(), "list items must be numbers or text in quotes, but " + found());
            }
            if (items.size() == MAX_LIST_ITEMS) {
                throw error(
                        item.span(),
                        "'in' list has more than " + MAX_LIST_ITEMS + " items (the limit is " + MAX_LIST_ITEMS
                                + "). Long lists belong in a blocklist");
            }
            items.add(item);
            if (at(Type.COMMA)) {
                advance();
            } else if (at(Type.RBRACKET)) {
                advance();
                return List.copyOf(items);
            } else {
                throw error(
                        current.span(),
                        "expected ',' or ']' in the list opened at " + where(open) + ", but " + found());
            }
        }
    }

    private Node binary(Token op, Node left, Node right) {
        return counted(new Node.Binary(op, left, right, left.span().to(right.span())));
    }

    private <N extends Node> N counted(N node) {
        nodeCount++;
        return node;
    }

    private void enter(Token at) {
        if (++depth > MAX_DEPTH) {
            throw error(
                    at.span(),
                    "condition is nested too deeply: more than " + MAX_DEPTH
                            + " levels of '(', '!' or '-'. Split it into simpler parts");
        }
    }

    private boolean at(Type type) {
        return current.type() == type;
    }

    private Token advance() {
        previous = current;
        current = lexer.next();
        return previous;
    }

    private String found() {
        return at(Type.EOF) ? "the condition ended" : "found " + current.describe();
    }

    private static String where(Token token) {
        return "line " + token.span().line() + ", column " + token.span().column();
    }

    private static BigDecimal number(String text) {
        return new BigDecimal(text.replace("_", ""));
    }

    private static CompileException error(Span span, String message) {
        return new CompileException(Diagnostic.error(span, message));
    }
}
