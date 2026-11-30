package io.github.jaeseongs95.opermand.server.lifecycle;

/** Why a restart request was refused instead of exiting the JVM (stage 4 design A.10, S4-RS-02, S4-RS-08). */
public enum RestartRefusalReason {
    /** One or more operations, approvals, transfers, desktop leases, or maintenance locks are still active. */
    BUSY,
    /** No process supervisor (systemd or Windows Service) was detected to bring the process back up. */
    NO_SUPERVISOR
}
