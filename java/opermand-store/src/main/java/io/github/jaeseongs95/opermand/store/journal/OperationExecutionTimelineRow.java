package io.github.jaeseongs95.opermand.store.journal;

import java.time.Instant;

import org.springframework.data.relational.core.mapping.Table;

/**
 * Append-only execution timeline phase row in {@code operation_execution_timeline} (defect SSH_PORTAL-D-0098).
 */
@Table("operation_execution_timeline")
public record OperationExecutionTimelineRow(String operationId, String phase, Instant occurredAt) {
}
