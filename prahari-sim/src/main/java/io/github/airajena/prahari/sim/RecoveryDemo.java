package io.github.airajena.prahari.sim;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.decision.Decision;
import io.github.airajena.prahari.core.decision.DecisionEngine;
import io.github.airajena.prahari.core.decision.DecisionRecord;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.github.airajena.prahari.core.decision.EngineConfig;
import io.github.airajena.prahari.core.decision.JournalRecord;
import io.github.airajena.prahari.core.journal.JournalReader;
import io.github.airajena.prahari.core.journal.JournaledDecision;
import io.github.airajena.prahari.core.replay.Recovery;
import io.github.airajena.prahari.core.replay.ReplayCheck;
import io.github.airajena.prahari.core.replay.RuleSetHistory;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.sim.traffic.Population;
import io.github.airajena.prahari.sim.traffic.Traffic;
import io.github.airajena.prahari.sim.traffic.TrafficConfig;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.LockSupport;

/**
 * Kills a running engine, starts it again from its journal, and shows that the counters are back and that
 * every decision can be repeated exactly. Run with {@code ./gradlew :prahari-sim:recoveryDemo}.
 */
public final class RecoveryDemo {

    private RecoveryDemo() {}

    public static void main(String[] args) throws Exception {
        Path data = Files.createTempDirectory("prahari-recovery-demo");
        Path journal = data.resolve("journal");
        RuleSet rules = StandardRules.compile(1);
        RuleSetHistory history = RuleSetHistory.of(rules);

        CrashDemo.runAndKill(data);
        System.out.println("1. An engine ran for 3 s and was killed without warning.");

        JournaledDecision[] last = new JournaledDecision[1];
        Map<String, Set<String>> payers = new HashMap<>();
        new JournalReader(journal).read((JournaledDecision d) -> {
            last[0] = d;
            if (d.request().checkpoint() == Checkpoint.PAYMENT) {
                payers.computeIfAbsent(d.request().payeeId(), payee -> new HashSet<>())
                        .add(d.request().userId());
            }
        });
        String busiest = payers.keySet().stream()
                .max(Comparator.comparingInt(payee -> payers.get(payee).size()))
                .orElseThrow();
        Recovery recovery = Recovery.run(journal, history);
        System.out.printf(
                "2. Recovery replayed %,d decisions in %d ms and remembers %,d answers.%n",
                recovery.report().decisions(),
                recovery.report().took().toMillis(),
                recovery.report().answersRemembered());

        Population population = CrashDemo.population();
        DecisionEngine engine =
                recovery.engine(EngineConfig.defaults(), rules, population.profileSet(1), FaultHooks.NONE);
        engine.start();
        // On a cold JVM the first requests take longer than the 20 ms limit and get the fallback answer.
        Traffic warmUp = new Traffic(population, TrafficConfig.of(1, 1_000, Duration.ofSeconds(1)));
        while (warmUp.hasNext()) {
            DecisionRequest request = warmUp.next().request();
            if (!request.payeeId().equals(busiest)) {
                engine.decide(request);
            }
        }
        String counter = "distinct(payee, 1h, PAYMENT)";
        engine.decide(new DecisionRequest(
                "after-restart", Checkpoint.PAYMENT, "someone", "a-phone", busiest, 5_000, "", false, false));
        long after = fact(recordOf("after-restart", engine), rules, counter);
        System.out.printf(
                "3. The journal has %,d different payers for the busiest payee. After the restart, %s is %,d.%n",
                payers.get(busiest).size(), counter, after);
        Decision again = engine.decide(last[0].request());
        System.out.printf(
                "4. Request %s sent again: same decision %d as before the crash: %b.%n",
                last[0].request().requestId(), again.decisionId(), again.decisionId() == last[0].sequence());
        engine.close();

        ReplayCheck.Report check = ReplayCheck.run(journal, history);
        System.out.printf(
                "5. Replay in shard order:  %,d decisions, %,d counter values, %d mismatches.%n",
                check.decisions(), check.counterValues(), check.decisionMismatches() + check.counterMismatches());
        long wrong = ReplayCheck.globalOrderMismatches(journal, rules);
        System.out.printf(
                "6. Replay in global order: %,d mismatches. %s%n",
                wrong,
                wrong > 0
                        ? "That is why every shard numbers its own events."
                        : "Lucky: no two requests raced for one counter this time. DeterminismTest makes them race.");
    }

    private static JournaledDecision recordOf(String requestId, DecisionEngine engine) {
        while (true) {
            JournalRecord next = engine.journal().poll();
            if (next == null) {
                LockSupport.parkNanos(100_000); // a record waits for every shard's reply
            } else if (next instanceof DecisionRecord record
                    && record.request().requestId().equals(requestId)) {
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
