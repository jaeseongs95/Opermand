package io.github.jaeseongs95.opermand.desktop.runtime;

import java.util.Objects;

import io.github.jaeseongs95.opermand.desktop.session.DesktopSessionCoordinator;

/** Periodic background reaper reclaiming expired or idle desktop sessions without waiting for client calls. */
public final class DesktopSessionReaper {
    private final DesktopSessionCoordinator coordinator;

    public DesktopSessionReaper(DesktopSessionCoordinator coordinator) {
        this.coordinator = Objects.requireNonNull(coordinator, "coordinator");
    }

    public void reapExpiredSessions() {
        coordinator.reapExpiredSessions();
    }
}
