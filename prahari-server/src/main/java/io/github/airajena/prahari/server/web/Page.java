package io.github.airajena.prahari.server.web;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.function.Function;

/**
 * One page of a list, newest first (05 §3.2).
 *
 * @param nextCursor where the next page starts, or {@code null} on the last page
 */
public record Page<T>(List<T> items, String nextCursor) {

    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_LIMIT = 200;

    public static int limit(Integer asked) {
        new Checks()
                .require(asked == null || (asked >= 1 && asked <= MAX_LIMIT), "limit", "must be 1 to " + MAX_LIMIT)
                .done();
        return asked == null ? DEFAULT_LIMIT : asked;
    }

    /**
     * @param rows up to {@code limit + 1} rows: the extra one tells that there is another page
     * @param position what {@link #position} needs to continue after a row
     */
    public static <R, T> Page<T> of(List<R> rows, int limit, Function<R, String> position, Function<R, T> view) {
        List<R> here = rows.subList(0, Math.min(limit, rows.size()));
        String next = rows.size() > limit
                ? Base64.getUrlEncoder()
                        .withoutPadding()
                        .encodeToString(position.apply(here.getLast()).getBytes(StandardCharsets.UTF_8))
                : null;
        return new Page<>(here.stream().map(view).toList(), next);
    }

    /** Reads a cursor, or returns {@code first} if there is none. */
    public static <P> P position(String cursor, P first, Function<String, P> parse) {
        if (cursor == null) {
            return first;
        }
        try {
            return parse.apply(new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED,
                    "The request is not valid.",
                    List.of(ErrorDetail.field("cursor", "is not a cursor from this list")));
        }
    }
}
