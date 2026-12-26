package io.github.airajena.prahari.core.decision;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.RemovalCause;
import java.time.Duration;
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

    record Claim(long fingerprint, CompletableFuture<Decision> decision) {}

    private final ConcurrentMap<String, Claim> claims;
    private final LongAdder sizeEvictions = new LongAdder();

    IdempotencyCache(ReceiveClock clock) {
        this.claims = Caffeine.newBuilder()
                .expireAfterWrite(KEEP)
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

    /** Frees an ID whose request was refused before anything was counted. */
    void release(String requestId, Claim mine) {
        claims.remove(requestId, mine);
    }

    long sizeEvictions() {
        return sizeEvictions.sum();
    }
}
