package io.github.airajena.prahari.core.rule;

/**
 * One compiler message: an error or a warning, with where it points.
 *
 * <p>Condition messages carry a line, column and length, and print with the source line and a
 * caret under the problem (FR-27). Messages about another field of the rule record (such as the
 * ID) name the field instead. Limit errors point at 1:1 with no caret. Messages about a segment have
 * both: the field and the place in it.
 *
 * @param field the rule field the message is about, or {@code null} for the condition
 * @param line 0 if the message is about the field as a whole
 * @param length how many characters to underline; 0 prints no source line
 */
public record Diagnostic(Severity severity, String field, int line, int column, int length, String message) {

    public enum Severity {
        ERROR,
        WARNING
    }

    static Diagnostic error(Span span, String message) {
        return new Diagnostic(Severity.ERROR, null, span.line(), span.column(), Math.max(1, span.length()), message);
    }

    static Diagnostic warning(Span span, String message) {
        return new Diagnostic(Severity.WARNING, null, span.line(), span.column(), Math.max(1, span.length()), message);
    }

    /** An error about the condition as a whole, such as a size limit: reported at 1:1 with no caret. */
    static Diagnostic limit(String message) {
        return new Diagnostic(Severity.ERROR, null, 1, 1, 0, message);
    }

    static Diagnostic field(String field, String message) {
        return new Diagnostic(Severity.ERROR, field, 0, 0, 0, message);
    }

    /** The same message about another field than the condition. */
    Diagnostic in(String field) {
        return new Diagnostic(severity, field, line, column, length, message);
    }

    /** Whether this points at a place in the condition or segment. */
    public boolean hasPosition() {
        return line > 0;
    }

    public boolean isError() {
        return severity == Severity.ERROR;
    }

    /**
     * Formats the message as in the rule language spec §10.1:
     *
     * <pre>
     * ATO_X:1:13: error: expected a value after '&gt;', but the condition ended
     *   1 | txn.amount &gt;
     *     |             ^
     * </pre>
     *
     * @param source the text of the condition or segment that this is about
     */
    public String format(String ruleId, String source) {
        String kind = severity == Severity.ERROR ? "error" : "warning";
        if (!hasPosition()) {
            return ruleId + ": field '" + field + "': " + message;
        }
        StringBuilder out = new StringBuilder()
                .append(ruleId)
                .append(':')
                .append(field == null ? "" : field + ":")
                .append(line)
                .append(':')
                .append(column)
                .append(": ")
                .append(kind)
                .append(": ")
                .append(message);
        String[] lines = source.split("\n", -1);
        if (length == 0 || line < 1 || line > lines.length) {
            return out.toString();
        }
        String text = lines[line - 1].replace("\r", "");
        String number = Integer.toString(line);
        out.append('\n').append("  ").append(number).append(" | ").append(text);
        out.append('\n').append(" ".repeat(number.length() + 3)).append("| ");
        for (int i = 0; i < column - 1; i++) {
            out.append(i < text.length() && text.charAt(i) == '\t' ? '\t' : ' ');
        }
        int room = Math.max(1, text.length() - (column - 1));
        out.append("^".repeat(Math.max(1, Math.min(length, room))));
        return out.toString();
    }
}
