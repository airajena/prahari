package io.github.airajena.prahari.server;

import io.github.airajena.prahari.core.decision.DecisionEngine;
import io.github.airajena.prahari.server.decision.DecisionPort;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** {@code GET /api/v1/health} (05 H1). Needs no key, so it shows only status and version numbers. */
@RestController
class HealthController {

    private static final long MAX_JOURNAL_LAG_MILLIS = 1_000;
    /** The same as in the alert ShardHangs (11 §6). */
    private static final long MAX_SHARD_SILENCE_NANOS = 500_000_000;

    enum Status {
        STARTING,
        UP,
        DEGRADED,
        DOWN
    }

    record Health(
            Status status,
            String decisionPort,
            RecoveryState recovery,
            Long ruleSetVersion,
            Long profileVersion,
            Journal journal,
            String postgres) {}

    record RecoveryState(String state, int progressPercent, Long tookMs) {}

    record Journal(long lagMs) {}

    private final EngineHost host;
    private final PostgresWatch postgres;
    private final DecisionPort port;

    HealthController(EngineHost host, PostgresWatch postgres, DecisionPort port) {
        this.host = host;
        this.postgres = postgres;
        this.port = port;
    }

    @GetMapping("/api/v1/health")
    ResponseEntity<Health> health() {
        String database = postgres.isUp() ? "UP" : "DOWN";
        if (!host.isRunning()) {
            RecoveryState recovery = new RecoveryState("RUNNING", host.recoveryPercent(), null);
            return ResponseEntity.status(503)
                    .body(new Health(Status.STARTING, "CLOSED", recovery, null, null, null, database));
        }
        DecisionEngine engine = host.engine();
        long lag = host.journalLag().toMillis();
        Status status = Status.UP;
        if (!host.isHealthy()) {
            status = Status.DOWN;
        } else if (!port.isOpen()) {
            status = Status.STARTING; // warming up
        } else if (lag > MAX_JOURNAL_LAG_MILLIS || !postgres.isUp() || aShardHangs(engine)) {
            status = Status.DEGRADED;
        }
        return ResponseEntity.status(status == Status.DOWN || status == Status.STARTING ? 503 : 200)
                .body(new Health(
                        status,
                        port.isOpen() ? "OPEN" : "CLOSED",
                        new RecoveryState("DONE", 100, host.recoveryTook().toMillis()),
                        engine.ruleSet().version(),
                        engine.profiles().version(),
                        new Journal(lag),
                        database));
    }

    /** The others go on, but nearly every payment asks more than one shard. */
    private static boolean aShardHangs(DecisionEngine engine) {
        for (int i = 0; i < engine.shards().size(); i++) {
            if (engine.shards().shard(i).stats().silentNanos() > MAX_SHARD_SILENCE_NANOS) {
                return true;
            }
        }
        return false;
    }
}
