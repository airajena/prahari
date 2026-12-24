package io.github.airajena.prahari.core.rule;

/** Thrown by the lexer and parser at the first syntax error; the compiler turns it into a diagnostic. */
final class CompileException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final transient Diagnostic diagnostic;

    CompileException(Diagnostic diagnostic) {
        super(diagnostic.message(), null, false, false);
        this.diagnostic = diagnostic;
    }

    Diagnostic diagnostic() {
        return diagnostic;
    }
}
