package io.github.airajena.prahari.core.decision;

/** An answer given before a restart, so that a repeat of the request gets the same one (FR-13). */
public record AnsweredRequest(String requestId, long fingerprint, long receiveMicros, Decision decision) {}
