package io.github.jaeseongs95.opermand.app.file;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.time.Duration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactRefusal;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactReservation;
import io.github.jaeseongs95.opermand.app.remote.DownloadResult;
import io.github.jaeseongs95.opermand.app.remote.FileDiagnostic;
import io.github.jaeseongs95.opermand.app.remote.TransferFailureCause;
import io.github.jaeseongs95.opermand.app.remote.UnconfirmedCause;
import io.github.jaeseongs95.opermand.app.remote.UploadResult;
import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionFailure;
import io.github.jaeseongs95.opermand.domain.error.ExecutionStage;
import io.github.jaeseongs95.opermand.domain.error.RemoteOutcome;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.error.TransferErrorCode;
import io.github.jaeseongs95.opermand.domain.operation.CompletionEvidence;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionOutcome;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.operation.Reconciliation;
import io.github.jaeseongs95.opermand.domain.operation.RemoteState;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/** The mapping of a transfer's answer to the outcome an operation settles from, without any I/O. */
@VeridgerKind("UNIT")
class TransferOutcomesTest {

    private static final Duration DEADLINE = Duration.ofSeconds(120);

    private final TransferOutcomes outcomes = new TransferOutcomes();

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4028")
    @Test
    @DisplayName("S3-AR-02 / S3-AR-03: the three reservation refusals are three codes with their own numbers, at stage OPERATION and NOT_STARTED, FAILED and never unknown")
    void eachReservationRefusalHasItsOwnCodeAndNumbers() {
        ExecutionOutcome budget = outcomes.reservationRefused(ArtifactRefusal.of(new ArtifactReservation.BudgetExceeded(1090, 9500, 10_000)));
        ExecutionOutcome disk = outcomes.reservationRefused(ArtifactRefusal.of(new ArtifactReservation.DiskSpaceInsufficient(1090, 1500, 1000)));
        ExecutionOutcome size = outcomes.reservationRefused(ArtifactRefusal.of(new ArtifactReservation.FileTooLarge(20_000, 10_000)));

        assertThat(budget.failure()).isEqualTo(new ExecutionFailure.Classified(ExecutionStage.OPERATION, ExecutionErrorCode.ARTIFACT_QUOTA, RemoteOutcome.NOT_STARTED));
        assertThat(budget.texts().getFirst()).contains("requestedBytes=1090", "liveBytes=9500", "budgetBytes=10000");
        assertThat(budget.texts().getFirst()).as("the quarantine is no part of the refusal").doesNotContain("holdingBytes");
        assertThat(disk.failure()).isEqualTo(new ExecutionFailure.Classified(ExecutionStage.OPERATION, ExecutionErrorCode.ARTIFACT_STORAGE_FULL, RemoteOutcome.NOT_STARTED));
        assertThat(disk.texts().getFirst()).contains("requestedBytes=1090", "usableBytes=1500", "marginBytes=1000");
        assertThat(size.failure()).isEqualTo(new ExecutionFailure.Classified(ExecutionStage.OPERATION, ExecutionErrorCode.OPERATION_FAILED, RemoteOutcome.NOT_STARTED));
        assertThat(size.texts().getFirst()).startsWith("FILE_TOO_LARGE").contains("limitBytes=10000");
        for (ExecutionOutcome outcome : new ExecutionOutcome[] {budget, disk, size}) {
            assertThat(outcome.verdict()).isEqualTo(OperationState.FAILED);
            assertThat(outcome.remoteState()).isEqualTo(RemoteState.NOT_DISPATCHED);
        }
        assertThat(ArtifactRefusal.of(new ArtifactReservation.BudgetExceeded(1, 0, 1)).code()).isEqualTo(ExecutionErrorCode.ARTIFACT_QUOTA);
        assertThat(ArtifactRefusal.of(new ArtifactReservation.FileTooLarge(2, 1)).code()).isEqualTo(ArtifactErrorCode.FILE_TOO_LARGE);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4029")
    @ParameterizedTest
    @EnumSource(TransferFailureCause.class)
    @DisplayName("S3-SF-09 / a download that did not get to its effect is NOT_DISPATCHED, needs no reconciliation and is FAILED (or CANCELLED when the owner asked), whatever the cause")
    void aFailedReadLeavesNothingToReconcile(TransferFailureCause cause) {
        ExecutionOutcome outcome = outcomes.download(new DownloadResult.Failed(cause), DEADLINE);

        assertThat(outcome.remoteState()).isEqualTo(RemoteState.NOT_DISPATCHED);
        assertThat(outcome.reconciliation()).isEqualTo(Reconciliation.NOT_REQUIRED);
        assertThat(outcome.verdict()).isEqualTo(cause == TransferFailureCause.CANCELLED ? OperationState.CANCELLED : OperationState.FAILED);
        assertThat(outcome.evidence()).isInstanceOf(CompletionEvidence.NoEvidence.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4030")
    @Test
    @DisplayName("S3-SF-08: a permission refusal of a read is a classified failure with its own code text and the SFTP status, not a lost transport")
    void aPermissionRefusalIsNotATransportFailure() {
        ExecutionOutcome denied = outcomes.download(new DownloadResult.Refused(TransferErrorCode.PERMISSION_DENIED, new FileDiagnostic.SftpStatus(3)), DEADLINE);
        ExecutionOutcome lost = outcomes.download(new DownloadResult.Failed(TransferFailureCause.TRANSPORT_LOST), DEADLINE);

        assertThat(denied.texts().getFirst()).startsWith("PERMISSION_DENIED").contains("sftpStatus=3");
        assertThat(lost.texts().getFirst()).startsWith("SSH_EXECUTION_FAILED");
        assertThat(denied.failure()).isNotEqualTo(lost.failure());
        assertThat(denied.verdict()).isEqualTo(OperationState.FAILED);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4031")
    @Test
    @DisplayName("a failure of the portal's own storage or code has its own sentence, while a failure to write the local file keeps the file-write sentence")
    void portalFailureAndLocalFileFailureKeepTheirOwnSentences() {
        ExecutionOutcome internal = outcomes.portalFailure(new IllegalStateException("database error"));
        ExecutionOutcome storeRefusal = outcomes.portalFailure(new RequestRefusedException(ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR));
        ExecutionOutcome fileWrite = outcomes.localFailure(new IOException("disk error"));

        assertThat(internal.texts().getFirst()).isEqualTo("LOCAL_IO_FAILED: The portal failed locally (its storage or an internal error); nothing on the target changed.");
        assertThat(storeRefusal.texts().getFirst())
            .isEqualTo("ARTIFACT_STORAGE_IO_ERROR: The portal failed locally (its storage or an internal error); nothing on the target changed.");
        assertThat(fileWrite.texts().getFirst()).isEqualTo("LOCAL_IO_FAILED: A local file of the portal could not be written; nothing on the target changed.");
        for (ExecutionOutcome outcome : new ExecutionOutcome[] {internal, storeRefusal, fileWrite}) {
            assertThat(outcome.verdict()).isEqualTo(OperationState.FAILED);
            assertThat(outcome.remoteState()).isEqualTo(RemoteState.NOT_DISPATCHED);
            assertThat(outcome.reconciliation()).isEqualTo(Reconciliation.NOT_REQUIRED);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4032")
    @Test
    @DisplayName("a fetched file is no outcome by itself (the use case stores and verifies it first), and a completion carries the evidence or it is not a completion")
    void aCompletionNeedsItsEvidence() {
        assertThatThrownBy(() -> outcomes.download(new DownloadResult.Fetched(0, new io.github.jaeseongs95.opermand.domain.id.Digest("a".repeat(64))), DEADLINE))
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(outcomes.downloaded().verdict()).isEqualTo(OperationState.COMPLETED);
        assertThat(outcomes.completed(new CompletionEvidence.NoEvidence(), "done").verdict()).as("an evidence that does not confirm gives UNKNOWN").isEqualTo(OperationState.UNKNOWN);
        assertThat(outcomes.completed(new CompletionEvidence.FileRead(false), "done").verdict()).isEqualTo(OperationState.UNKNOWN);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4033")
    @ParameterizedTest
    @EnumSource(TransferErrorCode.class)
    @DisplayName("every TransferErrorCode renders a descriptive prefixed refusal sentence")
    void everyTransferErrorCodeRendersDescriptiveSentence(TransferErrorCode code) {
        ExecutionOutcome outcome = outcomes.download(new DownloadResult.Refused(code, new FileDiagnostic.None()), DEADLINE);

        assertThat(outcome.verdict()).isEqualTo(OperationState.FAILED);
        assertThat(outcome.texts().getFirst()).startsWith(code.name() + ": ");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4034")
    @Test
    @DisplayName("CleanupUnconfirmed upload outcome settles as UNKNOWN requiring reconciliation and names the leftover temporary file")
    void cleanupUnconfirmedUploadSettlesAsUnknown() {
        io.github.jaeseongs95.opermand.domain.id.Digest digest = new io.github.jaeseongs95.opermand.domain.id.Digest("a".repeat(64));
        ExecutionOutcome outcome = outcomes.upload(
            new UploadResult.Unconfirmed(new UnconfirmedCause.CleanupUnconfirmed(".tmp-upload-1"), io.github.jaeseongs95.opermand.domain.operation.CleanupState.INCOMPLETE),
            digest, DEADLINE);

        assertThat(outcome.verdict()).isEqualTo(OperationState.UNKNOWN);
        assertThat(outcome.reconciliation()).isEqualTo(Reconciliation.REQUIRED);
        assertThat(outcome.texts().getFirst()).contains(".tmp-upload-1");
    }
}
