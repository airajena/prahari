package io.github.airajena.prahari.bench;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.EventType;
import io.github.airajena.prahari.core.counter.CounterKind;
import io.github.airajena.prahari.core.counter.CounterSpec;
import io.github.airajena.prahari.core.counter.CounterTable;
import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.counter.Window;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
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
 * Cost of one {@link CounterTable#readAndAdd} call: read every counter of a key, then add the
 * event. Two shapes from the memory estimate in docs/06: a user table with seven count and sum
 * counters, and a payee table with a distinct-payers counter.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@State(Scope.Thread)
public class CounterTableBenchmark {

    private static final long T0 = 1_766_000_000_000_000L;

    @Param({"10000", "200000"})
    int keys;

    private CounterTable users;
    private CounterTable payees;
    private long[] userOut;
    private long[] payeeOut;
    private long[] keyHashes;
    private long time;
    private int next;

    @Setup(Level.Trial)
    public void setUp() {
        users = new CounterTable(
                EntityType.USER,
                List.of(
                        spec(EntityType.USER, CounterKind.COUNT, Window.ONE_MINUTE, Checkpoint.PAYMENT),
                        spec(EntityType.USER, CounterKind.COUNT, Window.ONE_HOUR, Checkpoint.PAYMENT),
                        spec(EntityType.USER, CounterKind.COUNT, Window.ONE_DAY, Checkpoint.PAYMENT),
                        spec(EntityType.USER, CounterKind.SUM, Window.ONE_HOUR, Checkpoint.PAYMENT),
                        spec(EntityType.USER, CounterKind.SUM, Window.ONE_DAY, Checkpoint.PAYMENT),
                        spec(EntityType.USER, CounterKind.COUNT, Window.ONE_HOUR, Checkpoint.ADD_PAYEE),
                        spec(EntityType.USER, CounterKind.COUNT, Window.ONE_DAY, Checkpoint.ADD_PAYEE)),
                keys * 2);
        payees = new CounterTable(
                EntityType.PAYEE,
                List.of(
                        spec(EntityType.PAYEE, CounterKind.COUNT, Window.ONE_HOUR, Checkpoint.PAYMENT),
                        spec(EntityType.PAYEE, CounterKind.SUM, Window.ONE_DAY, Checkpoint.PAYMENT),
                        spec(EntityType.PAYEE, CounterKind.DISTINCT, Window.ONE_HOUR, Checkpoint.PAYMENT)),
                keys * 2);
        userOut = new long[users.specs().size()];
        payeeOut = new long[payees.specs().size()];

        keyHashes = new long[keys];
        java.util.SplittableRandom random = new java.util.SplittableRandom(42);
        for (int i = 0; i < keys; i++) {
            keyHashes[i] = random.nextLong();
        }
        time = T0;
        // Touch every key once so the benchmark measures steady state, not key creation.
        for (long key : keyHashes) {
            users.readAndAdd(key, time, EventType.PAYMENT, 100, 0, userOut);
            payees.readAndAdd(key, time, EventType.PAYMENT, 100, 1, payeeOut);
        }
    }

    @Benchmark
    public long userTable() {
        int i = nextIndex();
        time += 1_000; // 1 ms per event
        return users.readAndAdd(keyHashes[i], time, EventType.PAYMENT, 250_000, 0, userOut) + userOut[0];
    }

    @Benchmark
    public long payeeTableWithDistinct() {
        int i = nextIndex();
        time += 1_000;
        long payer = (i * 31L) & 63;
        return payees.readAndAdd(keyHashes[i], time, EventType.PAYMENT, 250_000, payer, payeeOut) + payeeOut[2];
    }

    private int nextIndex() {
        int i = next;
        next = (i + 1 == keys) ? 0 : i + 1;
        return i;
    }

    private static CounterSpec spec(EntityType entity, CounterKind kind, Window window, Checkpoint checkpoint) {
        return new CounterSpec(entity, kind, window, checkpoint);
    }
}
