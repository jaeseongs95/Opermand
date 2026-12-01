package io.github.jaeseongs95.opermand.server.lifecycle;

/** Reason why a supervised process restart was requested (stage 4 design A.10). */
public enum RestartReason {
    ENVIRONMENT_CHANGE,
    RELEASE_UPGRADE,
    ADMIN_REQUEST,
    RECOVERY_ROLLBACK
}
