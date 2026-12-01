package io.github.jaeseongs95.opermand.web.presentation;

import com.fasterxml.jackson.annotation.JsonInclude;

import io.github.jaeseongs95.opermand.domain.contract.ArtifactSummary;
import io.github.jaeseongs95.opermand.domain.contract.Diagnostic;
import io.github.jaeseongs95.opermand.domain.contract.ExecutionData;
import io.github.jaeseongs95.opermand.domain.contract.OutputPage;
import io.github.jaeseongs95.opermand.domain.contract.OutputReference;

/**
 * Strongly-typed admin HTTP operation view record (satisfies {@code A-WEB} no-Map controller return rule
 * while carrying all Contract 3.0 operation fields plus {@code reconciliation} for {@code S4-RC-02}).
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AdminOperationView(
    String id,
    String operationKey,
    String kind,
    String state,
    String targetId,
    String targetRevision,
    String approvalMode,
    long createdAt,
    Long expiresAt,
    Long finishedAt,
    Boolean failed,
    boolean auditFailure,
    String failureCode,
    String remoteOutcome,
    String allowedRoot,
    Diagnostic diagnostic,
    String remoteCleanup,
    ExecutionData execution,
    OutputReference output,
    ArtifactSummary artifact,
    OutputPage outputPage,
    Object streamPage,
    boolean waitTimedOut,
    String command,
    String remotePath,
    String fileName,
    ReconciliationView reconciliation
) {
    /** Reconciliation summary attached to operations settled via {@code OwnerReconciliationService} ({@code S4-RC-02}). */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ReconciliationView(
        long reconciledAt,
        String outcome,
        String evidenceKind
    ) {
    }
}
