package io.github.airajena.prahari.bench;

import io.github.airajena.prahari.core.queue.MessageQueue;
import io.github.airajena.prahari.core.queue.QueueType;
import java.util.concurrent.TimeUnit;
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
import org.openjdk.jmh.infra.Control;

/**
 * How long a caller waits for a shard that does nothing but answer: put a message into the queue, wait until the
 * consumer has set its flag. Percentiles of the {@code ask} methods; the {@code answer} methods are the consumer.
 */
@BenchmarkMode(Mode.SampleTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 4, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
public class HandoffBenchmark {

    @State(Scope.Thread)
    public static class Message {
        volatile boolean answered;
    }

    @State(Scope.Group)
    public static class Queue {
        @Param({"ARRAY_BLOCKING", "JCTOOLS", "PRAHARI_RING"})
        QueueType type;

        MessageQueue<Message> queue;

        @Setup(Level.Iteration)
        public void setUp() {
            queue = type.create(1_024);
        }
    }

    @Benchmark
    @Group("oneCaller")
    @GroupThreads(1)
    public void ask1(Queue q, Message message, Control control) {
        ask(q, message, control);
    }

    @Benchmark
    @Group("oneCaller")
    @GroupThreads(1)
    public void answer1(Queue q) {
        answer(q);
    }

    @Benchmark
    @Group("fourCallers")
    @GroupThreads(4)
    public void ask4(Queue q, Message message, Control control) {
        ask(q, message, control);
    }

    @Benchmark
    @Group("fourCallers")
    @GroupThreads(1)
    public void answer4(Queue q) {
        answer(q);
    }

    private static void ask(Queue q, Message message, Control control) {
        message.answered = false;
        if (!q.queue.offer(message)) {
            return;
        }
        while (!message.answered && !control.stopMeasurement) {
            Thread.onSpinWait();
        }
    }

    private static void answer(Queue q) {
        Message message = q.queue.poll();
        if (message != null) {
            message.answered = true;
        }
    }
}
