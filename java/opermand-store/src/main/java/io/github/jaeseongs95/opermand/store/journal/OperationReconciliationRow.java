package io.github.jaeseongs95.opermand.store.journal;

import java.time.Instant;

import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;

/**
 * Write-once owner reconciliation record in {@code operation_reconciliation} (stage 4 design B-10a).
 */
@Table("operation_reconciliation")
public record OperationReconciliationRow(@Id String operationId, String outcome, String evidenceKind, Instant confirmedAt, String reconciledBy) {
}
