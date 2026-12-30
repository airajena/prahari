package io.github.airajena.prahari.core.decision;

import io.github.airajena.prahari.core.EventType;
import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.counter.KeyHashing;
import java.util.Objects;

/**
 * What became of a payment, as the outcome feed tells it (FR-52).
 *
 * @param requestId the payment's request. Not checked, because a chargeback can come when nobody remembers it
 * @param deviceId empty if not known
 * @param eventMicros when it happened, in epoch microseconds. Often long before it is heard of
 * @param partition where in the feed this is, together with {@code offset}
 */
public record PaymentOutcome(
        EventType type,
        String requestId,
        String userId,
        String deviceId,
        String payeeId,
        long amountPaise,
        long eventMicros,
        int partition,
        long offset) {

    public PaymentOutcome {
        Objects.requireNonNull(requestId, "requestId");
        Objects.requireNonNull(userId, "userId");
        Objects.requireNonNull(deviceId, "deviceId");
        Objects.requireNonNull(payeeId, "payeeId");
        if (!type.isOutcome()) {
            throw new IllegalArgumentException(type + " is not an outcome");
        }
        if (partition < 0 || partition > 0xFFFF || offset < 0) {
            throw new IllegalArgumentException("no place in a feed: " + partition + "/" + offset);
        }
    }

    /** Nothing can happen after it was heard of, so a clock that runs ahead must not move the windows. */
    PaymentOutcome notAfter(long micros) {
        return eventMicros <= micros
                ? this
                : new PaymentOutcome(
                        type, requestId, userId, deviceId, payeeId, amountPaise, micros, partition, offset);
    }

    public long keyHash(EntityType entity) {
        return switch (entity) {
            case USER -> KeyHashing.user(userId);
            case DEVICE -> KeyHashing.device(deviceId);
            case PAYEE -> KeyHashing.payee(payeeId);
            case PAIR -> KeyHashing.pair(userId, payeeId);
        };
    }

    String name(EntityType entity) {
        return switch (entity) {
            case USER -> userId;
            case DEVICE -> deviceId;
            case PAYEE -> payeeId;
            case PAIR -> null;
        };
    }
}
