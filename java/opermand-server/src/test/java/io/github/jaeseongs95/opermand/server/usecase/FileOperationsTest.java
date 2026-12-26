package io.github.jaeseongs95.opermand.server.usecase;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.app.artifact.StagedActionKind;
import io.github.jaeseongs95.opermand.app.audit.AuditAction;
import io.github.jaeseongs95.opermand.app.file.OperationUploadAdmission;
import io.github.jaeseongs95.opermand.app.file.StagedBegin;
import io.github.jaeseongs95.opermand.app.file.StagedFileService;
import io.github.jaeseongs95.opermand.app.file.StagedPlacement;
import io.github.jaeseongs95.opermand.app.file.StagedPlacementRequest;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.app.maintenance.MaintenanceStore;
import io.github.jaeseongs95.opermand.app.operation.OperationIntake;
import io.github.jaeseongs95.opermand.app.operation.OperationsService;
import io.github.jaeseongs95.opermand.app.remote.ExecutionReport;
import io.github.jaeseongs95.opermand.app.remote.ExecutionTimeline;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.file.FileBinding;
import io.github.jaeseongs95.opermand.domain.file.FileName;
import io.github.jaeseongs95.opermand.domain.file.FileTargetBinding;
import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
import io.github.jaeseongs95.opermand.domain.id.ArtifactUuid;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.operation.ConflictKey;
import io.github.jaeseongs95.opermand.domain.operation.Deadline;
import io.github.jaeseongs95.opermand.domain.operation.DownloadInput;
import io.github.jaeseongs95.opermand.domain.operation.Elevation;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionOutcome;
import io.github.jaeseongs95.opermand.domain.operation.NewOperation;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OperationEvent;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.operation.OutcomeCertainty;
import io.github.jaeseongs95.opermand.domain.operation.OverwriteMode;
import io.github.jaeseongs95.opermand.domain.operation.Reconciliation;
import io.github.jaeseongs95.opermand.domain.operation.RecordedResult;
import io.github.jaeseongs95.opermand.domain.operation.RemoteState;
import io.github.jaeseongs95.opermand.domain.operation.Settlement;
import io.github.jaeseongs95.opermand.domain.operation.UploadInput;
import io.github.jaeseongs95.opermand.domain.operation.UploadProtocol;
import io.github.jaeseongs95.opermand.domain.path.PathSyntax;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * The file operations through the whole use case path with the real journal, artifact registry and payload stores: a copy of a staged file is admitted by
 * {@link OperationUploadAdmission} (the request entrance and the intake every request goes through), approved, dispatched to the upload runner, and settled from what
 * the SFTP boundary answers (stage 3 design 8.5: S3-SF-04 to S3-SF-06, S3-SF-09). Only the SFTP and the SSH boundaries are plain test classes.
 */
@VeridgerKind("INT")
@UseCaseTest
class FileOperationsTest {

    private final StagedFileService staged;
    private final OperationUploadAdmission admission;
    private final OperationIntake intake;
    private final OperationsService operations;
    private final OperationJournal journal;
    private final MaintenanceStore maintenance;
    private final ScriptedExecutor executor;
    private final ScriptedTransfer transfer;
    private final RecordingAudit audit;
    private final FixedTargets targets;
    private final UseCaseKit kit;
    private final Digester digester;

    FileOperationsTest(StagedFileService staged, OperationUploadAdmission admission, OperationIntake intake, OperationsService operations, OperationJournal journal,
                       MaintenanceStore maintenance, ScriptedExecutor executor, ScriptedTransfer transfer, RecordingAudit audit, FixedTargets targets, UseCaseKit kit,
                       Digester digester) {
        this.staged = staged;
        this.admission = admission;
        this.intake = intake;
        this.operations = operations;
        this.journal = journal;
        this.maintenance = maintenance;
        this.executor = executor;
        this.transfer = transfer;
        this.audit = audit;
        this.targets = targets;
        this.kit = kit;
        this.digester = digester;
    }

    @BeforeEach
    void start() {
        executor.reset();
        transfer.reset();
        audit.failNothing();
        targets.reset();
    }

    /** Stages a file and copies it to a path on the test target; the operation waits for the owner, as every operation does. */
    private OperationId place(byte[] content, String remotePath) {
        OwnerId owner = new OwnerId("owner");
        StagedBegin begun = staged.begin(owner, kit.newKey().value(), new FileName("staged.bin"), content.length);
        ArtifactUuid uuid = ((StagedBegin.Begun) begun).uuid();
        staged.append(owner, uuid, 0, content, digester.digest(content));
        staged.complete(owner, uuid);
        StagedPlacement placed = staged.place(new StagedPlacementRequest(owner, uuid, StagedActionKind.COPY, kit.newKey().value(), targets.current(),
            targets.current().revision(), PathSyntax.POSIX.path(remotePath), OverwriteMode.REPLACE, Elevation.NONE));
        return ((StagedPlacement.Placed) placed).operation();
    }

    private static RecordedResult resultOf(Operation operation) {
        return ((Settlement.Settled) operation.settlement()).result();
    }

    private Operation approvedAndDone(OperationId id) throws Exception {
        intake.approve(id);
        return kit.awaitTerminal(id);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1069")
    @Test
    @DisplayName("S3-SF-01 S3-UC-01 a copy of a staged file is admitted as a pending upload, approved, dispatched, published once with the staged bytes, and completed; the audit lines are written")
    void anUploadIsAdmittedDispatchedPublishedAndCompleted() throws Exception {
        byte[] content = "the content of the file".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        OperationId id = place(content, "/srv/app/file.txt");
        assertThat(kit.find(id).state()).isEqualTo(OperationState.PENDING);
        assertThat(transfer.uploadsSent()).isZero();

        Operation done = approvedAndDone(id);

        assertThat(done.state()).isEqualTo(OperationState.COMPLETED);
        assertThat(resultOf(done)).isInstanceOf(RecordedResult.Executed.class);
        assertThat(transfer.uploadsSent()).isEqualTo(1);
        assertThat(transfer.uploaded()).hasSize(1);
        assertThat(transfer.uploaded().getFirst()).isEqualTo(content);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(audit.actionsOf(id))
            .containsExactly(AuditAction.SUBMITTED, AuditAction.EXECUTION_QUEUED, AuditAction.APPROVED, AuditAction.COMPLETED));
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1070")
    @Test
    @DisplayName("S3-SF-01 the same copy request is the same operation: placing it again answers the operation that exists and admits nothing twice")
    void theSameCopyIsOneOperation() {
        OwnerId owner = new OwnerId("owner");
        byte[] content = "same copy".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        StagedBegin begun = staged.begin(owner, kit.newKey().value(), new FileName("staged.bin"), content.length);
        ArtifactUuid uuid = ((StagedBegin.Begun) begun).uuid();
        staged.append(owner, uuid, 0, content, digester.digest(content));
        staged.complete(owner, uuid);
        StagedPlacementRequest request = new StagedPlacementRequest(owner, uuid, StagedActionKind.COPY, kit.newKey().value(), targets.current(), targets.current().revision(),
            PathSyntax.POSIX.path("/srv/app/again.txt"), OverwriteMode.REPLACE, Elevation.NONE);

        StagedPlacement first = staged.place(request);
        StagedPlacement second = staged.place(request);

        assertThat(((StagedPlacement.Placed) second).operation()).isEqualTo(((StagedPlacement.Placed) first).operation());
        assertThat(audit.actionsOf(((StagedPlacement.Placed) first).operation())).containsExactly(AuditAction.SUBMITTED);
        intake.deny(((StagedPlacement.Placed) first).operation());
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1071")
    @Test
    @DisplayName("S3-SF-04 S3-SF-05 a failure after the replacement is never a completion: rolled back is FAILED, an original that cannot be confirmed back or a content that is not the approved one is UNKNOWN to reconcile, and no COMPLETED is ever written")
    void aFailureAfterTheReplacementIsNeverCompleted() throws Exception {
        transfer.onUpload(transfer.rollsBack());
        Operation rolledBack = approvedAndDone(place("rolled back".getBytes(java.nio.charset.StandardCharsets.UTF_8), "/srv/app/rolled.txt"));
        assertThat(rolledBack.state()).isEqualTo(OperationState.FAILED);
        assertNoCompletion(rolledBack.id());

        transfer.onUpload(transfer.losesTheOriginal());
        Operation lost = approvedAndDone(place("lost original".getBytes(java.nio.charset.StandardCharsets.UTF_8), "/srv/app/lost.txt"));
        assertThat(lost.state()).isEqualTo(OperationState.UNKNOWN);
        assertThat(((Settlement.Settled) lost.settlement()).reconciliation()).isEqualTo(Reconciliation.REQUIRED);
        assertNoCompletion(lost.id());

        transfer.onUpload(transfer.publishesAnotherDigest());
        Operation other = approvedAndDone(place("another digest".getBytes(java.nio.charset.StandardCharsets.UTF_8), "/srv/app/other.txt"));
        assertThat(other.state()).isEqualTo(OperationState.UNKNOWN);
        assertNoCompletion(other.id());

        assertThat(transfer.uploadsSent()).as("each upload was sent once, none again").isEqualTo(3);
    }

    private void assertNoCompletion(OperationId id) {
        assertThat(journal.events(id).stream().map(OperationEvent::state).toList()).doesNotContain(OperationState.COMPLETED);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1072")
    @Test
    @DisplayName("S3-SF-06 a small file (850 bytes) is read, stored and verified: the download completes")
    void aSmallDownloadCompletes() throws Exception {
        byte[] content = new byte[850];
        for (int i = 0; i < content.length; i++) {
            content[i] = (byte) (i % 251);
        }
        transfer.onDownload(transfer.fetches(content));

        Operation done = approvedAndDone(submitDownload("/var/log/small.log"));

        assertThat(done.state()).isEqualTo(OperationState.COMPLETED);
        assertThat(transfer.downloadsSent()).isEqualTo(1);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1073")
    @Test
    @DisplayName("S3-SF-09 a connection lost while a file is read is FAILED with nothing to reconcile, not UNKNOWN: a download changes nothing on the target; it is not sent again")
    void aDownloadThatLosesItsConnectionIsFailedNotUnknown() throws Exception {
        transfer.onDownload(transfer.disconnects());

        Operation done = approvedAndDone(submitDownload("/var/log/lost.log"));

        assertThat(done.state()).isEqualTo(OperationState.FAILED);
        Settlement.Settled settled = (Settlement.Settled) done.settlement();
        assertThat(settled.reconciliation()).isEqualTo(Reconciliation.NOT_REQUIRED);
        assertThat(settled.certainty()).isEqualTo(OutcomeCertainty.NOT_DISPATCHED);
        RecordedResult.Executed executed = (RecordedResult.Executed) settled.result();
        assertThat(executed.outcome().remoteState()).isEqualTo(RemoteState.NOT_DISPATCHED);
        assertThat(transfer.downloadsSent()).isEqualTo(1);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1074")
    @Test
    @DisplayName("a download whose adapter throws a runtime exception after the guard settles as FAILED and NOT_DISPATCHED, with nothing to reconcile and never UNKNOWN")
    void aDownloadWhoseAdapterThrowsARuntimeExceptionSettlesAsFailed() throws Exception {
        transfer.onDownload((request, sink) -> {
            throw new IllegalStateException("injected: an unexpected error inside the adapter");
        });

        Operation done = approvedAndDone(submitDownload("/var/log/adapter-error.log"));

        assertThat(done.state()).isEqualTo(OperationState.FAILED);
        Settlement.Settled settled = (Settlement.Settled) done.settlement();
        assertThat(settled.reconciliation()).isEqualTo(Reconciliation.NOT_REQUIRED);
        assertThat(settled.certainty()).isEqualTo(OutcomeCertainty.NOT_DISPATCHED);
        RecordedResult.Executed executed = (RecordedResult.Executed) settled.result();
        assertThat(executed.outcome().remoteState()).isEqualTo(RemoteState.NOT_DISPATCHED);
        assertThat(executed.outcome().texts().getFirst())
            .isEqualTo("LOCAL_IO_FAILED: The portal failed locally (its storage or an internal error); nothing on the target changed.");
        assertThat(journal.events(done.id()).stream().map(OperationEvent::state).toList())
            .contains(OperationState.RUNNING)
            .doesNotContain(OperationState.UNKNOWN, OperationState.COMPLETED);
        assertThat(transfer.downloadsSent()).isEqualTo(1);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1075")
    @Test
    @DisplayName("a runtime exception thrown inside the dispatch guard (START_AUDIT) settles the download as FAILED directly from STARTING without entering RUNNING")
    void aDownloadWhoseDispatchGuardThrowsARuntimeExceptionSettlesFromStarting() throws Exception {
        audit.whenWritten(event -> {
            if (event.action() == AuditAction.APPROVED) {
                throw new IllegalStateException("injected: the start audit threw a runtime exception");
            }
        });

        Operation done = approvedAndDone(submitDownload("/var/log/guard-error.log"));

        assertThat(done.state()).isEqualTo(OperationState.FAILED);
        Settlement.Settled settled = (Settlement.Settled) done.settlement();
        assertThat(settled.reconciliation()).isEqualTo(Reconciliation.NOT_REQUIRED);
        assertThat(settled.certainty()).isEqualTo(OutcomeCertainty.NOT_DISPATCHED);
        assertThat(journal.events(done.id()).stream().map(OperationEvent::state).toList())
            .contains(OperationState.STARTING)
            .doesNotContain(OperationState.RUNNING, OperationState.UNKNOWN, OperationState.COMPLETED);
        assertThat(transfer.downloadsSent()).isZero();
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1076")
    @Test
    @DisplayName("S3-SS-03 the admission is the intake of every request: in a maintenance window it is MAINTENANCE_ACTIVE and writes nothing, after the window the same upload is accepted once, and only an upload is admitted")
    void theAdmissionIsTheIntakeOfEveryRequest() {
        UploadInput input = new UploadInput(new ArtifactId("b".repeat(48)), PathSyntax.POSIX.path("/srv/app/window.txt"), new FileName("window.txt"), 10, new Digest("d".repeat(64)),
            OverwriteMode.REPLACE, Elevation.NONE, new FileBinding.Bound(new FileTargetBinding(FixedTargets.ID, targets.current().revision())), UploadProtocol.UNSPECIFIED);
        NewOperation upload = NewOperation.of(digester, kit.newKey(), new OwnerId("owner"), FixedTargets.ID, targets.current().revision(), FixedTargets.WRITE_PROFILE, input,
            new ConflictKey.None(), new Deadline.None());
        OperationId reserved = new OperationId(UUID.randomUUID().toString().replace("-", "") + "0".repeat(16));
        maintenance.reserve(java.time.Instant.EPOCH);
        try {
            assertThatThrownBy(() -> admission.admit(upload, reserved)).isInstanceOfSatisfying(RequestRefusedException.class,
                e -> assertThat(e.code()).isEqualTo(RequestErrorCode.MAINTENANCE_ACTIVE));
            assertThat(journal.findByRequestKey(upload.requestKey())).isEmpty();
        } finally {
            maintenance.release();
        }

        OperationId id = admission.admit(upload, reserved);

        assertThat(id).as("the operation has the id that the caller made").isEqualTo(reserved);
        assertThat(admission.admit(upload, new OperationId(UUID.randomUUID().toString().replace("-", "") + "1".repeat(16)))).as("the same key and contract is the same operation")
            .isEqualTo(id);
        assertThat(kit.find(id).state()).isEqualTo(OperationState.PENDING);
        assertThat(audit.actionsOf(id)).containsExactly(AuditAction.SUBMITTED);
        assertThatThrownBy(() -> admission.admit(kit.command("touch not-an-upload"), reserved)).isInstanceOf(IllegalArgumentException.class);
        assertThat(transfer.uploadsSent()).isZero();
        intake.deny(id);
    }

    private OperationId submitDownload(String remotePath) {
        DownloadInput input = new DownloadInput(PathSyntax.POSIX.path(remotePath), Elevation.NONE,
            new FileBinding.Bound(new FileTargetBinding(FixedTargets.ID, targets.current().revision())), new Utf8Text("caller"), new Utf8Text("display"));
        NewOperation spec = NewOperation.of(digester, kit.newKey(), new OwnerId("owner"), FixedTargets.ID, targets.current().revision(), FixedTargets.READ_PROFILE, input,
            new ConflictKey.None(), new Deadline.None());
        return intake.submit(spec).id();
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1077")
    @Test
    @DisplayName("a Windows download runs the link probe and then the SFTP read under one start check: completed once, one RUNNING event, one start audit")
    void aWindowsDownloadPassesBothGuardCallsAndCompletes() {
        byte[] content = "windows-download-bytes".getBytes(StandardCharsets.UTF_8);
        transfer.onDownload(transfer.fetches(content));
        DownloadInput input = new DownloadInput(PathSyntax.WINDOWS.path("C:\\srv\\app\\report.log"), Elevation.NONE,
            new FileBinding.Bound(new FileTargetBinding(FixedTargets.WINDOWS_ID, targets.windows().revision())), new Utf8Text("caller"), new Utf8Text("display"));
        NewOperation spec = NewOperation.of(digester, kit.newKey(), new OwnerId("owner"), FixedTargets.WINDOWS_ID, targets.windows().revision(),
            FixedTargets.WINDOWS_READ_PROFILE, input, new ConflictKey.None(), new Deadline.None());
        OperationId id = intake.submit(spec).id();

        intake.approve(id);
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(kit.find(id).state().isTerminal())
            .as("Windows download should reach terminal state instead of staying %s", kit.find(id).state()).isTrue());
        Operation done = kit.find(id);

        assertThat(done.state()).isEqualTo(OperationState.COMPLETED);
        assertThat(executor.sentLines()).containsExactly(ScriptedTransfer.WINDOWS_REPARSE_PROBE);
        assertThat(transfer.downloadsSent()).isEqualTo(1);
        assertThat(journal.events(id).stream().filter(event -> event.state() == OperationState.RUNNING).count()).isEqualTo(1);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(audit.actionsOf(id))
            .containsExactly(AuditAction.SUBMITTED, AuditAction.EXECUTION_QUEUED, AuditAction.APPROVED, AuditAction.COMPLETED));
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1078")
    @Test
    @DisplayName("an elevated Windows upload runs the link probe, the administrator probe and the SFTP write under one start check: completed once, one RUNNING event, one start audit")
    void anElevatedWindowsUploadPassesAllThreeGuardCallsAndCompletes() {
        byte[] content = "windows-elevated-upload".getBytes(StandardCharsets.UTF_8);
        OperationId id = placeElevatedWindows(content, "C:\\srv\\app\\elevated.bin");

        intake.approve(id);
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(kit.find(id).state().isTerminal())
            .as("Elevated Windows upload should reach terminal state instead of staying %s", kit.find(id).state()).isTrue());
        Operation done = kit.find(id);

        assertThat(done.state()).isEqualTo(OperationState.COMPLETED);
        assertThat(executor.sentLines()).containsExactly(ScriptedTransfer.WINDOWS_REPARSE_PROBE, TestPlatform.WINDOWS_ADMIN_PROBE);
        assertThat(transfer.uploadsSent()).isEqualTo(1);
        assertThat(transfer.uploaded()).containsExactly(content);
        assertThat(journal.events(id).stream().filter(event -> event.state() == OperationState.RUNNING).count()).isEqualTo(1);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(audit.actionsOf(id))
            .containsExactly(AuditAction.SUBMITTED, AuditAction.EXECUTION_QUEUED, AuditAction.APPROVED, AuditAction.COMPLETED));
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1079")
    @Test
    @DisplayName("a cancel after the first step entered RUNNING moves the operation to TERMINATING and the second step's guard passes so the adapter settles from the cancel token")
    void aCancelBetweenTwoStepsDoesNotThrowRequestStateAtTheSecondGuard() throws Exception {
        CountDownLatch probeStarted = new CountDownLatch(1);
        CountDownLatch cancelDone = new CountDownLatch(1);
        AtomicReference<Throwable> secondGuardFailure = new AtomicReference<>();
        executor.when(ScriptedTransfer.WINDOWS_REPARSE_PROBE, (request, sink, control) -> {
            control.guard().beforeDispatch();
            probeStarted.countDown();
            try {
                if (!cancelDone.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("The test did not cancel the operation in time");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            return new ExecutionReport(ExecutionOutcome.exited(0, List.of()), ExecutionTimeline.empty());
        });
        executor.when(TestPlatform.WINDOWS_ADMIN_PROBE, (request, sink, control) -> {
            try {
                control.guard().beforeDispatch();
            } catch (Throwable t) {
                secondGuardFailure.set(t);
                throw t;
            }
            return new ExecutionReport(ExecutionOutcome.exited(0, List.of()), ExecutionTimeline.empty());
        });

        OperationId id = placeElevatedWindows("cancelled-after-probe".getBytes(StandardCharsets.UTF_8), "C:\\srv\\app\\cancelled.bin");
        intake.approve(id);
        assertThat(probeStarted.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(kit.find(id).state()).isEqualTo(OperationState.RUNNING);

        Operation cancelling = operations.cancel(id);
        assertThat(cancelling.state()).isEqualTo(OperationState.TERMINATING);
        cancelDone.countDown();

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(kit.find(id).state().isTerminal()).isTrue());
        Operation done = kit.find(id);
        assertThat(secondGuardFailure.get()).as("the second step's guard must not throw REQUEST_STATE after RUNNING").isNull();
        assertThat(done.state()).isEqualTo(OperationState.CANCELLED);
        assertThat(transfer.uploadsSent()).isZero();
        assertThat(journal.events(id).stream().map(OperationEvent::state).toList())
            .containsSubsequence(OperationState.STARTING, OperationState.RUNNING, OperationState.TERMINATING, OperationState.CANCELLED);
    }

    private OperationId placeElevatedWindows(byte[] content, String remotePath) {
        OwnerId owner = new OwnerId("owner");
        StagedBegin begun = staged.begin(owner, kit.newKey().value(), new FileName("staged-win.bin"), content.length);
        ArtifactUuid uuid = ((StagedBegin.Begun) begun).uuid();
        staged.append(owner, uuid, 0, content, digester.digest(content));
        staged.complete(owner, uuid);
        StagedPlacement placed = staged.place(new StagedPlacementRequest(owner, uuid, StagedActionKind.COPY, kit.newKey().value(), targets.windows(),
            targets.windows().revision(), PathSyntax.WINDOWS.path(remotePath), OverwriteMode.REPLACE, Elevation.SUDO));
        return ((StagedPlacement.Placed) placed).operation();
    }
}
