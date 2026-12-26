package io.github.airajena.prahari.core.decision;

import com.dynatrace.hash4j.hashing.Hashing;
import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.counter.KeyHashing;
import java.util.Map;
import java.util.Objects;

/**
 * One question to the engine: may this payment, or this new payee, go ahead?
 *
 * <p>The API layer checks lengths and formats before building this. The looser limits here only make
 * sure that any request fits in one journal record.
 *
 * @param requestId the caller's ID for this request; repeats within 10 minutes get the same answer
 * @param amountPaise 0 at {@code ADD_PAYEE}, which has no amount
 * @param merchantCategory empty if not given
 * @param clientTimeMicros the caller's own time, or 0; journaled for debugging, never used to decide
 * @param metadata the caller's free-form tags; journaled, never visible to rules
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
        boolean payeeIsNew,
        long clientTimeMicros,
        Map<String, String> metadata) {

    public static final int MAX_TEXT_LENGTH = 256;
    public static final int MAX_METADATA_ENTRIES = 16;

    public DecisionRequest {
        Objects.requireNonNull(checkpoint, "checkpoint");
        checkText(requestId, "requestId");
        checkText(userId, "userId");
        checkText(deviceId, "deviceId");
        checkText(payeeId, "payeeId");
        checkText(merchantCategory, "merchantCategory");
        metadata = Map.copyOf(metadata);
        if (metadata.size() > MAX_METADATA_ENTRIES) {
            throw new IllegalArgumentException("metadata has more than " + MAX_METADATA_ENTRIES + " entries");
        }
        metadata.forEach((key, value) -> {
            checkText(key, "metadata key");
            checkText(value, "metadata value");
        });
        if (amountPaise < 0) {
            throw new IllegalArgumentException("amountPaise must not be negative");
        }
    }

    /** A request without client time or metadata. */
    public DecisionRequest(
            String requestId,
            Checkpoint checkpoint,
            String userId,
            String deviceId,
            String payeeId,
            long amountPaise,
            String merchantCategory,
            boolean deviceIsNew,
            boolean payeeIsNew) {
        this(
                requestId,
                checkpoint,
                userId,
                deviceId,
                payeeId,
                amountPaise,
                merchantCategory,
                deviceIsNew,
                payeeIsNew,
                0,
                Map.of());
    }

    private static void checkText(String text, String name) {
        if (Objects.requireNonNull(text, name).length() > MAX_TEXT_LENGTH) {
            throw new IllegalArgumentException(name + " is longer than " + MAX_TEXT_LENGTH + " characters");
        }
    }

    /** The counter key of one of this request's entities. */
    public long keyHash(EntityType entity) {
        return switch (entity) {
            case USER -> KeyHashing.user(userId);
            case DEVICE -> KeyHashing.device(deviceId);
            case PAYEE -> KeyHashing.payee(payeeId);
            case PAIR -> KeyHashing.pair(userId, payeeId);
        };
    }

    /**
     * A 64-bit hash of the fields that make up the question, to spot one ID reused for two different
     * requests (06 §5). The ID itself, client time and metadata are left out. It is stored in the journal, so the field order must never change. {@code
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
