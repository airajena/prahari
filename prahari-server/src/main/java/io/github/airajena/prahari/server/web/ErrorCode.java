package io.github.airajena.prahari.server.web;

/** Every error code of the admin API (05 §3.4) and its HTTP status. */
public enum ErrorCode {
    VALIDATION_FAILED(400),
    UNAUTHORIZED(401),
    NOT_FOUND(404),
    METHOD_NOT_ALLOWED(405),
    UNSUPPORTED_MEDIA_TYPE(415),
    ALREADY_EXISTS(409),
    VERSION_CONFLICT(409),
    INVALID_MODE_TRANSITION(409),
    RULE_SET_CONFLICT(409),
    RELOAD_IN_PROGRESS(409),
    JOB_NOT_FINISHED(409),
    BACKFILL_REQUIRED(409),
    RULE_NOT_PUBLISHED(409),
    RULE_COMPILE_FAILED(422),
    PUBLISH_FAILED(422),
    PROFILES_REFUSED(422),
    JOB_QUEUE_FULL(429),
    NOT_READY(503),
    DEPENDENCY_UNAVAILABLE(503),
    INTERNAL(500);

    private final int status;

    ErrorCode(int status) {
        this.status = status;
    }

    public int status() {
        return status;
    }
}
