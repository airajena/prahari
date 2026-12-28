package io.github.airajena.prahari.sim.traffic;

/**
 * The truth about one request. It goes to the label file and never to the engine (FR-49).
 *
 * @param actorId the fraud incident this request belongs to, or empty
 * @param step position in the incident, from 1, or 0
 */
public record Label(Scenario scenario, String actorId, int step) {}
