package io.github.jaeseongs95.opermand.web.presentation;

import java.io.Serial;
import java.util.Objects;

import org.springframework.http.HttpStatus;

import io.github.jaeseongs95.opermand.domain.error.ExecutionAttempt;

/**
 * HTTP-boundary refusal exception for admin API request validation, payload sizing, content-type, and post-body
 * re-authorization errors. Rendered by {@link AdminExceptionHandler} into RFC 9457 {@code application/problem+json}.
 */
public final class AdminApiException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final HttpStatus status;
    private final String code;
    private final String detail;
    private final boolean retryable;
    private final ExecutionAttempt executionAttempted;

    public AdminApiException(HttpStatus status, String code) {
        this(status, code, null, false, ExecutionAttempt.NOT_ATTEMPTED, null);
    }

    public AdminApiException(HttpStatus status, String code, Throwable cause) {
        this(status, code, null, false, ExecutionAttempt.NOT_ATTEMPTED, cause);
    }

    public AdminApiException(HttpStatus status, String code, String detail) {
        this(status, code, detail, false, ExecutionAttempt.NOT_ATTEMPTED, null);
    }

    public AdminApiException(HttpStatus status, String code, String detail, Throwable cause) {
        this(status, code, detail, false, ExecutionAttempt.NOT_ATTEMPTED, cause);
    }

    public AdminApiException(HttpStatus status, String code, boolean retryable, ExecutionAttempt executionAttempted) {
        this(status, code, null, retryable, executionAttempted, null);
    }

    public AdminApiException(HttpStatus status, String code, String detail, boolean retryable, ExecutionAttempt executionAttempted) {
        this(status, code, detail, retryable, executionAttempted, null);
    }

    public AdminApiException(
        HttpStatus status,
        String code,
        String detail,
        boolean retryable,
        ExecutionAttempt executionAttempted,
        Throwable cause
    ) {
        super(Objects.requireNonNull(code, "code"), cause);
        this.status = Objects.requireNonNull(status, "status");
        this.code = code;
        this.detail = detail;
        this.retryable = retryable;
        this.executionAttempted = Objects.requireNonNull(executionAttempted, "executionAttempted");
    }

    public HttpStatus status() {
        return status;
    }

    public String code() {
        return code;
    }

    public String detail() {
        return detail;
    }

    public boolean retryable() {
        return retryable;
    }

    public ExecutionAttempt executionAttempted() {
        return executionAttempted;
    }
}
