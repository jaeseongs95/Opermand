package io.github.jaeseongs95.opermand.app.file;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ReadableByteChannel;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactDestination;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactDirection;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactImporter;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactOrigin;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactPayloadStore;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactProvenance;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRecord;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRegistry;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRetention;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactSpec;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactState;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactSubmission;
import io.github.jaeseongs95.opermand.app.artifact.ChunkDigest;
import io.github.jaeseongs95.opermand.app.artifact.ConsumeReason;
import io.github.jaeseongs95.opermand.app.artifact.ConsumeState;
import io.github.jaeseongs95.opermand.app.artifact.ContentDigest;
import io.github.jaeseongs95.opermand.app.artifact.ImportResult;
import io.github.jaeseongs95.opermand.app.artifact.StagedAction;
import io.github.jaeseongs95.opermand.app.artifact.StagedActionKind;
import io.github.jaeseongs95.opermand.app.artifact.StagedActionState;
import io.github.jaeseongs95.opermand.app.artifact.StagedRemoveRecord;
import io.github.jaeseongs95.opermand.app.artifact.StagedRemoveState;
import io.github.jaeseongs95.opermand.app.artifact.StagedRemoveStore;
import io.github.jaeseongs95.opermand.app.artifact.StagingTimes;
import io.github.jaeseongs95.opermand.app.audit.AuditEvent;
import io.github.jaeseongs95.opermand.app.audit.AuditLog;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.app.maintenance.MaintenanceStore;
import io.github.jaeseongs95.opermand.app.remote.PayloadSource;
import io.github.jaeseongs95.opermand.app.storage.DiskSpace;
import io.github.jaeseongs95.opermand.app.storage.PayloadRead;
import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.file.FileBinding;
import io.github.jaeseongs95.opermand.domain.file.FileName;
import io.github.jaeseongs95.opermand.domain.file.FileTargetBinding;
import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
import io.github.jaeseongs95.opermand.domain.id.ArtifactUuid;
import io.github.jaeseongs95.opermand.domain.id.CanonicalForm;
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
import io.github.jaeseongs95.opermand.domain.operation.Elevation;
import io.github.jaeseongs95.opermand.domain.operation.NewOperation;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.operation.OverwriteMode;
import io.github.jaeseongs95.opermand.domain.operation.UploadInput;
import io.github.jaeseongs95.opermand.domain.operation.UploadProtocol;
import io.github.jaeseongs95.opermand.domain.path.PosixRemotePath;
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
class StagedFileServiceTest {

    private static final Instant NOW = Instant.parse("2026-11-17T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Sha256Digester DIGESTER = new Sha256Digester();
    private static final OwnerId OWNER = new OwnerId("owner");
    private static final OwnerId DEVICE_OWNER = new OwnerId("device:token-1");
    private static final OwnerId OTHER_OWNER = new OwnerId("other-user");
    private static final ArtifactId ART_ID = new ArtifactId("a".repeat(48));
    private static final ArtifactId COPY_ID = new ArtifactId("b".repeat(48));
    private static final ArtifactUuid ART_UUID = fixedUuids().next();
    private static final OperationId OP_ID = new OperationId("1".repeat(48));
    private static final OperationId OTHER_OP_ID = new OperationId("2".repeat(48));
    private static final String OP_KEY = "op-key-1234567890123456";
    private static final FileName FILE_NAME = new FileName("payload.bin");
    private static final PosixRemotePath REMOTE_PATH = new PosixRemotePath("/srv/app/payload.bin");
    private static final Digest PAYLOAD_DIGEST = DIGESTER.digest("hello".getBytes(StandardCharsets.UTF_8));
    private static final Digest OTHER_DIGEST = DIGESTER.digest("other".getBytes(StandardCharsets.UTF_8));
    private static final ResolvedTarget TARGET = resolvedTarget();

    private ArtifactRegistry registry;
    private ArtifactPayloadStore payloads;
    private ArtifactImporter importer;
    private MaintenanceStore maintenance;
    private UploadAdmission admission;
    private OperationJournal journal;
    private StagedRemoveStore stagedRemoves;
    private AuditLog auditLog;
    private StagedFileService service;

    @BeforeEach
    void setUp() {
        registry = mock(ArtifactRegistry.class);
        payloads = mock(ArtifactPayloadStore.class);
        importer = mock(ArtifactImporter.class);
        maintenance = mock(MaintenanceStore.class);
        admission = mock(UploadAdmission.class);
        journal = mock(OperationJournal.class);
        stagedRemoves = mock(StagedRemoveStore.class);
        auditLog = mock(AuditLog.class);

        when(maintenance.occupied()).thenReturn(false);
        when(payloads.usable()).thenReturn(new DiskSpace(1024L * 1024L * 1024L));

        service = new StagedFileService(
            registry, payloads, importer, maintenance, admission, journal, StagingTimes.defaults(),
            fixedUuids(), fixedOpIds(), DIGESTER, CLOCK,
            providerOf(stagedRemoves), providerOf(auditLog), noOpTxManager());
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4018")
    @Test
    @DisplayName("begin rejects conflicts on fileName, size, or expectedSha256 mismatch and succeeds on idempotent retry")
    void beginHandlesIdempotentRetryAndConflicts() {
        ArtifactRecord staging = stagedRecord(OWNER, ArtifactState.STAGING, 5L, 0L, 0, new ContentDigest.Pending(),
            new ConsumeState.NotConsumed(), ArtifactRetention.RELEASABLE, NOW.plusSeconds(600), PAYLOAD_DIGEST);
        when(registry.findStagedByKey(OWNER, OP_KEY)).thenReturn(Optional.of(staging));

        assertThat(service.begin(OWNER, OP_KEY, FILE_NAME, 5L, PAYLOAD_DIGEST))
            .isEqualTo(new StagedBegin.Begun(ART_UUID));

        assertThatThrownBy(() -> service.begin(OWNER, OP_KEY, new FileName("diff.bin"), 5L, PAYLOAD_DIGEST))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(RequestErrorCode.OPERATION_KEY_CONFLICT);

        assertThatThrownBy(() -> service.begin(OWNER, OP_KEY, FILE_NAME, 99L, PAYLOAD_DIGEST))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(RequestErrorCode.OPERATION_KEY_CONFLICT);

        assertThatThrownBy(() -> service.begin(OWNER, OP_KEY, FILE_NAME, 5L, OTHER_DIGEST))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(RequestErrorCode.OPERATION_KEY_CONFLICT);

        assertThatThrownBy(() -> service.begin(OWNER, OP_KEY, FILE_NAME, 5L, null))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(RequestErrorCode.OPERATION_KEY_CONFLICT);

        ArtifactRecord ready = stagedRecord(OWNER, ArtifactState.READY, 5L, 5L, 1, new ContentDigest.Sealed(PAYLOAD_DIGEST),
            new ConsumeState.NotConsumed(), ArtifactRetention.RELEASABLE, NOW.plusSeconds(600), null);
        when(registry.findStagedByKey(OWNER, OP_KEY)).thenReturn(Optional.of(ready));

        assertThat(service.begin(OWNER, OP_KEY, FILE_NAME, 5L, PAYLOAD_DIGEST))
            .isEqualTo(new StagedBegin.Begun(ART_UUID));
        assertThatThrownBy(() -> service.begin(OWNER, OP_KEY, FILE_NAME, 5L, OTHER_DIGEST))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(RequestErrorCode.OPERATION_KEY_CONFLICT);

        // Cross-purpose collision: an existing TRANSFER artifact sharing (owner, operationKey, fileName, sizeBytes, expectedSha256)
        // must be refused with OPERATION_KEY_CONFLICT rather than failing with ClassCastException.
        ArtifactSpec transferSpec = new ArtifactSpec(ArtifactDirection.UPLOAD, FILE_NAME, 5L,
            new ArtifactOrigin.Transfer(OWNER, new RequestKey(OP_KEY)),
            new ArtifactDestination.Assigned(REMOTE_PATH, TARGET.target().id(), TARGET.revision(),
                io.github.jaeseongs95.opermand.app.artifact.BindingKind.BOUND),
            OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1, ArtifactRetention.RELEASABLE,
            Duration.ofMinutes(15), PAYLOAD_DIGEST);
        ArtifactRecord transferRow = new ArtifactRecord(COPY_ID, transferSpec, ArtifactState.STAGING, 0L, 0,
            new ContentDigest.Pending(), new ArtifactSubmission.NotSubmitted(), new ArtifactProvenance.NoProvenance(),
            new ConsumeState.NotConsumed(), 1L, NOW, NOW.plusSeconds(600));
        when(registry.findStagedByKey(OWNER, OP_KEY)).thenReturn(Optional.of(transferRow));
        assertThatThrownBy(() -> service.begin(OWNER, OP_KEY, FILE_NAME, 5L, PAYLOAD_DIGEST))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(RequestErrorCode.OPERATION_KEY_CONFLICT);

        // Concurrent reserve conflict: when reserve hits OPERATION_KEY_CONFLICT, re-read resolves matching staged retry
        // or rejects cross-purpose transfer / missing staged record cleanly with OPERATION_KEY_CONFLICT.
        when(registry.findStagedByKey(OWNER, OP_KEY))
            .thenReturn(Optional.empty())
            .thenReturn(Optional.of(staging));
        when(registry.reserve(any(), any(), any())).thenThrow(new RequestRefusedException(RequestErrorCode.OPERATION_KEY_CONFLICT));
        assertThat(service.begin(OWNER, OP_KEY, FILE_NAME, 5L, PAYLOAD_DIGEST))
            .isEqualTo(new StagedBegin.Begun(ART_UUID));

        when(registry.findStagedByKey(OWNER, OP_KEY))
            .thenReturn(Optional.empty())
            .thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.begin(OWNER, OP_KEY, FILE_NAME, 5L, PAYLOAD_DIGEST))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(RequestErrorCode.OPERATION_KEY_CONFLICT);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4019")
    @Test
    @DisplayName("append validates chunk bounds, prior chunk conflicts, and owner access including device tokens")
    void appendValidatesBoundsPriorChunksAndOwnership() {
        ArtifactRecord staging = stagedRecord(DEVICE_OWNER, ArtifactState.STAGING, 10L, 5L, 1, new ContentDigest.Pending(),
            new ConsumeState.NotConsumed(), ArtifactRetention.RELEASABLE, NOW.plusSeconds(600), null);
        when(registry.findStaged(ART_UUID)).thenReturn(Optional.of(staging));

        byte[] empty = new byte[0];
        assertThatThrownBy(() -> service.append(OWNER, ART_UUID, 1, empty, DIGESTER.digest(empty)))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.INVALID_ARTIFACT_CHUNK);

        byte[] oversized = new byte[ChunkDigest.MAX_CHUNK_BYTES + 1];
        assertThatThrownBy(() -> service.append(OWNER, ART_UUID, 1, oversized, DIGESTER.digest(oversized)))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.INVALID_ARTIFACT_CHUNK);

        byte[] chunkBytes = "hello".getBytes(StandardCharsets.UTF_8);
        when(registry.chunks(ART_ID)).thenReturn(null);
        assertThatThrownBy(() -> service.append(OWNER, ART_UUID, 0, chunkBytes, PAYLOAD_DIGEST))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_CHUNK_CONFLICT);

        when(registry.chunks(ART_ID)).thenReturn(List.of());
        assertThatThrownBy(() -> service.append(OWNER, ART_UUID, 0, chunkBytes, PAYLOAD_DIGEST))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_CHUNK_CONFLICT);

        when(registry.chunks(ART_ID)).thenReturn(List.of(new ChunkDigest(5, OTHER_DIGEST)));
        assertThatThrownBy(() -> service.append(OWNER, ART_UUID, 0, chunkBytes, PAYLOAD_DIGEST))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_CHUNK_CONFLICT);

        assertThatThrownBy(() -> service.append(OTHER_OWNER, ART_UUID, 1, chunkBytes, PAYLOAD_DIGEST))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_NOT_FOUND);

        ArtifactRecord nonDevice = stagedRecord(OTHER_OWNER, ArtifactState.STAGING, 10L, 0L, 0, new ContentDigest.Pending(),
            new ConsumeState.NotConsumed(), ArtifactRetention.RELEASABLE, NOW.plusSeconds(600), null);
        when(registry.findStaged(ART_UUID)).thenReturn(Optional.of(nonDevice));
        assertThatThrownBy(() -> service.append(OWNER, ART_UUID, 0, chunkBytes, PAYLOAD_DIGEST))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_NOT_FOUND);

        ArtifactRecord nonStagedOrigin = new ArtifactRecord(ART_ID,
            new ArtifactSpec(ArtifactDirection.UPLOAD, FILE_NAME, 10L, new ArtifactOrigin.Transfer(OWNER),
                new ArtifactDestination.Unassigned(), OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1,
                ArtifactRetention.RELEASABLE, Duration.ofMinutes(15)),
            ArtifactState.STAGING, 0L, 0, new ContentDigest.Pending(), new ArtifactSubmission.NotSubmitted(),
            new ArtifactProvenance.NoProvenance(), new ConsumeState.NotConsumed(), 1L, NOW, NOW.plusSeconds(600));
        when(registry.findStaged(ART_UUID)).thenReturn(Optional.of(nonStagedOrigin));
        assertThatThrownBy(() -> service.append(OWNER, ART_UUID, 0, chunkBytes, PAYLOAD_DIGEST))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_NOT_FOUND);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4020")
    @Test
    @DisplayName("complete hashes zero-byte staged files without opening payload, handles early EOF and IO failures, and honors non-releasable retention")
    void completeHandlesZeroByteEarlyEofIoErrorAndRetention() {
        ArtifactRecord zeroByte = stagedRecord(OWNER, ArtifactState.STAGING, 0L, 0L, 0, new ContentDigest.Pending(),
            new ConsumeState.NotConsumed(), ArtifactRetention.PINNED, NOW.minusSeconds(60), null);
        ArtifactRecord zeroReady = stagedRecord(OWNER, ArtifactState.READY, 0L, 0L, 0, new ContentDigest.Sealed(DIGESTER.digest(new byte[0])),
            new ConsumeState.NotConsumed(), ArtifactRetention.PINNED, NOW.minusSeconds(60), null);
        when(registry.findStaged(ART_UUID)).thenReturn(Optional.of(zeroByte));
        when(registry.markReady(ART_ID, DIGESTER.digest(new byte[0]))).thenReturn(zeroReady);

        assertThat(service.complete(OWNER, ART_UUID)).isSameAs(zeroReady);
        org.mockito.Mockito.verify(payloads).length(ART_ID);
        org.mockito.Mockito.verify(payloads, org.mockito.Mockito.never()).open(any());

        ArtifactRecord fiveByte = stagedRecord(OWNER, ArtifactState.STAGING, 5L, 5L, 1, new ContentDigest.Pending(),
            new ConsumeState.NotConsumed(), ArtifactRetention.RELEASABLE, NOW.plusSeconds(600), null);
        when(registry.findStaged(ART_UUID)).thenReturn(Optional.of(fiveByte));
        when(payloads.open(ART_ID)).thenReturn(new PayloadRead(Channels.newChannel(new ByteArrayInputStream("hi".getBytes(StandardCharsets.UTF_8))), 2L));
        assertThatThrownBy(() -> service.complete(OWNER, ART_UUID))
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
        assertThatThrownBy(() -> service.complete(OWNER, ART_UUID))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR);

        ReadableByteChannel failingChannel = new ReadableByteChannel() {
            @Override
            public int read(ByteBuffer dst) throws IOException {
                throw new IOException("disk read error");
            }

            @Override
            public boolean isOpen() {
                return true;
            }

            @Override
            public void close() {
            }
        };
        when(payloads.open(ART_ID)).thenReturn(new PayloadRead(failingChannel, 5L));
        assertThatThrownBy(() -> service.complete(OWNER, ART_UUID))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR);

        when(payloads.open(ART_ID)).thenReturn(new PayloadRead(Channels.newChannel(new ByteArrayInputStream("123456".getBytes(StandardCharsets.UTF_8))), 6L));
        assertThatThrownBy(() -> service.complete(OWNER, ART_UUID))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR);

        ReadableByteChannel fiveThenOneChannel = new ReadableByteChannel() {
            private int calls;
            private final byte[] data = "123456".getBytes(StandardCharsets.UTF_8);

            @Override
            public int read(ByteBuffer dst) {
                if (calls == 0) {
                    calls++;
                    dst.put(data, 0, 5);
                    return 5;
                }
                if (calls == 1) {
                    calls++;
                    dst.put(data[5]);
                    return 1;
                }
                return -1;
            }

            @Override
            public boolean isOpen() {
                return true;
            }

            @Override
            public void close() {
            }
        };
        when(payloads.open(ART_ID)).thenReturn(new PayloadRead(fiveThenOneChannel, 6L));
        assertThatThrownBy(() -> service.complete(OWNER, ART_UUID))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4021")
    @Test
    @DisplayName("stat with operationKey records FILES_STAT audit event when auditLog is present and succeeds when absent")
    void statWithOperationKeyAuditsWhenPresent() {
        ArtifactRecord ready = readyRecord(5L);
        when(registry.findStaged(ART_UUID)).thenReturn(Optional.of(ready));
        when(registry.actions(ART_ID)).thenReturn(List.of());

        StagedFileView view = service.stat(OWNER, ART_UUID, OP_KEY);
        assertThat(view.artifact()).isSameAs(ready);
        verify(auditLog).append(any(AuditEvent.class));

        StagedFileService withoutOptionals = new StagedFileService(
            registry, payloads, importer, maintenance, admission, journal, StagingTimes.defaults(),
            fixedUuids(), fixedOpIds(), DIGESTER, CLOCK);
        StagedFileView viewNoAudit = withoutOptionals.stat(OWNER, ART_UUID, OP_KEY);
        assertThat(viewNoAudit.artifact()).isSameAs(ready);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4022")
    @Test
    @DisplayName("remove handles existing staged_remove records across states, digest conflict, consuming states, and absent store")
    void removeHandlesIdempotentRecordStatesAndConflicts() {
        Digest removeDigest = new CanonicalForm().field("uuid", ART_UUID.text()).field("action", "REMOVE").digest(DIGESTER);
        when(registry.actions(ART_ID)).thenReturn(List.of());

        ArtifactRecord ready = readyRecord(5L);
        when(registry.findStaged(ART_UUID)).thenReturn(Optional.of(ready));
        when(stagedRemoves.find(ART_ID, OP_KEY))
            .thenReturn(Optional.of(new StagedRemoveRecord(ART_ID, OP_KEY, OTHER_DIGEST, StagedRemoveState.RESERVED, null)));
        assertThatThrownBy(() -> service.remove(OWNER, ART_UUID, OP_KEY))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(RequestErrorCode.OPERATION_INPUT_CONFLICT);

        when(stagedRemoves.find(ART_ID, OP_KEY))
            .thenReturn(Optional.of(new StagedRemoveRecord(ART_ID, OP_KEY, removeDigest, StagedRemoveState.RESERVED, null)));

        ArtifactRecord alreadyConsumed = stagedRecord(OWNER, ArtifactState.CONSUMED, 5L, 5L, 1, new ContentDigest.Sealed(PAYLOAD_DIGEST),
            new ConsumeState.ConsumedBecause(ConsumeReason.REMOVED), ArtifactRetention.RELEASABLE, NOW.plusSeconds(600), null);
        when(registry.findStaged(ART_UUID)).thenReturn(Optional.of(alreadyConsumed));
        assertThat(service.remove(OWNER, ART_UUID, OP_KEY)).isSameAs(alreadyConsumed);

        ArtifactRecord consumingRemoved = stagedRecord(OWNER, ArtifactState.CONSUMING, 5L, 5L, 1, new ContentDigest.Sealed(PAYLOAD_DIGEST),
            new ConsumeState.Consuming(ConsumeReason.REMOVED), ArtifactRetention.RELEASABLE, NOW.plusSeconds(600), null);
        when(registry.findStaged(ART_UUID)).thenReturn(Optional.of(consumingRemoved));
        when(registry.completeConsume(ART_ID, ConsumeReason.REMOVED)).thenReturn(alreadyConsumed);
        assertThat(service.remove(OWNER, ART_UUID, OP_KEY)).isSameAs(alreadyConsumed);
        verify(stagedRemoves).markSettled(ART_ID, OP_KEY, NOW);

        ArtifactRecord staging = stagedRecord(OWNER, ArtifactState.STAGING, 5L, 0L, 0, new ContentDigest.Pending(),
            new ConsumeState.NotConsumed(), ArtifactRetention.RELEASABLE, NOW.plusSeconds(600), null);
        when(registry.findStaged(ART_UUID)).thenReturn(Optional.of(staging));
        when(registry.beginConsume(ART_ID, ConsumeReason.REMOVED)).thenReturn(consumingRemoved);
        assertThat(service.remove(OWNER, ART_UUID, OP_KEY)).isSameAs(alreadyConsumed);

        when(registry.findStaged(ART_UUID)).thenReturn(Optional.of(ready));
        assertThat(service.remove(OWNER, ART_UUID, OP_KEY)).isSameAs(alreadyConsumed);

        ArtifactRecord deleting = stagedRecord(OWNER, ArtifactState.DELETING, 5L, 5L, 1, new ContentDigest.Sealed(PAYLOAD_DIGEST),
            new ConsumeState.NotConsumed(), ArtifactRetention.RELEASABLE, NOW.plusSeconds(600), null);
        when(registry.findStaged(ART_UUID)).thenReturn(Optional.of(deleting));
        assertThat(service.remove(OWNER, ART_UUID, OP_KEY)).isSameAs(alreadyConsumed);

        when(stagedRemoves.find(ART_ID, OP_KEY)).thenReturn(Optional.empty());
        ArtifactRecord consumingMoved = stagedRecord(OWNER, ArtifactState.CONSUMING, 5L, 5L, 1, new ContentDigest.Sealed(PAYLOAD_DIGEST),
            new ConsumeState.Consuming(ConsumeReason.MOVED), ArtifactRetention.RELEASABLE, NOW.plusSeconds(600), null);
        when(registry.findStaged(ART_UUID)).thenReturn(Optional.of(consumingMoved));
        assertThatThrownBy(() -> service.remove(OWNER, ART_UUID, OP_KEY))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_BUSY);

        when(registry.findStaged(ART_UUID)).thenReturn(Optional.of(consumingRemoved));
        assertThat(service.remove(OWNER, ART_UUID)).isSameAs(alreadyConsumed);

        StagedFileService noStore = new StagedFileService(
            registry, payloads, importer, maintenance, admission, journal, StagingTimes.defaults(),
            fixedUuids(), fixedOpIds(), DIGESTER, CLOCK);
        when(registry.findStaged(ART_UUID)).thenReturn(Optional.of(staging));
        assertThat(noStore.remove(OWNER, ART_UUID, OP_KEY)).isSameAs(alreadyConsumed);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4023")
    @Test
    @DisplayName("place handles concurrent OPAQUE_ACTION_CONFLICT fallback, move busy checks, non-UploadInput adoption, and zero-byte copy")
    void placeHandlesConcurrencyFallbackBusyChecksAndAdoption() {
        ArtifactRecord ready = readyRecord(0L);
        StagedPlacementRequest copyReq = placementRequest(StagedActionKind.COPY);
        StagedPlacementRequest moveReq = placementRequest(StagedActionKind.MOVE);
        Digest copyInputDigest = inputDigest(copyReq);

        when(registry.findStaged(ART_UUID)).thenReturn(Optional.of(ready));
        when(stagedRemoves.find(ART_ID, OP_KEY)).thenReturn(Optional.empty());

        StagedAction winningAction = action(OP_KEY, StagedActionKind.COPY, StagedActionState.RESERVED, copyInputDigest);
        when(registry.actions(ART_ID)).thenReturn(List.of()).thenReturn(List.of()).thenReturn(List.of(winningAction));
        doThrow(new RequestRefusedException(ArtifactErrorCode.OPAQUE_ACTION_CONFLICT)).when(registry).addAction(any());
        Operation nonUploadOp = commandOperation(winningAction.requestKey());
        when(journal.findByRequestKey(winningAction.requestKey())).thenReturn(Optional.of(nonUploadOp));

        StagedPlacement adopted = service.place(copyReq);
        assertThat(adopted).isEqualTo(new StagedPlacement.Placed(OP_ID, StagedActionState.SUBMITTED));
        verify(registry, never()).submit(any(), any());
        verify(registry).updateAction(ART_ID, OP_KEY, StagedActionState.SUBMITTED);

        when(registry.actions(ART_ID)).thenReturn(List.of()).thenReturn(List.of()).thenReturn(List.of());
        assertThatThrownBy(() -> service.place(copyReq))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.OPAQUE_ACTION_CONFLICT);

        doThrow(new RequestRefusedException(ArtifactErrorCode.ARTIFACT_BUSY)).when(registry).addAction(any());
        assertThatThrownBy(() -> service.place(copyReq))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_BUSY);

        doNothing().when(registry).addAction(any());
        StagedAction openMove = action("other-op-key-1234567890", StagedActionKind.MOVE, StagedActionState.RESERVED, copyInputDigest);
        when(registry.actions(ART_ID)).thenReturn(List.of()).thenReturn(List.of(openMove));
        assertThatThrownBy(() -> service.place(copyReq))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_BUSY);

        StagedAction reservedCopy = action("other-op-key-1234567890", StagedActionKind.COPY, StagedActionState.RESERVED, copyInputDigest);
        when(registry.actions(ART_ID)).thenReturn(List.of()).thenReturn(List.of(reservedCopy));
        assertThatThrownBy(() -> service.place(moveReq))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_BUSY);

        StagedAction settledMove = action("other-op-key-1234567890", StagedActionKind.MOVE, StagedActionState.SETTLED, copyInputDigest);
        when(registry.actions(ART_ID)).thenReturn(List.of()).thenReturn(List.of(settledMove));
        ArtifactRecord copyRecord = copyRecord(0L);
        when(importer.importStream(any(), any(), any())).thenAnswer(inv -> {
            PayloadSource src = inv.getArgument(1);
            try (PayloadRead pr = src.open()) {
                assertThat(pr.size()).isEqualTo(0L);
            }
            return new ImportResult.Imported(copyRecord);
        });
        when(admission.admit(any(), eq(OP_ID))).thenReturn(OP_ID);
        assertThat(service.place(copyReq)).isEqualTo(new StagedPlacement.Placed(OP_ID, StagedActionState.SUBMITTED));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4024")
    @Test
    @DisplayName("place afterFailure covers import failure, operation id conflict, journal adoption, adoption failure, refuse failure, and discard failure")
    void placeAfterFailureCoversAllRecoveryBranches() {
        ArtifactRecord ready = readyRecord(5L);
        StagedPlacementRequest copyReq = placementRequest(StagedActionKind.COPY);
        when(registry.findStaged(ART_UUID)).thenReturn(Optional.of(ready));
        when(stagedRemoves.find(ART_ID, OP_KEY)).thenReturn(Optional.empty());
        when(registry.actions(ART_ID)).thenReturn(List.of());
        when(journal.findByRequestKey(any())).thenReturn(Optional.empty());

        when(importer.importStream(any(), any(), any())).thenReturn(new ImportResult.Failed(ImportResult.Reason.DIGEST_MISMATCH));
        assertThatThrownBy(() -> service.place(copyReq))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.STAGED_FILE_CHANGED);

        ArtifactRecord copyRecord = copyRecord(5L);
        when(importer.importStream(any(), any(), any())).thenReturn(new ImportResult.Imported(copyRecord));
        when(admission.admit(any(), eq(OP_ID))).thenReturn(OTHER_OP_ID);
        doThrow(new IllegalStateException("refuse failed")).when(registry).updateAction(ART_ID, OP_KEY, StagedActionState.REFUSED);
        doThrow(new IllegalStateException("discard failed")).when(registry).beginDelete(COPY_ID);
        assertThatThrownBy(() -> service.place(copyReq))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(RequestErrorCode.OPERATION_KEY_CONFLICT);

        doNothing().when(registry).updateAction(any(), any(), any());
        when(registry.beginDelete(any())).thenReturn(copyRecord);
        RequestKey expectedReqKey = new RequestKey("opaque:" + DIGESTER.digestUtf8(OWNER.value() + "\0" + OP_KEY).hex());
        Operation acceptedUpload = uploadOperation(expectedReqKey);
        when(admission.admit(any(), eq(OP_ID))).thenThrow(new IllegalStateException("timeout after commit"));
        when(journal.findByRequestKey(expectedReqKey)).thenReturn(Optional.of(acceptedUpload));

        assertThat(service.place(copyReq)).isEqualTo(new StagedPlacement.Placed(OP_ID, StagedActionState.SUBMITTED));
        verify(registry).submit(COPY_ID, OP_ID);

        doThrow(new IllegalStateException("adopt db error")).when(registry).updateAction(ART_ID, OP_KEY, StagedActionState.SUBMITTED);
        assertThat(service.place(copyReq)).isEqualTo(new StagedPlacement.Placed(OP_ID, StagedActionState.RESERVED));

        when(journal.findByRequestKey(expectedReqKey)).thenThrow(new IllegalStateException("journal down"));
        assertThatThrownBy(() -> service.place(copyReq))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("timeout after commit")
            .satisfies(ex -> assertThat(ex.getSuppressed()).hasSize(1));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4025")
    @Test
    @DisplayName("place rejects unsealed or consumed staged files in requireUsable")
    void placeRejectsUnusableStagedFiles() {
        StagedPlacementRequest copyReq = placementRequest(StagedActionKind.COPY);
        when(stagedRemoves.find(ART_ID, OP_KEY)).thenReturn(Optional.empty());
        when(registry.actions(ART_ID)).thenReturn(List.of());

        ArtifactRecord consuming = stagedRecord(OWNER, ArtifactState.CONSUMING, 5L, 5L, 1, new ContentDigest.Sealed(PAYLOAD_DIGEST),
            new ConsumeState.Consuming(ConsumeReason.MOVED), ArtifactRetention.RELEASABLE, NOW.plusSeconds(600), null);
        when(registry.findStaged(ART_UUID)).thenReturn(Optional.of(consuming));
        assertThatThrownBy(() -> service.place(copyReq))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.STAGED_FILE_CONSUMED);

        ArtifactRecord unsealedReady = stagedRecord(OWNER, ArtifactState.READY, 5L, 5L, 1, new ContentDigest.Pending(),
            new ConsumeState.NotConsumed(), ArtifactRetention.RELEASABLE, NOW.plusSeconds(600), null);
        when(registry.findStaged(ART_UUID)).thenReturn(Optional.of(unsealedReady));
        assertThatThrownBy(() -> service.place(copyReq))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_NOT_READY);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4026")
    @Test
    @DisplayName("recoverReservations continues past runtime errors and operationSettled handles non-final, already-refused, consuming, and digest mismatch cases")
    void recoverReservationsAndOperationSettledEdgeCases() {
        ArtifactRecord staged = readyRecord(5L);
        StagedAction failingAction = action(OP_KEY, StagedActionKind.COPY, StagedActionState.RESERVED, PAYLOAD_DIGEST);
        when(registry.holding()).thenReturn(List.of(staged));
        when(registry.actions(ART_ID)).thenReturn(List.of(failingAction));
        when(journal.findByRequestKey(failingAction.requestKey())).thenThrow(new IllegalStateException("db unavailable"));

        assertThat(service.recoverReservations()).isZero();

        StagedAction refusedAction = action(OP_KEY, StagedActionKind.MOVE, StagedActionState.REFUSED, PAYLOAD_DIGEST);
        when(registry.actionOf(OP_ID)).thenReturn(Optional.of(refusedAction));
        when(registry.find(ART_ID)).thenReturn(Optional.of(staged));
        service.operationSettled(OP_ID, OperationState.COMPLETED, new CompletionEvidence.FilePublished(NOW, PAYLOAD_DIGEST));
        verify(registry, never()).completeConsume(any(), any());

        StagedAction submittedMove = action(OP_KEY, StagedActionKind.MOVE, StagedActionState.SUBMITTED, PAYLOAD_DIGEST);
        ArtifactRecord alreadyConsuming = stagedRecord(OWNER, ArtifactState.CONSUMING, 5L, 5L, 1, new ContentDigest.Sealed(PAYLOAD_DIGEST),
            new ConsumeState.Consuming(ConsumeReason.MOVED), ArtifactRetention.RELEASABLE, NOW.plusSeconds(600), null);
        when(registry.actionOf(OP_ID)).thenReturn(Optional.of(submittedMove));
        when(registry.find(ART_ID)).thenReturn(Optional.of(alreadyConsuming));

        service.operationSettled(OP_ID, OperationState.COMPLETED, new CompletionEvidence.FilePublished(NOW, PAYLOAD_DIGEST));
        verify(registry, never()).beginConsume(ART_ID, ConsumeReason.MOVED);
        verify(payloads).delete(ART_ID);
        verify(registry).completeConsume(ART_ID, ConsumeReason.MOVED);

        ArtifactRecord unsealed = stagedRecord(OWNER, ArtifactState.READY, 5L, 5L, 1, new ContentDigest.Pending(),
            new ConsumeState.NotConsumed(), ArtifactRetention.RELEASABLE, NOW.plusSeconds(600), null);
        when(registry.find(ART_ID)).thenReturn(Optional.of(unsealed));
        service.operationSettled(OP_ID, OperationState.COMPLETED, new CompletionEvidence.FilePublished(NOW, PAYLOAD_DIGEST));
        verify(registry, org.mockito.Mockito.times(2)).updateAction(ART_ID, OP_KEY, StagedActionState.SETTLED);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4027")
    @Test
    @DisplayName("append rejects negative sequence early and compensates payload file (delete, truncate, and suppressed cleanup failure) when registry commit throws")
    void appendRejectsNegativeSequenceAndCompensatesPayloadOnRegistryCommitFailure() {
        byte[] chunk = "hello".getBytes(StandardCharsets.UTF_8);

        // Negative sequence rejected before digest check or any registry/payload interaction
        assertThatThrownBy(() -> service.append(OWNER, ART_UUID, -1, chunk, PAYLOAD_DIGEST))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(ArtifactErrorCode.ARTIFACT_SEQUENCE_OR_SIZE);
        org.mockito.Mockito.verifyNoInteractions(payloads);

        // Chunk 0 (previousBytes == 0): DB commit failure with unchanged DB row triggers payloads.delete(ART_ID)
        ArtifactRecord stagingZero = stagedRecord(OWNER, ArtifactState.STAGING, 10L, 0L, 0, new ContentDigest.Pending(),
            new ConsumeState.NotConsumed(), ArtifactRetention.RELEASABLE, NOW.plusSeconds(600), null);
        when(registry.findStaged(ART_UUID)).thenReturn(Optional.of(stagingZero));
        when(registry.find(ART_ID)).thenReturn(Optional.of(stagingZero));
        when(registry.appendIdempotent(eq(ART_ID), eq(0), any(), any()))
            .thenAnswer(_ -> {
                throw new IllegalStateException("commit failed on chunk 0");
            });
        assertThatThrownBy(() -> service.append(OWNER, ART_UUID, 0, chunk, PAYLOAD_DIGEST))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("commit failed on chunk 0");
        verify(payloads).append(ART_ID, 0L, chunk);
        verify(payloads).delete(ART_ID);

        // Chunk 1 (previousBytes == 5): DB commit failure with unchanged DB row triggers payloads.truncate(ART_ID, 5L)
        ArtifactRecord stagingOne = stagedRecord(OWNER, ArtifactState.STAGING, 10L, 5L, 1, new ContentDigest.Pending(),
            new ConsumeState.NotConsumed(), ArtifactRetention.RELEASABLE, NOW.plusSeconds(600), null);
        when(registry.findStaged(ART_UUID)).thenReturn(Optional.of(stagingOne));
        when(registry.find(ART_ID)).thenReturn(Optional.of(stagingOne));
        when(registry.appendIdempotent(eq(ART_ID), eq(1), any(), any()))
            .thenAnswer(_ -> {
                throw new IllegalStateException("commit failed on chunk 1");
            });
        assertThatThrownBy(() -> service.append(OWNER, ART_UUID, 1, chunk, PAYLOAD_DIGEST))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("commit failed on chunk 1");
        verify(payloads).append(ART_ID, 5L, chunk);
        verify(payloads).truncate(ART_ID, 5L);

        // Cleanup failure during compensation is attached as suppressed exception while original DB failure propagates
        doThrow(new IllegalStateException("truncate io failed")).when(payloads).truncate(ART_ID, 5L);
        assertThatThrownBy(() -> service.append(OWNER, ART_UUID, 1, chunk, PAYLOAD_DIGEST))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("commit failed on chunk 1")
            .satisfies(ex -> {
                assertThat(ex.getSuppressed()).hasSize(1);
                assertThat(ex.getSuppressed()[0]).hasMessage("truncate io failed");
            });

        // If DB already committed the chunk before throwing, compensation must NOT delete or truncate committed bytes
        ArtifactRecord stagingAdvanced = stagedRecord(OWNER, ArtifactState.STAGING, 10L, 10L, 2, new ContentDigest.Pending(),
            new ConsumeState.NotConsumed(), ArtifactRetention.RELEASABLE, NOW.plusSeconds(600), null);
        when(registry.find(ART_ID)).thenReturn(Optional.of(stagingAdvanced));
        assertThatThrownBy(() -> service.append(OWNER, ART_UUID, 1, chunk, PAYLOAD_DIGEST))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("commit failed on chunk 1")
            .satisfies(ex -> assertThat(ex.getSuppressed()).isEmpty());
        verify(payloads, org.mockito.Mockito.times(1)).delete(ART_ID);
        verify(payloads, org.mockito.Mockito.times(2)).truncate(ART_ID, 5L);
    }

    private ArtifactRecord readyRecord(long sizeBytes) {
        Digest digest = sizeBytes == 0 ? DIGESTER.digest(new byte[0]) : PAYLOAD_DIGEST;
        return stagedRecord(OWNER, ArtifactState.READY, sizeBytes, sizeBytes, sizeBytes == 0 ? 0 : 1,
            new ContentDigest.Sealed(digest), new ConsumeState.NotConsumed(), ArtifactRetention.RELEASABLE, NOW.plusSeconds(600), null);
    }

    private ArtifactRecord stagedRecord(OwnerId owner, ArtifactState state, long sizeBytes, long received, int chunks,
                                        ContentDigest content, ConsumeState consume, ArtifactRetention retention, Instant expiresAt, Digest expectedSha256) {
        ArtifactSpec spec = new ArtifactSpec(ArtifactDirection.UPLOAD, FILE_NAME, sizeBytes,
            new ArtifactOrigin.Staged(ART_UUID, owner, OP_KEY), new ArtifactDestination.Unassigned(),
            OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1, retention, Duration.ofMinutes(15), expectedSha256);
        return new ArtifactRecord(ART_ID, spec, state, received, chunks, content, new ArtifactSubmission.NotSubmitted(),
            new ArtifactProvenance.NoProvenance(), consume, 1L, NOW, expiresAt);
    }

    private ArtifactRecord copyRecord(long sizeBytes) {
        Digest digest = sizeBytes == 0 ? DIGESTER.digest(new byte[0]) : PAYLOAD_DIGEST;
        ArtifactSpec spec = new ArtifactSpec(ArtifactDirection.UPLOAD, FILE_NAME, sizeBytes, new ArtifactOrigin.Transfer(),
            new ArtifactDestination.Assigned(REMOTE_PATH, TARGET.target().id(), TARGET.revision(),
                io.github.jaeseongs95.opermand.app.artifact.BindingKind.BOUND),
            OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1, ArtifactRetention.RELEASABLE, Duration.ofMinutes(15));
        return new ArtifactRecord(COPY_ID, spec, ArtifactState.READY, sizeBytes, 1, new ContentDigest.Sealed(digest),
            new ArtifactSubmission.NotSubmitted(), new ArtifactProvenance.NoProvenance(), new ConsumeState.NotConsumed(), 1L, NOW, NOW.plusSeconds(600));
    }

    private StagedPlacementRequest placementRequest(StagedActionKind kind) {
        return new StagedPlacementRequest(OWNER, ART_UUID, kind, OP_KEY, TARGET, TARGET.revision(),
            REMOTE_PATH, OverwriteMode.REPLACE, Elevation.NONE);
    }

    private Digest inputDigest(StagedPlacementRequest req) {
        return new CanonicalForm().field("uuid", req.uuid().text()).field("action", req.kind().name())
            .field("targetId", req.target().target().id().value()).field("targetRevision", req.target().revision().hex())
            .field("remotePath", req.remotePath().value()).field("overwrite", req.overwrite().name())
            .field("elevation", req.elevation().name()).digest(DIGESTER);
    }

    private StagedAction action(String key, StagedActionKind kind, StagedActionState state, Digest digest) {
        RequestKey reqKey = new RequestKey("opaque:" + DIGESTER.digestUtf8(OWNER.value() + "\0" + key).hex());
        return new StagedAction(ART_ID, key, reqKey, digest, OP_ID, kind, state,
            TARGET.target().id(), TARGET.revision(), REMOTE_PATH, OverwriteMode.REPLACE, Elevation.NONE);
    }

    private Operation commandOperation(RequestKey reqKey) {
        NewOperation spec = NewOperation.of(DIGESTER, reqKey, OWNER, TARGET.target().id(), TARGET.revision(),
            TARGET.target().writeProfile(), new CommandInput(new CommandText("id"), new Utf8Text(""), new Utf8Text("")),
            new ConflictKey.None(), new Deadline.None());
        return Operation.admit(spec, OP_ID, NOW, Admission.of(DecisionReason.NO_MATCHING_RULE, spec.kind(), 0L));
    }

    private Operation uploadOperation(RequestKey reqKey) {
        UploadInput input = new UploadInput(COPY_ID, REMOTE_PATH, FILE_NAME, 5L, PAYLOAD_DIGEST, OverwriteMode.REPLACE, Elevation.NONE,
            new FileBinding.Bound(new FileTargetBinding(TARGET.target().id(), TARGET.revision())), UploadProtocol.MCP_JSON_V1);
        NewOperation spec = NewOperation.of(DIGESTER, reqKey, OWNER, TARGET.target().id(), TARGET.revision(),
            TARGET.target().writeProfile(), input, new ConflictKey.None(), new Deadline.None());
        return Operation.admit(spec, OP_ID, NOW, Admission.of(DecisionReason.NO_MATCHING_RULE, spec.kind(), 0L));
    }

    private static io.github.jaeseongs95.opermand.domain.id.ArtifactUuidGenerator fixedUuids() {
        return new io.github.jaeseongs95.opermand.domain.id.ArtifactUuidGenerator(new java.util.random.RandomGenerator() {
            @Override
            public long nextLong() {
                return 0L;
            }

            @Override
            public void nextBytes(byte[] bytes) {
                java.util.Arrays.fill(bytes, (byte) 0x11);
            }
        });
    }

    private static io.github.jaeseongs95.opermand.domain.id.OperationIdGenerator fixedOpIds() {
        return new io.github.jaeseongs95.opermand.domain.id.OperationIdGenerator(new java.util.random.RandomGenerator() {
            @Override
            public long nextLong() {
                return 0L;
            }

            @Override
            public void nextBytes(byte[] bytes) {
                java.util.Arrays.fill(bytes, (byte) 0x11);
            }
        });
    }

    private static ResolvedTarget resolvedTarget() {
        Target entry = new Target(new TargetId("linux-1"), new TargetDisplayName("Linux"), new ProfileAlias("ro"), new ProfileAlias("rw"),
            new ProfileAlias("cred"), Toggle.ON, TargetOs.LINUX, WindowsRuntime.none(),
            new CapacityOverride.Inherited(), new CapacityOverride.Inherited(), new DesktopSettings.NoDesktop());
        ConnectionProfile ro = new ConnectionProfile("host.example", 22, "deploy", Setting.given("SHA256:key"), Setting.unset(), AuthMethod.AGENT,
            Setting.unset(), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY);
        ConnectionProfile rw = new ConnectionProfile("host.example", 22, "deploy", Setting.given("SHA256:key"), Setting.unset(), AuthMethod.AGENT,
            Setting.unset(), Setting.unset(), AccessMode.READ_WRITE, TtyMode.NO_TTY);
        return ResolvedTarget.of(entry, ro, rw, DIGESTER);
    }

    private static <T> ObjectProvider<T> providerOf(T value) {
        return new ObjectProvider<>() {
            @Override
            public T getIfAvailable() {
                return value;
            }
        };
    }

    private static PlatformTransactionManager noOpTxManager() {
        return new PlatformTransactionManager() {
            @Override
            public @NonNull TransactionStatus getTransaction(TransactionDefinition definition) {
                return new SimpleTransactionStatus();
            }

            @Override
            public void commit(@NonNull TransactionStatus status) {
            }

            @Override
            public void rollback(@NonNull TransactionStatus status) {
            }
        };
    }
}
