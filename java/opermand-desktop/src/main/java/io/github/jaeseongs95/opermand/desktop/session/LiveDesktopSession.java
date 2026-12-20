package io.github.jaeseongs95.opermand.desktop.session;

import java.time.Instant;
import java.util.concurrent.CompletableFuture;

import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseBackend;
import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.desktop.model.RfbClientPort;
import io.github.jaeseongs95.opermand.desktop.model.TeardownReceipt;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopReadiness;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;

/**
 * Mutable runtime state for a single live desktop session guarded by {@link #ioLock}.
 */
final class LiveDesktopSession {

    enum Lifecycle {
        OPENING,
        READY,
        CLOSED
    }

    final String sessionId;
    final String ownerId;
    final Target target;
    final TargetId targetId;
    final TargetRevision targetRevision;
    final DesktopLeaseBackend backend;
    final long epoch;
    final String resourceKey;
    final Instant expiresAt;
    final CancelSource cancelSource;
    final Object ioLock = new Object();
    final CompletableFuture<Void> readyFuture = new CompletableFuture<>();

    DesktopSessionCoordinator.ManagedXvncEndpoint managedEndpoint;
    RfbClientPort client;
    volatile Instant idleExpiresAt;
    DesktopReadiness readiness;
    long frameSequence;
    String lastFrameId;
    int lastWidth;
    int lastHeight;
    long lastGeometryRevision;
    long inputSequence;
    String lastInputRequestKey;
    Digest lastInputDigest;
    InputReceipt lastInputReceipt;
    boolean closed;
    volatile boolean expired;
    Lifecycle lifecycle = Lifecycle.OPENING;
    boolean openInFlight = true;
    int activeObserveCount;
    TeardownReceipt teardownReceipt;

    LiveDesktopSession(
        String sessionId,
        String ownerId,
        Target target,
        TargetId targetId,
        TargetRevision targetRevision,
        DesktopLeaseBackend backend,
        long epoch,
        String resourceKey,
        Instant expiresAt,
        Instant idleExpiresAt,
        CancelSource cancelSource,
        DesktopReadiness readiness
    ) {
        this.sessionId = sessionId;
        this.ownerId = ownerId;
        this.target = target;
        this.targetId = targetId;
        this.targetRevision = targetRevision;
        this.backend = backend;
        this.epoch = epoch;
        this.resourceKey = resourceKey;
        this.expiresAt = expiresAt;
        this.idleExpiresAt = idleExpiresAt;
        this.cancelSource = cancelSource;
        this.readiness = readiness;
    }

    boolean isExpiredAt(Instant now) {
        return !expiresAt.isAfter(now) || !idleExpiresAt.isAfter(now);
    }

    DesktopSessionSnapshot snapshot() {
        return new DesktopSessionSnapshot(
            sessionId,
            epoch,
            closed ? DesktopSessionState.CLOSED : DesktopSessionState.OPEN,
            targetId.value(),
            targetRevision.hex(),
            expiresAt.toEpochMilli(),
            idleExpiresAt.toEpochMilli(),
            backend,
            readiness,
            inputSequence + 1L,
            lastInputReceipt
        );
    }

    DesktopSessionSnapshot closedSnapshot() {
        return new DesktopSessionSnapshot(
            sessionId,
            epoch,
            DesktopSessionState.CLOSED,
            targetId.value(),
            targetRevision.hex(),
            expiresAt.toEpochMilli(),
            idleExpiresAt.toEpochMilli(),
            backend,
            readiness,
            inputSequence + 1L,
            lastInputReceipt
        );
    }
}
