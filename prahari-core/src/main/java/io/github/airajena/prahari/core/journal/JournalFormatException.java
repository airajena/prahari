package io.github.airajena.prahari.core.journal;

/**
 * A journal file is undamaged but this build cannot read it, usually because a newer build wrote it.
 * Guessing would be worse than stopping.
 */
public final class JournalFormatException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    JournalFormatException(String message) {
        super(message);
    }
}
