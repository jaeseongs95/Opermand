package io.github.jaeseongs95.opermand.app.desktop;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.TargetId;

/**
 * Storage port for persistent {@code desktop_lease} rows (stage 4 design B-13). Implementations declare no transaction boundary (Principles 4.4).
 */
public interface DesktopLeaseStore {

    Optional<DesktopLeaseRecord> findByOperationKey(RequestKey operationKey);

    Optional<DesktopLeaseRecord> findBySessionId(String sessionId);

    void insert(DesktopLeaseRecord record);

    /** Transitions an {@code OPEN} lease to {@code CLOSED} if {@code version == expectedVersion}; returns true if updated. */
    boolean closeIfOpen(String sessionId, long expectedVersion, Instant closedAt);

    /** Transitions an {@code OPEN} lease whose deadline passed to {@code EXPIRED}; returns true if updated. */
    boolean expireIfOpen(String sessionId, long expectedVersion, Instant expiredAt);

    /** Transitions every {@code OPEN} lease to {@code EXPIRED} on daemon restart; returns number updated. */
    int expireAllOpen(Instant expiredAt);

    List<DesktopLeaseRecord> listOpen();

    long countOpen();

    /** Counts currently open desktop leases bound to {@code targetId}. */
    default long countOpenForTarget(TargetId targetId) {
        long count = 0L;
        for (DesktopLeaseRecord lease : listOpen()) {
            if (targetId.equals(lease.targetId())) {
                count++;
            }
        }
        return count;
    }
}
