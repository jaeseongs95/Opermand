package io.github.jaeseongs95.opermand.app.target;

import java.io.Serial;
import java.util.Objects;

/**
 * Safe, non-secret domain/application exception raised when a dynamic target mutation violates invariants or state checks.
 */
public final class TargetManagementException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final TargetManagementError error;
    private final long activeOperations;
    private final long openDesktopLeases;

    public TargetManagementException(TargetManagementError error, String message) {
        this(error, message, 0L, 0L, null);
    }

    public TargetManagementException(TargetManagementError error, String message, Throwable cause) {
        this(error, message, 0L, 0L, cause);
    }

    public TargetManagementException(TargetManagementError error, String message, long activeOperations, long openDesktopLeases) {
        this(error, message, activeOperations, openDesktopLeases, null);
    }

    public TargetManagementException(
        TargetManagementError error,
        String message,
        long activeOperations,
        long openDesktopLeases,
        Throwable cause
    ) {
        super(Objects.requireNonNull(message, "message"), cause);
        this.error = Objects.requireNonNull(error, "error");
        this.activeOperations = activeOperations;
        this.openDesktopLeases = openDesktopLeases;
    }

    public TargetManagementError error() {
        return error;
    }

    public long activeOperations() {
        return activeOperations;
    }

    public long openDesktopLeases() {
        return openDesktopLeases;
    }
}
