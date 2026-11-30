package io.github.jaeseongs95.opermand.server.lifecycle;

/**
 * Contributor to {@link RestartGate} reporting whether a subsystem currently blocks a safe restart (stage 4 design A.10, S4-RS-02).
 */
public interface RestartBlocker {

    /** Short stable identifier for diagnostics (e.g. {@code "operations"}, {@code "maintenance"}, {@code "desktop-leases"}). */
    String blockerName();

    /** Returns {@code true} when active work in this subsystem forbids restarting right now. */
    boolean isBusy();
}
