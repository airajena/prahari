package io.github.airajena.prahari.bench;

import com.sun.management.OperatingSystemMXBean;
import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.time.Instant;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAccumulator;
import java.util.concurrent.atomic.LongAdder;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedThread;
import jdk.jfr.consumer.RecordingStream;

/**
 * What the JVM of a benchmark did while it was measured: processor time, garbage collector pauses, and memory
 * allocated, for the shard threads exactly.
 */
final class JvmWatch implements AutoCloseable {

    private static final String SHARD = "prahari-shard-";

    private final OperatingSystemMXBean system = (OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
    private final ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
    private final RecordingStream events = new RecordingStream();
    private final LongAdder pauses = new LongAdder();
    private final LongAccumulator longestPause = new LongAccumulator(Math::max, 0);
    private final Map<String, LongAdder> samples = new ConcurrentHashMap<>();
    /** Events arrive up to a second late, so what counts is when they happened. */
    private volatile Instant from = Instant.MAX;

    private volatile Instant to = Instant.MAX;
    private long startNanos;
    private long startCpu;
    private long startAllocated;
    private Map<Long, Long> startShards = Map.of();

    /** @param sampleAllocations also find out which threads allocate, with the flight recorder */
    JvmWatch(boolean sampleAllocations) {
        events.enable("jdk.GCPhasePause").withoutThreshold();
        events.onEvent("jdk.GCPhasePause", event -> {
            if (isMeasured(event)) {
                pauses.increment();
                longestPause.accumulate(event.getDuration().toNanos());
            }
        });
        if (sampleAllocations) {
            events.enable("jdk.ObjectAllocationSample").with("throttle", "2000/s");
            events.onEvent("jdk.ObjectAllocationSample", event -> {
                if (isMeasured(event)) {
                    samples.computeIfAbsent(group(event.getThread()), _ -> new LongAdder())
                            .increment();
                }
            });
        }
        events.startAsync();
        system.getCpuLoad(); // the first call takes up to 4 seconds on Windows
    }

    private boolean isMeasured(RecordedEvent event) {
        return !event.getStartTime().isBefore(from) && event.getStartTime().isBefore(to);
    }

    private static String group(RecordedThread thread) {
        if (thread == null) {
            return "unknown";
        }
        if (thread.isVirtual()) {
            return "requests";
        }
        String name = thread.getJavaName();
        return name == null ? "unknown" : name.replaceAll("[0-9]+$", "").replaceAll("-$", "");
    }

    void startMeasuring() {
        startShards = shardBytes();
        startAllocated = threads.getTotalThreadAllocatedBytes();
        system.getCpuLoad(); // the next call tells the load since this one
        startCpu = system.getProcessCpuTime();
        startNanos = System.nanoTime();
        from = Instant.now();
    }

    private Map<Long, Long> shardBytes() {
        Map<Long, Long> bytes = new HashMap<>();
        for (ThreadInfo thread : threads.getThreadInfo(threads.getAllThreadIds())) {
            if (thread != null && thread.getThreadName().startsWith(SHARD)) {
                bytes.put(thread.getThreadId(), threads.getThreadAllocatedBytes(thread.getThreadId()));
            }
        }
        return bytes;
    }

    /** Call before the shards stop. */
    Map<String, String> notes(long requests) throws InterruptedException {
        double cores = (double) (system.getProcessCpuTime() - startCpu) / (System.nanoTime() - startNanos);
        long allocated = threads.getTotalThreadAllocatedBytes() - startAllocated;
        long byShards = 0;
        for (Map.Entry<Long, Long> shard : shardBytes().entrySet()) {
            byShards += shard.getValue() - startShards.getOrDefault(shard.getKey(), 0L);
        }
        to = Instant.now();
        double machine = system.getCpuLoad() * system.getAvailableProcessors();
        events.stop(); // delivers what is still waiting
        Map<String, String> notes = new TreeMap<>();
        notes.put("cores", String.format(Locale.ROOT, "%.2f", cores));
        // Everything on this computer. Much more than this benchmark needs means that something else was running.
        notes.put("machineCores", String.format(Locale.ROOT, "%.2f", machine));
        notes.put("bytesPerRequest", Long.toString(allocated / Math.max(1, requests)));
        notes.put("shardBytes", Long.toString(byShards));
        notes.put("gcPauses", Long.toString(pauses.sum()));
        notes.put("gcLongestMicros", Long.toString(longestPause.get() / 1_000));
        samples.forEach((group, count) -> notes.put("samples:" + group, Long.toString(count.sum())));
        return notes;
    }

    @Override
    public void close() {
        events.close();
    }
}
