package io.github.jaeseongs95.opermand.desktop.model;

import java.util.Objects;

/**
 * Deterministic close teardown confirmation receipt for a GUI desktop session (SSH_PORTAL-D-0021).
 */
public record TeardownReceipt(
    TeardownStatus status,
    boolean releaseSent,
    boolean logout,
    int closedForwards,
    int incompleteForwards,
    String cleanupErrorCode,
    String detail
) {

    public TeardownReceipt {
        Objects.requireNonNull(status, "status");
        if (closedForwards < 0 || incompleteForwards < 0) {
            throw new IllegalArgumentException("Forward counts must not be negative");
        }
    }

    public boolean isClean() {
        return status == TeardownStatus.CLEAN;
    }
}
