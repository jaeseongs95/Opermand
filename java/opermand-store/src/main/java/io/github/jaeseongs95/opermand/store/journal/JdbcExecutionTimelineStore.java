package io.github.jaeseongs95.opermand.store.journal;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import io.github.jaeseongs95.opermand.app.history.ExecutionTimelineStore;
import io.github.jaeseongs95.opermand.app.remote.ExecutionPhase;
import io.github.jaeseongs95.opermand.app.remote.ExecutionTimeline;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.OperationId;

/**
 * Append-only {@link ExecutionTimelineStore} over {@code operation_execution_timeline} (V14, defect SSH_PORTAL-D-0098), falling back to legacy V7 columns on
 * {@code operation_result} only when reading older rows. Inserts one row per reached phase without mutating {@code operation_result}.
 */
@Repository
public class JdbcExecutionTimelineStore implements ExecutionTimelineStore {

    private static final List<ExecutionPhase> STORED_PHASES = List.of(ExecutionPhase.CONNECTED, ExecutionPhase.REQUEST_SENT, ExecutionPhase.CLOSED);

    private final OperationResultRowRepository results;
    private final OperationExecutionTimelineRowRepository timelines;

    @Autowired
    public JdbcExecutionTimelineStore(OperationResultRowRepository results, OperationExecutionTimelineRowRepository timelines) {
        this.results = results;
        this.timelines = timelines;
    }

    @Override
    public void record(OperationId operationId, ExecutionTimeline timeline) {
        Objects.requireNonNull(operationId, "operationId");
        Objects.requireNonNull(timeline, "timeline");
        results.findById(operationId.value()).orElseThrow(() -> new RequestRefusedException(OperationErrorCode.INVALID_OPERATION_RECORD));
        Map<String, Instant> existing = new HashMap<>();
        for (OperationExecutionTimelineRow row : timelines.findByOperationId(operationId.value())) {
            existing.put(row.phase(), row.occurredAt());
        }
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
            timelines.insertPhase(operationId.value(), phase.name(), occurredAt);
        }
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
