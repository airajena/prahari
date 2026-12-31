package io.github.airajena.prahari.server;

import io.github.airajena.prahari.core.profile.ProfileSet;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.server.backtest.BacktestWorker;
import io.github.airajena.prahari.server.decision.DecisionPort;
import io.github.airajena.prahari.server.decision.WarmUp;
import io.github.airajena.prahari.server.outcomes.BlocklistService;
import io.github.airajena.prahari.server.outcomes.OutcomeConsumer;
import io.github.airajena.prahari.server.profiles.ProfileReloader;
import io.github.airajena.prahari.server.rules.Publisher;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * Loads rule sets and profiles, recovers the engine, and opens the decision port last (FR-44). Spring runs
 * this after the admin port is open, so health can report progress. If it fails, the process ends with a
 * non-zero exit code.
 */
@Component
class Startup implements ApplicationRunner {

    private static final Logger LOG = LoggerFactory.getLogger(Startup.class);

    private final Publisher publisher;
    private final ProfileReloader profiles;
    private final EngineHost host;
    private final WarmUp warmUp;
    private final DecisionPort port;
    private final BacktestWorker backtests;
    private final BlocklistService blocklist;
    private final OutcomeConsumer outcomes;
    private final StartupReport report;

    Startup(
            Publisher publisher,
            ProfileReloader profiles,
            EngineHost host,
            WarmUp warmUp,
            DecisionPort port,
            BacktestWorker backtests,
            BlocklistService blocklist,
            OutcomeConsumer outcomes,
            StartupReport report) {
        this.publisher = publisher;
        this.profiles = profiles;
        this.host = host;
        this.warmUp = warmUp;
        this.port = port;
        this.backtests = backtests;
        this.blocklist = blocklist;
        this.outcomes = outcomes;
        this.report = report;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        long from = System.nanoTime();
        List<RuleSet> published = publisher.loadForStart(host.hasJournal());
        long rulesLoaded = System.nanoTime();
        report.phaseDone("rules", rulesLoaded - from);
        ProfileSet current = profiles.loadForStart();
        report.phaseDone("profiles", System.nanoTime() - rulesLoaded);
        host.start(published, current);
        blocklist.loadForStart();
        long recovered = System.nanoTime();
        warmUp.run(host.engine(), host.warmUpDir());
        report.phaseDone("warm_up", System.nanoTime() - recovered);
        port.open();
        report.allDone(System.nanoTime() - from);
        backtests.start();
        outcomes.start();
        LOG.atInfo()
                .addKeyValue("ruleSetVersion", published.getLast().version())
                .addKeyValue("profileVersion", current.version())
                .log(
                        "started: rule set {}, profile version {}",
                        published.getLast().version(),
                        current.version());
    }
}
