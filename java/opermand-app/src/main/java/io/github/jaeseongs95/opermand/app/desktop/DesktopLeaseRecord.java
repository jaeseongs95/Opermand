package io.github.jaeseongs95.opermand.app.desktop;

import java.time.Instant;
import java.util.Objects;

import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;

/**
 * Persistent remote desktop lease record backing {@code desktop-open} idempotency and closed/expired non-reopen semantics across restarts (stage 4 design B-13).
 */
public record DesktopLeaseRecord(String sessionId, RequestKey operationKey, Digest inputDigest, TargetId targetId, TargetRevision targetRevision,
                                 DesktopLeaseBackend backend, long epoch, DesktopLeaseState state, Instant openedAt, Instant expiresAt, Instant closedAt,
                                 long version, OwnerId owner) {

    public DesktopLeaseRecord(String sessionId, RequestKey operationKey, Digest inputDigest, TargetId targetId, TargetRevision targetRevision,
                              DesktopLeaseBackend backend, long epoch, DesktopLeaseState state, Instant openedAt, Instant expiresAt, Instant closedAt,
                              long version) {
        this(sessionId, operationKey, inputDigest, targetId, targetRevision, backend, epoch, state, openedAt, expiresAt, closedAt, version, new OwnerId("owner"));
    }

    public DesktopLeaseRecord {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(operationKey, "operationKey");
        Objects.requireNonNull(inputDigest, "inputDigest");
        Objects.requireNonNull(targetId, "targetId");
        Objects.requireNonNull(targetRevision, "targetRevision");
        Objects.requireNonNull(backend, "backend");
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(openedAt, "openedAt");
        Objects.requireNonNull(expiresAt, "expiresAt");
        Objects.requireNonNull(owner, "owner");
        if (epoch < 1L) {
            throw new IllegalArgumentException("epoch must be >= 1");
        }
        if (version < 1L) {
            throw new IllegalArgumentException("version must be >= 1");
        }
    }
}
