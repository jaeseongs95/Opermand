package io.github.jaeseongs95.opermand.app.desktop;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.CanonicalForm;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;

/**
 * Use cases over {@link DesktopLeaseStore} (stage 4 design B-13). Enforces strict {@code operationKey} idempotency for {@code desktop-open},
 * input conflict detection, and permanent non-reopen semantics once closed, expired, or restarted.
 */
@Service
public class DesktopLeaseService {

    public static final Duration DEFAULT_LEASE_TTL = Duration.ofMinutes(15);

    private final DesktopLeaseStore store;
    private final Digester digester;
    private final Clock clock;
    private final TransactionOperations readTx;
    private final TransactionOperations writeTx;

    @Autowired
    public DesktopLeaseService(DesktopLeaseStore store, Digester digester, Clock clock, PlatformTransactionManager transactionManager) {
        this(store, digester, clock, readOnly(transactionManager), new TransactionTemplate(transactionManager));
    }

    public DesktopLeaseService(DesktopLeaseStore store, Digester digester, Clock clock) {
        this(store, digester, clock, TransactionOperations.withoutTransaction(), TransactionOperations.withoutTransaction());
    }

    private DesktopLeaseService(DesktopLeaseStore store, Digester digester, Clock clock, TransactionOperations readTx, TransactionOperations writeTx) {
        this.store = Objects.requireNonNull(store, "store");
        this.digester = Objects.requireNonNull(digester, "digester");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.readTx = readTx;
        this.writeTx = writeTx;
    }

    private static TransactionOperations readOnly(PlatformTransactionManager transactionManager) {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setReadOnly(true);
        return tx;
    }

    public DesktopLeaseRecord open(RequestKey operationKey, TargetId targetId, TargetRevision targetRevision, DesktopLeaseBackend backend) {
        return open(operationKey, targetId, targetRevision, backend, DEFAULT_LEASE_TTL);
    }

    /** Opens a lease or returns the existing open lease for {@code operationKey}; closed/expired leases are never reopened. */
    public DesktopLeaseRecord open(RequestKey operationKey, TargetId targetId, TargetRevision targetRevision, DesktopLeaseBackend backend, Duration ttl) {
        Objects.requireNonNull(operationKey, "operationKey");
        Objects.requireNonNull(targetId, "targetId");
        Objects.requireNonNull(targetRevision, "targetRevision");
        Objects.requireNonNull(backend, "backend");
        Objects.requireNonNull(ttl, "ttl");
        if (ttl.isNegative() || ttl.isZero()) {
            throw new IllegalArgumentException("ttl must be positive");
        }
        Digest inputDigest = new CanonicalForm()
            .field("targetId", targetId.value())
            .field("targetRevision", targetRevision.hex())
            .field("backend", backend.name())
            .digest(digester);

        DesktopLeaseRecord existing = readTx.execute(status -> store.findByOperationKey(operationKey).orElse(null));
        if (existing != null) {
            return handleExisting(existing, inputDigest);
        }

        Instant now = clock.instant();
        DesktopLeaseRecord fresh = new DesktopLeaseRecord(
            UUID.randomUUID().toString(),
            operationKey,
            inputDigest,
            targetId,
            targetRevision,
            backend,
            1L,
            DesktopLeaseState.OPEN,
            now,
            now.plus(ttl),
            null,
            1L
        );
        try {
            writeTx.executeWithoutResult(status -> store.insert(fresh));
            return fresh;
        } catch (DuplicateKeyException e) {
            DesktopLeaseRecord winner = readTx.execute(status -> store.findByOperationKey(operationKey).orElse(null));
            if (winner != null) {
                return handleExisting(winner, inputDigest);
            }
            throw e;
        }
    }

    /** Closes an open lease, or returns idempotently if already {@code CLOSED} at the same epoch. */
    public DesktopLeaseRecord close(String sessionId, long expectedEpoch) {
        Objects.requireNonNull(sessionId, "sessionId");
        DesktopLeaseRecord current = readTx.execute(status -> store.findBySessionId(sessionId).orElse(null));
        if (current == null) {
            throw new RequestRefusedException(DesktopErrorCode.DESKTOP_NOT_FOUND);
        }
        if (current.epoch() != expectedEpoch) {
            throw new RequestRefusedException(DesktopErrorCode.DESKTOP_STALE_LEASE);
        }
        if (current.state() == DesktopLeaseState.CLOSED) {
            return current;
        }
        if (current.state() == DesktopLeaseState.EXPIRED) {
            throw new RequestRefusedException(DesktopErrorCode.DESKTOP_EXPIRED);
        }
        Instant now = clock.instant();
        Boolean closed = writeTx.execute(status -> store.closeIfOpen(sessionId, current.version(), now));
        DesktopLeaseRecord updated = readTx.execute(status -> store.findBySessionId(sessionId).orElseThrow());
        if (Boolean.TRUE.equals(closed) || updated.state() == DesktopLeaseState.CLOSED) {
            return updated;
        }
        if (updated.state() == DesktopLeaseState.EXPIRED) {
            throw new RequestRefusedException(DesktopErrorCode.DESKTOP_EXPIRED);
        }
        throw new RequestRefusedException(DesktopErrorCode.DESKTOP_STALE_LEASE);
    }

    /** Finds a lease by session id without mutating state. */
    public Optional<DesktopLeaseRecord> findBySessionId(String sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        return readTx.execute(status -> store.findBySessionId(sessionId));
    }

    /** Returns all currently open leases (expired ones whose deadline passed stay hidden until transitioned). */
    public List<DesktopLeaseRecord> listOpen() {
        return Objects.requireNonNull(readTx.execute(status -> store.listOpen()), "openLeases");
    }

    public long countOpen() {
        return Objects.requireNonNull(readTx.execute(status -> store.countOpen()), "openCount");
    }

    /** Expires every open lease during daemon startup so closed/restarted keys never reopen (stage 4 design B-13). */
    public int expireAllOpenOnStartup() {
        Instant now = clock.instant();
        return Objects.requireNonNull(writeTx.execute(status -> store.expireAllOpen(now)), "expiredCount");
    }

    private DesktopLeaseRecord handleExisting(DesktopLeaseRecord existing, Digest inputDigest) {
        if (!existing.inputDigest().equals(inputDigest)) {
            throw new RequestRefusedException(RequestErrorCode.OPERATION_INPUT_CONFLICT);
        }
        Instant now = clock.instant();
        return switch (existing.state()) {
            case OPEN -> {
                if (!existing.expiresAt().isAfter(now)) {
                    writeTx.executeWithoutResult(status -> store.expireIfOpen(existing.sessionId(), existing.version(), now));
                    throw new RequestRefusedException(DesktopErrorCode.DESKTOP_EXPIRED);
                }
                yield existing;
            }
            case CLOSED -> throw new RequestRefusedException(DesktopErrorCode.DESKTOP_STALE_LEASE);
            case EXPIRED -> throw new RequestRefusedException(DesktopErrorCode.DESKTOP_EXPIRED);
        };
    }
}
