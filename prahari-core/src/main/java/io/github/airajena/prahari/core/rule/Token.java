package io.github.airajena.prahari.core.rule;

/** One "word" of a condition, as the lexer produced it. For strings, {@code text} is the decoded value. */
record Token(Type type, String text, Span span) {

    enum Type {
        IDENT,
        NUMBER,
        DURATION,
        STRING,
        TRUE,
        FALSE,
        IN,
        OR,
        AND,
        EQ,
        NE,
        LT,
        LE,
        GT,
        GE,
        PLUS,
        MINUS,
        STAR,
        SLASH,
        BANG,
        LPAREN,
        RPAREN,
        LBRACKET,
        RBRACKET,
        COMMA,
        DOT,
        EOF
    }

    /** How the token appears in an error message: {@code '>'}, {@code "P2P"} or "the end of the condition". */
    String describe() {
        return switch (type) {
            case EOF -> "the end of the condition";
            case STRING -> '"' + text + '"';
            default -> "'" + text + "'";
        };
    }

    boolean isComparison() {
        return switch (type) {
            case EQ, NE, LT, LE, GT, GE -> true;
            default -> false;
        };
    }
}
