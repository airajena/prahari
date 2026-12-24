package io.github.airajena.prahari.bench;

import io.github.airajena.prahari.core.queue.MessageQueue;
import io.github.airajena.prahari.core.queue.QueueType;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.AuxCounters;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Group;
import org.openjdk.jmh.annotations.GroupThreads;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

/**
 * Throughput of the three shard queues with one consumer and 1 or 4 producers.
 *
 * <p>Each benchmark method is one attempt. The {@code offered} and {@code polled} counters report
 * only successful operations, so failed offers (queue full) and empty polls don't inflate the
 * score: read {@code polled} as "messages moved per second".
 */
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
public class QueueBenchmark {

    private static final Object MESSAGE = new Object();

    @State(Scope.Group)
    public static class Queue {
        @Param({"ARRAY_BLOCKING", "JCTOOLS", "PRAHARI_RING"})
        QueueType type;

        @Param({"1024"})
        int capacity;

        MessageQueue<Object> queue;

        @Setup(Level.Iteration)
        public void setUp() {
            queue = type.create(capacity);
        }
    }

    @AuxCounters(AuxCounters.Type.OPERATIONS)
    @State(Scope.Thread)
    public static class Offers {
        public long offered;
        public long offerFull;

        @Setup(Level.Iteration)
        public void reset() {
            offered = 0;
            offerFull = 0;
        }
    }

    @AuxCounters(AuxCounters.Type.OPERATIONS)
    @State(Scope.Thread)
    public static class Polls {
        public long polled;
        public long pollEmpty;

        @Setup(Level.Iteration)
        public void reset() {
            polled = 0;
            pollEmpty = 0;
        }
    }

    @Benchmark
    @Group("oneProducer")
    @GroupThreads(1)
    public void offer1(Queue q, Offers counts) {
        offer(q, counts);
    }

    @Benchmark
    @Group("oneProducer")
    @GroupThreads(1)
    public void poll1(Queue q, Polls counts) {
        poll(q, counts);
    }

    @Benchmark
    @Group("fourProducers")
    @GroupThreads(4)
    public void offer4(Queue q, Offers counts) {
        offer(q, counts);
    }

    @Benchmark
    @Group("fourProducers")
    @GroupThreads(1)
    public void poll4(Queue q, Polls counts) {
        poll(q, counts);
    }

    private static void offer(Queue q, Offers counts) {
        if (q.queue.offer(MESSAGE)) {
            counts.offered++;
        } else {
            counts.offerFull++;
        }
    }

    private static void poll(Queue q, Polls counts) {
        if (q.queue.poll() != null) {
            counts.polled++;
        } else {
            counts.pollEmpty++;
        }
    }
}
