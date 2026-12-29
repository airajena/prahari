package io.github.airajena.prahari.server.web;

import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.transaction.TransactionException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import tools.jackson.core.JacksonException;

/** Turns every exception into the one error shape. */
@RestControllerAdvice
final class ErrorHandler {

    private static final Logger LOG = LoggerFactory.getLogger(ErrorHandler.class);

    @ExceptionHandler
    ResponseEntity<ErrorAnswer> refused(ApiException e) {
        return answer(e.code(), e.getMessage(), e.details());
    }

    @ExceptionHandler
    ResponseEntity<ErrorAnswer> unreadableBody(HttpMessageNotReadableException e) {
        String message =
                e.getCause() instanceof JacksonException json ? json.getOriginalMessage() : "a JSON body is required";
        return answer(
                ErrorCode.VALIDATION_FAILED, "The request body is not valid.", List.of(ErrorDetail.general(message)));
    }

    @ExceptionHandler
    ResponseEntity<ErrorAnswer> wrongType(MethodArgumentTypeMismatchException e) {
        return answer(
                ErrorCode.VALIDATION_FAILED,
                "The request is not valid.",
                List.of(ErrorDetail.field(e.getName(), "must be a whole number")));
    }

    @ExceptionHandler({
        DataAccessResourceFailureException.class,
        TransientDataAccessException.class,
        RecoverableDataAccessException.class,
        TransactionException.class
    })
    ResponseEntity<ErrorAnswer> databaseUnreachable(Exception e) {
        LOG.warn("postgres_unavailable: {}", e.toString());
        return answer(
                ErrorCode.DEPENDENCY_UNAVAILABLE,
                "Postgres cannot be reached. Live decisions go on unchanged. If this was a change, check whether it was"
                        + " saved before you send it again.",
                List.of());
    }

    @ExceptionHandler
    ResponseEntity<ErrorAnswer> anythingElse(Exception e) {
        if (e instanceof ErrorResponse known) {
            HttpStatusCode status = known.getStatusCode();
            ErrorCode code = switch (status.value()) {
                case 404 -> ErrorCode.NOT_FOUND;
                case 405 -> ErrorCode.METHOD_NOT_ALLOWED;
                case 415 -> ErrorCode.UNSUPPORTED_MEDIA_TYPE;
                default -> status.is4xxClientError() ? ErrorCode.VALIDATION_FAILED : ErrorCode.INTERNAL;
            };
            if (code != ErrorCode.INTERNAL) {
                String detail = known.getBody().getDetail();
                return answer(code, detail == null ? "The request is not valid." : detail, List.of());
            }
        }
        LOG.error("internal_error", e);
        return answer(ErrorCode.INTERNAL, "Something went wrong in Prahari. The log has the trace ID.", List.of());
    }

    private static ResponseEntity<ErrorAnswer> answer(ErrorCode code, String message, List<ErrorDetail> details) {
        ResponseEntity.BodyBuilder answer = ResponseEntity.status(code.status());
        if (code == ErrorCode.JOB_QUEUE_FULL) {
            answer.header(HttpHeaders.RETRY_AFTER, "60");
        }
        return answer.body(ErrorAnswer.of(code, message, details));
    }
}
