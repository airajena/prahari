package io.github.airajena.prahari.bench.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.github.airajena.prahari.sim.StandardRules;
import io.github.airajena.prahari.sim.traffic.PlannedRequest;
import io.github.airajena.prahari.sim.traffic.Population;
import io.github.airajena.prahari.sim.traffic.Traffic;
import io.github.airajena.prahari.sim.traffic.TrafficConfig;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

/** A comparison is only fair if every store does the same work, so all of them must give the same values. */
class CounterStoreTest {

    private static final long START_MICROS = 1_798_000_000_000_000L;

    private final Shape shape = new Shape(StandardRules.compile(1));

    @Test
    void allStoresInThisProcessAgree() {
        compare(new ShardStore(shape, 5, true), 400, Duration.ofMinutes(100));
        compare(new LockStore(shape), 400, Duration.ofMinutes(100));
        compare(new MapStore(shape), 400, Duration.ofMinutes(100));
    }

    @Test
    void redisAgrees() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "needs Docker");
        try (GenericContainer<?> redis =
                new GenericContainer<>(DockerImageName.parse("redis:8")).withExposedPorts(6379)) {
            redis.start();
            String uri = "redis://" + redis.getHost() + ":" + redis.getMappedPort(6379);
            compare(new RedisStore(shape, uri), 10, Duration.ofMinutes(100));
        }
    }

    /** @param perSecond of simulated time; the requests are sent one after the other */
    private void compare(CounterStore other, int perSecond, Duration simulated) {
        Traffic traffic = new Traffic(new Population(3, 1_000), TrafficConfig.of(5, perSecond, simulated));
        long nonZero = 0;
        int compared = 0;
        try (other;
                CounterStore ours = new ShardStore(shape, 3, false)) {
            // Every 40th second, so that buckets and windows end during the test.
            while (traffic.hasNext()) {
                PlannedRequest next = traffic.next();
                if (next.offsetMicros() / 1_000_000 % 40 != 0) {
                    continue;
                }
                long micros = START_MICROS + next.offsetMicros();
                DecisionRequest request = next.request();
                long[] expected = ours.readAndAdd(request, micros);
                assertThat(other.readAndAdd(request, micros))
                        .as("%s after %d requests", request, compared)
                        .isEqualTo(expected);
                compared++;
                for (long value : expected) {
                    nonZero += value > 0 ? 1 : 0;
                }
            }
        }
        assertThat(compared).isGreaterThan(1_000);
        assertThat(nonZero).as("values that say something").isGreaterThan(compared);
    }

    @Test
    void aUsersPairsLiveOnTheUsersShard() {
        try (ShardStore byHash = new ShardStore(shape, 6, false);
                ShardStore byUser = new ShardStore(shape, 6, true)) {
            for (CounterStore store : List.of(byHash, byUser)) {
                Traffic traffic =
                        new Traffic(new Population(3, 1_000), TrafficConfig.of(5, 2_000, Duration.ofSeconds(1)));
                traffic.forEachRemaining(next -> store.readAndAdd(next.request(), START_MICROS + next.offsetMicros()));
            }
            assertThat(byUser.shardsPerRequest()).isLessThan(byHash.shardsPerRequest() - 0.3);
        }
    }
}
