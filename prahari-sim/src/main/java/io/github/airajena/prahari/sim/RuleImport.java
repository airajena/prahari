package io.github.airajena.prahari.sim;

import io.github.airajena.prahari.core.rule.RuleDefinition;
import io.github.airajena.prahari.core.rule.RuleMode;
import java.io.IOException;
import java.net.URI;

/** Creates and publishes the {@link StandardRules} through the admin API, as an analyst would. */
public final class RuleImport {

    private static final int ALREADY_EXISTS = 409;

    private RuleImport() {}

    /**
     * Rules that exist already are left as they are.
     *
     * @return how many rules are new
     * @throws IOException if Prahari refuses something
     */
    public static int publish(URI admin, String apiKey) throws IOException, InterruptedException {
        try (AdminClient client = new AdminClient(admin, apiKey)) {
            int created = 0;
            for (RuleDefinition rule : StandardRules.DEFINITIONS) {
                if (client.post("/api/v1/rules", json(rule), ALREADY_EXISTS).statusCode() == ALREADY_EXISTS) {
                    continue;
                }
                created++;
                setMode(client, rule, RuleMode.SHADOW); // the only way to LIVE
                if (rule.mode() == RuleMode.LIVE) {
                    setMode(client, rule, RuleMode.LIVE);
                }
            }
            if (created > 0) {
                client.post("/api/v1/rule-sets", "{\"comment\": \"The simulator's standard rules\"}");
            }
            return created;
        }
    }

    private static void setMode(AdminClient client, RuleDefinition rule, RuleMode mode)
            throws IOException, InterruptedException {
        client.post(
                "/api/v1/rules/" + rule.id() + "/mode",
                "{\"mode\": \"" + mode + "\", \"reason\": \"Standard rule of the simulator\","
                        + " \"skipBackfill\": true}"); // on a new installation there is nothing to fill from
    }

    /** The standard rules contain no character that JSON would need escaped. */
    private static String json(RuleDefinition rule) {
        return """
                {"id": "%s", "checkpoint": "%s", "condition": "%s", "action": "%s", "description": "%s"}""".formatted(rule.id(), rule.checkpoint(), rule.condition(), rule.action(), rule.description());
    }
}
