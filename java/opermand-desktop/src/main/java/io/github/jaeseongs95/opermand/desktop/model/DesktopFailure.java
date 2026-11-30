package io.github.jaeseongs95.opermand.desktop.model;

import java.util.Objects;

import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionAttempt;

/**
 * Classified desktop failure carrying the contract {@link DesktopErrorCode}, an optional fine-grained diagnostic
 * code (such as {@code DESKTOP_XVNC_START_FAILED}), and a sanitized user-facing message free of raw stack traces.
 */
public record DesktopFailure(
    DesktopErrorCode errorCode,
    String diagnosticCode,
    String diagnosticMessage,
    boolean retryable,
    ExecutionAttempt attempt
) {

    public DesktopFailure {
        Objects.requireNonNull(errorCode, "errorCode");
        Objects.requireNonNull(diagnosticCode, "diagnosticCode");
        Objects.requireNonNull(diagnosticMessage, "diagnosticMessage");
        Objects.requireNonNull(attempt, "attempt");
        if (diagnosticCode.isBlank()) {
            throw new IllegalArgumentException("diagnosticCode must not be blank");
        }
        if (diagnosticMessage.isBlank()) {
            throw new IllegalArgumentException("diagnosticMessage must not be blank");
        }
    }
}
