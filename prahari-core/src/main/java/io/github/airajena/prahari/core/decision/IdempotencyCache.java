package io.github.airajena.prahari.core.decision;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.github.benmanes.caffeine.cache.RemovalCause;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Remembers each {@code requestId} for 10 minutes (FR-11). The first request with an ID claims it and
 * later completes the claim with its decision; every repeat gets that same claim and waits on it, so
 * two copies arriving together still cause one evaluation (FR-12).
 *
 * <p>Time comes from the receive clock, so replay and tests control expiry.
 */
final class IdempotencyCache {

    static final Duration KEEP = Duration.ofMinutes(10);

    /** Never reached at planned rates. Beyond it, repeats could be evaluated twice. */
    static final long MAX_ENTRIES = 5_000_000;

    /** @param keep how long to remember this claim; less than {@link #KEEP} only after a restart */
    record Claim(long fingerprint, CompletableFuture<Decision> decision, Duration keep) {

        Claim(long fingerprint) {
            this(fingerprint, new CompletableFuture<>(), KEEP);
        }
    }

    private final ReceiveClock clock;
    private final ConcurrentMap<String, Claim> claims;
    private final LongAdder sizeEvictions = new LongAdder();

    IdempotencyCache(ReceiveClock clock) {
        this.clock = clock;
        this.claims = Caffeine.newBuilder()
                .expireAfter(Expiry.creating((String id, Claim claim) -> claim.keep()))
                .maximumSize(MAX_ENTRIES)
                .ticker(() -> clock.nowMicros() * 1_000)
                .evictionListener((String id, Claim claim, RemovalCause cause) -> {
                    if (cause == RemovalCause.SIZE) {
                        sizeEvictions.increment();
                    }
                })
                .<String, Claim>build()
                .asMap();
    }

    /** Claims the ID for {@code mine}. Returns {@code null} if it was free, else the earlier claim. */
    Claim claim(String requestId, Claim mine) {
        return claims.putIfAbsent(requestId, mine);
    }

    /** Remembers an answer given before a restart, for what is left of its 10 minutes (FR-13). */
    void restore(AnsweredRequest answered) {
        Duration age = Duration.of(clock.nowMicros() - answered.receiveMicros(), ChronoUnit.MICROS);
        if (age.compareTo(KEEP) < 0) {
            claims.put(
                    answered.requestId(),
                    new Claim(
                            answered.fingerprint(),
                            CompletableFuture.completedFuture(answered.decision()),
                            KEEP.minus(age)));
        }
    }

    /** Frees an ID whose request was refused before anything was counted. */
    void release(String requestId, CompletableFuture<Decision> mine) {
        claims.computeIfPresent(requestId, (id, claim) -> claim.decision() == mine ? null : claim);
    }

    /** Counts some that are too old, until the cache gets to removing them. */
    int size() {
        return claims.size();
    }

    long sizeEvictions() {
        return sizeEvictions.sum();
    }
}
