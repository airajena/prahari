package io.github.airajena.prahari.sim;

import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.decision.DecisionEngine;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.github.airajena.prahari.core.decision.EngineConfig;
import io.github.airajena.prahari.core.decision.MonotonicClock;
import io.github.airajena.prahari.core.journal.DataDir;
import io.github.airajena.prahari.core.journal.JournalConfig;
import io.github.airajena.prahari.core.journal.JournalListener;
import io.github.airajena.prahari.core.journal.JournalPrinter;
import io.github.airajena.prahari.core.journal.JournalReader;
import io.github.airajena.prahari.core.journal.JournalWriter;
import io.github.airajena.prahari.core.journal.JournaledDecision;
import io.github.airajena.prahari.core.replay.Recovery;
import io.github.airajena.prahari.core.replay.RuleSetHistory;
import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Random;
import java.util.concurrent.locks.LockSupport;

/**
 * Starts an engine in a second process, kills that process without warning, and shows the last
 * decisions that reached the disk. Run with {@code ./gradlew :prahari-sim:crashDemo}.
 */
public final class CrashDemo {

    private static final int RUN_MILLIS = 3_000;

    private CrashDemo() {}

    public static void main(String[] args) throws Exception {
        if (args.length == 1) {
            decideForever(Path.of(args[0]));
            return;
        }
        // Not under the project: that may be a synced folder, which makes fsync slow.
        Path data = Files.createTempDirectory("prahari-crash-demo");
        String lastAnswer = runAndKill(data);
        System.out.printf(
                "Killed the engine after %,d ms. The last answer it gave was %s.%n%n", RUN_MILLIS, lastAnswer);

        Deque<JournaledDecision> last = new ArrayDeque<>();
        long[] total = new long[1];
        new JournalReader(data.resolve("journal")).read(new JournalReader.Visitor() {
            @Override
            public void decision(JournaledDecision decision) {
                total[0]++;
                last.addLast(decision);
                if (last.size() > 2) {
                    last.removeFirst();
                }
            }

            @Override
            public void damage(JournalReader.Damage damage) {
                System.out.println("Reader found: " + damage);
            }
        });
        System.out.printf("The journal has %,d decisions. The last two:%n%n", total[0]);
        for (JournaledDecision decision : last) {
            System.out.println(JournalPrinter.print(decision, SampleTraffic.rules()));
        }
        System.out.println("Journal files: " + data.resolve("journal"));
    }

    /** Runs the engine in its own process for three seconds. Returns the last request it answered. */
    static String runAndKill(Path data) throws IOException, InterruptedException {
        ProcessBuilder builder = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                CrashDemo.class.getName(),
                data.toString());
        builder.environment().put("CLASSPATH", System.getProperty("java.class.path"));
        builder.redirectError(ProcessBuilder.Redirect.INHERIT);
        Process engine = builder.start();
        String lastAnswer = null;
        try (BufferedReader out = engine.inputReader()) {
            out.readLine(); // the engine is up
            Thread killer = Thread.ofPlatform().start(() -> {
                LockSupport.parkNanos(RUN_MILLIS * 1_000_000L);
                engine.destroyForcibly();
            });
            String line;
            while ((line = out.readLine()) != null) {
                lastAnswer = line;
            }
            killer.join();
        } finally {
            engine.destroyForcibly();
        }
        return lastAnswer;
    }

    /** The process that gets killed: about 2,000 decisions per second. */
    private static void decideForever(Path dir) throws Exception {
        try (DataDir data = DataDir.open(dir)) {
            EngineConfig config = EngineConfig.defaults();
            DecisionEngine engine = Recovery.run(data.journal(), RuleSetHistory.of(SampleTraffic.rules()))
                    .engine(config, SampleTraffic.rules(), SampleTraffic.profiles(), FaultHooks.NONE);
            JournalWriter writer = new JournalWriter(
                    engine.journal(),
                    JournalConfig.in(data.journal()),
                    config.shardCount(),
                    new MonotonicClock(0).nowMicros(),
                    JournalListener.NONE);
            engine.start();
            writer.start();
            System.out.println("ready");
            DecisionRequest[] requests = SampleTraffic.traffic(new Random(7), "crash", 200_000);
            for (int i = 0; i < requests.length; i++) {
                DecisionRequest request = requests[i];
                Thread.ofVirtual().start(() -> {
                    engine.decide(request);
                    System.out.println(request.requestId());
                });
                if (i % 4 == 3) {
                    LockSupport.parkNanos(1_000_000);
                }
            }
        }
    }
}
