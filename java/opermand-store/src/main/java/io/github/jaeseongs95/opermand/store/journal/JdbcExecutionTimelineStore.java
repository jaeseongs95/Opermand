package io.github.jaeseongs95.opermand.store.journal;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcOperations;

import io.github.jaeseongs95.opermand.app.history.ExecutionTimelineStore;
import io.github.jaeseongs95.opermand.app.remote.ExecutionPhase;
import io.github.jaeseongs95.opermand.app.remote.ExecutionTimeline;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.store.JdbcSavepoints;
import io.github.jaeseongs95.opermand.store.UtcTimestamps;

/**
 * Append-only {@link ExecutionTimelineStore} over {@code operation_execution_timeline} (V14), falling back to legacy V7 columns on
 * {@code operation_result} only when reading older rows. Inserts one row per reached phase without mutating {@code operation_result},
 * guarding concurrent idempotent inserts with JDBC savepoints so PostgreSQL transactions are never aborted by {@code 23505}.
 */
public class JdbcExecutionTimelineStore implements ExecutionTimelineStore {

    private static final Logger LOG = LoggerFactory.getLogger(JdbcExecutionTimelineStore.class);
    private static final JdbcSavepoints SAVEPOINTS = new JdbcSavepoints(LOG);
    private static final List<ExecutionPhase> STORED_PHASES = List.of(ExecutionPhase.CONNECTED, ExecutionPhase.REQUEST_SENT, ExecutionPhase.CLOSED);
    private static final String INSERT_PHASE_PS_SQL =
        "INSERT INTO operation_execution_timeline (operation_id, phase, occurred_at) VALUES (?, ?, ?)";

    private final OperationResultRowRepository results;
    private final OperationExecutionTimelineRowRepository timelines;
    private final JdbcOperations jdbcOperations;
    private final UtcTimestamps timestamps;

    JdbcExecutionTimelineStore(
        OperationResultRowRepository results,
        OperationExecutionTimelineRowRepository timelines,
        JdbcOperations jdbcOperations,
        UtcTimestamps timestamps
    ) {
        this.results = results;
        this.timelines = timelines;
        this.jdbcOperations = Objects.requireNonNull(jdbcOperations, "jdbcOperations");
        this.timestamps = Objects.requireNonNull(timestamps, "timestamps");
    }

    @Override
    public void record(OperationId operationId, ExecutionTimeline timeline) {
        Objects.requireNonNull(operationId, "operationId");
        Objects.requireNonNull(timeline, "timeline");
        results.findById(operationId.value()).orElseThrow(() -> new RequestRefusedException(OperationErrorCode.INVALID_OPERATION_RECORD));
        Map<String, Instant> existing = loadPhaseMap(operationId.value());
        for (ExecutionPhase phase : STORED_PHASES) {
            Instant occurredAt = timeline.at(phase).orElse(null);
            if (occurredAt == null) {
                continue;
            }
            Instant previous = existing.get(phase.name());
            if (previous != null) {
                if (!previous.equals(occurredAt)) {
                    throw new RequestRefusedException(OperationErrorCode.INVALID_OPERATION_RECORD);
                }
                continue;
            }
            if (!insertPhaseSafely(operationId.value(), phase.name(), occurredAt)) {
                Instant winner = loadPhaseMap(operationId.value()).get(phase.name());
                if (winner == null || !winner.equals(occurredAt)) {
                    throw new RequestRefusedException(OperationErrorCode.INVALID_OPERATION_RECORD);
                }
            }
        }
    }

    private boolean insertPhaseSafely(String operationId, String phase, Instant occurredAt) {
        LocalDateTime writtenAt = timestamps.write(occurredAt);
        Boolean inserted = jdbcOperations.execute((ConnectionCallback<Boolean>) conn -> {
            Savepoint savepoint = conn.getAutoCommit() ? null : conn.setSavepoint();
            try (PreparedStatement ps = conn.prepareStatement(INSERT_PHASE_PS_SQL)) {
                ps.setString(1, operationId);
                ps.setString(2, phase);
                ps.setObject(3, writtenAt, Types.TIMESTAMP);
                int rows = ps.executeUpdate();
                SAVEPOINTS.releaseIfPresent(conn, savepoint);
                return rows == 1;
            } catch (SQLException ex) {
                if (SAVEPOINTS.hasUniqueViolationSqlState(ex)) {
                    SAVEPOINTS.rollbackAndRelease(conn, savepoint);
                    return false;
                }
                SAVEPOINTS.rollbackAndReleaseOnError(conn, savepoint, ex);
                throw ex;
            }
        });
        return Boolean.TRUE.equals(inserted);
    }

    private Map<String, Instant> loadPhaseMap(String operationId) {
        Map<String, Instant> existing = new HashMap<>();
        for (OperationExecutionTimelineRow row : timelines.findByOperationId(operationId)) {
            existing.put(row.phase(), row.occurredAt());
        }
        return existing;
    }

    @Override
    public ExecutionTimeline timelineOf(OperationId operationId) {
        Objects.requireNonNull(operationId, "operationId");
        List<OperationExecutionTimelineRow> storedRows = timelines.findByOperationId(operationId.value());
        if (!storedRows.isEmpty()) {
            return timelineOf(storedRows);
        }
        return results.findById(operationId.value()).map(JdbcExecutionTimelineStore::legacyTimelineOf).orElseGet(ExecutionTimeline::empty);
    }

    private static ExecutionTimeline timelineOf(List<OperationExecutionTimelineRow> rows) {
        Map<String, Instant> byPhase = new HashMap<>();
        for (OperationExecutionTimelineRow row : rows) {
            byPhase.put(row.phase(), row.occurredAt());
        }
        ExecutionTimeline timeline = ExecutionTimeline.empty();
        for (ExecutionPhase phase : STORED_PHASES) {
            Instant occurredAt = byPhase.get(phase.name());
            if (occurredAt != null) {
                timeline = timeline.marked(phase, occurredAt);
            }
        }
        return timeline;
    }

    private static ExecutionTimeline legacyTimelineOf(OperationResultRow row) {
        ExecutionTimeline timeline = ExecutionTimeline.empty();
        if (row.execConnectedAt() != null) {
            timeline = timeline.marked(ExecutionPhase.CONNECTED, row.execConnectedAt());
        }
        if (row.execDispatchedAt() != null) {
            timeline = timeline.marked(ExecutionPhase.REQUEST_SENT, row.execDispatchedAt());
        }
        if (row.execClosedAt() != null) {
            timeline = timeline.marked(ExecutionPhase.CLOSED, row.execClosedAt());
        }
        return timeline;
    }
}
