package io.github.airajena.prahari.server;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.decision.DecisionStats;
import io.github.airajena.prahari.core.decision.Fallback;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** One log line for all fallbacks since the last one, instead of a line for each (11 §4.2). */
@Component
class FallbackReporter {

    private static final Logger LOG = LoggerFactory.getLogger(FallbackReporter.class);

    private final EngineHost host;
    private long timeouts;
    private long overloads;

    FallbackReporter(EngineHost host) {
        this.host = host;
    }

    @Scheduled(fixedDelayString = "${prahari.fallback-summary-interval}")
    void report() {
        if (!host.isRunning()) {
            return;
        }
        DecisionStats stats = host.engine().stats();
        long newTimeouts = total(stats, Fallback.FALLBACK_TIMEOUT) - timeouts;
        long newOverloads = total(stats, Fallback.FALLBACK_OVERLOAD) - overloads;
        if (newTimeouts + newOverloads == 0) {
            return;
        }
        timeouts += newTimeouts;
        overloads += newOverloads;
        LOG.atWarn()
                .addKeyValue("timeouts", newTimeouts)
                .addKeyValue("overloads", newOverloads)
                .log(
                        "fallback_summary: {} decisions without rules since the last summary ({} timeouts, {}"
                                + " overloads)",
                        newTimeouts + newOverloads,
                        newTimeouts,
                        newOverloads);
    }

    private static long total(DecisionStats stats, Fallback reason) {
        long total = 0;
        for (Checkpoint checkpoint : Checkpoint.values()) {
            total += stats.fallbacks(checkpoint, reason);
        }
        return total;
    }
}
