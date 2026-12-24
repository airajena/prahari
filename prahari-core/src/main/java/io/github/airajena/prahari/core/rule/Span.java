package io.github.airajena.prahari.core.rule;

/**
 * Where a piece of text sits in a condition: character offset and length, plus the 1-based line
 * and column of its first character (a tab counts as one column).
 */
record Span(int offset, int length, int line, int column) {

    /** A span from the start of this one to the end of {@code other}. */
    Span to(Span other) {
        return new Span(offset, Math.max(length, other.offset + other.length - offset), line, column);
    }
}
