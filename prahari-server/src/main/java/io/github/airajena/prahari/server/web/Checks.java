package io.github.airajena.prahari.server.web;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Collects everything wrong with a request, so the caller hears it all at once. */
public final class Checks {

    public static final int MAX_NOTE_LENGTH = 500;

    private final List<ErrorDetail> problems = new ArrayList<>();

    public Checks require(boolean ok, String field, String message) {
        if (!ok) {
            problems.add(ErrorDetail.field(field, message));
        }
        return this;
    }

    /** Postgres cannot store the character with code 0 in a text. */
    public Checks storable(String field, String text) {
        return require(text == null || text.indexOf('\0') < 0, field, "must not contain the character with code 0");
    }

    /** An optional remark, such as a reason. */
    public Checks note(String field, String text) {
        require(
                text == null || text.length() <= MAX_NOTE_LENGTH,
                field,
                "must be at most " + MAX_NOTE_LENGTH + " characters");
        return storable(field, text);
    }

    /** Returns {@code null}, and notes the problem, if the text is not one of the enum's names. */
    public <E extends Enum<E>> E oneOf(String field, String text, Class<E> type) {
        for (E value : type.getEnumConstants()) {
            if (value.name().equals(text)) {
                return value;
            }
        }
        require(false, field, "must be one of " + Arrays.toString(type.getEnumConstants()));
        return null;
    }

    /** @throws ApiException if there was any problem */
    public void done() {
        if (!problems.isEmpty()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "The request is not valid.", problems);
        }
    }
}
