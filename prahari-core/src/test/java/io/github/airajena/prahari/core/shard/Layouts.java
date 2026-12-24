package io.github.airajena.prahari.core.shard;

import static io.github.airajena.prahari.core.counter.CounterKind.COUNT;
import static io.github.airajena.prahari.core.counter.CounterKind.DISTINCT;
import static io.github.airajena.prahari.core.counter.CounterKind.SUM;
import static io.github.airajena.prahari.core.counter.EntityType.DEVICE;
import static io.github.airajena.prahari.core.counter.EntityType.PAIR;
import static io.github.airajena.prahari.core.counter.EntityType.PAYEE;
import static io.github.airajena.prahari.core.counter.EntityType.USER;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.counter.CounterSpec;
import io.github.airajena.prahari.core.counter.Window;
import java.util.List;

/** Counter layouts shared by the shard tests. Value index = position among the entity's specs. */
final class Layouts {

    static final int USER_COUNT_24H = 0;
    static final int USER_SUM_24H = 1;

    private Layouts() {}

    /** A realistic layout touching every entity type, including distinct payers. */
    static CounterLayout full() {
        return new CounterLayout(List.of(
                new CounterSpec(USER, COUNT, Window.ONE_DAY, Checkpoint.PAYMENT),
                new CounterSpec(USER, SUM, Window.ONE_DAY, Checkpoint.PAYMENT),
                new CounterSpec(USER, COUNT, Window.ONE_MINUTE, Checkpoint.PAYMENT),
                new CounterSpec(USER, SUM, Window.ONE_HOUR, Checkpoint.PAYMENT),
                new CounterSpec(USER, COUNT, Window.ONE_DAY, Checkpoint.ADD_PAYEE),
                new CounterSpec(DEVICE, COUNT, Window.ONE_HOUR, Checkpoint.PAYMENT),
                new CounterSpec(PAYEE, COUNT, Window.ONE_HOUR, Checkpoint.PAYMENT),
                new CounterSpec(PAYEE, DISTINCT, Window.ONE_HOUR, Checkpoint.PAYMENT),
                new CounterSpec(PAYEE, DISTINCT, Window.ONE_DAY, Checkpoint.PAYMENT),
                new CounterSpec(PAIR, COUNT, Window.ONE_DAY, Checkpoint.PAYMENT),
                new CounterSpec(PAIR, SUM, Window.ONE_DAY, Checkpoint.PAYMENT)));
    }

    /** Just user count and sum over 24 h: the simplest layout for exact-total checks. */
    static CounterLayout userOnly() {
        return new CounterLayout(List.of(
                new CounterSpec(USER, COUNT, Window.ONE_DAY, Checkpoint.PAYMENT),
                new CounterSpec(USER, SUM, Window.ONE_DAY, Checkpoint.PAYMENT)));
    }
}
