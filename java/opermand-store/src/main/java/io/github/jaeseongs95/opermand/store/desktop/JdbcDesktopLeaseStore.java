package io.github.jaeseongs95.opermand.store.desktop;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.springframework.data.jdbc.core.JdbcAggregateOperations;
import org.springframework.stereotype.Repository;

import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseRecord;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseState;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseStore;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;

/**
 * JDBC adapter for {@link DesktopLeaseStore} (V12, stage 4 design B-13). Declares no transactions (Principles 4.4).
 */
@Repository
public class JdbcDesktopLeaseStore implements DesktopLeaseStore {

    private final DesktopLeaseRowRepository rows;
    private final JdbcAggregateOperations aggregates;

    public JdbcDesktopLeaseStore(DesktopLeaseRowRepository rows, JdbcAggregateOperations aggregates) {
        this.rows = rows;
        this.aggregates = aggregates;
    }

    @Override
    public Optional<DesktopLeaseRecord> findByOperationKey(RequestKey operationKey) {
        Objects.requireNonNull(operationKey, "operationKey");
        return rows.findByOperationKey(operationKey.value()).map(JdbcDesktopLeaseStore::toRecord);
    }

    @Override
    public Optional<DesktopLeaseRecord> findBySessionId(String sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        return rows.findById(sessionId).map(JdbcDesktopLeaseStore::toRecord);
    }

    @Override
    public void insert(DesktopLeaseRecord record) {
        Objects.requireNonNull(record, "record");
        aggregates.insert(toRow(record));
    }

    @Override
    public boolean closeIfOpen(String sessionId, long expectedVersion, Instant closedAt) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(closedAt, "closedAt");
        return rows.transitionFromOpen(sessionId, expectedVersion, DesktopLeaseState.CLOSED.name(), closedAt) == 1;
    }

    @Override
    public boolean expireIfOpen(String sessionId, long expectedVersion, Instant expiredAt) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(expiredAt, "expiredAt");
        return rows.transitionFromOpen(sessionId, expectedVersion, DesktopLeaseState.EXPIRED.name(), expiredAt) == 1;
    }

    @Override
    public int expireAllOpen(Instant expiredAt) {
        Objects.requireNonNull(expiredAt, "expiredAt");
        return rows.expireAllOpen(expiredAt);
    }

    @Override
    public List<DesktopLeaseRecord> listOpen() {
        return rows.findByStateOrderByOpenedAtAsc(DesktopLeaseState.OPEN).stream().map(JdbcDesktopLeaseStore::toRecord).toList();
    }

    @Override
    public long countOpenForTarget(TargetId targetId) {
        Objects.requireNonNull(targetId, "targetId");
        return rows.countByTargetIdAndState(targetId.value(), DesktopLeaseState.OPEN);
    }

    @Override
    public long countOpen() {
        return rows.countByState(DesktopLeaseState.OPEN);
    }

    private static DesktopLeaseRow toRow(DesktopLeaseRecord r) {
        return new DesktopLeaseRow(r.sessionId(), r.operationKey().value(), r.owner().value(), r.inputDigest().hex(), r.targetId().value(), r.targetRevision().hex(),
            r.backend(), r.epoch(), r.state(), r.openedAt(), r.expiresAt(), r.closedAt(), r.version());
    }

    private static DesktopLeaseRecord toRecord(DesktopLeaseRow row) {
        return new DesktopLeaseRecord(row.sessionId(), new RequestKey(row.operationKey()), new Digest(row.inputDigest()), new TargetId(row.targetId()),
            TargetRevision.of(row.targetRevision()), row.backend(), row.epoch(), row.state(), row.openedAt(), row.expiresAt(), row.closedAt(), row.version(),
            new OwnerId(row.ownerId()));
    }
}
