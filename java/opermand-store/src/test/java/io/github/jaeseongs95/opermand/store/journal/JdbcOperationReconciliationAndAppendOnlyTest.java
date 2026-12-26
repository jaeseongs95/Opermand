package io.github.jaeseongs95.opermand.store.journal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import io.github.jaeseongs95.opermand.domain.error.ExecutionErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionFailure;
import io.github.jaeseongs95.opermand.domain.error.ExecutionStage;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RemoteOutcome;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.operation.CompletionEvidence;
import io.github.jaeseongs95.opermand.domain.operation.ConflictKey;
import io.github.jaeseongs95.opermand.domain.operation.DecisionKind;
import io.github.jaeseongs95.opermand.domain.operation.DecisionReason;
import io.github.jaeseongs95.opermand.domain.operation.DecisionRecord;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionOutcome;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.operation.ReconciliationEvidence;
import io.github.jaeseongs95.opermand.domain.operation.ReviewReason;
import io.github.jaeseongs95.opermand.domain.schedule.ConcurrencyLimits;
import io.github.jaeseongs95.opermand.store.TestSavepoints;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Verifies B-10a {@code operation_reconciliation} round-trip on {@code NoResult} operations, V11 CHECK constraints,
 * and append-only enforcement in {@link OperationStorage}.
 */
@VeridgerKind("INT")
@JournalTest
class JdbcOperationReconciliationAndAppendOnlyTest {

    private static final Instant T = JournalFixture.NOW;

    private final JdbcOperationJournal journal;
    private final JdbcClaimStore claims;
    private final OperationRowRepository operations;
    private final OperationStorage storage;
    private final JdbcTemplate jdbc;
    private final TestSavepoints savepoints;
    private final JournalFixture fx = new JournalFixture();

    JdbcOperationReconciliationAndAppendOnlyTest(JdbcOperationJournal journal, JdbcClaimStore claims, OperationRowRepository operations,
                                                 OperationStorage storage, JdbcTemplate jdbc, TestSavepoints savepoints) {
        this.journal = journal;
        this.claims = claims;
        this.operations = operations;
        this.storage = storage;
        this.jdbc = jdbc;
        this.savepoints = savepoints;
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0695")
    @Test
    @DisplayName("OwnerConfirmed reconciliation persists on a restart-recovered NoResult operation and V11 CHECK rejects out-of-range values")
    void ownerConfirmedPersistsOnNoResultOperation() {
        Operation queued = fx.queued(journal, fx.command("reconcile-no-result", "alpha", "echo x", new ConflictKey.None()));
        Operation starting = ((io.github.jaeseongs95.opermand.app.journal.ClaimResult.Claimed)
            claims.claim(queued.id(), queued.version(), ConcurrencyLimits.defaults(), T.plusSeconds(1))).operation();
        Operation running = journal.save(starting.markRunning(T.plusSeconds(2)), starting.version());
        Operation unknownNoResult = journal.save(running.recoverAfterRestart(T.plusSeconds(3)), running.version());

        Instant confirmedAt = T.plusSeconds(20);
        Operation reconciled = journal.save(unknownNoResult.reconcile(
            new ReconciliationEvidence.Completed(new CompletionEvidence.OwnerConfirmed(confirmedAt)), confirmedAt), unknownNoResult.version());

        Operation reloaded = journal.find(reconciled.id()).orElseThrow();
        assertThat(reloaded.state()).isEqualTo(OperationState.COMPLETED);
        assertThat(reloaded.snapshot()).isEqualTo(reconciled.snapshot());
        assertThat(reloaded.reconciledAs()).isPresent();

        assertThatThrownBy(() -> savepoints.run(() -> jdbc.update(
            "INSERT INTO operation_reconciliation (operation_id, outcome, evidence_kind, confirmed_at, reconciled_by) VALUES (?, 'INVALID', NULL, ?, 'OWNER')",
            queued.id().value(), java.time.LocalDateTime.ofInstant(confirmedAt, java.time.ZoneOffset.UTC))))
            .isInstanceOf(DataIntegrityViolationException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0696")
    @Test
    @DisplayName("OperationStorage refuses mutating an already-written decision or result row rather than deleting and reinserting")
    void storageRefusesMutatingExistingDecisionOrResult() {
        Operation queued = fx.queued(journal, fx.command("append-only-guard", "alpha", "echo y", new ConflictKey.None()));
        Operation starting = ((io.github.jaeseongs95.opermand.app.journal.ClaimResult.Claimed)
            claims.claim(queued.id(), queued.version(), ConcurrencyLimits.defaults(), T.plusSeconds(1))).operation();
        ExecutionFailure failure = new ExecutionFailure.Classified(ExecutionStage.SSH_EXECUTION, ExecutionErrorCode.SSH_EXECUTION_FAILED, RemoteOutcome.UNKNOWN);
        Operation running = journal.save(starting.markRunning(T.plusSeconds(2)), starting.version());
        Operation settled = journal.save(running.settle(ExecutionOutcome.transportLost(failure, List.of("lost")), T.plusSeconds(3)), running.version());

        OperationRow before = operations.findById(settled.id().value()).orElseThrow();
        io.github.jaeseongs95.opermand.domain.operation.OperationSnapshot snap = settled.snapshot();
        io.github.jaeseongs95.opermand.domain.operation.OperationSnapshot alteredSnap = new io.github.jaeseongs95.opermand.domain.operation.OperationSnapshot(
            snap.id(), snap.requestKey(), snap.owner(), snap.targetId(), snap.targetRevision(),
            snap.kind(), snap.input(), snap.contractDigest(), snap.createdAt(), snap.expiry(),
            snap.conflictKey(), OperationState.UNKNOWN, settled.version() + 1, T.plusSeconds(5), snap.approvalMode(),
            new DecisionRecord.Decided(DecisionKind.DENY, DecisionReason.POLICY_DENIED, ReviewReason.NONE, 99L),
            snap.settlement(), snap.recovery(), snap.cancellation(), snap.profile(), snap.audit(), null);
        Operation alteredOp = Operation.restore(alteredSnap);

        assertThatThrownBy(() -> savepoints.run(() -> storage.persist(before, alteredOp, settled.version(), null, null)))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(OperationErrorCode.INVALID_OPERATION_RECORD));
    }
}
