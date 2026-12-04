package io.github.jaeseongs95.opermand.web.mcp.tool;

import java.util.Objects;

import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseRecord;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseService;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseState;
import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;

/** Shared active-lease check for desktop MCP tools when {@code DesktopMcpPort} is absent. */
public final class DesktopLeaseFallback {

    private final DesktopLeaseService desktopLeases;

    public DesktopLeaseFallback(DesktopLeaseService desktopLeases) {
        this.desktopLeases = Objects.requireNonNull(desktopLeases, "desktopLeases");
    }

    public DesktopLeaseRecord requireActive(String sessionId, long epoch, OwnerId callerOwner) {
        DesktopLeaseRecord lease = desktopLeases.findOwned(sessionId, callerOwner)
            .orElseThrow(() -> new RequestRefusedException(DesktopErrorCode.DESKTOP_NOT_FOUND));
        if (epoch != lease.epoch() || lease.state() == DesktopLeaseState.CLOSED) {
            throw new RequestRefusedException(DesktopErrorCode.DESKTOP_STALE_LEASE);
        }
        if (lease.state() == DesktopLeaseState.EXPIRED) {
            throw new RequestRefusedException(DesktopErrorCode.DESKTOP_EXPIRED);
        }
        return lease;
    }
}
