package io.github.airajena.prahari.server.outcomes;

import io.github.airajena.prahari.core.EventType;
import io.github.airajena.prahari.core.decision.PaymentOutcome;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * One message of the outcome feed, as JSON (05 §4). Unknown fields are ignored, so whoever writes the feed may add
 * some.
 */
record OutcomeMessage(
        String requestId,
        String outcome,
        String eventTime,
        String userId,
        String deviceId,
        String payeeId,
        Long amountPaise) {

    /** The message can never be used, however often it is read (FM-KFK-2). */
    static final class UnusableException extends Exception {
        private static final long serialVersionUID = 1;

        UnusableException(String message) {
            super(message);
        }
    }

    /** Clocks of other machines differ a little. More than this is a mistake (12 T-18). */
    static final Duration MAX_AHEAD = Duration.ofMinutes(5);

    private static final long MAX_AMOUNT_PAISE = 1_000_000_000_000L;
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_.:-]{1,64}");
    private static final JsonMapper JSON = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .build();

    /** @throws UnusableException with the reason. It never repeats the message, which may hold anything */
    static PaymentOutcome parse(byte[] value, int partition, long offset, Instant now) throws UnusableException {
        OutcomeMessage message;
        try {
            message = value == null ? null : JSON.readValue(value, OutcomeMessage.class);
        } catch (JacksonException e) {
            throw new UnusableException("it is not the expected JSON");
        }
        if (message == null) {
            throw new UnusableException("it is empty");
        }
        return new PaymentOutcome(
                message.type(),
                id("requestId", message.requestId),
                id("userId", message.userId),
                message.deviceId == null || message.deviceId.isEmpty() ? "" : id("deviceId", message.deviceId),
                id("payeeId", message.payeeId),
                message.amount(),
                message.eventMicros(now),
                partition,
                offset);
    }

    private EventType type() throws UnusableException {
        for (EventType type : EventType.values()) {
            if (type.isOutcome() && type.name().equals(outcome)) {
                return type;
            }
        }
        throw new UnusableException("outcome must be SUCCESS, FAILED, CHARGEBACK or FRAUD_CONFIRMED");
    }

    private static String id(String field, String value) throws UnusableException {
        if (value == null || !ID.matcher(value).matches()) {
            throw new UnusableException(field + " must have 1 to 64 of the characters A-Z a-z 0-9 . _ : -");
        }
        return value;
    }

    private long amount() throws UnusableException {
        if (amountPaise == null || amountPaise < 1 || amountPaise > MAX_AMOUNT_PAISE) {
            throw new UnusableException("amountPaise must be 1 to " + MAX_AMOUNT_PAISE);
        }
        return amountPaise;
    }

    private long eventMicros(Instant now) throws UnusableException {
        Instant at;
        try {
            at = Instant.parse(eventTime == null ? "" : eventTime);
        } catch (DateTimeException e) {
            throw new UnusableException("eventTime must be a time like 2026-12-30T10:15:30Z");
        }
        if (at.isBefore(Instant.EPOCH)) {
            throw new UnusableException("eventTime is before 1970");
        }
        if (at.isAfter(now.plus(MAX_AHEAD))) {
            throw new UnusableException("eventTime is in the future");
        }
        return ChronoUnit.MICROS.between(Instant.EPOCH, at);
    }
}
