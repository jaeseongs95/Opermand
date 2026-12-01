package io.github.jaeseongs95.opermand.desktop.model;

import java.io.Serial;
import java.util.Objects;

import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionAttempt;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;

/**
 * Runtime exception for desktop failures inside {@code opermand-desktop}, preserving structured diagnostics
 * while bridging cleanly to {@link RequestRefusedException} at the portal boundary.
 */
public final class DesktopFailureException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final transient DesktopFailure failure;

    public DesktopFailureException(DesktopFailure failure) {
        this(failure, null);
    }

    public DesktopFailureException(DesktopFailure failure, Throwable cause) {
        super(Objects.requireNonNull(failure, "failure").diagnosticMessage(), cause);
        this.failure = failure;
    }

    public DesktopFailure failure() {
        return failure;
    }

    public DesktopErrorCode errorCode() {
        return failure.errorCode();
    }

    public String diagnosticCode() {
        return failure.diagnosticCode();
    }

    public String diagnosticMessage() {
        return failure.diagnosticMessage();
    }

    public boolean retryable() {
        return failure.retryable();
    }

    public ExecutionAttempt attempt() {
        return failure.attempt();
    }

    public RequestRefusedException toRequestRefusedException() {
        return new RequestRefusedException(failure.errorCode(), failure.retryable(), failure.attempt(), this);
    }
}
