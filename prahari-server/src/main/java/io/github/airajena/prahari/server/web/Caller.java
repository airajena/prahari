package io.github.airajena.prahari.server.web;

/**
 * Who sends an admin request.
 *
 * @param name the name of their API key, never the key
 */
public record Caller(String name, String sourceIp) {

    /** The request attribute that holds the caller. */
    public static final String ATTRIBUTE = "prahari.caller";
}
