package io.github.airajena.prahari.bench;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.decision.ActiveRules;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.github.airajena.prahari.core.decision.Verdict;
import io.github.airajena.prahari.core.rule.Facts;
import io.github.airajena.prahari.core.rule.RuleDefinition;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.core.rule.RuleSetConfig;
import io.github.airajena.prahari.core.rule.RuleSetException;
import io.github.airajena.prahari.sim.StandardRules;
import io.github.airajena.prahari.sim.traffic.PlannedRequest;
import io.github.airajena.prahari.sim.traffic.Population;
import io.github.airajena.prahari.sim.traffic.Traffic;
import io.github.airajena.prahari.sim.traffic.TrafficConfig;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

/** The ten example rules on ready-made facts of a payment, and how long a publish takes to compile rules. */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 4, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@State(Scope.Thread)
public class RuleBenchmark {

    private static final int REQUESTS = 1_024;

    private ActiveRules active;
    private final DecisionRequest[] requests = new DecisionRequest[REQUESTS];
    private final Facts[] facts = new Facts[REQUESTS];
    private List<RuleDefinition> twoHundred;
    private int next;

    @Setup(Level.Trial)
    public void setUp() {
        active = new ActiveRules(StandardRules.compile(1));
        Traffic traffic =
                new Traffic(new Population(7, 1_000), TrafficConfig.of(1, 2 * REQUESTS, Duration.ofSeconds(4)));
        int made = 0;
        while (made < REQUESTS) {
            PlannedRequest planned = traffic.next();
            if (planned.request().checkpoint() != Checkpoint.PAYMENT) {
                continue;
            }
            Facts values = active.ruleSet().newFacts();
            active.setRequestFacts(planned.request(), values);
            for (ActiveRules.CounterRead read : active.plan(Checkpoint.PAYMENT).counters()) {
                if (read.valueSlot() >= 0) {
                    values.setLong(read.valueSlot(), made % 7);
                }
            }
            requests[made] = planned.request();
            facts[made++] = values;
        }
        twoHundred = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            RuleDefinition rule = StandardRules.DEFINITIONS.get(i % StandardRules.DEFINITIONS.size());
            twoHundred.add(new RuleDefinition(
                    "RULE_" + i, rule.checkpoint(), rule.condition(), rule.action(), rule.mode(), rule.description()));
        }
    }

    @Benchmark
    public Verdict evaluateTenRules() {
        next = (next + 1) % REQUESTS;
        return active.evaluate(requests[next], facts[next]);
    }

    @Benchmark
    public RuleSet compileTenRules() {
        return StandardRules.compile(1);
    }

    @Benchmark
    public RuleSet compileTwoHundredRules() throws RuleSetException {
        return RuleSet.compile(1, RuleSetConfig.DEFAULTS, twoHundred);
    }
}
