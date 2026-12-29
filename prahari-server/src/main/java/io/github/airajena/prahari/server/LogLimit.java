package io.github.airajena.prahari.server;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** Lets a log line through at most once every 10 seconds, so that a caller cannot flood the log (11 §4.2). */
public final class LogLimit {

    private static final long EVERY_NANOS = TimeUnit.SECONDS.toNanos(10);

    private final AtomicLong last = new AtomicLong(System.nanoTime() - EVERY_NANOS);

    public boolean allows() {
        long before = last.get();
        long now = System.nanoTime();
        return now - before >= EVERY_NANOS && last.compareAndSet(before, now);
    }
}
