package io.github.jaeseongs95.opermand.store.journal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.data.jdbc.core.JdbcAggregateOperations;

import io.github.jaeseongs95.opermand.app.attachment.AttachmentMetadata;
import io.github.jaeseongs95.opermand.app.attachment.AttachmentStore;
import io.github.jaeseongs95.opermand.app.attachment.AttachmentUnreadableException;
import io.github.jaeseongs95.opermand.app.attachment.AttachmentUnreadableException.Reason;
import io.github.jaeseongs95.opermand.app.attachment.OperationAttachmentPreparer;
import io.github.jaeseongs95.opermand.app.attachment.PreparedAttachment;
import io.github.jaeseongs95.opermand.app.attachment.PreparedOperationAttachments;
import io.github.jaeseongs95.opermand.app.remote.ExecutionPhase;
import io.github.jaeseongs95.opermand.app.remote.ExecutionTimeline;
import io.github.jaeseongs95.opermand.domain.attachment.AttachmentId;
import io.github.jaeseongs95.opermand.domain.attachment.AttachmentRole;
import io.github.jaeseongs95.opermand.domain.error.DispatchFailure;
import io.github.jaeseongs95.opermand.domain.error.DispatchReason;
import io.github.jaeseongs95.opermand.domain.error.DispatchStage;
import io.github.jaeseongs95.opermand.domain.error.ExecutionFailure;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.file.FileBinding;
import io.github.jaeseongs95.opermand.domain.file.FileTargetBinding;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.ApprovalMode;
import io.github.jaeseongs95.opermand.domain.operation.AuditState;
import io.github.jaeseongs95.opermand.domain.operation.CancellationRequest;
import io.github.jaeseongs95.opermand.domain.operation.CaptureState;
import io.github.jaeseongs95.opermand.domain.operation.CleanupState;
import io.github.jaeseongs95.opermand.domain.operation.CommandInput;
import io.github.jaeseongs95.opermand.domain.operation.CompletionEvidence;
import io.github.jaeseongs95.opermand.domain.operation.ConflictKey;
import io.github.jaeseongs95.opermand.domain.operation.Deadline;
import io.github.jaeseongs95.opermand.domain.operation.DecisionRecord;
import io.github.jaeseongs95.opermand.domain.operation.DownloadInput;
import io.github.jaeseongs95.opermand.domain.operation.Elevation;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionOutcome;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionReason;
import io.github.jaeseongs95.opermand.domain.operation.ExitStatus;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OperationKind;
import io.github.jaeseongs95.opermand.domain.operation.OperationSnapshot;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.operation.OutcomeCertainty;
import io.github.jaeseongs95.opermand.domain.operation.OutputState;
import io.github.jaeseongs95.opermand.domain.operation.OverwriteMode;
import io.github.jaeseongs95.opermand.domain.operation.ReconciledAs;
import io.github.jaeseongs95.opermand.domain.operation.Reconciliation;
import io.github.jaeseongs95.opermand.domain.operation.ReconciliationEvidence;
import io.github.jaeseongs95.opermand.domain.operation.RecordedResult;
import io.github.jaeseongs95.opermand.domain.operation.RecoveryReason;
import io.github.jaeseongs95.opermand.domain.operation.RemoteState;
import io.github.jaeseongs95.opermand.domain.operation.ResultFlag;
import io.github.jaeseongs95.opermand.domain.operation.Settlement;
import io.github.jaeseongs95.opermand.domain.operation.SignalDelivery;
import io.github.jaeseongs95.opermand.domain.operation.StreamCapture;
import io.github.jaeseongs95.opermand.domain.operation.TimeoutMs;
import io.github.jaeseongs95.opermand.domain.operation.Truncation;
import io.github.jaeseongs95.opermand.domain.operation.UploadProtocol;
import io.github.jaeseongs95.opermand.domain.path.RemotePath;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import tools.jackson.databind.json.JsonMapper;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Unit tests for {@link OperationMapper}, {@link OperationStorage}, and {@link JdbcExecutionTimelineStore}
 * covering missing/corrupted attachments, history masking, write-once conflict checks, and legacy timeline fallback.
 */
@VeridgerKind("UNIT")
class OperationMapperAndStorageEdgeTest {

    private static final Instant T0 = Instant.parse("2026-12-01T00:00:00Z");
    private static final Instant T1 = T0.plusSeconds(10);
    private static final Instant T2 = T0.plusSeconds(20);
    private static final String OP_ID_HEX = "a".repeat(48);
    private static final OperationId OP_ID = new OperationId(OP_ID_HEX);
    private static final String HEX = "0".repeat(64);
    private static final Digest DIGEST = new Digest(HEX);
    private static final AttachmentId ATT_CMD = new AttachmentId("1".repeat(48));
    private static final AttachmentId ATT_CALLER = new AttachmentId("2".repeat(48));
    private static final AttachmentId ATT_DISPLAY = new AttachmentId("3".repeat(48));
    private static final AttachmentId ATT_RESULT = new AttachmentId("4".repeat(48));

    private final OperationMapper mapper = new OperationMapper(JsonMapper.builder().build());

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4138")
    @Test
    @DisplayName("OperationMapper handles Deadline.None, ExitStatus.Signaled, TimeoutMs.After, unverified FileRead, Unclassified dispatch, and rejects unknown reconciliation outcomes")
    void operationMapperCoversSignaledTimeoutUnverifiedEvidenceAndInvalidReconciliation() {
        CommandInput input = new CommandInput(new CommandText("echo hi"), new Utf8Text("caller"), new Utf8Text("display"));
        OperationSnapshot noDeadlineSnap = new OperationSnapshot(OP_ID, new RequestKey("request-key-123456"), new OwnerId("owner"),
                new TargetId("target-1"), TargetRevision.of(HEX), OperationKind.COMMAND, input, DIGEST, T0, new Deadline.None(),
                new ConflictKey.None(), OperationState.QUEUED, 1L, T0, ApprovalMode.AUTOMATIC, new DecisionRecord.NoDecision(),
                new Settlement.Unsettled(), RecoveryReason.NONE, new CancellationRequest.NotRequested(), new ProfileAlias("default"),
                AuditState.NONE, null);

        OperationRow opRow = mapper.operationRow(noDeadlineSnap, 1L, T0, null);
        assertThat(opRow.expiresAt()).isNull();

        // 4-arg snapshot overload with null expiresAt
        OperationSnapshot restored = mapper.snapshot(opRow, input, new DecisionRecord.NoDecision(), new RecordedResult.NoResult());
        assertThat(restored.expiry()).isEqualTo(new Deadline.None());

        // Signaled + TimeoutMs.After + FileRead(false)
        ExecutionOutcome signaledOutcome = new ExecutionOutcome(ExecutionReason.DEADLINE, RemoteState.EXITED,
                new ExitStatus.Signaled("SIGKILL"), SignalDelivery.REQUESTED, CleanupState.COMPLETE, Reconciliation.NOT_REQUIRED,
                OutputState.PARTIAL, CaptureState.OK, new TimeoutMs.After(5000L), new StreamCapture.NotCaptured(),
                new StreamCapture.NotCaptured(), new ExecutionFailure.Unclassified(), ResultFlag.FAILED, List.of("timed out"),
                new CompletionEvidence.FileRead(false));
        OperationResultRow signaledRow = mapper.resultRow(OP_ID, new RecordedResult.Executed(signaledOutcome), ATT_RESULT);
        assertThat(signaledRow.exitKind()).isEqualTo(OperationResultRow.ExitKind.SIGNALED);
        assertThat(signaledRow.exitSignal()).isEqualTo("SIGKILL");
        assertThat(signaledRow.timeoutMs()).isEqualTo(5000L);
        assertThat(signaledRow.evidenceRead()).isEqualTo(OperationResultRow.EvidenceRead.UNVERIFIED);

        RecordedResult.Executed restoredExec = (RecordedResult.Executed) mapper.result(signaledRow, List.of("timed out"));
        assertThat(restoredExec.outcome().exit()).isEqualTo(new ExitStatus.Signaled("SIGKILL"));
        assertThat(restoredExec.outcome().timeout()).isEqualTo(new TimeoutMs.After(5000L));
        assertThat(restoredExec.outcome().evidence()).isEqualTo(new CompletionEvidence.FileRead(false));

        // Refused with DispatchFailure.Unclassified
        OperationResultRow refusedRow = mapper.resultRow(OP_ID, new RecordedResult.Refused(new DispatchFailure.Unclassified()), ATT_RESULT);
        assertThat(refusedRow.dispatchKind()).isEqualTo(OperationResultRow.DispatchKind.UNCLASSIFIED);
        RecordedResult.Refused restoredRefused = (RecordedResult.Refused) mapper.result(refusedRow, List.of());
        assertThat(restoredRefused.failure()).isEqualTo(new DispatchFailure.Unclassified());

        // Null reconciliation outcome throws IllegalStateException; enum wire-value conversion rejects null and unknown values
        OperationReconciliationRow badRec = new OperationReconciliationRow(OP_ID_HEX, null, null, T1, OperationReconciliationRow.ReconciledBy.OWNER);
        assertThatThrownBy(() -> mapper.snapshot(opRow, input, new DecisionRecord.NoDecision(), new RecordedResult.NoResult(), badRec))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> ReconciliationOutcome.fromWireValue("BOGUS_OUTCOME"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ReconciliationOutcome.fromWireValue(null))
                .isInstanceOf(IllegalArgumentException.class);
        for (ReconciliationOutcome outcome : ReconciliationOutcome.values()) {
            assertThat(ReconciliationOutcome.fromWireValue(outcome.wireValue())).isEqualTo(outcome);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4139")
    @Test
    @DisplayName("OperationMapper round-trips cancellation requests, bound download inputs, captured streams, file evidences, NeverRan reconciliation, and classified dispatch refusals")
    void operationMapperRoundTripsRemainingDomainVariants() {
        DownloadInput boundDownload = new DownloadInput(RemotePath.parse("/tmp/out.txt"), Elevation.NONE,
                new FileBinding.Bound(new FileTargetBinding(new TargetId("target-1"), TargetRevision.of(HEX))),
                new Utf8Text("caller"), new Utf8Text("display"));
        PreparedOperationAttachments dlAttachments = PreparedOperationAttachments.of(Map.of(
                AttachmentRole.CALLER_CONTEXT, new PreparedAttachment(new AttachmentMetadata(ATT_CALLER, AttachmentRole.CALLER_CONTEXT, 6, DIGEST, T0)),
                AttachmentRole.DISPLAY_CONTEXT, new PreparedAttachment(new AttachmentMetadata(ATT_DISPLAY, AttachmentRole.DISPLAY_CONTEXT, 7, DIGEST, T0))));
        OperationDownloadRow dlRow = mapper.downloadRow(OP_ID, boundDownload, dlAttachments);
        assertThat(dlRow.fileTargetId()).isEqualTo("target-1");
        assertThat(dlRow.fileTargetRevision()).isEqualTo(HEX);
        assertThat(mapper.downloadInput(dlRow, "caller", "display")).isEqualTo(boundDownload);

        OperationSnapshot cancelledSnap = new OperationSnapshot(OP_ID, new RequestKey("request-key-123456"), new OwnerId("owner"),
                new TargetId("target-1"), TargetRevision.of(HEX), OperationKind.DOWNLOAD, boundDownload, DIGEST, T0, new Deadline.At(T2),
                new ConflictKey.None(), OperationState.TERMINATING, 2L, T1, ApprovalMode.OWNER, new DecisionRecord.NoDecision(),
                new Settlement.Unsettled(), RecoveryReason.NONE, new CancellationRequest.RequestedAt(T1), new ProfileAlias("default"),
                AuditState.NONE, null);
        OperationRow cancelledRow = mapper.operationRow(cancelledSnap, 1L, T0, T0);
        assertThat(cancelledRow.cancellationRequestedAt()).isEqualTo(T1);

        // NeverRan, Failed, and Completed reconciliation round-trips
        ReconciledAs neverRan = new ReconciledAs(new ReconciliationEvidence.NeverRan(), T2);
        OperationReconciliationRow neverRanRow = mapper.reconciliationRow(OP_ID, neverRan);
        assertThat(neverRanRow.outcome()).isEqualTo(ReconciliationOutcome.NEVER_RAN);
        assertThat(neverRanRow.evidenceKind()).isNull();
        assertThat(neverRanRow.reconciledBy()).isEqualTo(OperationReconciliationRow.ReconciledBy.OWNER);
        OperationSnapshot withNeverRan = mapper.snapshot(cancelledRow, boundDownload, new DecisionRecord.NoDecision(), new RecordedResult.NoResult(), neverRanRow);
        assertThat(withNeverRan.cancellation()).isEqualTo(new CancellationRequest.RequestedAt(T1));
        assertThat(withNeverRan.reconciledAs()).isEqualTo(neverRan);

        ReconciledAs completedRec = new ReconciledAs(new ReconciliationEvidence.Completed(new CompletionEvidence.OwnerConfirmed(T2)), T2);
        OperationReconciliationRow completedRow = mapper.reconciliationRow(OP_ID, completedRec);
        assertThat(completedRow.outcome()).isEqualTo(ReconciliationOutcome.COMPLETED);
        assertThat(completedRow.evidenceKind()).isEqualTo(OperationReconciliationRow.EvidenceKind.OWNER_CONFIRMED);
        assertThat(mapper.snapshot(cancelledRow, boundDownload, new DecisionRecord.NoDecision(), new RecordedResult.NoResult(), completedRow).reconciledAs())
                .isEqualTo(completedRec);

        ReconciledAs failedRec = new ReconciledAs(new ReconciliationEvidence.Failed(), T2);
        OperationReconciliationRow failedRow = mapper.reconciliationRow(OP_ID, failedRec);
        assertThat(failedRow.outcome()).isEqualTo(ReconciliationOutcome.FAILED);
        assertThat(failedRow.evidenceKind()).isNull();
        assertThat(mapper.snapshot(cancelledRow, boundDownload, new DecisionRecord.NoDecision(), new RecordedResult.NoResult(), failedRow).reconciledAs())
                .isEqualTo(failedRec);

        // Captured stdout/stderr + FilePublished + FileRead(true)
        StreamCapture.Captured stdoutCap = new StreamCapture.Captured(128L, 128L, 128L, Truncation.COMPLETE);
        StreamCapture.Captured stderrCap = new StreamCapture.Captured(64L, 32L, 32L, Truncation.TRUNCATED);
        ExecutionOutcome publishedOutcome = new ExecutionOutcome(ExecutionReason.EXIT, RemoteState.EXITED, new ExitStatus.Exited(0),
                SignalDelivery.NOT_SENT, CleanupState.COMPLETE, Reconciliation.NOT_REQUIRED, OutputState.COMPLETE, CaptureState.OK,
                new TimeoutMs.None(), stdoutCap, stderrCap, new ExecutionFailure.Unclassified(), ResultFlag.OK, List.of("ok"),
                new CompletionEvidence.FilePublished(T1, DIGEST));
        OperationResultRow pubRow = mapper.resultRow(OP_ID, new RecordedResult.Executed(publishedOutcome), ATT_RESULT);
        RecordedResult.Executed restoredPub = (RecordedResult.Executed) mapper.result(pubRow, List.of("ok"));
        assertThat(restoredPub.outcome().stdout()).isEqualTo(stdoutCap);
        assertThat(restoredPub.outcome().stderr()).isEqualTo(stderrCap);
        assertThat(restoredPub.outcome().evidence()).isEqualTo(new CompletionEvidence.FilePublished(T1, DIGEST));

        ExecutionOutcome readVerifiedOutcome = new ExecutionOutcome(ExecutionReason.EXIT, RemoteState.EXITED, new ExitStatus.Exited(0),
                SignalDelivery.NOT_SENT, CleanupState.COMPLETE, Reconciliation.NOT_REQUIRED, OutputState.COMPLETE, CaptureState.OK,
                new TimeoutMs.None(), new StreamCapture.NotCaptured(), new StreamCapture.NotCaptured(), new ExecutionFailure.Unclassified(),
                ResultFlag.OK, List.of("read"), new CompletionEvidence.FileRead(true));
        OperationResultRow readRow = mapper.resultRow(OP_ID, new RecordedResult.Executed(readVerifiedOutcome), ATT_RESULT);
        RecordedResult.Executed restoredRead = (RecordedResult.Executed) mapper.result(readRow, List.of("read"));
        assertThat(restoredRead.outcome().evidence()).isEqualTo(new CompletionEvidence.FileRead(true));

        // DispatchFailure.Refused and DispatchFailure.StepFailed round-trip
        DispatchFailure refused = new DispatchFailure.Refused(DispatchReason.POLICY_DENIED, DispatchStage.POLICY_GUARD);
        OperationResultRow refusedRow = mapper.resultRow(OP_ID, new RecordedResult.Refused(refused), ATT_RESULT);
        assertThat(((RecordedResult.Refused) mapper.result(refusedRow, List.of())).failure()).isEqualTo(refused);

        DispatchFailure stepFailed = new DispatchFailure.StepFailed(DispatchStage.START_PERSISTENCE, DispatchReason.PERSISTENCE_FAILED);
        OperationResultRow stepFailedRow = mapper.resultRow(OP_ID, new RecordedResult.Refused(stepFailed), ATT_RESULT);
        assertThat(((RecordedResult.Refused) mapper.result(stepFailedRow, List.of())).failure()).isEqualTo(stepFailed);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4140")
    @Test
    @DisplayName("OperationStorage masks missing metadata and malformed RESULT_TEXTS in history mode and fails closed in strict mode")
    void operationStorageHandlesMissingMetadataAndMalformedResultTexts() {
        Mocks m = new Mocks(mapper);

        OperationRow settledRow = new OperationRow(OP_ID_HEX, "request-key-123456", "owner", "target-1", HEX, OperationKind.COMMAND,
                OperationState.COMPLETED, 2L, ApprovalMode.AUTOMATIC, "default", null, HEX, null, 1L, T0, T1, T2, T0, T0, T1, null,
                OutcomeCertainty.EXITED, Reconciliation.NOT_REQUIRED, RecoveryReason.NONE, AuditState.NONE);
        OperationCommandRow cmdRow = new OperationCommandRow(OP_ID_HEX, ATT_CMD.value(), ATT_CALLER.value(), ATT_DISPLAY.value());
        OperationResultRow resRow = mapper.resultRow(OP_ID, new RecordedResult.Executed(ExecutionOutcome.exited(0, List.of("ok"))), ATT_RESULT);

        Mockito.when(m.commands.findById(OP_ID_HEX)).thenReturn(Optional.of(cmdRow));
        Mockito.when(m.decisions.findById(OP_ID_HEX)).thenReturn(Optional.empty());
        Mockito.when(m.results.findById(OP_ID_HEX)).thenReturn(Optional.of(resRow));
        Mockito.when(m.reconciliations.findById(OP_ID_HEX)).thenReturn(Optional.empty());

        // Case 1: All metadata missing -> history mode masks every body + result texts; strict mode throws MISSING_METADATA
        Mockito.when(m.attachments.findMetadata(Mockito.anyList())).thenReturn(Map.of());
        Operation masked = m.storage.loadForHistory(settledRow);
        CommandInput maskedInput = (CommandInput) masked.snapshot().input();
        assertThat(maskedInput.command().value()).isEqualTo(OperationStorage.MASKED_BODY);
        Settlement.Settled maskedSettlement = (Settlement.Settled) masked.snapshot().settlement();
        assertThat(((RecordedResult.Executed) maskedSettlement.result()).outcome().texts()).isEqualTo(OperationStorage.MASKED_RESULT_TEXTS);

        assertThatThrownBy(() -> m.storage.load(settledRow))
                .isInstanceOfSatisfying(AttachmentUnreadableException.class, e -> assertThat(e.reason()).isEqualTo(Reason.MISSING_METADATA));

        // Case 2: Metadata present, RESULT_TEXTS contains invalid JSON -> history masks it, strict throws CORRUPTED_ENVELOPE
        AttachmentMetadata cmdMeta = new AttachmentMetadata(ATT_CMD, AttachmentRole.COMMAND_TEXT, 4, DIGEST, T0);
        AttachmentMetadata callerMeta = new AttachmentMetadata(ATT_CALLER, AttachmentRole.CALLER_CONTEXT, 4, DIGEST, T0);
        AttachmentMetadata displayMeta = new AttachmentMetadata(ATT_DISPLAY, AttachmentRole.DISPLAY_CONTEXT, 4, DIGEST, T0);
        AttachmentMetadata resMeta = new AttachmentMetadata(ATT_RESULT, AttachmentRole.RESULT_TEXTS, 8, DIGEST, T0);
        Mockito.when(m.attachments.findMetadata(Mockito.anyList())).thenReturn(Map.of(
                ATT_CMD, cmdMeta, ATT_CALLER, callerMeta, ATT_DISPLAY, displayMeta, ATT_RESULT, resMeta));
        Mockito.when(m.attachments.readUtf8(cmdMeta, AttachmentRole.COMMAND_TEXT)).thenReturn("echo ok");
        Mockito.when(m.attachments.readUtf8(callerMeta, AttachmentRole.CALLER_CONTEXT)).thenReturn("cli");
        Mockito.when(m.attachments.readUtf8(displayMeta, AttachmentRole.DISPLAY_CONTEXT)).thenReturn("disp");
        Mockito.when(m.attachments.readUtf8(resMeta, AttachmentRole.RESULT_TEXTS)).thenReturn("{not-a-json-array");

        Operation maskedJson = m.storage.loadForHistory(settledRow);
        Settlement.Settled jsonSettled = (Settlement.Settled) maskedJson.snapshot().settlement();
        assertThat(((RecordedResult.Executed) jsonSettled.result()).outcome().texts()).isEqualTo(OperationStorage.MASKED_RESULT_TEXTS);

        assertThatThrownBy(() -> m.storage.load(settledRow))
                .isInstanceOfSatisfying(AttachmentUnreadableException.class, e -> assertThat(e.reason()).isEqualTo(Reason.CORRUPTED_ENVELOPE));

        // Case 3: RESULT_TEXTS contains literal JSON "null" -> history masks it, strict throws CORRUPTED_ENVELOPE
        Mockito.when(m.attachments.readUtf8(resMeta, AttachmentRole.RESULT_TEXTS)).thenReturn("null");

        Operation maskedNullJson = m.storage.loadForHistory(settledRow);
        Settlement.Settled nullJsonSettled = (Settlement.Settled) maskedNullJson.snapshot().settlement();
        assertThat(((RecordedResult.Executed) nullJsonSettled.result()).outcome().texts()).isEqualTo(OperationStorage.MASKED_RESULT_TEXTS);

        assertThatThrownBy(() -> m.storage.load(settledRow))
                .isInstanceOfSatisfying(AttachmentUnreadableException.class, e -> {
                    assertThat(e.reason()).isEqualTo(Reason.CORRUPTED_ENVELOPE);
                    assertThat(e.getMessage()).contains("decoded to null");
                });
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4141")
    @Test
    @DisplayName("OperationStorage enforces insert/persist invariants, discards locally prepared attachments on error, and rejects write-once mismatches")
    void operationStorageEnforcesInvariantsDiscardAndWriteOnceMismatches() {
        Mocks m = new Mocks(mapper);

        CommandInput input = new CommandInput(new CommandText("echo hi"), new Utf8Text("caller"), new Utf8Text("display"));
        Operation pendingOp = Operation.restore(new OperationSnapshot(OP_ID, new RequestKey("request-key-123456"), new OwnerId("owner"),
                new TargetId("target-1"), TargetRevision.of(HEX), OperationKind.COMMAND, input, DIGEST, T0, new Deadline.At(T2),
                new ConflictKey.None(), OperationState.PENDING, 1L, T0, ApprovalMode.NOT_DECIDED, new DecisionRecord.NoDecision(),
                new Settlement.Unsettled(), RecoveryReason.NONE, new CancellationRequest.NotRequested(), new ProfileAlias("default"),
                AuditState.NONE, null));

        // insertNew: non-QUEUED with non-null readySequence throws IllegalArgumentException
        assertThatThrownBy(() -> m.storage.insertNew(pendingOp, 1L, null)).isInstanceOf(IllegalArgumentException.class);

        // insertNew: when supplied != null and insert fails, preparer.discard is NOT called
        PreparedOperationAttachments supplied = PreparedOperationAttachments.empty();
        Mockito.when(m.aggregates.insert(Mockito.any())).thenThrow(new RuntimeException("db failure"));
        assertThatThrownBy(() -> m.storage.insertNew(pendingOp, null, supplied)).hasMessage("db failure");
        Mockito.verify(m.preparer, Mockito.never()).discard(Mockito.any());

        // persist: wrong next version throws IllegalArgumentException
        OperationRow beforePending = mapper.operationRow(pendingOp.snapshot(), null, null, null);
        assertThatThrownBy(() -> m.storage.persist(beforePending, pendingOp, 1L)).isInstanceOf(IllegalArgumentException.class);

        // persist: QUEUED with explicit place != null skips maxReadySequence()
        Operation queuedNext = Operation.restore(new OperationSnapshot(OP_ID, new RequestKey("request-key-123456"), new OwnerId("owner"),
                new TargetId("target-1"), TargetRevision.of(HEX), OperationKind.COMMAND, input, DIGEST, T0, new Deadline.At(T2),
                new ConflictKey.None(), OperationState.QUEUED, 2L, T1, ApprovalMode.OWNER, new DecisionRecord.NoDecision(),
                new Settlement.Unsettled(), RecoveryReason.NONE, new CancellationRequest.NotRequested(), new ProfileAlias("default"),
                AuditState.NONE, null));
        Mockito.reset(m.aggregates);
        Mockito.when(m.operations.bumpVersion(OP_ID_HEX, 1L, 2L)).thenReturn(1);
        m.storage.persist(beforePending, queuedNext, 1L, 99L, null);
        Mockito.verify(m.operations, Mockito.never()).maxReadySequence();

        // persist: writeResult discards locally prepared attachment if recordMetadata fails
        Operation settledNext = Operation.restore(new OperationSnapshot(OP_ID, new RequestKey("request-key-123456"), new OwnerId("owner"),
                new TargetId("target-1"), TargetRevision.of(HEX), OperationKind.COMMAND, input, DIGEST, T0, new Deadline.At(T2),
                new ConflictKey.None(), OperationState.COMPLETED, 3L, T1, ApprovalMode.OWNER, new DecisionRecord.NoDecision(),
                new Settlement.Settled(new RecordedResult.Executed(ExecutionOutcome.exited(0, List.of("done"))),
                        OutcomeCertainty.EXITED, Reconciliation.NOT_REQUIRED, T1),
                RecoveryReason.NONE, new CancellationRequest.NotRequested(), new ProfileAlias("default"), AuditState.NONE, null));
        OperationRow beforeRunning = new OperationRow(OP_ID_HEX, "request-key-123456", "owner", "target-1", HEX, OperationKind.COMMAND,
                OperationState.RUNNING, 2L, ApprovalMode.OWNER, "default", null, HEX, null, 1L, T0, T0, T2, T0, T0, null, null,
                null, null, RecoveryReason.NONE, AuditState.NONE);

        AttachmentMetadata resMeta = new AttachmentMetadata(ATT_RESULT, AttachmentRole.RESULT_TEXTS, 8, DIGEST, T1);
        PreparedOperationAttachments localPrepared = PreparedOperationAttachments.of(
                Map.of(AttachmentRole.RESULT_TEXTS, new PreparedAttachment(resMeta)));
        Mockito.when(m.operations.bumpVersion(OP_ID_HEX, 2L, 3L)).thenReturn(1);
        Mockito.when(m.results.findById(OP_ID_HEX)).thenReturn(Optional.empty());
        Mockito.when(m.preparer.prepareResult(Mockito.any())).thenReturn(localPrepared);
        Mockito.doThrow(new RuntimeException("meta fail")).when(m.attachments).recordMetadata(resMeta);

        assertThatThrownBy(() -> m.storage.persist(beforeRunning, settledNext, 2L)).hasMessage("meta fail");
        Mockito.verify(m.preparer).discard(localPrepared);

        // persist: writeResult discards locally prepared attachment if aggregates.insert(candidate) fails
        Mockito.reset(m.preparer, m.attachments, m.aggregates);
        PreparedOperationAttachments localPrepared2 = PreparedOperationAttachments.of(
                Map.of(AttachmentRole.RESULT_TEXTS, new PreparedAttachment(resMeta)));
        Mockito.when(m.preparer.prepareResult(Mockito.any())).thenReturn(localPrepared2);
        Mockito.when(m.aggregates.insert(Mockito.any(OperationResultRow.class))).thenThrow(new RuntimeException("result insert fail"));
        assertThatThrownBy(() -> m.storage.persist(beforeRunning, settledNext, 2L)).hasMessage("result insert fail");
        Mockito.verify(m.preparer).discard(localPrepared2);

        // persist: writeResult rejects conflicting stored result with INVALID_OPERATION_RECORD
        OperationResultRow existingDifferent = mapper.resultRow(OP_ID, new RecordedResult.Executed(ExecutionOutcome.exited(1, List.of("err"))), ATT_RESULT);
        Mockito.when(m.results.findById(OP_ID_HEX)).thenReturn(Optional.of(existingDifferent));
        assertThatThrownBy(() -> m.storage.persist(beforeRunning, settledNext, 2L))
                .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(OperationErrorCode.INVALID_OPERATION_RECORD));

        // persist: writeReconciliation accepts identical stored row and rejects conflicting stored row
        ExecutionOutcome lostOutcome = ExecutionOutcome.transportLost(new ExecutionFailure.Unclassified(), List.of("lost"));
        OperationResultRow existingLost = mapper.resultRow(OP_ID, new RecordedResult.Executed(lostOutcome), ATT_RESULT);
        Mockito.when(m.results.findById(OP_ID_HEX)).thenReturn(Optional.of(existingLost));
        Mockito.reset(m.aggregates);
        ReconciledAs recFailed = new ReconciledAs(new ReconciliationEvidence.Failed(), T2);
        Operation reconciledOp = Operation.restore(new OperationSnapshot(OP_ID, new RequestKey("request-key-123456"), new OwnerId("owner"),
                new TargetId("target-1"), TargetRevision.of(HEX), OperationKind.COMMAND, input, DIGEST, T0, new Deadline.At(T2),
                new ConflictKey.None(), OperationState.FAILED, 3L, T2, ApprovalMode.OWNER, new DecisionRecord.NoDecision(),
                new Settlement.Settled(new RecordedResult.Executed(lostOutcome),
                        OutcomeCertainty.EXITED, Reconciliation.NOT_REQUIRED, T1),
                RecoveryReason.NONE, new CancellationRequest.NotRequested(), new ProfileAlias("default"), AuditState.NONE, recFailed));

        OperationReconciliationRow sameRecRow = mapper.reconciliationRow(OP_ID, recFailed);
        Mockito.when(m.reconciliations.findById(OP_ID_HEX)).thenReturn(Optional.of(sameRecRow));
        m.storage.persist(beforeRunning, reconciledOp, 2L);

        OperationReconciliationRow diffRecRow = new OperationReconciliationRow(OP_ID_HEX, ReconciliationOutcome.NEVER_RAN, null, T2, OperationReconciliationRow.ReconciledBy.OWNER);
        Mockito.when(m.reconciliations.findById(OP_ID_HEX)).thenReturn(Optional.of(diffRecRow));
        assertThatThrownBy(() -> m.storage.persist(beforeRunning, reconciledOp, 2L))
                .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(OperationErrorCode.INVALID_OPERATION_RECORD));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4142")
    @Test
    @DisplayName("OperationStorage.fetchRawBatch loads all four operation kinds, rejects missing child rows, and persistClaim enforces state and version conflicts")
    void operationStorageFetchRawBatchAllKindsAndPersistClaimGuards() {
        Mocks m = new Mocks(mapper);

        assertThat(m.storage.fetchRawBatch(List.of())).isEmpty();

        String cmdId = "a".repeat(48);
        String srcId = "b".repeat(48);
        String upId = "c".repeat(48);
        String dlId = "d".repeat(48);

        OperationRow cmdRow = new OperationRow(cmdId, "rk-cmd-1234567890", "owner", "target-1", HEX, OperationKind.COMMAND,
                OperationState.COMPLETED, 2L, ApprovalMode.AUTOMATIC, "default", null, HEX, null, 1L, T0, T1, T2, T0, T0, T1, null,
                OutcomeCertainty.EXITED, Reconciliation.NOT_REQUIRED, RecoveryReason.NONE, AuditState.NONE);
        OperationRow srcRow = new OperationRow(srcId, "rk-src-1234567890", "owner", "target-1", HEX, OperationKind.SOURCE,
                OperationState.QUEUED, 1L, ApprovalMode.AUTOMATIC, "default", null, HEX, null, 2L, T0, T0, T2, T0, null, null, null,
                null, null, RecoveryReason.NONE, AuditState.NONE);
        OperationRow upRow = new OperationRow(upId, "rk-up-12345678901", "owner", "target-1", HEX, OperationKind.UPLOAD,
                OperationState.QUEUED, 1L, ApprovalMode.AUTOMATIC, "default", null, HEX, null, 3L, T0, T0, T2, T0, null, null, null,
                null, null, RecoveryReason.NONE, AuditState.NONE);
        OperationRow dlRow = new OperationRow(dlId, "rk-dl-12345678901", "owner", "target-1", HEX, OperationKind.DOWNLOAD,
                OperationState.PENDING, 1L, ApprovalMode.OWNER, "default", null, HEX, null, null, T0, T0, T2, null, null, null, null,
                null, null, RecoveryReason.NONE, AuditState.NONE);

        OperationCommandRow cmdChild = new OperationCommandRow(cmdId, ATT_CMD.value(), ATT_CALLER.value(), ATT_DISPLAY.value());
        OperationSourceRow srcChild = new OperationSourceRow(srcId, HEX, HEX, 16, "/tmp", Elevation.NONE, "rev-1",
                ATT_CMD.value(), ATT_RESULT.value(), ATT_CALLER.value(), ATT_DISPLAY.value());
        OperationUploadRow upChild = new OperationUploadRow(upId, "e".repeat(48), "/tmp/up.bin", "up.bin", 12L, HEX,
                OverwriteMode.REPLACE, Elevation.NONE, null, null, UploadProtocol.UNSPECIFIED);
        OperationDownloadRow dlChild = new OperationDownloadRow(dlId, "/tmp/dl.bin", Elevation.NONE, null, null,
                ATT_CALLER.value(), ATT_DISPLAY.value());
        OperationResultRow resChild = mapper.resultRow(new OperationId(cmdId),
                new RecordedResult.Executed(ExecutionOutcome.exited(0, List.of("ok"))), ATT_RESULT);

        Mockito.when(m.commands.findAllById(List.of(cmdId))).thenReturn(List.of(cmdChild));
        Mockito.when(m.sources.findAllById(List.of(srcId))).thenReturn(List.of(srcChild));
        Mockito.when(m.uploads.findAllById(List.of(upId))).thenReturn(List.of(upChild));
        Mockito.when(m.downloads.findAllById(List.of(dlId))).thenReturn(List.of(dlChild));
        Mockito.when(m.decisions.findAllById(Mockito.anyIterable())).thenReturn(List.of());
        Mockito.when(m.results.findAllById(List.of(cmdId))).thenReturn(List.of(resChild));
        Mockito.when(m.reconciliations.findAllById(Mockito.anyIterable())).thenReturn(List.of());
        Mockito.when(m.attachments.findMetadata(Mockito.anyList())).thenReturn(Map.of());

        List<OperationStorage.LoadedOperation> batch = m.storage.fetchRawBatch(List.of(cmdRow, srcRow, upRow, dlRow));
        assertThat(batch).hasSize(4);
        assertThat(batch.get(0).command()).isEqualTo(cmdChild);
        assertThat(batch.get(0).result()).isEqualTo(resChild);
        assertThat(batch.get(1).source()).isEqualTo(srcChild);
        assertThat(batch.get(2).upload()).isEqualTo(upChild);
        assertThat(batch.get(3).download()).isEqualTo(dlChild);

        // Missing child row fails closed with INVALID_OPERATION_RECORD
        Mockito.when(m.commands.findAllById(List.of(cmdId))).thenReturn(List.of());
        assertThatThrownBy(() -> m.storage.fetchRawBatch(List.of(cmdRow)))
                .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(OperationErrorCode.INVALID_OPERATION_RECORD));

        // persistClaim rejects non-QUEUED state
        assertThatThrownBy(() -> m.storage.persistClaim(dlRow, T1, 1L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("cannot claim from state");

        // persistClaim rejects optimistic version conflict when bumpVersion updates 0 rows
        Mockito.when(m.operations.bumpVersion(srcId, 1L, 2L)).thenReturn(0);
        assertThatThrownBy(() -> m.storage.persistClaim(srcRow, T1, 1L))
                .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(OperationErrorCode.OPERATION_VERSION_CONFLICT));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4143")
    @Test
    @DisplayName("JdbcExecutionTimelineStore falls back to legacy operation_result timestamp columns when timeline table has no rows")
    void jdbcExecutionTimelineStoreReadsLegacyTimelineColumns() {
        OperationResultRowRepository results = Mockito.mock(OperationResultRowRepository.class);
        OperationExecutionTimelineRowRepository timelines = Mockito.mock(OperationExecutionTimelineRowRepository.class);
        JdbcExecutionTimelineStore store = new JdbcExecutionTimelineStore(
            results, timelines,
            Mockito.mock(org.springframework.jdbc.core.JdbcOperations.class),
            new io.github.jaeseongs95.opermand.store.UtcTimestamps()
        );

        OperationResultRow legacy = mapper.resultRow(OP_ID, new RecordedResult.Executed(ExecutionOutcome.exited(0, List.of("ok"))), ATT_RESULT)
                .withTimeline(T0, T1, T2);
        Mockito.when(timelines.findByOperationId(OP_ID_HEX)).thenReturn(List.of());
        Mockito.when(results.findById(OP_ID_HEX)).thenReturn(Optional.of(legacy));

        ExecutionTimeline timeline = store.timelineOf(OP_ID);
        assertThat(timeline.at(ExecutionPhase.CONNECTED)).contains(T0);
        assertThat(timeline.at(ExecutionPhase.REQUEST_SENT)).contains(T1);
        assertThat(timeline.at(ExecutionPhase.CLOSED)).contains(T2);
    }

    private static final class Mocks {
        final OperationRowRepository operations = Mockito.mock(OperationRowRepository.class);
        final OperationCommandRowRepository commands = Mockito.mock(OperationCommandRowRepository.class);
        final OperationSourceRowRepository sources = Mockito.mock(OperationSourceRowRepository.class);
        final OperationUploadRowRepository uploads = Mockito.mock(OperationUploadRowRepository.class);
        final OperationDownloadRowRepository downloads = Mockito.mock(OperationDownloadRowRepository.class);
        final OperationDecisionRowRepository decisions = Mockito.mock(OperationDecisionRowRepository.class);
        final OperationResultRowRepository results = Mockito.mock(OperationResultRowRepository.class);
        final OperationReconciliationRowRepository reconciliations = Mockito.mock(OperationReconciliationRowRepository.class);
        final OperationSlotRowRepository slots = Mockito.mock(OperationSlotRowRepository.class);
        final OperationFenceRowRepository fences = Mockito.mock(OperationFenceRowRepository.class);
        final JdbcAggregateOperations aggregates = Mockito.mock(JdbcAggregateOperations.class);
        final AttachmentStore attachments = Mockito.mock(AttachmentStore.class);
        final OperationAttachmentPreparer preparer = Mockito.mock(OperationAttachmentPreparer.class);
        final OperationStorage storage;

        Mocks(OperationMapper mapper) {
            this.storage = new OperationStorage(operations, commands, sources, uploads, downloads, decisions,
                    results, reconciliations, slots, fences, aggregates, mapper, attachments, preparer);
        }
    }
}
