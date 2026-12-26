package io.github.jaeseongs95.opermand.app.operation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.app.audit.AuditLog;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.app.journal.OperationQueueView;
import io.github.jaeseongs95.opermand.domain.error.ExecutionFailure;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.Admission;
import io.github.jaeseongs95.opermand.domain.operation.CommandInput;
import io.github.jaeseongs95.opermand.domain.operation.ConflictKey;
import io.github.jaeseongs95.opermand.domain.operation.Deadline;
import io.github.jaeseongs95.opermand.domain.operation.DecisionReason;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionOutcome;
import io.github.jaeseongs95.opermand.domain.operation.NewOperation;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.ReconciliationEvidence;
import io.github.jaeseongs95.opermand.domain.operation.StartAuthority;
import io.github.jaeseongs95.opermand.domain.schedule.ConcurrencyLimits;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class OwnerReconciliationServiceTest {

    private static final Instant NOW = Instant.parse("2026-11-17T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Sha256Digester DIGESTER = new Sha256Digester();
    private static final OperationId OP_ID = new OperationId("b".repeat(48));

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4057")
    @Test
    @DisplayName("reconcile returns Conflicted on version conflict and rethrows other RequestRefusedExceptions")
    void reconcileHandlesVersionConflictAndOtherRefusals() {
        OperationJournal journal = mock(OperationJournal.class);
        OperationQueueView queueView = mock(OperationQueueView.class);
        OperationWrites writes = mock(OperationWrites.class);
        AuditLog auditLog = mock(AuditLog.class);

        OwnerReconciliationService service = new OwnerReconciliationService(journal, queueView, ConcurrencyLimits.defaults(), writes, auditLog, CLOCK);

        NewOperation spec = NewOperation.of(DIGESTER, new RequestKey("reconcile-key-123456"), new OwnerId("owner"),
            new TargetId("linux-1"), new TargetRevision(DIGESTER.digestUtf8("rev")), new ProfileAlias("rw"),
            new CommandInput(new CommandText("id"), new Utf8Text(""), new Utf8Text("")), new ConflictKey.None(), new Deadline.None());
        Operation unknownOp = Operation.admit(spec, OP_ID, NOW, Admission.of(DecisionReason.NO_MATCHING_RULE, spec.kind(), 0L))
            .enqueue(new StartAuthority.Owner(), NOW).claim(NOW).markRunning(NOW)
            .settle(ExecutionOutcome.transportLost(new ExecutionFailure.Unclassified(), List.of()), NOW);
        Operation alreadyReconciled = unknownOp.reconcile(new ReconciliationEvidence.Failed(), NOW);

        when(journal.fetch(OP_ID)).thenReturn(() -> Optional.of(unknownOp)).thenReturn(() -> Optional.of(alreadyReconciled));
        doThrow(new RequestRefusedException(OperationErrorCode.OPERATION_VERSION_CONFLICT))
            .when(journal).save(any(), eq(unknownOp.version()));

        ReconcileOutcome conflicted = service.reconcile(OP_ID,
            new ReconciliationEvidence.Completed(new io.github.jaeseongs95.opermand.domain.operation.CompletionEvidence.OwnerConfirmed(NOW)));
        assertThat(conflicted).isEqualTo(new ReconcileOutcome.Conflicted(alreadyReconciled));

        when(journal.fetch(OP_ID)).thenReturn(() -> Optional.of(unknownOp));
        doThrow(new RequestRefusedException(RequestErrorCode.OPERATIONS_UNAVAILABLE))
            .when(journal).save(any(), eq(unknownOp.version()));
        assertThatThrownBy(() -> service.reconcile(OP_ID, new ReconciliationEvidence.NeverRan()))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(RequestErrorCode.OPERATIONS_UNAVAILABLE);
    }
}
