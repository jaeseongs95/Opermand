package io.github.jaeseongs95.opermand.server;

import java.util.Base64;
import java.util.List;
import java.util.Objects;

import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseBackend;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureException;
import io.github.jaeseongs95.opermand.desktop.model.TeardownReceipt;
import io.github.jaeseongs95.opermand.desktop.session.CloseResult;
import io.github.jaeseongs95.opermand.desktop.session.DesktopSessionCoordinator;
import io.github.jaeseongs95.opermand.desktop.session.DesktopSessionSnapshot;
import io.github.jaeseongs95.opermand.desktop.session.ObserveResult;
import io.github.jaeseongs95.opermand.domain.contract.CloseData;
import io.github.jaeseongs95.opermand.domain.contract.DesktopBlockerWire;
import io.github.jaeseongs95.opermand.domain.contract.DesktopCapabilitiesData;
import io.github.jaeseongs95.opermand.domain.contract.DesktopReadinessData;
import io.github.jaeseongs95.opermand.domain.contract.DesktopReadinessStateWire;
import io.github.jaeseongs95.opermand.domain.contract.DesktopSessionStateWire;
import io.github.jaeseongs95.opermand.domain.contract.FrameData;
import io.github.jaeseongs95.opermand.domain.contract.GuiLifecycleWire;
import io.github.jaeseongs95.opermand.domain.contract.InputReceipt;
import io.github.jaeseongs95.opermand.domain.contract.SessionData;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopActions;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopBlocker;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopGeneration;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopOsSessionId;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopReadiness;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopSessionRef;
import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.web.desktop.DesktopMcpPort;

/**
 * Adapts {@link DesktopSessionCoordinator} to {@link DesktopMcpPort}, translating desktop snapshots,
 * frames, input receipts, close teardowns, and failures into Contract 3.0 MCP wire types.
 */
final class DesktopMcpBridge implements DesktopMcpPort {

    private static final DesktopCapabilitiesData ALL_CAPABILITIES = new DesktopCapabilitiesData(true, true, true, true);

    private final DesktopSessionCoordinator coordinator;

    DesktopMcpBridge(DesktopSessionCoordinator coordinator) {
        this.coordinator = Objects.requireNonNull(coordinator, "coordinator");
    }

    @Override
    public SessionData open(OwnerId owner, TargetId targetId, TargetRevision expectedRevision, RequestKey operationKey) {
        try {
            return toSessionData(coordinator.open(owner.value(), targetId, expectedRevision, operationKey));
        } catch (DesktopFailureException ex) {
            throw ex.toRequestRefusedException();
        }
    }

    @Override
    public SessionData status(OwnerId owner, String sessionId, long epoch) {
        try {
            return toSessionData(coordinator.status(owner.value(), sessionId, epoch));
        } catch (DesktopFailureException ex) {
            throw ex.toRequestRefusedException();
        }
    }

    @Override
    public ObservedFrame observe(OwnerId owner, String sessionId, long epoch) {
        try {
            ObserveResult observed = coordinator.observe(owner.value(), sessionId, epoch);
            byte[] pngBytes = decodePngBytes(observed.pngBase64());
            DesktopSessionSnapshot snap = observed.session();
            FrameData frame = new FrameData(
                snap.sessionId(),
                snap.epoch(),
                snap.targetId(),
                snap.targetRevision(),
                snap.expiresAt(),
                snap.idleExpiresAt(),
                SessionData.DESKTOP_KIND,
                toReadinessData(snap.readiness()),
                ALL_CAPABILITIES,
                lifecycleFor(snap.backend()),
                snap.nextInputSequence(),
                toContractInputReceipt(snap.lastInputReceipt()),
                observed.frameId(),
                observed.width(),
                observed.height(),
                observed.geometryRevision(),
                FrameData.COORDINATE_SPACE,
                FrameData.MIME_TYPE,
                FrameData.IMAGE_CONTENT_INDEX
            );
            return new ObservedFrame(frame, pngBytes);
        } catch (DesktopFailureException ex) {
            throw ex.toRequestRefusedException();
        }
    }

    @Override
    public InputReceipt input(
        OwnerId owner,
        String sessionId,
        long epoch,
        String frameId,
        long geometryRevision,
        long sequence,
        String requestKey,
        DesktopActions actions
    ) {
        try {
            io.github.jaeseongs95.opermand.desktop.session.InputReceipt receipt = coordinator.input(
                owner.value(), sessionId, epoch, frameId, geometryRevision, sequence, requestKey, actions
            );
            return new InputReceipt(receipt.sessionId(), receipt.sequence(), receipt.requestKey(), receipt.state());
        } catch (DesktopFailureException ex) {
            throw ex.toRequestRefusedException();
        }
    }

    @Override
    public CloseData close(OwnerId owner, String sessionId, long epoch) {
        try {
            CloseResult closed = coordinator.close(owner.value(), sessionId, epoch);
            TeardownReceipt teardown = closed.teardown();
            DesktopSessionStateWire sessionState = resolveClosedSessionState(closed.session().backend(), teardown);
            return new CloseData(
                closed.session().sessionId(),
                true,
                teardown.releaseSent(),
                teardown.logout(),
                sessionState,
                teardown.cleanupErrorCode()
            );
        } catch (DesktopFailureException ex) {
            throw ex.toRequestRefusedException();
        }
    }

    private static SessionData toSessionData(DesktopSessionSnapshot snap) {
        return new SessionData(
            snap.sessionId(),
            snap.epoch(),
            snap.targetId(),
            snap.targetRevision(),
            snap.expiresAt(),
            snap.idleExpiresAt(),
            SessionData.DESKTOP_KIND,
            toReadinessData(snap.readiness()),
            ALL_CAPABILITIES,
            lifecycleFor(snap.backend()),
            snap.nextInputSequence(),
            toContractInputReceipt(snap.lastInputReceipt())
        );
    }

    private static DesktopReadinessData toReadinessData(DesktopReadiness readiness) {
        DesktopReadinessStateWire state = switch (readiness.state()) {
            case TRANSPORT_READY -> DesktopReadinessStateWire.TRANSPORT_READY;
            case AUTH_REQUIRED -> DesktopReadinessStateWire.AUTH_REQUIRED;
            case DESKTOP_READY -> DesktopReadinessStateWire.DESKTOP_READY;
            case CAPTURE_UNAVAILABLE -> DesktopReadinessStateWire.CAPTURE_UNAVAILABLE;
        };
        String generation = readiness.generation() instanceof DesktopGeneration.GenerationHex g ? g.hex() : null;
        String sessionRef = readiness.sessionRef() instanceof DesktopSessionRef.SessionRefName ref ? ref.value() : null;
        String resourceGeneration = readiness.resourceGeneration() instanceof DesktopGeneration.GenerationHex g ? g.hex() : null;
        Long osSessionId = readiness.osSessionId() instanceof DesktopOsSessionId.OsSessionNumber n ? n.value() : null;
        Boolean locked = switch (readiness.locked()) {
            case LOCKED -> Boolean.TRUE;
            case UNLOCKED -> Boolean.FALSE;
            case UNKNOWN -> null;
        };
        List<DesktopBlockerWire> blockers = readiness.blockers().stream()
            .map(DesktopMcpBridge::toBlockerWire)
            .toList();
        return new DesktopReadinessData(
            state,
            readiness.observedAt().toEpochMilli(),
            generation,
            sessionRef,
            resourceGeneration,
            osSessionId,
            locked,
            readiness.sessionBindingVerified(),
            readiness.displayBindingVerified(),
            readiness.inputVerified(),
            readiness.inputAllowed(),
            readiness.ownerOnly(),
            blockers
        );
    }

    private static DesktopBlockerWire toBlockerWire(DesktopBlocker blocker) {
        return switch (blocker) {
            case DESKTOP_AUTH_REQUIRED -> DesktopBlockerWire.DESKTOP_AUTH_REQUIRED;
            case DESKTOP_SESSION_BINDING_UNVERIFIED -> DesktopBlockerWire.DESKTOP_SESSION_BINDING_UNVERIFIED;
            case DESKTOP_SESSION_QUERY_FAILED -> DesktopBlockerWire.DESKTOP_SESSION_QUERY_FAILED;
            case DESKTOP_SESSION_QUERY_UNSUPPORTED -> DesktopBlockerWire.DESKTOP_SESSION_QUERY_UNSUPPORTED;
            case DESKTOP_AUTH_BROKER_UNAVAILABLE -> DesktopBlockerWire.DESKTOP_AUTH_BROKER_UNAVAILABLE;
            case DESKTOP_CAPTURE_UNAVAILABLE -> DesktopBlockerWire.DESKTOP_CAPTURE_UNAVAILABLE;
        };
    }

    private static GuiLifecycleWire lifecycleFor(DesktopLeaseBackend backend) {
        return backend == DesktopLeaseBackend.RFB ? GuiLifecycleWire.ATTACHED : GuiLifecycleWire.MANAGED;
    }

    private static InputReceipt toContractInputReceipt(io.github.jaeseongs95.opermand.desktop.session.InputReceipt receipt) {
        if (receipt == null) {
            return null;
        }
        return new InputReceipt(receipt.sessionId(), receipt.sequence(), receipt.requestKey(), receipt.state());
    }

    private static DesktopSessionStateWire resolveClosedSessionState(DesktopLeaseBackend backend, TeardownReceipt teardown) {
        if (!teardown.isClean()) {
            return DesktopSessionStateWire.UNKNOWN;
        }
        return backend == DesktopLeaseBackend.RFB ? DesktopSessionStateWire.PRESERVED : DesktopSessionStateWire.TERMINATED;
    }

    static byte[] decodePngBytes(String pngBase64) {
        try {
            byte[] decoded = Base64.getDecoder().decode(pngBase64);
            if (decoded.length == 0) {
                throw new RequestRefusedException(DesktopErrorCode.DESKTOP_INVALID_FRAME);
            }
            return decoded;
        } catch (IllegalArgumentException ex) {
            throw new RequestRefusedException(DesktopErrorCode.DESKTOP_INVALID_FRAME, ex);
        }
    }
}
