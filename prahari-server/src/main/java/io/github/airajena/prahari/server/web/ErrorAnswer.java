package io.github.airajena.prahari.server.web;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import org.slf4j.MDC;

/** The one shape of every error answer (05 §3.3). */
record ErrorAnswer(Body error) {

    record Body(
            ErrorCode code,
            String message,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) List<ErrorDetail> details,
            String traceId) {}

    static ErrorAnswer of(ErrorCode code, String message, List<ErrorDetail> details) {
        return new ErrorAnswer(new Body(code, message, details, MDC.get(AdminFilter.TRACE_ID)));
    }
}
