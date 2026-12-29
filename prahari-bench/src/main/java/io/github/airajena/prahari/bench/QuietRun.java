package io.github.airajena.prahari.bench;

import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Runs a command while no other program keeps the processors busy. It waits for a quiet moment first, and answers with
 * exit code {@value #DISTURBED} if another program was busy during the run, so that the caller can repeat it.
 *
 * <p>Another program is every process that this user may look at, except the JVMs of the JDK that runs this one: those
 * are the benchmark and the server. The virtual machine of Docker belongs to the system and does not count either.
 */
final class QuietRun {

    static final int DISTURBED = 75;
    /** Editors and browsers in the background stay below this. A build, a video or a rendering does not. */
    private static final double BUSY_CORES = 1.5;

    private static final Duration LOOK = Duration.ofSeconds(3);
    private static final Duration PATIENCE = Duration.ofHours(1);
    private static final Path OWN_JDK = Path.of(System.getProperty("java.home"));

    private QuietRun() {}

    public static void main(String[] command) throws Exception {
        long giveUp = System.nanoTime() + PATIENCE.toNanos();
        boolean told = false;
        while (true) {
            Look look = new Look();
            TimeUnit.NANOSECONDS.sleep(LOOK.toNanos());
            double cores = look.coresOfOthers();
            if (cores < BUSY_CORES) {
                break;
            }
            if (!told) {
                System.err.printf("other programs use %.1f processors; waiting%n", cores);
                told = true;
            }
            if (System.nanoTime() > giveUp) {
                System.err.println("the machine did not get quiet");
                System.exit(1);
            }
        }
        Look look = new Look();
        int code = new ProcessBuilder(List.of(command)).inheritIO().start().waitFor();
        double cores = look.coresOfOthers();
        if (code == 0 && cores >= BUSY_CORES) {
            System.err.printf("other programs used %.1f processors during the run%n", cores);
            code = DISTURBED;
        }
        System.exit(code);
    }

    /** The processor time of the others from now on. */
    private static final class Look {

        private final long startNanos = System.nanoTime();
        private final Map<Long, Duration> before = processorTimes();

        double coresOfOthers() {
            long used = 0;
            for (Map.Entry<Long, Duration> process : processorTimes().entrySet()) {
                Duration earlier = before.getOrDefault(process.getKey(), Duration.ZERO);
                used += Math.max(0, process.getValue().minus(earlier).toNanos());
            }
            return (double) used / (System.nanoTime() - startNanos);
        }

        private static Map<Long, Duration> processorTimes() {
            Map<Long, Duration> times = new HashMap<>();
            ProcessHandle.allProcesses().forEach(process -> {
                ProcessHandle.Info info = process.info();
                boolean own = info.command()
                        .map(command -> Path.of(command).startsWith(OWN_JDK))
                        .orElse(true);
                if (!own) {
                    info.totalCpuDuration().ifPresent(time -> times.put(process.pid(), time));
                }
            });
            return times;
        }
    }
}
