package io.github.jaeseongs95.opermand.server.assembly;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactDestination;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactDirection;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactOrigin;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactPayloadStore;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRecord;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRegistry;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactReservation;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRetention;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactSpec;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactState;
import io.github.jaeseongs95.opermand.app.artifact.BindingKind;
import io.github.jaeseongs95.opermand.app.artifact.ChunkDigest;
import io.github.jaeseongs95.opermand.app.artifact.ContentDigest;
import io.github.jaeseongs95.opermand.app.file.DownloadExecution;
import io.github.jaeseongs95.opermand.app.file.DownloadJob;
import io.github.jaeseongs95.opermand.app.file.DownloadService;
import io.github.jaeseongs95.opermand.app.file.FilePermission;
import io.github.jaeseongs95.opermand.app.file.UploadJob;
import io.github.jaeseongs95.opermand.app.file.UploadService;
import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.app.remote.ExecutionControl;
import io.github.jaeseongs95.opermand.app.remote.FileAccess;
import io.github.jaeseongs95.opermand.app.remote.FileDiagnostic;
import io.github.jaeseongs95.opermand.app.remote.FileMode;
import io.github.jaeseongs95.opermand.app.remote.PermissionResult;
import io.github.jaeseongs95.opermand.app.remote.RestoreEvidence;
import io.github.jaeseongs95.opermand.app.remote.TransferFailureCause;
import io.github.jaeseongs95.opermand.app.remote.UnconfirmedCause;
import io.github.jaeseongs95.opermand.app.remote.UploadResult;
import io.github.jaeseongs95.opermand.app.storage.DiskCheck;
import io.github.jaeseongs95.opermand.domain.error.DispatchFailure;
import io.github.jaeseongs95.opermand.domain.error.DispatchReason;
import io.github.jaeseongs95.opermand.domain.error.DispatchRefusedException;
import io.github.jaeseongs95.opermand.domain.error.DispatchStage;
import io.github.jaeseongs95.opermand.domain.error.ExecutionErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionFailure;
import io.github.jaeseongs95.opermand.domain.error.ExecutionStage;
import io.github.jaeseongs95.opermand.domain.error.RemoteOutcome;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.error.TransferErrorCode;
import io.github.jaeseongs95.opermand.domain.file.FileBinding;
import io.github.jaeseongs95.opermand.domain.file.FileName;
import io.github.jaeseongs95.opermand.domain.file.FileTargetBinding;
import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.operation.CleanupState;
import io.github.jaeseongs95.opermand.domain.operation.CompletionEvidence;
import io.github.jaeseongs95.opermand.domain.operation.DownloadInput;
import io.github.jaeseongs95.opermand.domain.operation.Elevation;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionOutcome;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.operation.OverwriteMode;
import io.github.jaeseongs95.opermand.domain.operation.Reconciliation;
import io.github.jaeseongs95.opermand.domain.operation.RemoteState;
import io.github.jaeseongs95.opermand.domain.operation.UploadInput;
import io.github.jaeseongs95.opermand.domain.operation.UploadProtocol;
import io.github.jaeseongs95.opermand.domain.path.PosixRemotePath;
import io.github.jaeseongs95.opermand.domain.path.WindowsRemotePath;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * The upload and the download use cases on the real artifact store (H2 and real files) with the SSH boundary faked: cases of (no completed operation without
 * the evidence) and (a read-only download never leaves the target in doubt) (the reservation refusal and its numbers), and design 4.6 (permission
 * bits are never set on a target that cannot set them, and never ignored silently).
 */
@VeridgerKind("INT")
@AssemblyTest
class TransferServicesTest {

    private static final Sha256Digester DIGEST = new Sha256Digester();
    private static final ExecutionControl CONTROL = new ExecutionControl(new CancelSource(), () -> { });

    private final UploadService uploads;
    private final DownloadService downloads;
    private final ArtifactRegistry registry;
    private final ArtifactPayloadStore payloads;
    private final FakeRemote remote;
    private final FakeTargets targets;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    TransferServicesTest(UploadService uploads, DownloadService downloads, ArtifactRegistry registry, ArtifactPayloadStore payloads, FakeRemote remote, FakeTargets targets,
                         JdbcTemplate jdbc, Clock clock) {
        this.uploads = uploads;
        this.downloads = downloads;
        this.registry = registry;
        this.payloads = payloads;
        this.remote = remote;
        this.targets = targets;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @BeforeEach
    void clean() {
        remote.reset();
        targets.reset();
        jdbc.update("DELETE FROM staged_action");
        jdbc.update("DELETE FROM artifact_chunk");
        jdbc.update("DELETE FROM artifact");
        jdbc.update("UPDATE storage_budget SET charged_bytes = 0, item_count = 0 WHERE scope = 'ARTIFACT'");
    }

    // ---- upload ----

    @VeridgerCase("SSH_PORTAL-TC-INT-1160")
    @Test
    @DisplayName("S3-SF-01 / G4: a published upload completes only with the FilePublished evidence of the approved digest; the target got exactly the stored bytes, once")
    void aPublishedUploadCompletesWithItsEvidence() {
        byte[] bytes = bytes(1500, 7);
        UploadJob job = uploadJob(readyUpload(bytes), bytes, new FilePermission.PlatformDefault(), Elevation.NONE, targets.linux());

        ExecutionOutcome outcome = uploads.upload(job, CONTROL);

        assertThat(outcome.verdict()).isEqualTo(OperationState.COMPLETED);
        assertThat(outcome.evidence()).isInstanceOfSatisfying(CompletionEvidence.FilePublished.class, evidence -> assertThat(evidence.sha256()).isEqualTo(DIGEST.digest(bytes)));
        assertThat(remote.uploads).hasSize(1);
        assertThat(remote.uploaded).isEqualTo(bytes);
        assertThat(remote.uploads.getFirst().target().access()).isEqualTo(AccessMode.READ_WRITE);
        assertThat(remote.uploads.getFirst().target().profile()).isEqualTo(FakeTargets.LINUX_WRITE);
        assertThat(remote.permissions).as("a request without a mode sets none").isEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1161")
    @Test
    @DisplayName("the answers of an upload that is not a confirmed publication are never a completion: the digest that does not match the approved one, a failure after the replacement, a refusal, a result that is not known")
    void onlyAConfirmedPublicationCompletes() {
        byte[] bytes = bytes(600, 3);
        Digest other = DIGEST.digest(bytes(5, 9));
        Map<String, Case> cases = new LinkedHashMap<>();
        cases.put("published with another digest", new Case(new UploadResult.Published(other, clock.instant(), io.github.jaeseongs95.opermand.app.remote.ReplaceMethod.POSIX_RENAME),
            OperationState.UNKNOWN));
        cases.put("rolled back, original confirmed", new Case(new UploadResult.RolledBack(TransferErrorCode.PERMISSION_DENIED, new FileDiagnostic.SftpStatus(3),
            new RestoreEvidence(clock.instant())), OperationState.FAILED));
        cases.put("refused, temporary file removed", new Case(new UploadResult.Refused(TransferErrorCode.PERMISSION_DENIED, new FileDiagnostic.SftpStatus(3),
            CleanupState.COMPLETE), OperationState.FAILED));
        cases.put("refused, temporary file may remain", new Case(new UploadResult.Refused(TransferErrorCode.STAGING_UNAVAILABLE, new FileDiagnostic.NoSpace(),
            CleanupState.INCOMPLETE), OperationState.UNKNOWN));
        cases.put("transport lost after the first write", new Case(new UploadResult.Unconfirmed(new UnconfirmedCause.TransportLost(), CleanupState.INCOMPLETE),
            OperationState.UNKNOWN));
        cases.put("replacement confirmed, durability not", new Case(new UploadResult.Unconfirmed(new UnconfirmedCause.DurabilityUnconfirmed(), CleanupState.COMPLETE),
            OperationState.UNKNOWN));
        cases.put("restore not confirmed", new Case(new UploadResult.Unconfirmed(new UnconfirmedCause.RestoreUnconfirmed(".opermand-bak-1"), CleanupState.INCOMPLETE),
            OperationState.UNKNOWN));
        cases.put("not dispatched, connection failed", new Case(new UploadResult.NotDispatched(TransferFailureCause.CONNECT_FAILED), OperationState.FAILED));

        for (Map.Entry<String, Case> entry : cases.entrySet()) {
            remote.reset();
            remote.uploadAnswer = entry.getValue().answer();
            ExecutionOutcome outcome = uploads.upload(uploadJob(readyUpload(bytes), bytes, new FilePermission.PlatformDefault(), Elevation.NONE, targets.linux()), CONTROL);

            assertThat(outcome.verdict()).as(entry.getKey()).isEqualTo(entry.getValue().state());
            assertThat(outcome.evidence()).as(entry.getKey() + ": no evidence").isInstanceOf(CompletionEvidence.NoEvidence.class);
            assertThat(outcome.reconciliation() == Reconciliation.REQUIRED).as(entry.getKey() + ": reconcile only when unknown")
                .isEqualTo(entry.getValue().state() == OperationState.UNKNOWN);
            assertThat(remote.uploads).as(entry.getKey() + ": sent once").hasSize(1);
            jdbc.update("DELETE FROM artifact_chunk");
            jdbc.update("DELETE FROM artifact");
            jdbc.update("UPDATE storage_budget SET charged_bytes = 0, item_count = 0 WHERE scope = 'ARTIFACT'");
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1162")
    @Test
    @DisplayName("S3-SF-11 / design 4.6: an explicit permission mode on a target that cannot set it is refused with TARGET_CAPABILITY_UNSUPPORTED before anything is sent; the default publication skips the step")
    void permissionBitsAreRefusedOnWindowsAndSkippedByDefault() {
        byte[] bytes = bytes(100, 1);
        UploadJob explicit = windowsJob(bytes, new FilePermission.Explicit(new FileMode(0x1A0)), Elevation.NONE);

        assertThatThrownBy(() -> uploads.upload(explicit, CONTROL)).isInstanceOfSatisfying(RequestRefusedException.class,
            e -> assertThat(e.code()).isEqualTo(RequestErrorCode.TARGET_CAPABILITY_UNSUPPORTED));
        assertThat(remote.uploads).as("nothing was sent").isEmpty();
        assertThat(remote.permissions).isEmpty();

        ExecutionOutcome outcome = uploads.upload(windowsJob(bytes, new FilePermission.PlatformDefault(), Elevation.NONE), CONTROL);

        assertThat(outcome.verdict()).isEqualTo(OperationState.COMPLETED);
        assertThat(remote.permissions).as("the default publication of a Windows target sets no bits").isEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1163")
    @Test
    @DisplayName("S3-SF-12: an explicit mode on a Linux target is applied after the publication; Unsupported/Refused/NotDispatched settle as FAILED while only Unconfirmed settles as UNKNOWN")
    void anExplicitModeIsAppliedAfterThePublication() {
        byte[] bytes = bytes(100, 2);

        ExecutionOutcome applied = uploads.upload(uploadJob(readyUpload(bytes), bytes, new FilePermission.Explicit(new FileMode(0x1A0)), Elevation.NONE, targets.linux()), CONTROL);
        assertThat(applied.verdict()).isEqualTo(OperationState.COMPLETED);
        assertThat(remote.permissions).hasSize(1);
        assertThat(remote.permissions.getFirst().mode()).isEqualTo(new FileMode(0x1A0));

        for (PermissionResult deterministicFailure : new PermissionResult[] {
            new PermissionResult.Refused(TransferErrorCode.PERMISSION_DENIED, new FileDiagnostic.SftpStatus(3)),
            new PermissionResult.Unsupported(io.github.jaeseongs95.opermand.app.remote.UnsupportedReason.WINDOWS_SFTP_CHMOD),
            new PermissionResult.NotDispatched(TransferFailureCause.CANCELLED)
        }) {
            jdbc.update("DELETE FROM artifact_chunk");
            jdbc.update("DELETE FROM artifact");
            jdbc.update("UPDATE storage_budget SET charged_bytes = 0, item_count = 0 WHERE scope = 'ARTIFACT'");
            remote.permissionAnswer = deterministicFailure;
            ExecutionOutcome outcome = uploads.upload(uploadJob(readyUpload(bytes), bytes, new FilePermission.Explicit(new FileMode(0x1A0)), Elevation.NONE, targets.linux()),
                CONTROL);
            assertThat(outcome.verdict()).as("deterministic permission failure (%s) settles as FAILED, not UNKNOWN", deterministicFailure).isEqualTo(OperationState.FAILED);
        }

        jdbc.update("DELETE FROM artifact_chunk");
        jdbc.update("DELETE FROM artifact");
        jdbc.update("UPDATE storage_budget SET charged_bytes = 0, item_count = 0 WHERE scope = 'ARTIFACT'");
        remote.permissionAnswer = new PermissionResult.Unconfirmed(new UnconfirmedCause.TransportLost());
        ExecutionOutcome unconfirmed = uploads.upload(uploadJob(readyUpload(bytes), bytes, new FilePermission.Explicit(new FileMode(0x1A0)), Elevation.NONE, targets.linux()),
            CONTROL);
        assertThat(unconfirmed.verdict()).as("only Unconfirmed settles as UNKNOWN").isEqualTo(OperationState.UNKNOWN);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1164")
    @Test
    @DisplayName("G4 / an artifact that is no longer what was approved is refused as a file guard with the reason authority before any byte is sent: another digest, a file that is not ready, and a missing one")
    void anArtifactThatChangedIsRefusedBeforeDispatch() {
        byte[] bytes = bytes(100, 4);
        ArtifactId id = readyUpload(bytes);
        UploadJob changed = uploadJob(id, bytes(100, 5), new FilePermission.PlatformDefault(), Elevation.NONE, targets.linux());
        UploadJob missing = uploadJob(new ArtifactId("1".repeat(48)), bytes, new FilePermission.PlatformDefault(), Elevation.NONE, targets.linux());
        ArtifactId staging = reserveUpload(bytes);
        UploadJob notReady = uploadJob(staging, bytes, new FilePermission.PlatformDefault(), Elevation.NONE, targets.linux());

        for (UploadJob job : new UploadJob[] {changed, missing, notReady}) {
            assertThatThrownBy(() -> uploads.upload(job, CONTROL)).isInstanceOfSatisfying(DispatchRefusedException.class,
                e -> assertThat(e.failure()).as("the approval no longer covers the artifact: authority, not unknown")
                    .isEqualTo(DispatchFailure.refused(DispatchReason.AUTHORITY, DispatchStage.FILE_GUARD)));
        }
        assertThat(remote.uploads).isEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1165")
    @Test
    @DisplayName("G4: an elevated upload needs an elevation plan: a Linux target gets an elevated access, a Windows target is refused with TARGET_CAPABILITY_UNSUPPORTED")
    void elevationNeedsAPlan() {
        byte[] bytes = bytes(100, 6);

        uploads.upload(uploadJob(ready(uploadSpec(bytes, Elevation.SUDO), bytes), bytes, new FilePermission.PlatformDefault(), Elevation.SUDO, targets.linux()), CONTROL);
        assertThat(remote.uploads.getFirst().access()).isInstanceOf(FileAccess.Elevated.class);

        UploadJob windows = windowsJob(bytes, new FilePermission.PlatformDefault(), Elevation.SUDO);
        assertThatThrownBy(() -> uploads.upload(windows, CONTROL)).isInstanceOfSatisfying(RequestRefusedException.class,
            e -> assertThat(e.code()).isEqualTo(RequestErrorCode.TARGET_CAPABILITY_UNSUPPORTED));
    }

    // ---- download ----

    @VeridgerCase("SSH_PORTAL-TC-INT-1166")
    @Test
    @DisplayName("S3-SF-06: an 850 byte download is stored, verified and ready with its real size and digest; the outcome completes with FileRead(verified), at the read profile")
    void aSmallDownloadIsStoredAndVerified() {
        remote.served = bytes(850, 9);

        DownloadExecution execution = downloads.download(downloadJob(), CONTROL);

        assertThat(execution).isInstanceOf(DownloadExecution.Stored.class);
        DownloadExecution.Stored stored = (DownloadExecution.Stored) execution;
        assertThat(stored.outcome().verdict()).isEqualTo(OperationState.COMPLETED);
        assertThat(stored.outcome().evidence()).isEqualTo(new CompletionEvidence.FileRead(true));
        ArtifactRecord artifact = stored.artifact();
        assertThat(artifact.state()).isEqualTo(ArtifactState.READY);
        assertThat(artifact.spec().sizeBytes()).isEqualTo(850);
        assertThat(artifact.content()).isEqualTo(new ContentDigest.Sealed(DIGEST.digest(remote.served)));
        assertThat(registry.budget().chargedBytes()).as("the charge fell from the reservation to the real size").isEqualTo(850);
        assertThat(remote.downloads.getFirst().target().access()).isEqualTo(AccessMode.READ_ONLY);
        assertThat(payloads.length(artifact.id())).isEqualTo(850);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1167")
    @Test
    @DisplayName("S3-SF-08 / S3-SF-09 / every failure of a download is NOT_DISPATCHED, needs no reconciliation and is FAILED, and gives the reserved bytes back; a refusal, a too large file and a lost connection alike")
    void aFailedDownloadLeavesNothingToReconcile() {
        Map<String, io.github.jaeseongs95.opermand.app.remote.DownloadResult> answers = downloadFailureAnswers();

        for (Map.Entry<String, io.github.jaeseongs95.opermand.app.remote.DownloadResult> entry : answers.entrySet()) {
            remote.downloadAnswer = entry.getValue();

            DownloadExecution execution = downloads.download(downloadJob(), CONTROL);

            assertThat(execution).as(entry.getKey()).isInstanceOf(DownloadExecution.NotStored.class);
            ExecutionOutcome outcome = execution.outcome();
            assertThat(outcome.verdict()).as(entry.getKey()).isEqualTo(OperationState.FAILED);
            assertThat(outcome.remoteState()).as(entry.getKey()).isEqualTo(RemoteState.NOT_DISPATCHED);
            assertThat(outcome.reconciliation()).as(entry.getKey()).isEqualTo(Reconciliation.NOT_REQUIRED);
            assertThat(registry.holding()).as(entry.getKey() + ": no artifact is left").isEmpty();
            assertThat(registry.budget().chargedBytes()).as(entry.getKey() + ": no charge is left").isZero();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1168")
    @Test
    @DisplayName("(S3-AR-02 replaced): a small file is downloaded although less than a whole file (10,000) of the budget is left: the target is asked for the size first and the budget judges that size")
    void aSmallDownloadFitsWhereTheLargestFileWouldNot() {
        // Ten uploads leave 5,000 of the budget of 100,000, less than the whole file (10,000) that the old reservation held for every download; nine left 14,500 and
        // passed with the old reservation as well.
        for (int i = 0; i < 10; i++) {
            reserveUpload(bytes(9_500, i));
        }
        remote.served = bytes(1_000, 3);

        DownloadExecution execution = downloads.download(downloadJob(), CONTROL);

        assertThat(execution).isInstanceOf(DownloadExecution.Stored.class);
        assertThat(registry.budget().chargedBytes()).isEqualTo(95_000L + 1_000L);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1169")
    @Test
    @DisplayName("(S3-AR-02 replaced): a download whose announced size the budget refuses is FAILED with ARTIFACT_QUOTA (retryable) at the operation stage, NOT_STARTED, the numbers in the text; no row and no charge is left")
    void anAnnouncedSizeTheBudgetRefusesIsAClassifiedFailure() {
        for (int i = 0; i < 10; i++) {
            reserveUpload(bytes(9_500, i));
        }
        remote.served = bytes(6_000, 4);

        DownloadExecution execution = downloads.download(downloadJob(), CONTROL);

        ExecutionOutcome outcome = execution.outcome();
        assertThat(execution).isInstanceOf(DownloadExecution.NotStored.class);
        assertThat(outcome.failure()).isEqualTo(new ExecutionFailure.Classified(ExecutionStage.OPERATION, ExecutionErrorCode.ARTIFACT_QUOTA, RemoteOutcome.NOT_STARTED));
        assertThat(outcome.texts().getFirst()).contains("requestedBytes=6000", "liveBytes=95000", "budgetBytes=100000");
        assertThat(outcome.verdict()).isEqualTo(OperationState.FAILED);
        assertThat(ExecutionErrorCode.ARTIFACT_QUOTA.retryableByDefault()).as("the budget is released by other transfers and the reaper").isTrue();
        assertThat(ExecutionErrorCode.ARTIFACT_STORAGE_FULL.retryableByDefault()).as("the owner has to free the disk").isFalse();
        assertThat(registry.holding()).as("only the ten uploads").hasSize(10);
        assertThat(registry.budget().chargedBytes()).isEqualTo(95_000L);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1170")
    @Test
    @DisplayName("bytes whose digest is not the one the adapter confirmed are not delivered: the artifact, its bytes and its charge are gone")
    void bytesThatDoNotMatchWhatTheAdapterConfirmedAreNotDelivered() {
        remote.served = bytes(300, 2);
        remote.lieAboutTheDigest = true;

        DownloadExecution execution = downloads.download(downloadJob(), CONTROL);

        assertThat(execution).isInstanceOf(DownloadExecution.NotStored.class);
        assertThat(execution.outcome().texts().getFirst()).startsWith("FILE_CHANGED");
        assertThat(execution.outcome().verdict()).isEqualTo(OperationState.FAILED);
        assertThat(registry.holding()).isEmpty();
        assertThat(registry.budget().chargedBytes()).isZero();
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1171")
    @Test
    @DisplayName("an exception of the adapter (the dispatch guard) discards the artifact and goes on to the caller; nothing stays reserved")
    void anExceptionOfTheAdapterDiscardsTheArtifact() {
        remote.downloadFailure = new DispatchRefusedException(DispatchFailure.refused(DispatchReason.TARGET_CHANGED, DispatchStage.TARGET_GUARD));

        assertThatThrownBy(() -> downloads.download(downloadJob(), CONTROL)).isInstanceOf(DispatchRefusedException.class);

        assertThat(registry.holding()).isEmpty();
        assertThat(registry.budget().chargedBytes()).isZero();
    }

    // ---- helpers ----

    private record Case(UploadResult answer, OperationState state) {
    }

    private byte[] bytes(int length, int fill) {
        byte[] bytes = new byte[length];
        Arrays.fill(bytes, (byte) fill);
        return bytes;
    }

    private ArtifactSpec uploadSpec(byte[] bytes) {
        return uploadSpec(bytes, Elevation.NONE);
    }

    private ArtifactSpec uploadSpec(byte[] bytes, Elevation elevation) {
        ResolvedTarget linux = targets.linux();
        return new ArtifactSpec(ArtifactDirection.UPLOAD, new FileName("a.bin"), bytes.length, new ArtifactOrigin.Transfer(),
            new ArtifactDestination.Assigned(new PosixRemotePath("/srv/a.bin"), FakeTargets.LINUX_ID, linux.revision(), BindingKind.BOUND), OverwriteMode.REPLACE, elevation,
            UploadProtocol.MCP_JSON_V1, ArtifactRetention.RELEASABLE, java.time.Duration.ofMinutes(10));
    }

    /** A reserved upload that stays {@code STAGING}. */
    private ArtifactId reserveUpload(byte[] bytes) {
        ArtifactReservation reservation = registry.reserve(uploadSpec(bytes), clock.instant(), DiskCheck.measure(payloads::usable));
        assertThat(reservation).isInstanceOf(ArtifactReservation.Reserved.class);
        return ((ArtifactReservation.Reserved) reservation).id();
    }

    private ArtifactId readyUpload(byte[] bytes) {
        return ready(uploadSpec(bytes), bytes);
    }

    private ArtifactId ready(ArtifactSpec spec, byte[] bytes) {
        ArtifactReservation reservation = registry.reserve(spec, clock.instant(), DiskCheck.measure(payloads::usable));
        ArtifactId id = ((ArtifactReservation.Reserved) reservation).id();
        payloads.append(id, 0, bytes);
        registry.append(id, 0, new ChunkDigest(bytes.length, DIGEST.digest(bytes)));
        registry.markReady(id, DIGEST.digest(bytes));
        return id;
    }

    private UploadInput uploadInput(ArtifactId id, byte[] bytes, Elevation elevation, io.github.jaeseongs95.opermand.domain.id.TargetId target, ResolvedTarget resolved) {
        return new UploadInput(id, new PosixRemotePath("/srv/a.bin"), new FileName("a.bin"), bytes.length, DIGEST.digest(bytes), OverwriteMode.REPLACE, elevation,
            new FileBinding.Bound(new FileTargetBinding(target, resolved.revision())), UploadProtocol.MCP_JSON_V1);
    }

    private UploadJob uploadJob(ArtifactId id, byte[] bytes, FilePermission permission, Elevation elevation, ResolvedTarget target) {
        return new UploadJob(target, target.revision(), uploadInput(id, bytes, elevation, target.target().id(), target), permission);
    }

    /** An upload to the Windows target; its artifact is bound to that target and a Windows path. */
    private UploadJob windowsJob(byte[] bytes, FilePermission permission, Elevation elevation) {
        ResolvedTarget windows = targets.windows();
        ArtifactSpec spec = new ArtifactSpec(ArtifactDirection.UPLOAD, new FileName("a.bin"), bytes.length, new ArtifactOrigin.Transfer(),
            new ArtifactDestination.Assigned(new WindowsRemotePath("C:/data/a.bin"), FakeTargets.WINDOWS_ID, windows.revision(), BindingKind.BOUND), OverwriteMode.REPLACE,
            elevation, UploadProtocol.MCP_JSON_V1, ArtifactRetention.RELEASABLE, java.time.Duration.ofMinutes(10));
        ArtifactId id = ready(spec, bytes);
        UploadInput input = new UploadInput(id, new WindowsRemotePath("C:/data/a.bin"), new FileName("a.bin"), bytes.length, DIGEST.digest(bytes), OverwriteMode.REPLACE,
            elevation, new FileBinding.Bound(new FileTargetBinding(FakeTargets.WINDOWS_ID, windows.revision())), UploadProtocol.MCP_JSON_V1);
        return new UploadJob(windows, windows.revision(), input, permission);
    }

    private DownloadJob downloadJob() {
        ResolvedTarget linux = targets.linux();
        return new DownloadJob(linux, linux.revision(), new DownloadInput(new PosixRemotePath("/var/log/result.bin"), Elevation.NONE,
            new FileBinding.Bound(new FileTargetBinding(FakeTargets.LINUX_ID, linux.revision())), new Utf8Text("caller"), new Utf8Text("display")));
    }

    private static Map<String, io.github.jaeseongs95.opermand.app.remote.DownloadResult> downloadFailureAnswers() {
        Map<String, io.github.jaeseongs95.opermand.app.remote.DownloadResult> answers = new LinkedHashMap<>();
        answers.put("permission denied", new io.github.jaeseongs95.opermand.app.remote.DownloadResult.Refused(TransferErrorCode.PERMISSION_DENIED, new FileDiagnostic.SftpStatus(3)));
        answers.put("file not found", new io.github.jaeseongs95.opermand.app.remote.DownloadResult.Refused(TransferErrorCode.FILE_NOT_FOUND, new FileDiagnostic.None()));
        answers.put("too large", new io.github.jaeseongs95.opermand.app.remote.DownloadResult.TooLarge(20_000, 10_000));
        answers.put("connection lost during the read", new io.github.jaeseongs95.opermand.app.remote.DownloadResult.Failed(TransferFailureCause.TRANSPORT_LOST));
        return answers;
    }
}
