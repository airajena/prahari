package io.github.airajena.prahari.server;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.decision.Decision;
import io.github.airajena.prahari.core.decision.DecisionEngine;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.github.airajena.prahari.core.replay.RuleSetHistory;
import io.github.airajena.prahari.server.decision.DecisionPort;
import io.github.airajena.prahari.server.rules.Publisher;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** A whole Prahari on free ports, used through HTTP and gRPC as a client would. */
public final class TestServer implements AutoCloseable {

    public static final String KEY = "prh_only-for-tests";

    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final JsonMapper JSON = new JsonMapper();

    public record Answer(int status, JsonNode body, HttpResponse<String> raw) {

        /** Fails with the whole answer if the status is another one. */
        public JsonNode expect(int wanted) {
            assertThat(status).as(raw.body()).isEqualTo(wanted);
            return body;
        }

        public void expectError(int wanted, String code) {
            assertThat(expect(wanted).at("/error/code").asString()).isEqualTo(code);
            assertThat(body.at("/error/traceId").asString()).matches("[0-9a-f]{16}");
        }
    }

    private final ConfigurableApplicationContext context;
    private final int port;

    private TestServer(ConfigurableApplicationContext context, int port) {
        this.context = context;
        this.port = port;
    }

    public static TestServer start(TestDatabase database, Path data, String... settings) {
        return start(database, data, FaultHooks.NONE, settings);
    }

    /** @param hooks may slow down or break the engine */
    public static TestServer start(TestDatabase database, Path data, FaultHooks hooks, String... settings) {
        SpringApplication application = new SpringApplication(PrahariServer.class);
        application.addInitializers(context -> context.getBeanFactory().registerSingleton("faultHooks", hooks));
        ConfigurableApplicationContext context =
                PrahariServer.start(application, arguments(database.url(), data, settings));
        return new TestServer(context, context.getEnvironment().getProperty("local.server.port", Integer.class));
    }

    /** A server that may still be starting. Can only send requests. */
    static TestServer at(int port) {
        return new TestServer(null, port);
    }

    /** @param settings {@code --name=value}; they replace the usual ones, because Spring would join them */
    static String[] arguments(String url, Path data, String... settings) {
        Map<String, String> all = new LinkedHashMap<>();
        all.put("--server.port", "0");
        all.put("--prahari.decision-port", "0");
        all.put("--prahari.warm-up-requests", "0"); // most tests are not about speed
        all.put("--logging.file.name", ""); // no file
        all.put("--spring.datasource.url", url);
        all.put("--spring.datasource.username", TestDatabase.USER);
        all.put("--spring.datasource.password", TestDatabase.PASSWORD);
        all.put("--prahari.data-dir", data.toString());
        all.put("--prahari.admin-keys", "tester:" + hash(KEY));
        for (String setting : settings) {
            String[] parts = setting.split("=", 2);
            all.put(parts[0], parts[1]);
        }
        return all.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).toArray(String[]::new);
    }

    public static String hash(String key) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public Answer get(String path) {
        return send("GET", path, null, KEY);
    }

    public Answer post(String path, String body) {
        return send("POST", path, body, KEY);
    }

    public Answer put(String path, String body) {
        return send("PUT", path, body, KEY);
    }

    public Answer send(String method, String path, String body, String key) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .method(
                        method,
                        body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        if (key != null) {
            request.header("X-Api-Key", key);
        }
        try {
            HttpResponse<String> answer = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
            boolean json =
                    answer.headers().firstValue("Content-Type").orElse("").startsWith("application/json");
            return new Answer(answer.statusCode(), json ? JSON.readTree(answer.body()) : null, answer);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    public URI uri() {
        return URI.create("http://127.0.0.1:" + port);
    }

    /** Every route of every controller. */
    RequestMappingHandlerMapping routes() {
        return context.getBean("requestMappingHandlerMapping", RequestMappingHandlerMapping.class);
    }

    /** Where it takes decisions. */
    public String target() {
        return "127.0.0.1:" + context.getBean(DecisionPort.class).port();
    }

    public DecisionEngine engine() {
        return context.getBean(EngineHost.class).engine();
    }

    /** One payment of an amount in paise, straight to the engine. */
    public Decision pay(String id, String user, String payee, long paise) {
        return engine().decide(
                        new DecisionRequest(id, Checkpoint.PAYMENT, user, "D-" + user, payee, paise, "", false, false));
    }

    /** Creates a rule and takes it to a mode. */
    public void rule(String id, String condition, String action, String mode) {
        post("/api/v1/rules", ruleJson(id, condition, action)).expect(201);
        if (!mode.equals("DRAFT")) {
            mode(id, "SHADOW").expect(200);
        }
        if (mode.equals("LIVE")) {
            post("/api/v1/rules/" + id + "/mode", "{\"mode\": \"LIVE\", \"skipBackfill\": true}")
                    .expect(200);
        }
    }

    public Answer mode(String id, String mode) {
        return post("/api/v1/rules/" + id + "/mode", "{\"mode\": \"" + mode + "\", \"reason\": \"test\"}");
    }

    public Answer rollout(String id, Integer baseVersion, Integer percent, String segment) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("baseVersion", baseVersion);
        body.put("rolloutPercent", percent);
        body.put("segment", segment);
        return put("/api/v1/rules/" + id + "/rollout", JSON.writeValueAsString(body));
    }

    /** Every rule set there ever was, as this start read it from Postgres. */
    RuleSetHistory history() {
        return new RuleSetHistory(context.getBean(Publisher.class).published());
    }

    /** Publishes with a time limit that a busy test machine does not run into. */
    public JsonNode publish() {
        return post("/api/v1/rule-sets", "{\"config\": {\"timeLimitMs\": 200}}").expect(201);
    }

    public static String ruleJson(String id, String condition, String action) {
        return JSON.writeValueAsString(Map.of(
                "id", id,
                "checkpoint", "PAYMENT",
                "condition", condition,
                "action", action,
                "description", "A rule for a test."));
    }

    @Override
    public void close() {
        context.close();
    }
}
