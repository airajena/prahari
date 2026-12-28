package io.github.airajena.prahari.server;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Ends the process when a shard or the journal thread has died (FM-SHD-1). The counters of a dead shard
 * cannot be trusted any more, but a restart rebuilds them from the journal. Until the process is gone,
 * callers get fallbacks.
 */
@Component
class EngineWatch {

    private static final Logger LOG = LoggerFactory.getLogger(EngineWatch.class);

    private final EngineHost host;
    private final ConfigurableApplicationContext context;
    private boolean ending;

    EngineWatch(EngineHost host, ConfigurableApplicationContext context) {
        this.host = host;
        this.context = context;
    }

    @Scheduled(fixedDelay = 100)
    void check() {
        if (ending || !host.hasDied()) {
            return;
        }
        ending = true;
        LOG.error("engine_died: the process ends now and has to be started again", host.failure());
        // Closing the context writes every finished record to the journal first. It also stops the
        // scheduler and waits for its tasks, so this must not run on the scheduler's thread. Not a daemon,
        // or Java would end with exit code 0 as soon as the last other thread is gone.
        Thread.ofPlatform()
                .name("prahari-exit")
                .daemon(false)
                .start(() -> System.exit(SpringApplication.exit(context, () -> 1)));
    }
}
