package io.github.airajena.prahari.core.decision;

/** The same {@code requestId} arrived with different details. Nothing was evaluated or counted. */
public final class IdempotencyConflictException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    IdempotencyConflictException(String requestId) {
        super("requestId " + requestId + " was already used for a different request");
    }
}
