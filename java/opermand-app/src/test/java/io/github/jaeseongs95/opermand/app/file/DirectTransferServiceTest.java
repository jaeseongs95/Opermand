package io.github.jaeseongs95.opermand.app.file;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactDestination;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactDirection;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactOrigin;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactPayloadStore;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactProvenance;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRecord;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRegistry;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactReservation;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRetention;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactSpec;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactState;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactSubmission;
import io.github.jaeseongs95.opermand.app.artifact.BindingKind;
import io.github.jaeseongs95.opermand.app.artifact.ChunkDigest;
import io.github.jaeseongs95.opermand.app.artifact.ConsumeState;
import io.github.jaeseongs95.opermand.app.artifact.ContentDigest;
import io.github.jaeseongs95.opermand.app.artifact.StagingTimes;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.app.maintenance.MaintenanceStore;
import io.github.jaeseongs95.opermand.app.operation.CurrentTargets;
import io.github.jaeseongs95.opermand.app.storage.DiskSpace;
import io.github.jaeseongs95.opermand.app.storage.PayloadRead;
import io.github.jaeseongs95.opermand.app.target.TargetPlatform;
import io.github.jaeseongs95.opermand.app.target.TargetPlatformRegistry;
import io.github.jaeseongs95.opermand.domain.contract.ArtifactPage;
import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.file.FileBinding;
import io.github.jaeseongs95.opermand.domain.file.FileName;
import io.github.jaeseongs95.opermand.domain.file.FileTargetBinding;
import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
import io.github.jaeseongs95.opermand.domain.id.ArtifactUuid;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.Admission;
import io.github.jaeseongs95.opermand.domain.operation.CommandInput;
import io.github.jaeseongs95.opermand.domain.operation.CompletionEvidence;
import io.github.jaeseongs95.opermand.domain.operation.ConflictKey;
import io.github.jaeseongs95.opermand.domain.operation.Deadline;
import io.github.jaeseongs95.opermand.domain.operation.DecisionReason;
import io.github.jaeseongs95.opermand.domain.operation.DownloadInput;
import io.github.jaeseongs95.opermand.domain.operation.Elevation;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionOutcome;
import io.github.jaeseongs95.opermand.domain.operation.NewOperation;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OverwriteMode;
import io.github.jaeseongs95.opermand.domain.operation.StartAuthority;
import io.github.jaeseongs95.opermand.domain.operation.UploadProtocol;
import io.github.jaeseongs95.opermand.domain.path.PosixRemotePath;
import io.github.jaeseongs95.opermand.domain.path.PathSyntax;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.AuthMethod;
import io.github.jaeseongs95.opermand.domain.target.CapacityOverride;
import io.github.jaeseongs95.opermand.domain.target.ConnectionProfile;
import io.github.jaeseongs95.opermand.domain.target.DesktopSettings;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.domain.target.TargetDisplayName;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.Toggle;
import io.github.jaeseongs95.opermand.domain.target.TtyMode;
import io.github.jaeseongs95.opermand.domain.target.WindowsRuntime;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class DirectTransferServiceTest {

    private static final Instant NOW = Instant.parse("2026-11-17T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Sha256Digester DIGESTER = new Sha256Digester();
    private static final OwnerId OWNER = new OwnerId("owner");
    private static final OwnerId OTHER_OWNER = new OwnerId("other");
    private static final ArtifactId ART_ID = new ArtifactId("c".repeat(48));
    private static final OperationId OP_ID = new OperationId("3".repeat(48));
    private static final TargetId TARGET_ID = new TargetId("linux-1");
    private static final TargetId OTHER_TARGET_ID = new TargetId("linux-2");
    private static final ResolvedTarget TARGET = resolvedTarget(TARGET_ID, "host1.example");
    private static final ResolvedTarget OTHER_TARGET = resolvedTarget(OTHER_TARGET_ID, "host2.example");
    private static final PosixRemotePath REMOTE_PATH = new PosixRemotePath("/srv/data/file.bin");
    private static final FileName FILE_NAME = new FileName("file.bin");
    private static final Digest DIGEST = DIGESTER.digest("hello".getBytes(StandardCharsets.UTF_8));
    private static final Digest OTHER_DIGEST = DIGESTER.digest("world".getBytes(StandardCharsets.UTF_8));

    private ArtifactRegistry registry;
    private ArtifactPayloadStore payloads;
    private MaintenanceStore maintenance;
    private CurrentTargets targets;
    private TargetPlatformRegistry platforms;
    private UploadAdmission admission;
    private OperationJournal journal;
    private DirectTransferService service;

    @BeforeEach
    void setUp() {
        registry = mock(ArtifactRegistry.class);
        payloads = mock(ArtifactPayloadStore.class);
        maintenance = mock(MaintenanceStore.class);
        targets = mock(CurrentTargets.class);
        TargetPlatform linuxPlatform = mock(TargetPlatform.class);
        when(linuxPlatform.os()).thenReturn(TargetOs.LINUX);
        when(linuxPlatform.pathSyntax()).thenReturn(PathSyntax.POSIX);
        TargetPlatform windowsPlatform = mock(TargetPlatform.class);
        when(windowsPlatform.os()).thenReturn(TargetOs.WINDOWS);
        when(windowsPlatform.pathSyntax()).thenReturn(PathSyntax.WINDOWS);
        platforms = new TargetPlatformRegistry(List.of(linuxPlatform, windowsPlatform));
        admission = mock(UploadAdmission.class);
        journal = mock(OperationJournal.class);

        when(maintenance.occupied()).thenReturn(false);
        when(payloads.usable()).thenReturn(new DiskSpace(1024L * 1024L * 1024L));
        when(targets.requireAt(TARGET_ID, TARGET.revision())).thenReturn(TARGET);
        when(targets.requireAt(OTHER_TARGET_ID, OTHER_TARGET.revision())).thenReturn(OTHER_TARGET);

        service = new DirectTransferService(registry, payloads, maintenance, targets, platforms,
            StagingTimes.defaults(), DIGESTER, fixedOpIds(), CLOCK, admission, journal);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4007")
    @Test
    @DisplayName("beginUpload enforces maintenance, handles 9-arg overload, stale key cache, and transfer begin mismatch branches")
    void beginUploadHandlesMaintenanceOverloadAndConflictBranches() {
        when(maintenance.occupied()).thenReturn(true);
        assertThatThrownBy(() -> service.beginUpload(TARGET_ID, TARGET.revision(), REMOTE_PATH, FILE_NAME, 5L,
            DIGEST, OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_MAINTENANCE);

        when(maintenance.occupied()).thenReturn(false);
        ArtifactRecord created = transferUploadRecord(ArtifactState.STAGING, 5L, 0L, 0,
            new ContentDigest.Pending(), new ArtifactSubmission.NotSubmitted(), ArtifactRetention.RELEASABLE, NOW.plusSeconds(600));
        when(registry.reserve(any(), any(), any())).thenReturn(new ArtifactReservation.Reserved(ART_ID));
        when(registry.find(ART_ID)).thenReturn(Optional.of(created));

        assertThat(service.beginUpload(TARGET_ID, TARGET.revision(), REMOTE_PATH, FILE_NAME, 5L,
            DIGEST, OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1))
            .isEqualTo(new DirectTransferService.DirectBegin.Begun(created));

        RequestKey opKey = new RequestKey("direct-key-1234567890");
        ArtifactRecord keyedCreated = new ArtifactRecord(ART_ID,
            new ArtifactSpec(ArtifactDirection.UPLOAD, FILE_NAME, 5L, new ArtifactOrigin.Transfer(OWNER, opKey),
                new ArtifactDestination.Assigned(REMOTE_PATH, TARGET_ID, TARGET.revision(), BindingKind.BOUND),
                OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1,
                ArtifactRetention.RELEASABLE, Duration.ofMinutes(15), DIGEST),
            ArtifactState.STAGING, 0L, 0, new ContentDigest.Pending(), new ArtifactSubmission.NotSubmitted(),
            new ArtifactProvenance.NoProvenance(), new ConsumeState.NotConsumed(), 1L, NOW, NOW.plusSeconds(600));
        when(registry.find(ART_ID)).thenReturn(Optional.of(keyedCreated));
        assertThat(service.beginUpload(OWNER, opKey, TARGET_ID, TARGET.revision(), REMOTE_PATH, FILE_NAME, 5L,
            DIGEST, OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1))
            .isEqualTo(new DirectTransferService.DirectBegin.Begun(keyedCreated));

        when(registry.findTransferByKey(OWNER, opKey)).thenReturn(Optional.of(keyedCreated));

        // Mismatch targetId
        assertThatThrownBy(() -> service.beginUpload(OWNER, opKey, OTHER_TARGET_ID, OTHER_TARGET.revision(), REMOTE_PATH, FILE_NAME, 5L,
            DIGEST, OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(RequestErrorCode.OPERATION_KEY_CONFLICT);

        // Mismatch targetRevision
        when(targets.requireAt(TARGET_ID, OTHER_TARGET.revision())).thenReturn(TARGET);
        assertThatThrownBy(() -> service.beginUpload(OWNER, opKey, TARGET_ID, OTHER_TARGET.revision(), REMOTE_PATH, FILE_NAME, 5L,
            DIGEST, OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(RequestErrorCode.OPERATION_KEY_CONFLICT);

        // Unassigned destination in persisted record
        ArtifactRecord unassigned = new ArtifactRecord(ART_ID,
            new ArtifactSpec(ArtifactDirection.UPLOAD, FILE_NAME, 5L, new ArtifactOrigin.Transfer(OWNER, opKey),
                new ArtifactDestination.Unassigned(), OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1,
                ArtifactRetention.RELEASABLE, Duration.ofMinutes(15), DIGEST),
            ArtifactState.STAGING, 0L, 0, new ContentDigest.Pending(), new ArtifactSubmission.NotSubmitted(),
            new ArtifactProvenance.NoProvenance(), new ConsumeState.NotConsumed(), 1L, NOW, NOW.plusSeconds(600));
        when(registry.findTransferByKey(OWNER, opKey)).thenReturn(Optional.of(unassigned));
        assertThatThrownBy(() -> service.beginUpload(OWNER, opKey, TARGET_ID, TARGET.revision(), REMOTE_PATH, FILE_NAME, 5L,
            DIGEST, OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(RequestErrorCode.OPERATION_KEY_CONFLICT);

        // Key absent in registry -> reserves fresh
        when(registry.findTransferByKey(OWNER, opKey)).thenReturn(Optional.empty());
        when(registry.find(ART_ID)).thenReturn(Optional.of(keyedCreated));
        assertThat(service.beginUpload(OWNER, opKey, TARGET_ID, TARGET.revision(), REMOTE_PATH, FILE_NAME, 5L,
            DIGEST, OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1))
            .isEqualTo(new DirectTransferService.DirectBegin.Begun(keyedCreated));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4008")
    @Test
    @DisplayName("appendChunk validates chunk size limits, prior chunk conflicts, non-transfer origins, and wrong direction")
    void appendChunkValidatesBoundsPriorChunksAndTransferOrigin() {
        assertThatThrownBy(() -> service.appendChunk(ART_ID, 0, new byte[0], null, UploadProtocol.MCP_JSON_V1))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.INVALID_ARTIFACT_CHUNK);

        assertThatThrownBy(() -> service.appendChunk(ART_ID, 0, new byte[ChunkDigest.MAX_CHUNK_BYTES + 1], null, UploadProtocol.MCP_JSON_V1))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.INVALID_ARTIFACT_CHUNK);

        ArtifactRecord staging = transferUploadRecord(ArtifactState.STAGING, 10L, 5L, 1,
            new ContentDigest.Pending(), new ArtifactSubmission.NotSubmitted(), ArtifactRetention.RELEASABLE, NOW.plusSeconds(600));
        when(registry.find(ART_ID)).thenReturn(Optional.of(staging));

        byte[] hello = "hello".getBytes(StandardCharsets.UTF_8);
        when(registry.chunks(ART_ID)).thenReturn(null);
        assertThatThrownBy(() -> service.appendChunk(ART_ID, 0, hello, DIGEST, UploadProtocol.MCP_JSON_V1))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_CHUNK_CONFLICT);

        when(registry.chunks(ART_ID)).thenReturn(List.of());
        assertThatThrownBy(() -> service.appendChunk(ART_ID, 0, hello, DIGEST, UploadProtocol.MCP_JSON_V1))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_CHUNK_CONFLICT);

        when(registry.chunks(ART_ID)).thenReturn(List.of(new ChunkDigest(5, OTHER_DIGEST)));
        assertThatThrownBy(() -> service.appendChunk(ART_ID, 0, hello, DIGEST, UploadProtocol.MCP_JSON_V1))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_CHUNK_CONFLICT);

        ArtifactRecord stagedOrigin = new ArtifactRecord(ART_ID,
            new ArtifactSpec(ArtifactDirection.UPLOAD, FILE_NAME, 5L, new ArtifactOrigin.Staged(new ArtifactUuid(UUID.randomUUID()), OWNER, "staged-key-12345678"),
                new ArtifactDestination.Unassigned(), OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1,
                ArtifactRetention.RELEASABLE, Duration.ofMinutes(15)),
            ArtifactState.STAGING, 0L, 0, new ContentDigest.Pending(), new ArtifactSubmission.NotSubmitted(),
            new ArtifactProvenance.NoProvenance(), new ConsumeState.NotConsumed(), 1L, NOW, NOW.plusSeconds(600));
        when(registry.find(ART_ID)).thenReturn(Optional.of(stagedOrigin));
        assertThatThrownBy(() -> service.appendChunk(ART_ID, 0, hello, DIGEST, UploadProtocol.MCP_JSON_V1))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_NOT_FOUND);

        ArtifactRecord downloadDir = new ArtifactRecord(ART_ID,
            new ArtifactSpec(ArtifactDirection.DOWNLOAD, FILE_NAME, 5L, new ArtifactOrigin.Transfer(OWNER),
                new ArtifactDestination.Assigned(REMOTE_PATH, TARGET_ID, TARGET.revision(), BindingKind.BOUND),
                OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1, ArtifactRetention.RELEASABLE, Duration.ofMinutes(15)),
            ArtifactState.STAGING, 0L, 0, new ContentDigest.Pending(), new ArtifactSubmission.NotSubmitted(),
            new ArtifactProvenance.NoProvenance(), new ConsumeState.NotConsumed(), 1L, NOW, NOW.plusSeconds(600));
        when(registry.find(ART_ID)).thenReturn(Optional.of(downloadDir));
        assertThatThrownBy(() -> service.appendChunk(ART_ID, 0, hello, DIGEST, UploadProtocol.MCP_JSON_V1))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_NOT_FOUND);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4009")
    @Test
    @DisplayName("status checks submitted operation owner, retention expiry, and missing journal")
    void statusChecksOperationOwnerExpiryAndMissingJournal() {
        ArtifactRecord submittedRec = transferUploadRecord(ArtifactState.READY, 5L, 5L, 1,
            new ContentDigest.Sealed(DIGEST), new ArtifactSubmission.SubmittedAs(OP_ID), ArtifactRetention.PINNED, NOW.minusSeconds(10));
        when(registry.find(ART_ID)).thenReturn(Optional.of(submittedRec));

        Operation otherOwnerOp = commandOperation(OTHER_OWNER);
        when(journal.find(OP_ID)).thenReturn(Optional.of(otherOwnerOp));
        assertThatThrownBy(() -> service.status(ART_ID, OWNER))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_NOT_FOUND);

        Operation sameOwnerOp = commandOperation(OWNER);
        when(journal.find(OP_ID)).thenReturn(Optional.of(sameOwnerOp));
        DirectTransferService.TransferStatusView heldView = service.status(ART_ID, OWNER);
        assertThat(heldView.operation()).isSameAs(sameOwnerOp);
        assertThat(heldView.expired()).isFalse();

        when(journal.find(OP_ID)).thenReturn(Optional.empty());
        DirectTransferService.TransferStatusView noOpView = service.status(ART_ID, OWNER);
        assertThat(noOpView.operation()).isNull();

        ArtifactRecord expiredRec = transferUploadRecord(ArtifactState.STAGING, 5L, 0L, 0,
            new ContentDigest.Pending(), new ArtifactSubmission.NotSubmitted(), ArtifactRetention.RELEASABLE, NOW.minusSeconds(1));
        when(registry.find(ART_ID)).thenReturn(Optional.of(expiredRec));
        assertThat(service.status(ART_ID).expired()).isTrue();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4010")
    @Test
    @DisplayName("finishUpload covers owner check on submitted op, unassigned destination, READY/DELETING states, zero-byte hash, IO error, and unavailable ports")
    void finishUploadCoversAllEdgePaths() {
        ArtifactRecord submittedRec = transferUploadRecord(ArtifactState.READY, 5L, 5L, 1,
            new ContentDigest.Sealed(DIGEST), new ArtifactSubmission.SubmittedAs(OP_ID), ArtifactRetention.RELEASABLE, NOW.plusSeconds(600));
        when(registry.find(ART_ID)).thenReturn(Optional.of(submittedRec));
        when(journal.find(OP_ID)).thenReturn(Optional.of(commandOperation(OTHER_OWNER)));

        assertThatThrownBy(() -> service.finishUpload(ART_ID, OWNER, true))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_NOT_FOUND);

        ArtifactRecord unassigned = new ArtifactRecord(ART_ID,
            new ArtifactSpec(ArtifactDirection.UPLOAD, FILE_NAME, 5L, new ArtifactOrigin.Transfer(OWNER),
                new ArtifactDestination.Unassigned(), OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1,
                ArtifactRetention.RELEASABLE, Duration.ofMinutes(15), DIGEST),
            ArtifactState.STAGING, 5L, 1, new ContentDigest.Pending(), new ArtifactSubmission.NotSubmitted(),
            new ArtifactProvenance.NoProvenance(), new ConsumeState.NotConsumed(), 1L, NOW, NOW.plusSeconds(600));
        when(registry.find(ART_ID)).thenReturn(Optional.of(unassigned));
        assertThatThrownBy(() -> service.finishUpload(ART_ID, OWNER))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_INTERNAL_ERROR);

        ArtifactRecord deleting = transferUploadRecord(ArtifactState.DELETING, 5L, 5L, 1,
            new ContentDigest.Sealed(DIGEST), new ArtifactSubmission.NotSubmitted(), ArtifactRetention.RELEASABLE, NOW.plusSeconds(600));
        when(registry.find(ART_ID)).thenReturn(Optional.of(deleting));
        assertThatThrownBy(() -> service.finishUpload(ART_ID, OWNER))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_NOT_READY);

        ArtifactRecord zeroByteStaging = transferUploadRecord(ArtifactState.STAGING, 0L, 0L, 0,
            new ContentDigest.Pending(), new ArtifactSubmission.NotSubmitted(), ArtifactRetention.PINNED, NOW.minusSeconds(10));
        Digest emptyDigest = DIGESTER.digest(new byte[0]);
        ArtifactRecord zeroByteReady = transferUploadRecord(ArtifactState.READY, 0L, 0L, 0,
            new ContentDigest.Sealed(emptyDigest), new ArtifactSubmission.NotSubmitted(), ArtifactRetention.PINNED, NOW.minusSeconds(10));
        when(registry.find(ART_ID)).thenReturn(Optional.of(zeroByteStaging));
        when(registry.markReady(ART_ID, emptyDigest)).thenReturn(zeroByteReady);
        when(admission.admit(any(), any())).thenReturn(OP_ID);
        Operation admittedOp = commandOperation(OWNER);
        when(journal.find(OP_ID)).thenReturn(Optional.of(admittedOp));
        assertThat(service.finishUpload(ART_ID, OWNER)).isSameAs(admittedOp);

        // Already READY bypasses markReady
        when(registry.find(ART_ID)).thenReturn(Optional.of(zeroByteReady));
        assertThat(service.finishUpload(ART_ID, OWNER)).isSameAs(admittedOp);

        // hashStoredBytes early EOF, zero-progress read, and IOException all fail closed with ARTIFACT_STORAGE_IO_ERROR
        ArtifactRecord fiveByteStaging = transferUploadRecord(ArtifactState.STAGING, 5L, 5L, 1,
            new ContentDigest.Pending(), new ArtifactSubmission.NotSubmitted(), ArtifactRetention.RELEASABLE, NOW.plusSeconds(600));
        when(registry.find(ART_ID)).thenReturn(Optional.of(fiveByteStaging));
        when(payloads.open(ART_ID)).thenReturn(new PayloadRead(Channels.newChannel(new ByteArrayInputStream("ab".getBytes(StandardCharsets.UTF_8))), 2L));
        assertThatThrownBy(() -> service.finishUpload(ART_ID, OWNER))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR);

        ReadableByteChannel zeroReadChannel = new ReadableByteChannel() {
            @Override
            public int read(ByteBuffer dst) {
                return 0;
            }

            @Override
            public boolean isOpen() {
                return true;
            }

            @Override
            public void close() {
            }
        };
        when(payloads.open(ART_ID)).thenReturn(new PayloadRead(zeroReadChannel, 5L));
        assertThatThrownBy(() -> service.finishUpload(ART_ID, OWNER))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR);

        when(payloads.open(ART_ID)).thenReturn(new PayloadRead(failingReadChannel(), 5L));
        assertThatThrownBy(() -> service.finishUpload(ART_ID, OWNER))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR);

        // Extra bytes beyond declared size fail closed both in a single read and across subsequent reads
        when(payloads.open(ART_ID)).thenReturn(new PayloadRead(new ChunkedReadableChannel("abcdef".getBytes(StandardCharsets.UTF_8), 16), 6L));
        assertThatThrownBy(() -> service.finishUpload(ART_ID, OWNER))
            .isInstanceOfSatisfying(RequestRefusedException.class,
                ex -> assertThat(ex.code()).isEqualTo(ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR));
        when(payloads.open(ART_ID)).thenReturn(new PayloadRead(new ChunkedReadableChannel("abcdef".getBytes(StandardCharsets.UTF_8), 5), 6L));
        assertThatThrownBy(() -> service.finishUpload(ART_ID, OWNER))
            .isInstanceOfSatisfying(RequestRefusedException.class,
                ex -> assertThat(ex.code()).isEqualTo(ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR));

        // readRange and skipFully reject zero-progress read() == 0 instead of returning truncated empty pages
        Operation completedDownload = completedDownloadOperation();
        ArtifactRecord downloadReady = downloadArtifact(ArtifactState.READY, 10L, new ContentDigest.Sealed(DIGEST));
        when(journal.find(OP_ID)).thenReturn(Optional.of(completedDownload));
        when(registry.findByOperation(OP_ID)).thenReturn(Optional.of(downloadReady));
        when(payloads.open(ART_ID)).thenReturn(new PayloadRead(zeroReadChannel, 10L));
        assertThatThrownBy(() -> service.readDownloadPage(OP_ID, 0L, 10))
            .isInstanceOfSatisfying(RequestRefusedException.class,
                ex -> assertThat(ex.code()).isEqualTo(ArtifactErrorCode.ARTIFACT_READ_UNAVAILABLE));
        when(payloads.open(ART_ID)).thenReturn(new PayloadRead(zeroReadChannel, 10L));
        assertThatThrownBy(() -> service.readDownloadPage(OP_ID, 4L, 6))
            .isInstanceOfSatisfying(RequestRefusedException.class,
                ex -> assertThat(ex.code()).isEqualTo(ArtifactErrorCode.ARTIFACT_READ_UNAVAILABLE));

        // Unavailable admission / journal providers
        DirectTransferService noAdmission = new DirectTransferService(registry, payloads, maintenance, targets, platforms,
            StagingTimes.defaults(), DIGESTER, fixedOpIds(), CLOCK, null, journal);
        when(registry.find(ART_ID)).thenReturn(Optional.of(zeroByteReady));
        assertThatThrownBy(() -> noAdmission.finishUpload(ART_ID, OWNER))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(RequestErrorCode.OPERATIONS_UNAVAILABLE);

        DirectTransferService noJournal = new DirectTransferService(registry, payloads, maintenance, targets, platforms,
            StagingTimes.defaults(), DIGESTER, fixedOpIds(), CLOCK, admission, null);
        when(registry.find(ART_ID)).thenReturn(Optional.of(submittedRec));
        assertThatThrownBy(() -> noJournal.status(ART_ID))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(RequestErrorCode.OPERATIONS_UNAVAILABLE);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4011")
    @Test
    @DisplayName("readDownloadPage, requireVerifiedDownload, and parseRemotePath cover range limits, state guards, seekable and non-seekable skipping, EOF, and IO errors")
    void downloadReadingAndPathParsingCoverAllBranches() throws IOException {
        assertThat(service.parseRemotePath(TARGET, "/srv/data/file.bin")).isEqualTo(REMOTE_PATH);
        assertThatThrownBy(() -> service.parseRemotePath(TARGET, "/bad\0path"))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.INVALID_REMOTE_PATH);

        assertThatThrownBy(() -> service.readDownloadPage(OP_ID, -1L, 10))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_INVALID_RANGE);
        assertThatThrownBy(() -> service.readDownloadPage(OP_ID, 0L, 0))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_INVALID_RANGE);
        assertThatThrownBy(() -> service.readDownloadPage(OP_ID, 0L, ChunkDigest.MAX_CHUNK_BYTES + 1))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_INVALID_RANGE);

        Operation nonDownloadOp = commandOperation(OWNER);
        when(journal.find(OP_ID)).thenReturn(Optional.of(nonDownloadOp));
        assertThatThrownBy(() -> service.readDownloadPage(OP_ID, 0L, 10))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_NOT_READY);
        assertThatThrownBy(() -> {
            try (DirectTransferService.VerifiedDownload _ = service.requireVerifiedDownload(OP_ID)) {
                org.assertj.core.api.Assertions.fail("Expected RequestRefusedException");
            }
        })
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_NOT_READY);

        Operation completedDownload = completedDownloadOperation();
        when(journal.find(OP_ID)).thenReturn(Optional.of(completedDownload));

        ArtifactRecord unsealedArtifact = downloadArtifact(ArtifactState.READY, 10L, new ContentDigest.Pending());
        when(registry.findByOperation(OP_ID)).thenReturn(Optional.of(unsealedArtifact));
        assertThatThrownBy(() -> service.readDownloadPage(OP_ID, 0L, 10))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_NOT_READY);
        assertThatThrownBy(() -> {
            try (DirectTransferService.VerifiedDownload _ = service.requireVerifiedDownload(OP_ID)) {
                org.assertj.core.api.Assertions.fail("Expected RequestRefusedException");
            }
        })
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_NOT_READY);

        ArtifactRecord notReadyArtifact = downloadArtifact(ArtifactState.STAGING, 10L, new ContentDigest.Sealed(DIGEST));
        when(registry.findByOperation(OP_ID)).thenReturn(Optional.of(notReadyArtifact));
        assertThatThrownBy(() -> service.readDownloadPage(OP_ID, 0L, 10))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_NOT_READY);
        assertThatThrownBy(() -> {
            try (DirectTransferService.VerifiedDownload _ = service.requireVerifiedDownload(OP_ID)) {
                org.assertj.core.api.Assertions.fail("Expected RequestRefusedException");
            }
        })
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_NOT_READY);

        // Zero-length page at EOF
        ArtifactRecord readyTen = downloadArtifact(ArtifactState.READY, 10L, new ContentDigest.Sealed(DIGEST));
        when(registry.findByOperation(OP_ID)).thenReturn(Optional.of(readyTen));
        ArtifactPage emptyAtEof = service.readDownloadPage(OP_ID, 10L, 5);
        assertThat(emptyAtEof.bytes()).isZero();
        assertThat(emptyAtEof.nextOffset()).isEqualTo(10L);
        assertThat(emptyAtEof.data()).isEmpty();
        assertThat(emptyAtEof.eof()).isTrue();

        // SeekableByteChannel skip
        byte[] content = "0123456789".getBytes(StandardCharsets.UTF_8);
        when(payloads.open(ART_ID)).thenReturn(new PayloadRead(new InMemorySeekableChannel(content), content.length));
        ArtifactPage seeked = service.readDownloadPage(OP_ID, 4L, 3);
        assertThat(new String(java.util.Base64.getDecoder().decode(seeked.data()), StandardCharsets.UTF_8)).isEqualTo("456");
        assertThat(seeked.bytes()).isEqualTo(3);
        assertThat(seeked.nextOffset()).isEqualTo(7L);
        assertThat(seeked.eof()).isFalse();

        // Non-seekable ReadableByteChannel skip with short chunks + short read loop + early EOF
        byte[] big = new byte[20000];
        for (int i = 0; i < big.length; i++) {
            big[i] = (byte) (i & 0xFF);
        }
        ArtifactRecord readyBig = downloadArtifact(ArtifactState.READY, big.length, new ContentDigest.Sealed(DIGEST));
        when(registry.findByOperation(OP_ID)).thenReturn(Optional.of(readyBig));
        when(payloads.open(ART_ID)).thenReturn(new PayloadRead(new ChunkedReadableChannel(big, 4096), big.length));
        ArtifactPage nonSeekablePage = service.readDownloadPage(OP_ID, 17000L, 100);
        assertThat(nonSeekablePage.bytes()).isEqualTo(100);
        assertThat(nonSeekablePage.nextOffset()).isEqualTo(17100L);
        assertThat(nonSeekablePage.eof()).isFalse();
        assertThat(java.util.Base64.getDecoder().decode(nonSeekablePage.data()))
            .isEqualTo(java.util.Arrays.copyOfRange(big, 17000, 17100));

        // Non-seekable early EOF during skip and during read fails closed instead of returning empty/short pages with eof=false
        when(payloads.open(ART_ID)).thenReturn(new PayloadRead(new ChunkedReadableChannel("abc".getBytes(StandardCharsets.UTF_8), 2), big.length));
        assertThatThrownBy(() -> service.readDownloadPage(OP_ID, 100L, 50))
            .isInstanceOfSatisfying(RequestRefusedException.class,
                ex -> assertThat(ex.code()).isEqualTo(ArtifactErrorCode.ARTIFACT_READ_UNAVAILABLE));

        when(payloads.open(ART_ID)).thenReturn(new PayloadRead(new ChunkedReadableChannel("abc".getBytes(StandardCharsets.UTF_8), 2), 10L));
        when(registry.findByOperation(OP_ID)).thenReturn(Optional.of(readyTen));
        assertThatThrownBy(() -> service.readDownloadPage(OP_ID, 0L, 10))
            .isInstanceOfSatisfying(RequestRefusedException.class,
                ex -> assertThat(ex.code()).isEqualTo(ArtifactErrorCode.ARTIFACT_READ_UNAVAILABLE));

        // SeekableByteChannel early EOF during skip and read fails closed instead of looping with eof=false
        when(payloads.open(ART_ID)).thenReturn(new PayloadRead(new InMemorySeekableChannel("abc".getBytes(StandardCharsets.UTF_8)), 3L));
        assertThatThrownBy(() -> service.readDownloadPage(OP_ID, 5L, 5))
            .isInstanceOfSatisfying(RequestRefusedException.class,
                ex -> assertThat(ex.code()).isEqualTo(ArtifactErrorCode.ARTIFACT_READ_UNAVAILABLE));
        when(payloads.open(ART_ID)).thenReturn(new PayloadRead(new InMemorySeekableChannel("abc".getBytes(StandardCharsets.UTF_8)), 3L));
        assertThatThrownBy(() -> service.readDownloadPage(OP_ID, 0L, 10))
            .isInstanceOfSatisfying(RequestRefusedException.class,
                ex -> assertThat(ex.code()).isEqualTo(ArtifactErrorCode.ARTIFACT_READ_UNAVAILABLE));
        when(payloads.open(ART_ID)).thenReturn(new PayloadRead(new InMemorySeekableChannel("abc".getBytes(StandardCharsets.UTF_8), 10L), 10L));
        assertThatThrownBy(() -> service.readDownloadPage(OP_ID, 0L, 10))
            .isInstanceOfSatisfying(RequestRefusedException.class,
                ex -> assertThat(ex.code()).isEqualTo(ArtifactErrorCode.ARTIFACT_READ_UNAVAILABLE));
        when(registry.findByOperation(OP_ID)).thenReturn(Optional.of(readyBig));

        // Read IO failure
        when(payloads.open(ART_ID)).thenReturn(new PayloadRead(failingReadChannel(), big.length));
        assertThatThrownBy(() -> service.readDownloadPage(OP_ID, 0L, 10))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_READ_UNAVAILABLE);

        // VerifiedDownload close delegation
        when(payloads.open(ART_ID)).thenReturn(new PayloadRead(new InMemorySeekableChannel(content), content.length));
        try (DirectTransferService.VerifiedDownload vd = service.requireVerifiedDownload(OP_ID, OWNER)) {
            assertThat(vd.sha256()).isEqualTo(DIGEST);
        }

        // Persistent idempotency key survives across service restarts and resolves DB key conflicts atomically
        RequestKey duplicateKey = new RequestKey("race-transfer-key-01");
        ArtifactSpec specWithKey = new ArtifactSpec(ArtifactDirection.UPLOAD, FILE_NAME, 10, new ArtifactOrigin.Transfer(OWNER, duplicateKey),
            new ArtifactDestination.Assigned(REMOTE_PATH, TARGET_ID, TARGET.revision(), BindingKind.BOUND),
            OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1, ArtifactRetention.RELEASABLE, Duration.ofMinutes(15), DIGEST);
        java.util.concurrent.atomic.AtomicReference<ArtifactRecord> persisted = new java.util.concurrent.atomic.AtomicReference<>();
        when(registry.findTransferByKey(OWNER, duplicateKey)).thenAnswer(_ -> Optional.ofNullable(persisted.get()));
        when(registry.reserve(any(), any(), any())).thenAnswer(_ -> {
            ArtifactId aid = new ArtifactId(String.format("%048x", 1L));
            ArtifactRecord rec = new ArtifactRecord(aid, specWithKey, ArtifactState.STAGING, 0, 0,
                new ContentDigest.Sealed(DIGEST), new ArtifactSubmission.NotSubmitted(),
                new ArtifactProvenance.NoProvenance(), new ConsumeState.NotConsumed(), 1L, NOW, NOW.plusSeconds(600));
            if (persisted.compareAndSet(null, rec)) {
                return new ArtifactReservation.Reserved(aid);
            }
            throw new RequestRefusedException(RequestErrorCode.OPERATION_KEY_CONFLICT);
        });
        when(registry.find(any())).thenAnswer(inv -> {
            ArtifactRecord rec = persisted.get();
            ArtifactId aid = inv.getArgument(0);
            return rec != null && rec.id().equals(aid) ? Optional.of(rec) : Optional.empty();
        });

        DirectTransferService freshService = new DirectTransferService(registry, payloads, maintenance, targets, platforms,
            StagingTimes.defaults(), DIGESTER, fixedOpIds(), CLOCK, admission, journal);
        DirectTransferService.DirectBegin first = service.beginUpload(
            OWNER, duplicateKey, TARGET_ID, TARGET.revision(), REMOTE_PATH, FILE_NAME, 10, DIGEST,
            OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1);
        DirectTransferService.DirectBegin second = freshService.beginUpload(
            OWNER, duplicateKey, TARGET_ID, TARGET.revision(), REMOTE_PATH, FILE_NAME, 10, DIGEST,
            OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1);
        assertThat(first).isInstanceOf(DirectTransferService.DirectBegin.Begun.class);
        assertThat(second).isEqualTo(first);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4012")
    @Test
    void concurrentDuplicateOperationKeyResolvesToSameWinningArtifact() throws Exception {
        RequestKey duplicateKey = new RequestKey("race-transfer-key-01");
        ArtifactSpec specWithKey = new ArtifactSpec(ArtifactDirection.UPLOAD, FILE_NAME, 10, new ArtifactOrigin.Transfer(OWNER, duplicateKey),
            new ArtifactDestination.Assigned(REMOTE_PATH, TARGET_ID, TARGET.revision(), BindingKind.BOUND),
            OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1, ArtifactRetention.RELEASABLE, Duration.ofMinutes(15), DIGEST);
        java.util.concurrent.CyclicBarrier barrier = new java.util.concurrent.CyclicBarrier(2);
        java.util.concurrent.atomic.AtomicReference<ArtifactRecord> persisted = new java.util.concurrent.atomic.AtomicReference<>();
        when(registry.findTransferByKey(OWNER, duplicateKey)).thenAnswer(_ -> Optional.ofNullable(persisted.get()));
        when(registry.reserve(any(), any(), any())).thenAnswer(_ -> {
            barrier.await(5, java.util.concurrent.TimeUnit.SECONDS);
            ArtifactId aid = new ArtifactId(String.format("%048x", 1L));
            ArtifactRecord rec = new ArtifactRecord(aid, specWithKey, ArtifactState.STAGING, 0, 0,
                new ContentDigest.Sealed(DIGEST), new ArtifactSubmission.NotSubmitted(),
                new ArtifactProvenance.NoProvenance(), new ConsumeState.NotConsumed(), 1L, NOW, NOW.plusSeconds(600));
            if (persisted.compareAndSet(null, rec)) {
                return new ArtifactReservation.Reserved(aid);
            }
            throw new RequestRefusedException(RequestErrorCode.OPERATION_KEY_CONFLICT);
        });
        when(registry.find(any())).thenAnswer(inv -> {
            ArtifactRecord rec = persisted.get();
            ArtifactId aid = inv.getArgument(0);
            return rec != null && rec.id().equals(aid) ? Optional.of(rec) : Optional.empty();
        });

        try (java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            try {
                java.util.concurrent.Future<DirectTransferService.DirectBegin> first = pool.submit(() -> service.beginUpload(
                    OWNER, duplicateKey, TARGET_ID, TARGET.revision(), REMOTE_PATH, FILE_NAME, 10, DIGEST,
                    OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1));
                java.util.concurrent.Future<DirectTransferService.DirectBegin> second = pool.submit(() -> service.beginUpload(
                    OWNER, duplicateKey, TARGET_ID, TARGET.revision(), REMOTE_PATH, FILE_NAME, 10, DIGEST,
                    OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1));
                DirectTransferService.DirectBegin r1 = first.get(5, java.util.concurrent.TimeUnit.SECONDS);
                DirectTransferService.DirectBegin r2 = second.get(5, java.util.concurrent.TimeUnit.SECONDS);
                assertThat(r1).isInstanceOf(DirectTransferService.DirectBegin.Begun.class);
                assertThat(r2).isEqualTo(r1);
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4013")
    @Test
    void validatesChunkBoundsEarlyAndCompensatesDiskOnDbCommitFailure() {
        // sequence = -1 refused before hashing or DB access
        assertThatThrownBy(() -> service.appendChunk(ART_ID, -1, new byte[]{1, 2}, DIGEST, UploadProtocol.MCP_JSON_V1))
            .isInstanceOfSatisfying(RequestRefusedException.class,
                ex -> assertThat(ex.code()).isEqualTo(ArtifactErrorCode.ARTIFACT_SEQUENCE_OR_SIZE));
        org.mockito.Mockito.verifyNoInteractions(payloads);

        ArtifactRecord staging1 = transferUploadRecord(ArtifactState.STAGING, 20, 4, 1,
            new ContentDigest.Pending(), new ArtifactSubmission.NotSubmitted(), ArtifactRetention.RELEASABLE, NOW.plusSeconds(600));
        when(registry.find(ART_ID)).thenReturn(Optional.of(staging1));
        when(registry.appendIdempotent(org.mockito.ArgumentMatchers.eq(ART_ID), org.mockito.ArgumentMatchers.eq(1), any(), any()))
            .thenThrow(new IllegalStateException("db commit failed"));
        byte[] chunk = new byte[]{1, 2, 3};
        Digest chunkDigest = new Sha256Digester().digest(chunk);
        assertThatThrownBy(() -> service.appendChunk(ART_ID, 1, chunk, chunkDigest, UploadProtocol.MCP_JSON_V1))
            .isInstanceOf(IllegalStateException.class);
        org.mockito.Mockito.verify(payloads).append(ART_ID, 4L, chunk);
        org.mockito.Mockito.verify(payloads).truncate(ART_ID, 4L);

        ArtifactRecord staging0 = transferUploadRecord(ArtifactState.STAGING, 20, 0, 0,
            new ContentDigest.Pending(), new ArtifactSubmission.NotSubmitted(), ArtifactRetention.RELEASABLE, NOW.plusSeconds(600));
        when(registry.find(ART_ID)).thenReturn(Optional.of(staging0));
        when(registry.appendIdempotent(org.mockito.ArgumentMatchers.eq(ART_ID), org.mockito.ArgumentMatchers.eq(0), any(), any()))
            .thenThrow(new IllegalStateException("db commit failed at chunk 0"));
        assertThatThrownBy(() -> service.appendChunk(ART_ID, 0, chunk, chunkDigest, UploadProtocol.MCP_JSON_V1))
            .isInstanceOf(IllegalStateException.class);
        org.mockito.Mockito.verify(payloads).delete(ART_ID);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4014")
    @Test
    @DisplayName("Covers beginUpload race conflict branches, keyed finishUpload request key, appendChunk cleanup suppression, and requireVerifiedDownload beforeOpen gate")
    void coversConcurrentBeginConflictBranchesKeyedFinishCleanupSuppressionAndBeforeOpenGate() throws IOException {
        RequestKey opKey = new RequestKey("direct-race-key-12345");
        ArtifactRecord mismatchedWinner = new ArtifactRecord(ART_ID,
            new ArtifactSpec(ArtifactDirection.UPLOAD, FILE_NAME, 5L, new ArtifactOrigin.Transfer(OWNER, opKey),
                new ArtifactDestination.Assigned(REMOTE_PATH, TARGET_ID, TARGET.revision(), BindingKind.BOUND),
                OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1,
                ArtifactRetention.RELEASABLE, Duration.ofMinutes(15), OTHER_DIGEST),
            ArtifactState.STAGING, 0L, 0, new ContentDigest.Pending(), new ArtifactSubmission.NotSubmitted(),
            new ArtifactProvenance.NoProvenance(), new ConsumeState.NotConsumed(), 1L, NOW, NOW.plusSeconds(600));

        // 1. Concurrent reserve conflict where winning record has mismatched digest -> OPERATION_KEY_CONFLICT
        when(registry.findTransferByKey(OWNER, opKey))
            .thenReturn(Optional.empty())
            .thenReturn(Optional.of(mismatchedWinner));
        when(registry.reserve(any(), any(), any()))
            .thenThrow(new RequestRefusedException(RequestErrorCode.OPERATION_KEY_CONFLICT));
        assertThatThrownBy(() -> service.beginUpload(OWNER, opKey, TARGET_ID, TARGET.revision(), REMOTE_PATH, FILE_NAME, 5L,
            DIGEST, OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1))
            .isInstanceOfSatisfying(RequestRefusedException.class,
                ex -> assertThat(ex.code()).isEqualTo(RequestErrorCode.OPERATION_KEY_CONFLICT));

        // 1b. Cross-purpose collision: existing STAGED artifact with same (owner, operationKey, fileName, sizeBytes, digest)
        // is refused with OPERATION_KEY_CONFLICT on direct beginUpload.
        ArtifactRecord stagedRow = new ArtifactRecord(ART_ID,
            new ArtifactSpec(ArtifactDirection.UPLOAD, FILE_NAME, 5L,
                new ArtifactOrigin.Staged(new io.github.jaeseongs95.opermand.domain.id.ArtifactUuid(java.util.UUID.fromString("11111111-1111-4111-8111-111111111111")), OWNER, opKey.value()),
                new ArtifactDestination.Unassigned(),
                OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1,
                ArtifactRetention.RELEASABLE, Duration.ofMinutes(15), DIGEST),
            ArtifactState.STAGING, 0L, 0, new ContentDigest.Pending(), new ArtifactSubmission.NotSubmitted(),
            new ArtifactProvenance.NoProvenance(), new ConsumeState.NotConsumed(), 1L, NOW, NOW.plusSeconds(600));
        when(registry.findTransferByKey(OWNER, opKey)).thenReturn(Optional.of(stagedRow));
        assertThatThrownBy(() -> service.beginUpload(OWNER, opKey, TARGET_ID, TARGET.revision(), REMOTE_PATH, FILE_NAME, 5L,
            DIGEST, OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1))
            .isInstanceOfSatisfying(RequestRefusedException.class,
                ex -> assertThat(ex.code()).isEqualTo(RequestErrorCode.OPERATION_KEY_CONFLICT));

        // 2. Concurrent reserve conflict where winner is no longer present -> rethrows original conflict
        when(registry.findTransferByKey(OWNER, opKey)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.beginUpload(OWNER, opKey, TARGET_ID, TARGET.revision(), REMOTE_PATH, FILE_NAME, 5L,
            DIGEST, OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1))
            .isInstanceOfSatisfying(RequestRefusedException.class,
                ex -> assertThat(ex.code()).isEqualTo(RequestErrorCode.OPERATION_KEY_CONFLICT));

        // 3. Reserve throws non-key-conflict RequestRefusedException -> rethrows directly without lookup retry
        org.mockito.Mockito.doThrow(new RequestRefusedException(ArtifactErrorCode.ARTIFACT_MAINTENANCE))
            .when(registry).reserve(any(), any(), any());
        assertThatThrownBy(() -> service.beginUpload(OWNER, opKey, TARGET_ID, TARGET.revision(), REMOTE_PATH, FILE_NAME, 5L,
            DIGEST, OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1))
            .isInstanceOfSatisfying(RequestRefusedException.class,
                ex -> assertThat(ex.code()).isEqualTo(ArtifactErrorCode.ARTIFACT_MAINTENANCE));

        // 4. Reserve throws OPERATION_KEY_CONFLICT when operationKey == null -> rethrows directly
        org.mockito.Mockito.doThrow(new RequestRefusedException(RequestErrorCode.OPERATION_KEY_CONFLICT))
            .when(registry).reserve(any(), any(), any());
        assertThatThrownBy(() -> service.beginUpload(OWNER, null, TARGET_ID, TARGET.revision(), REMOTE_PATH, FILE_NAME, 5L,
            DIGEST, OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1))
            .isInstanceOfSatisfying(RequestRefusedException.class,
                ex -> assertThat(ex.code()).isEqualTo(RequestErrorCode.OPERATION_KEY_CONFLICT));

        // 5. finishUpload on keyed transfer artifact preserves transfer.operationKey() as NewOperation requestKey
        ArtifactRecord keyedReady = new ArtifactRecord(ART_ID,
            new ArtifactSpec(ArtifactDirection.UPLOAD, FILE_NAME, 5L, new ArtifactOrigin.Transfer(OWNER, opKey),
                new ArtifactDestination.Assigned(REMOTE_PATH, TARGET_ID, TARGET.revision(), BindingKind.BOUND),
                OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1,
                ArtifactRetention.RELEASABLE, Duration.ofMinutes(15), DIGEST),
            ArtifactState.READY, 5L, 1, new ContentDigest.Sealed(DIGEST), new ArtifactSubmission.NotSubmitted(),
            new ArtifactProvenance.NoProvenance(), new ConsumeState.NotConsumed(), 1L, NOW, NOW.plusSeconds(600));
        when(registry.find(ART_ID)).thenReturn(Optional.of(keyedReady));
        java.util.concurrent.atomic.AtomicReference<NewOperation> admittedSpec = new java.util.concurrent.atomic.AtomicReference<>();
        when(admission.admit(any(), any())).thenAnswer(inv -> {
            admittedSpec.set(inv.getArgument(0));
            return OP_ID;
        });
        Operation admittedOp = commandOperation(OWNER);
        when(journal.find(OP_ID)).thenReturn(Optional.of(admittedOp));
        assertThat(service.finishUpload(ART_ID, OWNER)).isSameAs(admittedOp);
        assertThat(admittedSpec.get().requestKey()).isEqualTo(opKey);

        // 6. appendChunk attaches cleanup exception as suppressed when compensating truncate fails
        ArtifactRecord stagingOne = transferUploadRecord(ArtifactState.STAGING, 20, 4, 1,
            new ContentDigest.Pending(), new ArtifactSubmission.NotSubmitted(), ArtifactRetention.RELEASABLE, NOW.plusSeconds(600));
        when(registry.find(ART_ID)).thenReturn(Optional.of(stagingOne));
        when(registry.appendIdempotent(org.mockito.ArgumentMatchers.eq(ART_ID), org.mockito.ArgumentMatchers.eq(1), any(), any()))
            .thenThrow(new IllegalStateException("db write failed"));
        org.mockito.Mockito.doThrow(new IllegalStateException("truncate cleanup failed")).when(payloads).truncate(ART_ID, 4L);
        byte[] chunk = new byte[]{9, 8, 7};
        Digest chunkDigest = DIGESTER.digest(chunk);
        assertThatThrownBy(() -> service.appendChunk(ART_ID, 1, chunk, chunkDigest, UploadProtocol.MCP_JSON_V1))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("db write failed")
            .satisfies(ex -> {
                assertThat(ex.getSuppressed()).hasSize(1);
                assertThat(ex.getSuppressed()[0]).hasMessage("truncate cleanup failed");
            });

        // 7. 1-arg requireVerifiedDownload succeeds on READY sealed download; failing beforeOpen predicate refuses without opening payload
        Operation completedDownload = completedDownloadOperation();
        ArtifactRecord readyDownload = downloadArtifact(ArtifactState.READY, 5L, new ContentDigest.Sealed(DIGEST));
        when(journal.find(OP_ID)).thenReturn(Optional.of(completedDownload));
        when(registry.findByOperation(OP_ID)).thenReturn(Optional.of(readyDownload));
        byte[] content = "hello".getBytes(StandardCharsets.UTF_8);
        when(payloads.open(ART_ID)).thenReturn(new PayloadRead(new InMemorySeekableChannel(content), content.length));
        try (DirectTransferService.VerifiedDownload verified = service.requireVerifiedDownload(OP_ID)) {
            assertThat(verified.artifact()).isSameAs(readyDownload);
            assertThat(verified.sha256()).isEqualTo(DIGEST);
        }

        org.mockito.Mockito.clearInvocations(payloads);
        assertThatThrownBy(() -> {
            try (DirectTransferService.VerifiedDownload _ = service.requireVerifiedDownload(OP_ID, (_, _) -> false)) {
                org.assertj.core.api.Assertions.fail("Expected RequestRefusedException");
            }
        })
            .isInstanceOfSatisfying(RequestRefusedException.class,
                ex -> assertThat(ex.code()).isEqualTo(ArtifactErrorCode.ARTIFACT_NOT_READY));
        org.mockito.Mockito.verifyNoInteractions(payloads);
    }

    private ArtifactRecord transferUploadRecord(ArtifactState state, long size, long received, int chunks,
                                                ContentDigest content, ArtifactSubmission submission, ArtifactRetention retention, Instant expiresAt) {
        ArtifactSpec spec = new ArtifactSpec(ArtifactDirection.UPLOAD, FILE_NAME, size, new ArtifactOrigin.Transfer(OWNER),
            new ArtifactDestination.Assigned(REMOTE_PATH, TARGET_ID, TARGET.revision(), BindingKind.BOUND),
            OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1, retention, Duration.ofMinutes(15), DIGEST);
        return new ArtifactRecord(ART_ID, spec, state, received, chunks, content, submission,
            new ArtifactProvenance.NoProvenance(), new ConsumeState.NotConsumed(), 1L, NOW, expiresAt);
    }

    private ArtifactRecord downloadArtifact(ArtifactState state, long size, ContentDigest content) {
        ArtifactSpec spec = new ArtifactSpec(ArtifactDirection.DOWNLOAD, FILE_NAME, size, new ArtifactOrigin.Transfer(OWNER),
            new ArtifactDestination.Assigned(REMOTE_PATH, TARGET_ID, TARGET.revision(), BindingKind.BOUND),
            OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1, ArtifactRetention.RELEASABLE, Duration.ofMinutes(15));
        return new ArtifactRecord(ART_ID, spec, state, size, 1, content, new ArtifactSubmission.SubmittedAs(OP_ID),
            new ArtifactProvenance.NoProvenance(), new ConsumeState.NotConsumed(), 1L, NOW, NOW.plusSeconds(600));
    }

    private Operation commandOperation(OwnerId owner) {
        NewOperation spec = NewOperation.of(DIGESTER, new RequestKey("cmd-key-1234567890"), owner, TARGET_ID, TARGET.revision(),
            TARGET.target().writeProfile(), new CommandInput(new CommandText("id"), new Utf8Text(""), new Utf8Text("")),
            new ConflictKey.None(), new Deadline.None());
        return Operation.admit(spec, OP_ID, NOW, Admission.of(DecisionReason.NO_MATCHING_RULE, spec.kind(), 0L));
    }

    private Operation completedDownloadOperation() {
        DownloadInput input = new DownloadInput(REMOTE_PATH, Elevation.NONE,
            new FileBinding.Bound(new FileTargetBinding(TARGET_ID, TARGET.revision())), new Utf8Text("caller"), new Utf8Text("display"));
        NewOperation spec = NewOperation.of(DIGESTER, new RequestKey("dl-key-1234567890"), OWNER, TARGET_ID, TARGET.revision(),
            TARGET.target().readProfile(), input, new ConflictKey.None(), new Deadline.None());
        Operation pending = Operation.admit(spec, OP_ID, NOW, Admission.of(DecisionReason.NO_MATCHING_RULE, spec.kind(), 0L));
        Operation queued = pending.enqueue(new StartAuthority.Owner(), NOW);
        Operation starting = queued.claim(NOW);
        Operation running = starting.markRunning(NOW);
        return running.settle(new ExecutionOutcome(
            io.github.jaeseongs95.opermand.domain.operation.ExecutionReason.EXIT,
            io.github.jaeseongs95.opermand.domain.operation.RemoteState.EXITED,
            new io.github.jaeseongs95.opermand.domain.operation.ExitStatus.NoExit(),
            io.github.jaeseongs95.opermand.domain.operation.SignalDelivery.NOT_SENT,
            io.github.jaeseongs95.opermand.domain.operation.CleanupState.COMPLETE,
            io.github.jaeseongs95.opermand.domain.operation.Reconciliation.NOT_REQUIRED,
            io.github.jaeseongs95.opermand.domain.operation.OutputState.NOT_REPORTED,
            io.github.jaeseongs95.opermand.domain.operation.CaptureState.NOT_REPORTED,
            new io.github.jaeseongs95.opermand.domain.operation.TimeoutMs.None(),
            new io.github.jaeseongs95.opermand.domain.operation.StreamCapture.NotCaptured(),
            new io.github.jaeseongs95.opermand.domain.operation.StreamCapture.NotCaptured(),
            new io.github.jaeseongs95.opermand.domain.error.ExecutionFailure.Unclassified(),
            io.github.jaeseongs95.opermand.domain.operation.ResultFlag.OK,
            List.of(),
            new CompletionEvidence.FileRead(true)), NOW);
    }

    private static io.github.jaeseongs95.opermand.domain.id.OperationIdGenerator fixedOpIds() {
        return new io.github.jaeseongs95.opermand.domain.id.OperationIdGenerator(new java.util.random.RandomGenerator() {
            @Override
            public long nextLong() {
                return 0L;
            }

            @Override
            public void nextBytes(byte[] bytes) {
                java.util.Arrays.fill(bytes, (byte) 0x33);
            }
        });
    }

    private static ResolvedTarget resolvedTarget(TargetId id, String host) {
        Target entry = new Target(id, new TargetDisplayName("Linux"), new ProfileAlias("ro"), new ProfileAlias("rw"),
            new ProfileAlias("cred"), Toggle.ON, TargetOs.LINUX, WindowsRuntime.none(),
            new CapacityOverride.Inherited(), new CapacityOverride.Inherited(), new DesktopSettings.NoDesktop());
        ConnectionProfile ro = new ConnectionProfile(host, 22, "deploy", Setting.given("SHA256:key"), Setting.unset(), AuthMethod.AGENT,
            Setting.unset(), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY);
        ConnectionProfile rw = new ConnectionProfile(host, 22, "deploy", Setting.given("SHA256:key"), Setting.unset(), AuthMethod.AGENT,
            Setting.unset(), Setting.unset(), AccessMode.READ_WRITE, TtyMode.NO_TTY);
        return ResolvedTarget.of(entry, ro, rw, DIGESTER);
    }

    private static ReadableByteChannel failingReadChannel() {
        return new ReadableByteChannel() {
            @Override
            public int read(ByteBuffer dst) throws IOException {
                throw new IOException("read failed");
            }

            @Override
            public boolean isOpen() {
                return true;
            }

            @Override
            public void close() {
            }
        };
    }

    private static final class ChunkedReadableChannel implements ReadableByteChannel {
        private final byte[] data;
        private final int maxPerRead;
        private int pos;

        ChunkedReadableChannel(byte[] data, int maxPerRead) {
            this.data = data;
            this.maxPerRead = maxPerRead;
        }

        @Override
        public int read(ByteBuffer dst) {
            if (pos >= data.length) {
                return -1;
            }
            int count = Math.min(Math.min(dst.remaining(), maxPerRead), data.length - pos);
            dst.put(data, pos, count);
            pos += count;
            return count;
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public void close() {
        }
    }

    private static final class InMemorySeekableChannel implements SeekableByteChannel {
        private final byte[] data;
        private final long reportedSize;
        private long pos;
        private boolean open = true;

        InMemorySeekableChannel(byte[] data) {
            this(data, data.length);
        }

        InMemorySeekableChannel(byte[] data, long reportedSize) {
            this.data = data;
            this.reportedSize = reportedSize;
        }

        @Override
        public int read(ByteBuffer dst) {
            if (pos >= data.length) {
                return -1;
            }
            int count = (int) Math.min(dst.remaining(), data.length - pos);
            dst.put(data, (int) pos, count);
            pos += count;
            return count;
        }

        @Override
        public int write(ByteBuffer src) {
            throw new UnsupportedOperationException();
        }

        @Override
        public long position() {
            return pos;
        }

        @Override
        public SeekableByteChannel position(long newPosition) {
            this.pos = newPosition;
            return this;
        }

        @Override
        public long size() {
            return reportedSize;
        }

        @Override
        public SeekableByteChannel truncate(long size) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean isOpen() {
            return open;
        }

        @Override
        public void close() {
            open = false;
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4375")
    @Test
    @DisplayName("Duration bounds saturate without overflow, zero-byte payloads reject rogue files, extra==0 EOF fails, and Error rolls back appended bytes")
    void durationSaturationZeroByteVerificationExtraZeroAndErrorRollback() throws Exception {
        Duration huge = Duration.ofSeconds(Long.MAX_VALUE);
        var outcome = new TransferOutcomes().notDispatched(io.github.jaeseongs95.opermand.app.remote.TransferFailureCause.DEADLINE, huge);
        assertThat(outcome.timeout()).isEqualTo(new io.github.jaeseongs95.opermand.domain.operation.TimeoutMs.After(Long.MAX_VALUE));

        var running = new io.github.jaeseongs95.opermand.app.operation.RunningExecutions();
        var activeOp = new io.github.jaeseongs95.opermand.domain.id.OperationId("0".repeat(48));
        running.register(activeOp);
        var waiterStarted = new java.util.concurrent.CountDownLatch(1);
        var waiterDone = new java.util.concurrent.CompletableFuture<Boolean>();
        Thread waiter = Thread.ofVirtual().start(() -> {
            waiterStarted.countDown();
            try {
                waiterDone.complete(running.awaitEmpty(huge));
            } catch (Throwable t) {
                waiterDone.completeExceptionally(t);
            }
        });
        assertThat(waiterStarted.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (waiter.getState() != Thread.State.TIMED_WAITING && !waiterDone.isDone() && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        running.release(activeOp);
        assertThat(waiterDone.get(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        waiter.join(5_000);
        assertThat(waiter.isAlive()).isFalse();

        // 0-byte upload: absent file (ARTIFACT_NOT_FOUND) -> EMPTY_SHA256; non-zero file or UNSAFE -> rejected
        Digest emptyDigest = DIGESTER.digest(new byte[0]);
        ArtifactRecord zeroByte = transferUploadRecord(ArtifactState.STAGING, 0L, 0L, 0,
            new ContentDigest.Pending(), new ArtifactSubmission.NotSubmitted(), ArtifactRetention.PINNED, NOW.minusSeconds(10));
        when(registry.find(ART_ID)).thenReturn(Optional.of(zeroByte));
        org.mockito.Mockito.doThrow(new RequestRefusedException(ArtifactErrorCode.ARTIFACT_NOT_FOUND)).when(payloads).length(ART_ID);
        StoredPayloadDigests digests = new StoredPayloadDigests(DIGESTER);
        assertThat(digests.hashStoredBytes(payloads, zeroByte)).isEqualTo(emptyDigest);

        org.mockito.Mockito.doReturn(0L).when(payloads).length(ART_ID);
        assertThat(digests.hashStoredBytes(payloads, zeroByte)).isEqualTo(emptyDigest);

        org.mockito.Mockito.doReturn(5L).when(payloads).length(ART_ID);
        assertThatThrownBy(() -> digests.hashStoredBytes(payloads, zeroByte))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR));

        org.mockito.Mockito.doThrow(new RequestRefusedException(ArtifactErrorCode.ARTIFACT_STORAGE_UNSAFE)).when(payloads).length(ART_ID);
        assertThatThrownBy(() -> digests.hashStoredBytes(payloads, zeroByte))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(ArtifactErrorCode.ARTIFACT_STORAGE_UNSAFE));

        // Non-empty extra == 0 EOF verification fails closed
        ArtifactRecord fiveBytes = transferUploadRecord(ArtifactState.STAGING, 5L, 5L, 1,
            new ContentDigest.Pending(), new ArtifactSubmission.NotSubmitted(), ArtifactRetention.PINNED, NOW.minusSeconds(10));
        ReadableByteChannel exactThenZeroChannel = new ReadableByteChannel() {
            private boolean sent;
            @Override public int read(ByteBuffer dst) {
                if (!sent) {
                    sent = true;
                    dst.put("12345".getBytes(StandardCharsets.UTF_8));
                    return 5;
                }
                return 0;
            }
            @Override public boolean isOpen() { return true; }
            @Override public void close() { }
        };
        when(payloads.open(ART_ID)).thenReturn(new PayloadRead(exactThenZeroChannel, 5L));
        assertThatThrownBy(() -> digests.hashStoredBytes(payloads, fiveBytes))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR));

        // Pre-commit Error rolls back appended bytes and attaches cleanup Error as suppressed
        ArtifactRecord staging = transferUploadRecord(ArtifactState.STAGING, 5L, 0L, 0,
            new ContentDigest.Pending(), new ArtifactSubmission.NotSubmitted(), ArtifactRetention.PINNED, NOW.plusSeconds(600));
        when(registry.find(ART_ID)).thenReturn(Optional.of(staging));
        when(registry.appendIdempotent(any(), any(Integer.class), any(), any()))
            .thenThrow(new AssertionError("tx fatal error"));
        org.mockito.Mockito.doThrow(new AssertionError("cleanup error")).when(payloads).delete(ART_ID);
        assertThatThrownBy(() -> service.appendChunk(ART_ID, 0, "hello".getBytes(StandardCharsets.UTF_8), null, UploadProtocol.MCP_JSON_V1, OWNER))
            .isInstanceOfSatisfying(AssertionError.class, err -> {
                assertThat(err).hasMessageContaining("tx fatal error");
                assertThat(err.getSuppressed()).anyMatch(s -> s instanceof AssertionError && s.getMessage().contains("cleanup error"));
            });
    }
}
