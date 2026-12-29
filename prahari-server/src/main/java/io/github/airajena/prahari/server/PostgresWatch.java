package io.github.airajena.prahari.server;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Checks in the background whether Postgres answers. So the health endpoint, which needs no key, never
 * waits for the database and cannot be used to flood it.
 */
@Component
class PostgresWatch {

    private static final Logger LOG = LoggerFactory.getLogger(PostgresWatch.class);

    private final JdbcClient jdbc;
    private volatile boolean up = true;

    PostgresWatch(JdbcClient jdbc, MeterRegistry metrics) {
        this.jdbc = jdbc;
        Gauge.builder("prahari.postgres.up", () -> up ? 1 : 0).register(metrics);
    }

    @Scheduled(fixedDelayString = "${prahari.postgres-check-interval}")
    void check() {
        boolean answers;
        try {
            answers = jdbc.sql("SELECT 1").query(Integer.class).single() == 1;
        } catch (RuntimeException e) {
            answers = false;
        }
        if (answers != up) {
            LOG.warn(answers ? "postgres_up" : "postgres_down: admin changes fail, decisions go on");
        }
        up = answers;
    }

    boolean isUp() {
        return up;
    }
}
