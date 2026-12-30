package io.github.airajena.prahari.server;

import io.github.airajena.prahari.core.snapshot.SnapshotHeader;
import io.github.airajena.prahari.core.snapshot.SnapshotListener;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Counts and logs what the snapshot writer does. */
final class SnapshotMetrics implements SnapshotListener {

    private static final Logger LOG = LoggerFactory.getLogger(SnapshotMetrics.class);

    private final Timer[] pauses;
    private final AtomicLong[] bytes;
    private final AtomicLong[] takenAt;
    private final Counter written;
    private final Counter failed;

    SnapshotMetrics(MeterRegistry metrics, int shards) {
        pauses = new Timer[shards];
        bytes = new AtomicLong[shards];
        takenAt = new AtomicLong[shards];
        for (int i = 0; i < shards; i++) {
            String shard = Integer.toString(i);
            pauses[i] = Timer.builder("prahari.snapshot.pause")
                    .tag("shard", shard)
                    .serviceLevelObjectives(
                            Duration.ofNanos(50_000),
                            Duration.ofNanos(100_000),
                            Duration.ofNanos(250_000),
                            Duration.ofNanos(500_000),
                            Duration.ofMillis(1),
                            Duration.ofMillis(5),
                            Duration.ofMillis(20))
                    .register(metrics);
            AtomicLong size = new AtomicLong();
            AtomicLong time = new AtomicLong(System.nanoTime());
            bytes[i] = size;
            takenAt[i] = time;
            Gauge.builder("prahari.snapshot.bytes", size::get)
                    .tag("shard", shard)
                    .register(metrics);
            Gauge.builder("prahari.snapshot.age", () -> (System.nanoTime() - time.get()) / 1e9)
                    .baseUnit("seconds")
                    .tag("shard", shard)
                    .register(metrics);
        }
        written = metrics.counter("prahari.snapshots", "result", "written");
        failed = metrics.counter("prahari.snapshots", "result", "failed");
    }

    @Override
    public void taken(SnapshotHeader header, long size, long copyNanos, long longestHoldNanos, long tookNanos) {
        int shard = header.shardId();
        pauses[shard].record(longestHoldNanos, TimeUnit.NANOSECONDS);
        bytes[shard].set(size);
        takenAt[shard].set(System.nanoTime());
        written.increment();
        LOG.atDebug()
                .addKeyValue("shard", shard)
                .addKeyValue("shardSeq", header.shardSeq())
                .addKeyValue("bytes", size)
                .log(
                        "snapshot_written: shard {}, {} bytes, {} µs of copying, at most {} µs at a time, {} ms in all",
                        shard,
                        size,
                        copyNanos / 1_000,
                        longestHoldNanos / 1_000,
                        tookNanos / 1_000_000);
    }

    @Override
    public void failed(int shardId, Exception error) {
        failed.increment();
        LOG.warn("snapshot_failed: shard {}: {}. The next restart may take longer", shardId, error.toString());
    }
}
