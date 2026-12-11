package io.github.jaeseongs95.opermand.store.journal;

import java.time.Instant;

import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;

/**
 * Write-once owner reconciliation record in {@code operation_reconciliation} (stage 4 design B-10a).
 */
@Table("operation_reconciliation")
public record OperationReconciliationRow(@Id String operationId, ReconciliationOutcome outcome, EvidenceKind evidenceKind, Instant confirmedAt, ReconciledBy reconciledBy) {

    /** Persisted {@code operation_reconciliation.evidence_kind} values; {@code null} when outcome is not {@code COMPLETED}. */
    public enum EvidenceKind {
        OWNER_CONFIRMED
    }

    /** Persisted {@code operation_reconciliation.reconciled_by} actor values. */
    public enum ReconciledBy {
        OWNER
    }
}
