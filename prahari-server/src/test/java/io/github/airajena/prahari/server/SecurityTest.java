package io.github.airajena.prahari.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** API keys (FR-47, NFR-11) and the audit log (12 §6). */
@ExtendWith(OutputCaptureExtension.class)
class SecurityTest {

    private static final String OLD_KEY = "prh_old-key-of-aira";
    private static final String NEW_KEY = "prh_new-key-of-aira";

    @TempDir
    static Path data;

    private static TestServer server;

    @BeforeAll
    static void start() {
        String keys = "aira:" + TestServer.hash(OLD_KEY) + ", aira:"
                + TestServer.hash(NEW_KEY).toUpperCase(java.util.Locale.ROOT) + ",tester:"
                + TestServer.hash(TestServer.KEY);
        server = TestServer.start(new TestDatabase(), data, "--prahari.admin-keys=" + keys);
    }

    @AfterAll
    static void stop() {
        server.close();
    }

    /** Asks Spring for every route, so an endpoint added later is tested too. */
    @Test
    void everyRouteButHealthNeedsAValidKey() {
        List<String> tested = new ArrayList<>();
        server.routes()
                .getHandlerMethods()
                .forEach((route, handler) -> route.getPatternValues()
                        .forEach(pattern -> route.getMethodsCondition()
                                .getMethods()
                                .forEach(method -> {
                                    String path = pattern.replaceAll("\\{[^}]+}", "1");
                                    if (path.equals("/api/v1/health")) {
                                        return;
                                    }
                                    tested.add(method + " " + path);
                                    for (String key :
                                            new String[] {null, "", "wrong", TestServer.hash(TestServer.KEY)}) {
                                        server.send(method.name(), path, "{}", key)
                                                .expectError(401, "UNAUTHORIZED");
                                    }
                                })));
        assertThat(tested)
                .hasSizeGreaterThanOrEqualTo(14)
                .contains(
                        "POST /api/v1/rule-sets", "POST /api/v1/rule-sets/1/rollback", "POST /api/v1/profiles/reload");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "/",
                "/api/v1/nothing",
                "/actuator",
                "/actuator/env",
                "/actuator/health",
                "/error",
                "/api/v1/health/",
                "/api/v1/health/../rules",
                "/api/v1/health/%2e%2e/rules",
                "/api/v1/health;x=/../rules",
                "/api/v1/health%2f..%2frules",
                "/actuator/prometheus/../env",
                "//api/v1/rules"
            })
    void noOtherPathIsOpenEither(String path) {
        assertThat(server.send("GET", path, null, null).status()).isIn(400, 401);
    }

    @Test
    void healthAndMetricsNeedNoKeyAndNoOtherActuatorEndpointExists() {
        assertThat(server.send("GET", "/api/v1/health", null, null)
                        .expect(200)
                        .get("status")
                        .asString())
                .isEqualTo("UP");
        server.send("GET", "/api/v1/rules", null, null).expectError(401, "UNAUTHORIZED");
        var metrics = server.send("GET", "/actuator/prometheus", null, null);
        assertThat(metrics.status()).isEqualTo(200);
        assertThat(metrics.raw().body())
                .containsPattern("prahari_admin_auth_failures_total [1-9]")
                .doesNotContain("tester");
        for (String endpoint : List.of("health", "env", "beans", "heapdump", "loggers", "shutdown")) {
            server.get("/actuator/" + endpoint).expectError(404, "NOT_FOUND");
        }
    }

    @Test
    void twoKeysOfOnePersonWorkWhileTheyMoveToTheNewOne() {
        for (String key : List.of(OLD_KEY, NEW_KEY)) {
            assertThat(server.send("POST", "/api/v1/rule-sets", "{}", key)
                            .expect(201)
                            .get("publishedBy")
                            .asString())
                    .isEqualTo("aira");
        }
    }

    @Test
    void everyChangeIsAuditedWithoutKeysOrConditions(CapturedOutput output) {
        server.rule("AUDITED", "txn.amount > 98765", "REVIEW", "SHADOW");
        server.post("/api/v1/rules", TestServer.ruleJson("AUDITED", "device.is_new", "BLOCK"))
                .expect(409);
        server.publish();
        server.post("/api/v1/rule-sets/1/rollback", "{}").expect(201);
        server.rollout("AUDITED", 1, 25, "txn.amount > 87654").expect(200);
        server.post("/api/v1/profiles/reload", null).expect(200);
        server.send("GET", "/api/v1/rules", null, "prh_a-wrong-key").expect(401);

        List<String> audit = output.toString()
                .lines()
                .filter(line -> line.contains("prahari.audit"))
                .toList();
        assertThat(audit)
                .hasSize(7)
                .allMatch(line -> line.contains("\"actor\":\"tester\"") && line.contains("\"sourceIp\":\"127.0.0.1\""));
        assertThat(audit.get(0)).contains("\"action\":\"rule.create\"", "\"target\":\"rule AUDITED v1\"", "success");
        assertThat(audit.get(1)).contains("\"fromMode\":\"DRAFT\"", "\"toMode\":\"SHADOW\"");
        assertThat(audit.get(2)).contains("\"result\":\"rejected\",\"reason\":\"ALREADY_EXISTS\"");
        assertThat(audit.get(3)).contains("\"action\":\"ruleset.publish\"", "\"shadow\":1", "\"timeLimitMs\":200");
        assertThat(audit.get(4)).contains("\"action\":\"ruleset.rollback\"", "\"rollbackOf\":1");
        assertThat(audit.get(5)).contains("\"action\":\"rule.rollout_change\"", "v2", "\"rolloutPercent\":25");
        assertThat(audit.get(6)).contains("\"action\":\"profiles.reload\"");
        assertThat(output.toString())
                .doesNotContain("98765", TestServer.KEY, "prh_a-wrong-key", TestServer.hash(TestServer.KEY));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "aira", "aira:1234", "aira:prh_a-key-instead-of-its-hash", "two words:x"})
    void withoutProperKeysItDoesNotStartAndDoesNotRepeatWhatItGot(String keys, @TempDir Path other) {
        assertThatThrownBy(() -> TestServer.start(new TestDatabase(), other, "--prahari.admin-keys=" + keys)
                        .close())
                .rootCause()
                .hasMessageStartingWith("PRAHARI_ADMIN_KEYS")
                .message()
                .doesNotContain("instead-of-its-hash");
    }
}
