package io.github.airajena.prahari.sim;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.decision.Decision;
import io.github.airajena.prahari.core.decision.DecisionEngine;
import io.github.airajena.prahari.core.decision.DecisionRecord;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.github.airajena.prahari.core.decision.EngineConfig;
import io.github.airajena.prahari.core.journal.JournalReader;
import io.github.airajena.prahari.core.journal.JournaledDecision;
import io.github.airajena.prahari.core.replay.Recovery;
import io.github.airajena.prahari.core.replay.ReplayCheck;
import io.github.airajena.prahari.core.replay.RuleSetHistory;
import io.github.airajena.prahari.core.rule.RuleSet;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import java.util.concurrent.locks.LockSupport;

/**
 * Kills a running engine, starts it again from its journal, and shows that the counters are back and that
 * every decision can be repeated exactly. Run with {@code ./gradlew :prahari-sim:recoveryDemo}.
 */
public final class RecoveryDemo {

    private static final String BUSY_DEVICE = "D-TESTER";

    private RecoveryDemo() {}

    public static void main(String[] args) throws Exception {
        Path data = Files.createTempDirectory("prahari-recovery-demo");
        Path journal = data.resolve("journal");
        RuleSet rules = SampleTraffic.rules();
        RuleSetHistory history = RuleSetHistory.of(rules);

        CrashDemo.runAndKill(data);
        System.out.println("1. An engine ran for 3 s and was killed without warning.");

        JournaledDecision[] last = new JournaledDecision[2]; // the last one, and the last from the busy device
        new JournalReader(journal).read((JournaledDecision d) -> {
            last[0] = d;
            if (d.request().deviceId().equals(BUSY_DEVICE) && !d.facts().isEmpty()) {
                last[1] = d;
            }
        });
        Recovery recovery = Recovery.run(journal, history);
        System.out.printf(
                "2. Recovery replayed %,d decisions in %d ms and remembers %,d answers.%n",
                recovery.report().decisions(),
                recovery.report().took().toMillis(),
                recovery.report().answersRemembered());

        DecisionEngine engine =
                recovery.engine(EngineConfig.defaults(), rules, SampleTraffic.profiles(), FaultHooks.NONE);
        engine.start();
        // On a cold JVM the first requests take longer than the 20 ms limit and get the fallback answer.
        for (DecisionRequest warmUp : SampleTraffic.traffic(new Random(1), "warm-up", 500)) {
            if (!warmUp.deviceId().equals(BUSY_DEVICE)) {
                engine.decide(warmUp);
            }
        }
        String counter = "count(device, 1h, PAYMENT)";
        long before = fact(last[1], rules, counter) + 1; // the live value did not include that payment itself
        engine.decide(new DecisionRequest(
                "after-restart", Checkpoint.PAYMENT, "U1", BUSY_DEVICE, "P100", 5_000, "", false, false));
        long after = fact(recordOf("after-restart", engine), rules, counter);
        System.out.printf(
                "3. %s of %s: %,d before the crash, %,d after the restart.%n", counter, BUSY_DEVICE, before, after);
        Decision again = engine.decide(last[0].request());
        System.out.printf(
                "4. Request %s sent again: same decision %d as before the crash: %b.%n",
                last[0].request().requestId(), again.decisionId(), again.decisionId() == last[0].sequence());
        engine.close();

        ReplayCheck.Report check = ReplayCheck.run(journal, history);
        System.out.printf(
                "5. Replay in shard order:  %,d decisions, %,d counter values, %d mismatches.%n",
                check.decisions(), check.counterValues(), check.decisionMismatches() + check.counterMismatches());
        System.out.printf(
                "6. Replay in global order: %,d mismatches. That is why every shard numbers its own events.%n",
                ReplayCheck.globalOrderMismatches(journal, rules));
    }

    private static JournaledDecision recordOf(String requestId, DecisionEngine engine) {
        while (true) {
            DecisionRecord record = engine.journal().poll();
            if (record == null) {
                LockSupport.parkNanos(100_000); // a record waits for every shard's reply
            } else if (record.request().requestId().equals(requestId)) {
                return JournaledDecision.of(record);
            }
        }
    }

    private static long fact(JournaledDecision decision, RuleSet rules, String name) {
        int id = rules.features().names().indexOf(name);
        return decision.facts().stream()
                .filter(f -> f.featureId() == id)
                .findFirst()
                .orElseThrow()
                .value();
    }
}
