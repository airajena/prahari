package io.github.airajena.prahari.core.decision;

import com.dynatrace.hash4j.hashing.Hashing;
import io.github.airajena.prahari.core.Checkpoint;
import java.util.Objects;

/**
 * One question to the engine: may this payment, or this new payee, go ahead?
 *
 * <p>The API layer checks lengths and formats before building this.
 *
 * @param requestId the caller's ID for this request; repeats within 10 minutes get the same answer
 * @param amountPaise 0 at {@code ADD_PAYEE}, which has no amount
 * @param merchantCategory empty if not given
 */
public record DecisionRequest(
        String requestId,
        Checkpoint checkpoint,
        String userId,
        String deviceId,
        String payeeId,
        long amountPaise,
        String merchantCategory,
        boolean deviceIsNew,
        boolean payeeIsNew) {

    public DecisionRequest {
        Objects.requireNonNull(requestId, "requestId");
        Objects.requireNonNull(checkpoint, "checkpoint");
        Objects.requireNonNull(userId, "userId");
        Objects.requireNonNull(deviceId, "deviceId");
        Objects.requireNonNull(payeeId, "payeeId");
        Objects.requireNonNull(merchantCategory, "merchantCategory");
        if (amountPaise < 0) {
            throw new IllegalArgumentException("amountPaise must not be negative");
        }
    }

    /**
     * A 64-bit hash of every field except {@code requestId}, to spot one ID reused for two different
     * requests (06 §5). It is stored in the journal, so the field order must never change. {@code
     * putString} includes each string's length, so "ab"+"c" and "a"+"bc" differ.
     */
    public long fingerprint() {
        return Hashing.xxh3_64()
                .hashStream()
                .putByte(checkpoint.code())
                .putString(userId)
                .putString(payeeId)
                .putString(deviceId)
                .putLong(amountPaise)
                .putString(merchantCategory)
                .putBoolean(deviceIsNew)
                .putBoolean(payeeIsNew)
                .getAsLong();
    }
}
