package io.github.jaeseongs95.opermand.web.presentation;

import java.util.Objects;

import org.springframework.http.HttpStatus;

import io.github.jaeseongs95.opermand.domain.error.ExecutionAttempt;

/**
 * HTTP-boundary refusal exception for admin API request validation, payload sizing, content-type, and post-body
 * re-authorization errors. Rendered by {@link AdminExceptionHandler} into RFC 9457 {@code application/problem+json}.
 */
public final class AdminApiException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final HttpStatus status;
    private final String code;
    private final boolean retryable;
    private final ExecutionAttempt executionAttempted;

    public AdminApiException(HttpStatus status, String code) {
        this(status, code, false, ExecutionAttempt.NOT_ATTEMPTED);
    }

    public AdminApiException(HttpStatus status, String code, boolean retryable, ExecutionAttempt executionAttempted) {
        super(Objects.requireNonNull(code, "code"));
        this.status = Objects.requireNonNull(status, "status");
        this.code = code;
        this.retryable = retryable;
        this.executionAttempted = Objects.requireNonNull(executionAttempted, "executionAttempted");
    }

    public HttpStatus status() {
        return status;
    }

    public String code() {
        return code;
    }

    public boolean retryable() {
        return retryable;
    }

    public ExecutionAttempt executionAttempted() {
        return executionAttempted;
    }
}
