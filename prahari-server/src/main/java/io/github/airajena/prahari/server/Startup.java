package io.github.airajena.prahari.server;

import io.github.airajena.prahari.core.profile.ProfileSet;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.server.profiles.ProfileReloader;
import io.github.airajena.prahari.server.rules.Publisher;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * Loads rule sets and profiles, then recovers the engine. Spring runs this after the admin port is open,
 * so health can report progress. If it fails, the process ends with a non-zero exit code.
 */
@Component
class Startup implements ApplicationRunner {

    private static final Logger LOG = LoggerFactory.getLogger(Startup.class);

    private final Publisher publisher;
    private final ProfileReloader profiles;
    private final EngineHost host;

    Startup(Publisher publisher, ProfileReloader profiles, EngineHost host) {
        this.publisher = publisher;
        this.profiles = profiles;
        this.host = host;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        List<RuleSet> published = publisher.loadForStart(host.hasJournal());
        ProfileSet current = profiles.loadForStart();
        host.start(published, current);
        LOG.info("started: rule set {}, profile version {}", published.getLast().version(), current.version());
    }
}
