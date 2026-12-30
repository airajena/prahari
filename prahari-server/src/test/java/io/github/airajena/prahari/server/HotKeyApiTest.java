package io.github.airajena.prahari.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Finding a key that gets too many payments, and spreading it (FR-56, FR-57). */
class HotKeyApiTest {

    @TempDir
    Path data;

    private static String hotKeys(TestServer server) {
        return server.get("/api/v1/hot-keys").expect(200).toString();
    }

    @Test
    void aHotPayeeIsNamedAndCanBeSplit() throws Exception {
        TestDatabase database = new TestDatabase();
        try (TestServer server = TestServer.start(database, data)) {
            server.rule("MANY", "count(payee, 1h) >= 1000000", "BLOCK", "LIVE");
            server.publish();
            assertThat(hotKeys(server)).isEqualTo("{\"items\":[]}");
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
            int sent = 0;
            while (!hotKeys(server).contains("GIANT")) {
                assertThat(System.nanoTime()).isLessThan(end);
                for (int i = 0; i < 100; i++, sent++) {
                    server.pay("r" + sent, "U" + sent, i % 2 == 0 ? "GIANT" : "P" + sent, 100);
                }
                Thread.sleep(50);
            }
            assertThat(hotKeys(server))
                    .containsPattern("\\{\"shard\":\\d+,\"entity\":\"PAYEE\",\"id\":\"GIANT\","
                            + "\"share\":0\\.\\d+,\"split\":false}");
        }
        Path empty = data.resolve("empty");
        try (TestServer server = TestServer.start(database, empty, "--prahari.split-payees=OTHER,GIANT")) {
            for (int i = 0; i < 200; i++) {
                server.pay("s" + i, "V" + i, "GIANT", 100);
            }
            for (int i = 0; i < server.engine().shards().size(); i++) {
                assertThat(server.engine().shards().shard(i).stats().keys())
                        .as("parts of the payee in shard " + i)
                        .isEqualTo(1);
            }
        }
    }
}
