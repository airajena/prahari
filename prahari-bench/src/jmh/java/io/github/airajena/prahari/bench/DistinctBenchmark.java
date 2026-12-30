package io.github.airajena.prahari.bench;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.EventType;
import io.github.airajena.prahari.core.counter.CounterKind;
import io.github.airajena.prahari.core.counter.CounterSpec;
import io.github.airajena.prahari.core.counter.CounterTable;
import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.counter.Window;
import java.util.List;
import java.util.SplittableRandom;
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

/** One payment to a payee who already had this many different payers in the last hour: count them, add this one. */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 4, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@State(Scope.Thread)
public class DistinctBenchmark {

    private static final long T0 = 1_766_000_000_000_000L;
    private static final long PAYEE = 7;

    @Param({"10", "1000", "9999"})
    int payers;

    private CounterTable payees;
    private long[] hashes;
    private final long[] out = new long[1];
    private long time;
    private int next;

    @Setup(Level.Trial)
    public void setUp() {
        payees = new CounterTable(
                EntityType.PAYEE,
                List.of(new CounterSpec(EntityType.PAYEE, CounterKind.DISTINCT, Window.ONE_HOUR, Checkpoint.PAYMENT)),
                1_024);
        hashes = new SplittableRandom(42).longs(payers).toArray();
        time = T0;
        for (long payer : hashes) {
            time += 3_300_000_000L / payers; // spread over 55 minutes
            payees.add(PAYEE, time, EventType.PAYMENT, 100, payer);
        }
    }

    @Benchmark
    public long payment() {
        next = next + 1 == payers ? 0 : next + 1;
        payees.readAndAdd(PAYEE, time, EventType.PAYMENT, 100, hashes[next], out);
        return out[0];
    }
}
