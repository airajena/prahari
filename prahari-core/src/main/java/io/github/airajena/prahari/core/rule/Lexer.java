package io.github.airajena.prahari.core.rule;

import io.github.airajena.prahari.core.rule.Token.Type;

/**
 * Stage 1: turns condition text into tokens, one at a time, on demand.
 *
 * <p>Tokens are produced lazily so the parser reports the first error in reading order, whether it
 * is a bad character or bad grammar. Whitespace and {@code #} comments are skipped here.
 */
final class Lexer {

    static final int MAX_STRING_LENGTH = 256;

    private final String src;
    private int pos;
    private int line = 1;
    private int column = 1;

    // Where the last token ended: the end-of-condition token points just past it (spec §10 E1, E10).
    private int endOffset;
    private int endLine = 1;
    private int endColumn = 1;

    Lexer(String src) {
        this.src = src;
    }

    Token next() {
        skipSpaceAndComments();
        if (pos >= src.length()) {
            return new Token(Type.EOF, "", new Span(endOffset, 1, endLine, endColumn));
        }
        int start = pos;
        int startLine = line;
        int startColumn = column;
        char c = src.charAt(pos);
        Token token;
        if (isLetter(c)) {
            token = word(start, startLine, startColumn);
        } else if (isDigit(c)) {
            token = number(start, startLine, startColumn);
        } else if (c == '"') {
            token = string(start, startLine, startColumn);
        } else {
            token = operator(start, startLine, startColumn);
        }
        endOffset = pos;
        endLine = line;
        endColumn = column;
        return token;
    }

    private void skipSpaceAndComments() {
        while (pos < src.length()) {
            char c = src.charAt(pos);
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                advance();
            } else if (c == '#') {
                while (pos < src.length() && src.charAt(pos) != '\n') {
                    advance();
                }
            } else {
                return;
            }
        }
    }

    private Token word(int start, int startLine, int startColumn) {
        while (pos < src.length() && isWordChar(src.charAt(pos))) {
            advance();
        }
        String text = src.substring(start, pos);
        Type type = switch (text) {
            case "true" -> Type.TRUE;
            case "false" -> Type.FALSE;
            case "in" -> Type.IN;
            default -> Type.IDENT;
        };
        return new Token(type, text, span(start, startLine, startColumn));
    }

    private Token number(int start, int startLine, int startColumn) {
        boolean underscore = false;
        while (pos < src.length()) {
            char c = src.charAt(pos);
            if (isDigit(c)) {
                advance();
            } else if (c == '_') {
                if (!isDigit(peek(1))) {
                    while (pos < src.length() && isWordChar(src.charAt(pos))) {
                        advance();
                    }
                    throw error(
                            start,
                            startLine,
                            startColumn,
                            "malformed number '" + src.substring(start, pos)
                                    + "': '_' can only sit between two digits");
                }
                underscore = true;
                advance();
            } else {
                break;
            }
        }
        boolean decimal = false;
        if (pos < src.length() && src.charAt(pos) == '.') {
            if (!isDigit(peek(1))) {
                advance();
                throw error(
                        start,
                        startLine,
                        startColumn,
                        "malformed number '" + src.substring(start, pos)
                                + "': a decimal point must be followed by a digit");
            }
            decimal = true;
            advance();
            while (pos < src.length() && isDigit(src.charAt(pos))) {
                advance();
            }
        }
        if (pos < src.length() && isWordChar(src.charAt(pos))) {
            char unit = src.charAt(pos);
            if (!decimal && !underscore && "smhd".indexOf(unit) >= 0 && !isWordChar(peek(1))) {
                advance();
                return new Token(Type.DURATION, src.substring(start, pos), span(start, startLine, startColumn));
            }
            while (pos < src.length() && isWordChar(src.charAt(pos))) {
                advance();
            }
            throw error(start, startLine, startColumn, "malformed number '" + src.substring(start, pos) + "'");
        }
        return new Token(Type.NUMBER, src.substring(start, pos), span(start, startLine, startColumn));
    }

    private Token string(int start, int startLine, int startColumn) {
        advance(); // opening quote
        StringBuilder value = new StringBuilder();
        while (true) {
            if (pos >= src.length() || src.charAt(pos) == '\n') {
                throw error(start, startLine, startColumn, "unclosed text: add a closing '\"'");
            }
            char c = src.charAt(pos);
            if (c == '"') {
                advance();
                break;
            }
            if (c == '\\') {
                char escaped = peek(1);
                if (escaped != '"' && escaped != '\\') {
                    int at = pos;
                    int atColumn = column;
                    advance();
                    throw new CompileException(Diagnostic.error(
                            new Span(at, 2, line, atColumn),
                            "unknown escape '\\" + (escaped == 0 ? "" : escaped)
                                    + "'. Inside text, only \\\" and \\\\ are allowed"));
                }
                advance();
                c = escaped;
            }
            value.append(c);
            advance();
        }
        if (value.length() > MAX_STRING_LENGTH) {
            throw error(
                    start,
                    startLine,
                    startColumn,
                    "text is too long: " + value.length() + " characters (the limit is " + MAX_STRING_LENGTH + ")");
        }
        return new Token(Type.STRING, value.toString(), span(start, startLine, startColumn));
    }

    private Token operator(int start, int startLine, int startColumn) {
        char c = src.charAt(pos);
        char n = peek(1);
        Type type;
        int width = 1;
        switch (c) {
            case '(' -> type = Type.LPAREN;
            case ')' -> type = Type.RPAREN;
            case '[' -> type = Type.LBRACKET;
            case ']' -> type = Type.RBRACKET;
            case ',' -> type = Type.COMMA;
            case '.' -> type = Type.DOT;
            case '+' -> type = Type.PLUS;
            case '-' -> type = Type.MINUS;
            case '*' -> type = Type.STAR;
            case '/' -> type = Type.SLASH;
            case '!' -> {
                type = n == '=' ? Type.NE : Type.BANG;
                width = n == '=' ? 2 : 1;
            }
            case '<' -> {
                type = n == '=' ? Type.LE : Type.LT;
                width = n == '=' ? 2 : 1;
            }
            case '>' -> {
                type = n == '=' ? Type.GE : Type.GT;
                width = n == '=' ? 2 : 1;
            }
            case '=' -> {
                if (n != '=') {
                    advance();
                    throw error(start, startLine, startColumn, "unexpected '='. To compare, use '=='");
                }
                type = Type.EQ;
                width = 2;
            }
            case '&' -> {
                if (n != '&') {
                    advance();
                    throw error(start, startLine, startColumn, "unexpected '&'. For 'and', use '&&'");
                }
                type = Type.AND;
                width = 2;
            }
            case '|' -> {
                if (n != '|') {
                    advance();
                    throw error(start, startLine, startColumn, "unexpected '|'. For 'or', use '||'");
                }
                type = Type.OR;
                width = 2;
            }
            default -> {
                int codePoint = src.codePointAt(pos);
                for (int i = 0; i < Character.charCount(codePoint); i++) {
                    advance();
                }
                throw error(
                        start,
                        startLine,
                        startColumn,
                        "unexpected character '" + new String(Character.toChars(codePoint)) + "'");
            }
        }
        for (int i = 0; i < width; i++) {
            advance();
        }
        return new Token(type, src.substring(start, pos), span(start, startLine, startColumn));
    }

    private void advance() {
        if (src.charAt(pos) == '\n') {
            line++;
            column = 1;
        } else {
            column++;
        }
        pos++;
    }

    private char peek(int ahead) {
        int at = pos + ahead;
        return at < src.length() ? src.charAt(at) : 0;
    }

    private Span span(int start, int startLine, int startColumn) {
        return new Span(start, pos - start, startLine, startColumn);
    }

    private CompileException error(int start, int startLine, int startColumn, String message) {
        return new CompileException(Diagnostic.error(span(start, startLine, startColumn), message));
    }

    private static boolean isLetter(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private static boolean isWordChar(char c) {
        return isLetter(c) || isDigit(c) || c == '_';
    }
}
