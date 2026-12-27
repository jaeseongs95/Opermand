package io.github.jaeseongs95.opermand.desktop.session;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseBackend;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseRecord;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseService;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseState;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailure;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureClassifier;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureException;
import io.github.jaeseongs95.opermand.desktop.model.TeardownReceipt;
import io.github.jaeseongs95.opermand.desktop.tunnel.OwnedForwardRegistry;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopReadiness;
import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionAttempt;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;

/**
 * Synchronizes persistent desktop lease records in {@link DesktopLeaseService} with live in-memory session
 * transitions and handles absent or expired lease lookups cleanly.
 */
final class DesktopLeaseSynchronizer {

    private static final Logger LOG = LoggerFactory.getLogger(DesktopLeaseSynchronizer.class);

    private final DesktopLeaseService leaseService;
    private final DesktopFailureClassifier classifier;
    private final Clock clock;
    private final DesktopRuntimeSettings settings;

    DesktopLeaseSynchronizer(
        DesktopLeaseService leaseService,
        DesktopFailureClassifier classifier,
        Clock clock,
        DesktopRuntimeSettings settings
    ) {
        this.leaseService = Objects.requireNonNull(leaseService, "leaseService");
        this.classifier = Objects.requireNonNull(classifier, "classifier");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.settings = Objects.requireNonNull(settings, "settings");
    }

    DesktopLeaseRecord open(
        RequestKey operationKey,
        OwnerId owner,
        TargetId targetId,
        TargetRevision expectedRevision,
        DesktopLeaseBackend backend
    ) {
        try {
            return leaseService.open(operationKey, owner, targetId, expectedRevision, backend, settings.leaseTtl());
        } catch (RequestRefusedException ex) {
            throw mapLeaseRefusal(ex);
        }
    }

    DesktopLeaseRecord close(String sessionId, long epoch) {
        try {
            return leaseService.close(sessionId, epoch);
        } catch (RequestRefusedException ex) {
            throw mapLeaseRefusal(ex);
        }
    }

    void closeQuietly(String sessionId, long epoch) {
        try {
            leaseService.close(sessionId, epoch);
        } catch (RequestRefusedException ex) {
            LOG.debug("Lease close during cleanup for session {} refused ({})", sessionId, ex.code(), ex);
        } catch (RuntimeException ex) {
            LOG.warn("Unexpected failure persisting lease close for session {} (epoch={})", sessionId, epoch, ex);
        }
    }

    void expireQuietly(String sessionId) {
        try {
            leaseService.expireIfOpen(sessionId);
        } catch (RuntimeException ex) {
            LOG.warn("Unexpected failure persisting lease expiration for session {}", sessionId, ex);
        }
    }

    void verifyOpenLease(String sessionId, long epoch) {
        DesktopLeaseRecord current = leaseService.findBySessionId(sessionId).orElse(null);
        if (current == null || current.epoch() != epoch || current.state() == DesktopLeaseState.CLOSED) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_STALE_LEASE, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        }
        if (current.state() == DesktopLeaseState.EXPIRED || !current.expiresAt().isAfter(clock.instant())) {
            throw new DesktopFailureException(classifier.leaseExpired());
        }
    }

    DesktopFailureException resolveAbsentSessionFailure(String ownerId, String sessionId, long epoch) {
        DesktopLeaseRecord record = leaseService.findBySessionId(sessionId).orElse(null);
        if (record == null || !record.owner().value().equals(ownerId)) {
            return new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_NOT_FOUND, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        }
        if (record.epoch() != epoch) {
            return new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_STALE_LEASE, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        }
        if (record.state() == DesktopLeaseState.EXPIRED) {
            return new DesktopFailureException(classifier.leaseExpired());
        }
        if (record.state() == DesktopLeaseState.OPEN && !record.expiresAt().isAfter(clock.instant())) {
            expireQuietly(sessionId);
            return new DesktopFailureException(classifier.leaseExpired());
        }
        return new DesktopFailureException(
            classifier.classify(DesktopErrorCode.DESKTOP_STALE_LEASE, false, ExecutionAttempt.NOT_ATTEMPTED, "")
        );
    }

    CloseResult closeAbsentOrExpired(
        String ownerId,
        String sessionId,
        long epoch,
        OwnedForwardRegistry forwardRegistry
    ) {
        DesktopLeaseRecord record = leaseService.findBySessionId(sessionId)
            .orElseThrow(() -> new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_NOT_FOUND, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            ));
        if (!record.owner().value().equals(ownerId)) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_NOT_FOUND, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        }
        if (record.epoch() != epoch) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_STALE_LEASE, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        }
        Instant now = clock.instant();
        if (record.state() == DesktopLeaseState.EXPIRED
            || (record.state() == DesktopLeaseState.OPEN && !record.expiresAt().isAfter(now))) {
            if (record.state() == DesktopLeaseState.OPEN) {
                expireQuietly(sessionId);
            }
            TeardownReceipt receipt = forwardRegistry.teardownSession(sessionId, false);
            LOG.debug("Closed residual forwards for expired session {}: {}", sessionId, receipt.status());
            throw new DesktopFailureException(classifier.leaseExpired());
        }
        TeardownReceipt receipt = forwardRegistry.teardownSession(sessionId, false);
        DesktopLeaseRecord closed = close(sessionId, epoch);
        return new CloseResult(
            new DesktopSessionSnapshot(
                closed.sessionId(),
                closed.epoch(),
                DesktopSessionState.CLOSED,
                closed.targetId().value(),
                closed.targetRevision().hex(),
                closed.expiresAt().toEpochMilli(),
                closed.expiresAt().toEpochMilli(),
                closed.backend(),
                DesktopReadiness.transportReady(now),
                1L,
                null
            ),
            receipt
        );
    }

    private DesktopFailureException mapLeaseRefusal(RequestRefusedException ex) {
        ErrorCode code = ex.code();
        if (code == DesktopErrorCode.DESKTOP_EXPIRED) {
            return new DesktopFailureException(classifier.leaseExpired(), ex);
        }
        if (code instanceof DesktopErrorCode desktopCode) {
            return new DesktopFailureException(
                classifier.classify(desktopCode, ex.retryable(), ex.attempt(), ""),
                ex
            );
        }
        return new DesktopFailureException(
            new DesktopFailure(
                DesktopErrorCode.DESKTOP_OPEN_CONFLICT,
                code.name(),
                "The desktop operationKey conflicts with an earlier open request. (" + code.name() + ")",
                ex.retryable(),
                ex.attempt()
            ),
            ex
        );
    }
}
