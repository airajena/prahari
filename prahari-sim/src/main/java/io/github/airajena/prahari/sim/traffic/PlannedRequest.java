package io.github.airajena.prahari.sim.traffic;

import io.github.airajena.prahari.core.decision.DecisionRequest;

/**
 * One request to send, and the truth about it. Whoever sends it gets only {@link #request}.
 *
 * @param offsetMicros when to send it, counted from the start of the run
 */
public record PlannedRequest(long offsetMicros, DecisionRequest request, Label label) {}
