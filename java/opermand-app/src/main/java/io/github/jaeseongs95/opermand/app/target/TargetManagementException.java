package io.github.jaeseongs95.opermand.app.target;

import java.util.Objects;

/**
 * Safe, non-secret domain/application exception raised when a dynamic target mutation violates invariants or state checks.
 */
public final class TargetManagementException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final TargetManagementError error;
    private final long activeOperations;
    private final long openDesktopLeases;

    public TargetManagementException(TargetManagementError error, String message) {
        this(error, message, 0L, 0L);
    }

    public TargetManagementException(TargetManagementError error, String message, long activeOperations, long openDesktopLeases) {
        super(Objects.requireNonNull(message, "message"));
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
