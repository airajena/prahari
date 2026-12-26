package io.github.airajena.prahari.core.replay;

import io.github.airajena.prahari.core.replay.Simulation.Fault;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * Runs seeds of the simulation harness (08 §5), from tests or by hand:
 *
 * <pre>
 * ./gradlew :prahari-core:simulate --args="--seed 0x5EED2C419A07 --mode DETERMINISTIC"
 * ./gradlew :prahari-core:simulate --args="--seeds 10000"
 * </pre>
 */
final class Simulate {

    enum Mode {
        /** Everything on one thread: the same seed always gives the same run. */
        DETERMINISTIC,
        /** Real threads: the seed fixes the inputs, not the timing. */
        REAL_THREADS
    }

    static final int REQUESTS = 1_000;

    private Simulate() {}

    /** Throws if an invariant does not hold. */
    static void run(Mode mode, long seed, int requests, Set<Fault> faults) throws Exception {
        Path dir = Files.createTempDirectory("prahari-sim");
        try {
            if (mode == Mode.DETERMINISTIC) {
                Simulation.run(seed, requests, faults, dir);
            } else {
                threaded(seed, requests, faults, dir);
            }
        } finally {
            deleteAll(dir);
        }
    }

    private static void threaded(long seed, int requests, Set<Fault> faults, Path dir) throws Exception {
        String detail;
        try {
            ReplayCheck.Report check =
                    ThreadedRun.run(seed, requests, faults, dir).check();
            if (check.matches()) {
                return;
            }
            detail = check.toString();
        } catch (AssertionError e) {
            detail = e.getMessage();
        }
        throw new AssertionError("""
                SIMULATION FAILED
                  seed:   0x%X
                  mode:   REAL_THREADS
                  detail: %s
                Re-run with (may need a few tries):
                  ./gradlew :prahari-core:simulate --args="--seed 0x%X --mode REAL_THREADS --requests %d"
                """.formatted(seed, detail, seed, requests));
    }

    static void deleteAll(Path dir) throws IOException {
        try (Stream<Path> files = Files.walk(dir)) {
            for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(file);
            }
        }
    }

    /** Runs {@code count} seeds from {@code first} on, several at once. Returns the failures. */
    static List<Throwable> runMany(Mode mode, long first, int count, int requests, int workers)
            throws InterruptedException {
        ConcurrentLinkedQueue<Throwable> failures = new ConcurrentLinkedQueue<>();
        AtomicLong next = new AtomicLong();
        Thread[] threads = new Thread[workers];
        for (int t = 0; t < workers; t++) {
            threads[t] = Thread.ofPlatform().start(() -> {
                long i;
                while ((i = next.getAndIncrement()) < count && failures.size() < 5) {
                    try {
                        run(mode, first + i, requests, EnumSet.allOf(Fault.class));
                    } catch (Throwable e) {
                        failures.add(e);
                    }
                }
            });
        }
        for (Thread t : threads) {
            t.join();
        }
        return List.copyOf(failures);
    }

    /** Half the cores: the machine stays usable. Runs with real threads already use many cores each. */
    static int workers(Mode mode) {
        return mode == Mode.REAL_THREADS ? 1 : Math.max(1, Runtime.getRuntime().availableProcessors() / 2);
    }

    static long randomSeed() {
        return ThreadLocalRandom.current().nextLong(1L << 48);
    }

    public static void main(String[] args) throws Exception {
        Mode mode = Mode.DETERMINISTIC;
        long first = randomSeed();
        int count = 1;
        int requests = REQUESTS;
        for (int i = 0; i + 1 < args.length; i += 2) {
            switch (args[i]) {
                case "--seed" -> first = Long.decode(args[i + 1]);
                case "--seeds" -> count = Integer.parseInt(args[i + 1]);
                case "--mode" -> mode = Mode.valueOf(args[i + 1]);
                case "--requests" -> requests = Integer.parseInt(args[i + 1]);
                default -> throw new IllegalArgumentException("unknown option " + args[i]);
            }
        }
        long from = System.nanoTime();
        System.out.printf("%s: %,d seeds from 0x%X, %,d requests each%n", mode, count, first, requests);
        List<Throwable> failures = runMany(mode, first, count, requests, workers(mode));
        failures.forEach(f -> System.out.println(f.getMessage()));
        System.out.printf("%d failed, %d s%n", failures.size(), (System.nanoTime() - from) / 1_000_000_000);
        System.exit(failures.isEmpty() ? 0 : 1);
    }
}
