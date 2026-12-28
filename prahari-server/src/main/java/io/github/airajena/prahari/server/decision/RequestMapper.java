package io.github.airajena.prahari.server.decision;

import com.google.protobuf.Timestamp;
import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import java.util.Map;
import prahari.grpc.v1.DecideRequest;

/** Checks a request against the field rules (05 §2.2) and turns it into the engine's form. */
final class RequestMapper {

    /** The message names the field, and is meant for the caller. */
    static final class InvalidRequestException extends Exception {

        private static final long serialVersionUID = 1L;

        InvalidRequestException(String field, String problem) {
            super(field + ": " + problem);
        }
    }

    private static final int MAX_ID = 64;
    private static final int MAX_CATEGORY = 32;
    private static final long MAX_AMOUNT_PAISE = 1_000_000_000_000L;
    private static final int MAX_METADATA_KEY = 64;

    /** The years 1 to 9999, all that a protobuf timestamp may hold. */
    private static final long MIN_SECONDS = -62_135_596_800L;

    private static final long MAX_SECONDS = 253_402_300_799L;

    private RequestMapper() {}

    static DecisionRequest toEngine(DecideRequest request) throws InvalidRequestException {
        String requestId = id("request_id", request.getRequestId());
        Checkpoint checkpoint = switch (request.getCheckpoint()) {
            case CHECKPOINT_PAYMENT -> Checkpoint.PAYMENT;
            case CHECKPOINT_ADD_PAYEE -> Checkpoint.ADD_PAYEE;
            case CHECKPOINT_UNSPECIFIED, UNRECOGNIZED ->
                throw new InvalidRequestException("checkpoint", "must be CHECKPOINT_PAYMENT or CHECKPOINT_ADD_PAYEE");
        };
        return new DecisionRequest(
                requestId,
                checkpoint,
                id("user_id", request.getUserId()),
                id("device_id", request.getDeviceId()),
                id("payee_id", request.getPayeeId()),
                amount(checkpoint, request.getAmountPaise()),
                category(checkpoint, request.getMerchantCategory()),
                request.getDeviceIsNew(),
                request.getPayeeIsNew(),
                request.hasClientTime() ? micros(request.getClientTime()) : 0,
                metadata(request.getMetadataMap()));
    }

    private static String id(String field, String value) throws InvalidRequestException {
        if (value.isEmpty() || value.length() > MAX_ID) {
            throw new InvalidRequestException(field, "must have 1 to " + MAX_ID + " characters");
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!isWordCharacter(c) && c != '.' && c != ':' && c != '-') {
                throw new InvalidRequestException(field, "may only contain A-Z a-z 0-9 . _ : -");
            }
        }
        return value;
    }

    private static long amount(Checkpoint checkpoint, long paise) throws InvalidRequestException {
        if (checkpoint == Checkpoint.ADD_PAYEE) {
            if (paise != 0) {
                throw new InvalidRequestException("amount_paise", "must be 0 for CHECKPOINT_ADD_PAYEE");
            }
        } else if (paise < 1 || paise > MAX_AMOUNT_PAISE) {
            throw new InvalidRequestException(
                    "amount_paise", "must be 1 to " + MAX_AMOUNT_PAISE + " for CHECKPOINT_PAYMENT");
        }
        return paise;
    }

    private static String category(Checkpoint checkpoint, String value) throws InvalidRequestException {
        if (checkpoint == Checkpoint.ADD_PAYEE && !value.isEmpty()) {
            throw new InvalidRequestException("merchant_category", "must be empty for CHECKPOINT_ADD_PAYEE");
        }
        if (value.length() > MAX_CATEGORY) {
            throw new InvalidRequestException("merchant_category", "must have at most " + MAX_CATEGORY + " characters");
        }
        for (int i = 0; i < value.length(); i++) {
            if (!isWordCharacter(value.charAt(i))) {
                throw new InvalidRequestException("merchant_category", "may only contain A-Z a-z 0-9 _");
            }
        }
        return value;
    }

    private static long micros(Timestamp time) throws InvalidRequestException {
        if (time.getSeconds() < MIN_SECONDS
                || time.getSeconds() > MAX_SECONDS
                || time.getNanos() < 0
                || time.getNanos() > 999_999_999) {
            throw new InvalidRequestException("client_time", "is not a valid time");
        }
        return time.getSeconds() * 1_000_000 + time.getNanos() / 1_000;
    }

    private static Map<String, String> metadata(Map<String, String> metadata) throws InvalidRequestException {
        if (metadata.size() > DecisionRequest.MAX_METADATA_ENTRIES) {
            throw new InvalidRequestException(
                    "metadata", "must have at most " + DecisionRequest.MAX_METADATA_ENTRIES + " entries");
        }
        for (Map.Entry<String, String> entry : metadata.entrySet()) {
            if (entry.getKey().isEmpty() || entry.getKey().length() > MAX_METADATA_KEY) {
                throw new InvalidRequestException(
                        "metadata", "every key must have 1 to " + MAX_METADATA_KEY + " characters");
            }
            if (entry.getValue().length() > DecisionRequest.MAX_TEXT_LENGTH) {
                throw new InvalidRequestException(
                        "metadata", "every value must have at most " + DecisionRequest.MAX_TEXT_LENGTH + " characters");
            }
        }
        return metadata;
    }

    private static boolean isWordCharacter(char c) {
        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_';
    }
}
