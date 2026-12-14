package io.github.jaeseongs95.opermand.desktop.session;

import java.util.Objects;

import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseBackend;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopReadiness;

/**
 * Snapshot of a live or closing desktop session.
 */
public record DesktopSessionSnapshot(
    String sessionId,
    long epoch,
    DesktopSessionState state,
    String targetId,
    String targetRevision,
    long expiresAt,
    long idleExpiresAt,
    DesktopLeaseBackend backend,
    DesktopReadiness readiness,
    long nextInputSequence,
    InputReceipt lastInputReceipt
) {

    public DesktopSessionSnapshot {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(targetId, "targetId");
        Objects.requireNonNull(targetRevision, "targetRevision");
        Objects.requireNonNull(backend, "backend");
        Objects.requireNonNull(readiness, "readiness");
    }
}
