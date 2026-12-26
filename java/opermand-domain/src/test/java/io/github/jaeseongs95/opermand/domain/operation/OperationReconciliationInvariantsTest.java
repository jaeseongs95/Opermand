package io.github.jaeseongs95.opermand.domain.operation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.domain.error.ExecutionErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionFailure;
import io.github.jaeseongs95.opermand.domain.error.ExecutionStage;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RemoteOutcome;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/** Domain invariants for {@link CompletionEvidence.OwnerConfirmed} and {@link ReconciledAs}. */
@VeridgerKind("UNIT")
class OperationReconciliationInvariantsTest {

    private static final Instant T0 = Instant.parse("2026-11-30T00:00:00Z");
    private static final Sha256Digester DIGEST = new Sha256Digester();

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3767")
    @Test
    @DisplayName("ExecutionOutcome rejects OwnerConfirmed evidence")
    void executionOutcomeRejectsOwnerConfirmed() {
        assertThatThrownBy(() -> new ExecutionOutcome(
            ExecutionReason.EXIT, RemoteState.EXITED, new ExitStatus.Exited(0), SignalDelivery.NOT_SENT, CleanupState.COMPLETE,
            Reconciliation.NOT_REQUIRED, OutputState.COMPLETE, CaptureState.OK, new TimeoutMs.None(),
            new StreamCapture.NotCaptured(), new StreamCapture.NotCaptured(), new ExecutionFailure.Unclassified(),
            ResultFlag.OK, List.of(), new CompletionEvidence.OwnerConfirmed(T0)))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3768")
    @Test
    @DisplayName("Operation.reconcile populates ReconciledAs while preserving finishedAt and prior NoResult")
    void reconcilePopulatesReconciledAs() {
        NewOperation spec = NewOperation.of(DIGEST, new RequestKey("reconcile-key-00001"), new OwnerId("owner"),
            new TargetId("alpha"), TargetRevision.of("a".repeat(64)), new ProfileAlias("default"),
            new CommandInput(new CommandText("echo hi"), new Utf8Text(""), new Utf8Text("")),
            new ConflictKey.None(), new Deadline.None());
        Operation op = Operation.admit(spec, new OperationId("b".repeat(48)), T0,
                Admission.of(DecisionReason.COMMAND_SET, OperationKind.COMMAND, 1L))
            .claim(T0.plusSeconds(1))
            .markRunning(T0.plusSeconds(2))
            .recoverAfterRestart(T0.plusSeconds(3));
        assertThat(op.state()).isEqualTo(OperationState.UNKNOWN);
        assertThat(op.reconciledAs()).isEmpty();

        Operation reconciled = op.reconcile(new ReconciliationEvidence.Completed(new CompletionEvidence.OwnerConfirmed(T0.plusSeconds(10))),
            T0.plusSeconds(10));
        assertThat(reconciled.state()).isEqualTo(OperationState.COMPLETED);
        assertThat(reconciled.reconciledAs()).contains(new ReconciledAs(
            new ReconciliationEvidence.Completed(new CompletionEvidence.OwnerConfirmed(T0.plusSeconds(10))), T0.plusSeconds(10)));
        assertThat(((Settlement.Settled) reconciled.settlement()).finishedAt()).isEqualTo(T0.plusSeconds(3));
        assertThat(Operation.restore(reconciled.snapshot()).snapshot()).isEqualTo(reconciled.snapshot());

        OperationSnapshot broken = reconciled.snapshot().advanced(OperationState.UNKNOWN, T0.plusSeconds(11));
        assertThatThrownBy(() -> Operation.restore(broken)).isInstanceOfSatisfying(RequestRefusedException.class,
            e -> assertThat(e.code()).isEqualTo(OperationErrorCode.INVALID_OPERATION_RECORD));
        ExecutionFailure failure = new ExecutionFailure.Classified(ExecutionStage.SSH_EXECUTION, ExecutionErrorCode.SSH_EXECUTION_FAILED, RemoteOutcome.UNKNOWN);
        assertThat(failure.code()).isEqualTo(ExecutionErrorCode.SSH_EXECUTION_FAILED);
    }
}
