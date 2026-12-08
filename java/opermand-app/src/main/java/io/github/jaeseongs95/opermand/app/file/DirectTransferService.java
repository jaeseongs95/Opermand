package io.github.jaeseongs95.opermand.app.file;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.SeekableByteChannel;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactDestination;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactDirection;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactOrigin;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactPayloadStore;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRecord;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRefusal;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRegistry;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactReservation;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRetention;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactSpec;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactState;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactSubmission;
import io.github.jaeseongs95.opermand.app.artifact.BindingKind;
import io.github.jaeseongs95.opermand.app.artifact.ChunkDigest;
import io.github.jaeseongs95.opermand.app.artifact.ContentDigest;
import io.github.jaeseongs95.opermand.app.artifact.StagingTimes;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.app.maintenance.MaintenanceStore;
import io.github.jaeseongs95.opermand.app.operation.CurrentTargets;
import io.github.jaeseongs95.opermand.app.storage.DiskCheck;
import io.github.jaeseongs95.opermand.app.storage.PayloadRead;
import io.github.jaeseongs95.opermand.domain.id.StreamDigest;
import io.github.jaeseongs95.opermand.app.target.TargetPlatformRegistry;
import io.github.jaeseongs95.opermand.domain.contract.ArtifactPage;
import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.file.FileBinding;
import io.github.jaeseongs95.opermand.domain.file.FileName;
import io.github.jaeseongs95.opermand.domain.file.FileTargetBinding;
import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.OperationIdGenerator;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.operation.ConflictKey;
import io.github.jaeseongs95.opermand.domain.operation.Deadline;
import io.github.jaeseongs95.opermand.domain.operation.DownloadInput;
import io.github.jaeseongs95.opermand.domain.operation.Elevation;
import io.github.jaeseongs95.opermand.domain.operation.NewOperation;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OperationKind;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.operation.OverwriteMode;
import io.github.jaeseongs95.opermand.domain.operation.UploadInput;
import io.github.jaeseongs95.opermand.domain.operation.UploadProtocol;
import io.github.jaeseongs95.opermand.domain.path.RemotePath;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;

/**
 * Direct target-bound upload and download artifact transfers for MCP {@code artifact-*} tools and Admin {@code /api/files/uploads*}
 * routes (Principles 4.4: transaction boundaries own {@link ArtifactRegistry} calls while file I/O runs outside transactions).
 */
@Service
public class DirectTransferService {

    private final ArtifactRegistry registry;
    private final ArtifactPayloadStore payloads;
    private final MaintenanceStore maintenance;
    private final CurrentTargets targets;
    private final TargetPlatformRegistry platforms;
    private final StagingTimes times;
    private final Digester digester;
    private final OperationIdGenerator operationIds;
    private final Clock clock;
    private final ObjectProvider<UploadAdmission> admissionProvider;
    private final ObjectProvider<OperationJournal> journalProvider;
    private final TransactionOperations readTx;
    private final TransactionOperations writeTx;
    static final int MAX_TRACKED_KEYS = 4096;

    private final Object keyCacheLock = new Object();
    private final Map<ArtifactId, RequestKey> transferKeys = new HashMap<>();
    private final Map<String, TrackedTransferKey> transferByKey = new LinkedHashMap<>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, TrackedTransferKey> eldest) {
            if (size() > MAX_TRACKED_KEYS) {
                transferKeys.remove(eldest.getValue().artifactId());
                return true;
            }
            return false;
        }
    };

    private record TrackedTransferKey(ArtifactId artifactId, RequestKey requestKey, Instant expiresAt) {
    }

    @Autowired
    public DirectTransferService(ArtifactRegistry registry, ArtifactPayloadStore payloads, MaintenanceStore maintenance, CurrentTargets targets,
                                 TargetPlatformRegistry platforms, StagingTimes times, Digester digester, OperationIdGenerator operationIds, Clock clock,
                                 ObjectProvider<UploadAdmission> admissionProvider, ObjectProvider<OperationJournal> journalProvider,
                                 PlatformTransactionManager transactionManager) {
        this(registry, payloads, maintenance, targets, platforms, times, digester, operationIds, clock, admissionProvider, journalProvider,
            readOnly(transactionManager), new TransactionTemplate(transactionManager));
    }

    public DirectTransferService(ArtifactRegistry registry, ArtifactPayloadStore payloads, MaintenanceStore maintenance, CurrentTargets targets,
                                 TargetPlatformRegistry platforms, StagingTimes times, Digester digester, OperationIdGenerator operationIds, Clock clock,
                                 UploadAdmission admission, OperationJournal journal) {
        this(registry, payloads, maintenance, targets, platforms, times, digester, operationIds, clock,
            fixedProvider(admission), fixedProvider(journal),
            TransactionOperations.withoutTransaction(), TransactionOperations.withoutTransaction());
    }

    private DirectTransferService(ArtifactRegistry registry, ArtifactPayloadStore payloads, MaintenanceStore maintenance, CurrentTargets targets,
                                  TargetPlatformRegistry platforms, StagingTimes times, Digester digester, OperationIdGenerator operationIds, Clock clock,
                                  ObjectProvider<UploadAdmission> admissionProvider, ObjectProvider<OperationJournal> journalProvider,
                                  TransactionOperations readTx, TransactionOperations writeTx) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.payloads = Objects.requireNonNull(payloads, "payloads");
        this.maintenance = Objects.requireNonNull(maintenance, "maintenance");
        this.targets = Objects.requireNonNull(targets, "targets");
        this.platforms = Objects.requireNonNull(platforms, "platforms");
        this.times = Objects.requireNonNull(times, "times");
        this.digester = Objects.requireNonNull(digester, "digester");
        this.operationIds = Objects.requireNonNull(operationIds, "operationIds");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.admissionProvider = Objects.requireNonNull(admissionProvider, "admissionProvider");
        this.journalProvider = Objects.requireNonNull(journalProvider, "journalProvider");
        this.readTx = readTx;
        this.writeTx = writeTx;
    }

    private static TransactionOperations readOnly(PlatformTransactionManager transactionManager) {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setReadOnly(true);
        return tx;
    }

    private static <T> ObjectProvider<T> fixedProvider(T instance) {
        return new ObjectProvider<>() {
            @Override
            public T getIfAvailable() {
                return instance;
            }
        };
    }

    /** Begins a direct target-bound upload transfer (optionally keyed by {@code operationKey} for idempotency). */
    public DirectBegin beginUpload(TargetId targetId, TargetRevision expectedRevision, RemotePath remotePath, FileName fileName, long sizeBytes,
                                 Digest expectedSha256, OverwriteMode overwrite, Elevation elevation, UploadProtocol protocol) {
        return beginUpload(null, null, targetId, expectedRevision, remotePath, fileName, sizeBytes, expectedSha256, overwrite, elevation, protocol);
    }

    /** Begins a direct target-bound upload transfer, preserving idempotency for {@code operationKey} when provided. */
    public DirectBegin beginUpload(RequestKey operationKey, TargetId targetId, TargetRevision expectedRevision, RemotePath remotePath, FileName fileName, long sizeBytes,
                                 Digest expectedSha256, OverwriteMode overwrite, Elevation elevation, UploadProtocol protocol) {
        return beginUpload(null, operationKey, targetId, expectedRevision, remotePath, fileName, sizeBytes, expectedSha256, overwrite, elevation, protocol);
    }

    /** Begins a direct target-bound upload transfer attributed to {@code owner}, preserving idempotency for {@code operationKey} when provided. */
    public DirectBegin beginUpload(OwnerId owner, RequestKey operationKey, TargetId targetId, TargetRevision expectedRevision, RemotePath remotePath,
                                 FileName fileName, long sizeBytes, Digest expectedSha256, OverwriteMode overwrite, Elevation elevation, UploadProtocol protocol) {
        Objects.requireNonNull(targetId, "targetId");
        Objects.requireNonNull(expectedRevision, "expectedRevision");
        Objects.requireNonNull(remotePath, "remotePath");
        Objects.requireNonNull(fileName, "fileName");
        Objects.requireNonNull(expectedSha256, "expectedSha256");
        Objects.requireNonNull(overwrite, "overwrite");
        Objects.requireNonNull(elevation, "elevation");
        Objects.requireNonNull(protocol, "protocol");
        readTx.executeWithoutResult(status -> {
            requireOpen();
            targets.requireAt(targetId, expectedRevision);
        });
        if (operationKey != null) {
            ArtifactId knownId = lookupTrackedArtifact(operationKey.value(), clock.instant());
            if (knownId != null) {
                ArtifactRecord rec = readTx.execute(status -> registry.find(knownId).orElse(null));
                if (rec != null) {
                    if (!matchesTransferBegin(rec, owner, targetId, expectedRevision, remotePath, fileName, sizeBytes, expectedSha256, overwrite, elevation, protocol)) {
                        throw new RequestRefusedException(RequestErrorCode.OPERATION_KEY_CONFLICT);
                    }
                    return new DirectBegin.Begun(rec);
                }
            }
        }
        ArtifactSpec spec = new ArtifactSpec(
            ArtifactDirection.UPLOAD,
            fileName,
            sizeBytes,
            new ArtifactOrigin.Transfer(owner),
            new ArtifactDestination.Assigned(remotePath, targetId, expectedRevision, BindingKind.BOUND),
            overwrite,
            elevation,
            protocol,
            ArtifactRetention.RELEASABLE,
            times.upload(),
            expectedSha256
        );
        DiskCheck disk = DiskCheck.measure(payloads::usable);
        ArtifactReservation reservation = Objects.requireNonNull(writeTx.execute(status -> registry.reserve(spec, clock.instant(), disk)), "reservation");
        if (reservation instanceof ArtifactReservation.Reserved reserved) {
            ArtifactRecord created = Objects.requireNonNull(readTx.execute(status -> registry.find(reserved.id()).orElseThrow()), "created");
            if (operationKey != null) {
                trackTransferKey(operationKey, created.id(), created.expiresAt(), clock.instant());
            }
            return new DirectBegin.Begun(created);
        }
        return new DirectBegin.Refused(ArtifactRefusal.of(reservation));
    }

    private ArtifactId lookupTrackedArtifact(String rawKey, Instant now) {
        synchronized (keyCacheLock) {
            pruneExpiredKeysLocked(now);
            TrackedTransferKey tracked = transferByKey.get(rawKey);
            return tracked != null ? tracked.artifactId() : null;
        }
    }

    private void trackTransferKey(RequestKey operationKey, ArtifactId artifactId, Instant expiresAt, Instant now) {
        synchronized (keyCacheLock) {
            pruneExpiredKeysLocked(now);
            if (transferByKey.putIfAbsent(operationKey.value(), new TrackedTransferKey(artifactId, operationKey, expiresAt)) == null) {
                transferKeys.putIfAbsent(artifactId, operationKey);
            }
        }
    }

    private RequestKey requestKeyFor(ArtifactId id) {
        synchronized (keyCacheLock) {
            return transferKeys.getOrDefault(id, new RequestKey("artifact:" + id.value()));
        }
    }

    private void pruneExpiredKeysLocked(Instant now) {
        Iterator<Map.Entry<String, TrackedTransferKey>> it = transferByKey.entrySet().iterator();
        while (it.hasNext()) {
            TrackedTransferKey entry = it.next().getValue();
            if (entry.expiresAt() != null && !entry.expiresAt().isAfter(now)) {
                it.remove();
                transferKeys.remove(entry.artifactId());
            }
        }
    }

    int trackedKeyCount() {
        synchronized (keyCacheLock) {
            return transferByKey.size();
        }
    }

    int trackedArtifactKeyCount() {
        synchronized (keyCacheLock) {
            return transferKeys.size();
        }
    }

    private boolean matchesTransferBegin(ArtifactRecord rec, OwnerId owner, TargetId targetId, TargetRevision expectedRevision, RemotePath remotePath,
                                         FileName fileName, long sizeBytes, Digest expectedSha256, OverwriteMode overwrite, Elevation elevation,
                                         UploadProtocol protocol) {
        if (!(rec.spec().destination() instanceof ArtifactDestination.Assigned assigned)) {
            return false;
        }
        if (owner != null && !matchesTransferOwner(rec, owner)) {
            return false;
        }
        Digest sealedOrExpected = rec.content() instanceof ContentDigest.Sealed sealed ? sealed.sha256() : rec.spec().expectedSha256();
        return rec.spec().fileName().equals(fileName)
            && rec.spec().sizeBytes() == sizeBytes
            && expectedSha256.equals(sealedOrExpected)
            && rec.spec().overwrite() == overwrite
            && rec.spec().elevation() == elevation
            && rec.spec().protocol() == protocol
            && assigned.targetId().equals(targetId)
            && assigned.targetRevision().equals(expectedRevision)
            && assigned.path().equals(remotePath);
    }

    /** Appends an upload chunk outside any write transaction, extending staging expiry idempotently on retry. */
    public ArtifactRecord appendChunk(ArtifactId id, int sequence, byte[] bytes, Digest claimedSha256, UploadProtocol expectedProtocol) {
        return appendChunk(id, sequence, bytes, claimedSha256, expectedProtocol, null);
    }

    /** Appends an upload chunk outside any write transaction, enforcing {@code requiredOwner} when non-null. */
    public ArtifactRecord appendChunk(ArtifactId id, int sequence, byte[] bytes, Digest claimedSha256, UploadProtocol expectedProtocol, OwnerId requiredOwner) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(bytes, "bytes");
        Objects.requireNonNull(expectedProtocol, "expectedProtocol");
        if (sequence < 0) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_SEQUENCE_OR_SIZE);
        }
        if (bytes.length < 1 || bytes.length > ChunkDigest.MAX_CHUNK_BYTES) {
            throw new RequestRefusedException(ArtifactErrorCode.INVALID_ARTIFACT_CHUNK);
        }
        Digest actual = digester.digest(bytes);
        if (claimedSha256 != null && !actual.equals(claimedSha256)) {
            throw new RequestRefusedException(ArtifactErrorCode.CHUNK_HASH_MISMATCH);
        }
        ArtifactRecord record = Objects.requireNonNull(readTx.execute(status -> {
            requireOpen();
            ArtifactRecord found = requireTransferUpload(id);
            if (requiredOwner != null && !matchesTransferOwner(found, requiredOwner)) {
                throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_NOT_FOUND);
            }
            return found;
        }), "record");
        if (record.spec().protocol() != expectedProtocol) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_WRONG_PROTOCOL);
        }
        if (record.state() != ArtifactState.STAGING) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_NOT_WRITABLE);
        }
        requireNotExpired(record, ArtifactErrorCode.ARTIFACT_EXPIRED);
        ChunkDigest chunk = new ChunkDigest(bytes.length, actual);
        if (sequence < record.chunkCount()) {
            List<ChunkDigest> priorChunks = readTx.execute(status -> registry.chunks(id));
            if (priorChunks == null || sequence >= priorChunks.size() || !priorChunks.get(sequence).equals(chunk)) {
                throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_CHUNK_CONFLICT);
            }
            return Objects.requireNonNull(writeTx.execute(status -> registry.appendIdempotent(id, sequence, chunk, clock.instant().plus(times.upload()))),
                "replayed");
        }
        if (sequence != record.chunkCount()) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_CHUNK_CONFLICT);
        }
        if (record.receivedBytes() + bytes.length > record.spec().sizeBytes()) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_SEQUENCE_OR_SIZE);
        }
        long previousBytes = record.receivedBytes();
        payloads.append(id, previousBytes, bytes);
        try {
            return Objects.requireNonNull(writeTx.execute(status -> registry.appendIdempotent(id, sequence, chunk, clock.instant().plus(times.upload()))),
                "appended");
        } catch (RuntimeException ex) {
            try {
                if (previousBytes == 0L) {
                    payloads.delete(id);
                } else {
                    payloads.truncate(id, previousBytes);
                }
            } catch (RuntimeException cleanupEx) {
                ex.addSuppressed(cleanupEx);
            }
            throw ex;
        }
    }

    /** Reads the status of a transfer upload and any submitted operation. */
    public TransferStatusView status(ArtifactId id) {
        return status(id, null);
    }

    /** Reads the status of a transfer upload, enforcing {@code requiredOwner} when non-null. */
    public TransferStatusView status(ArtifactId id, OwnerId requiredOwner) {
        Objects.requireNonNull(id, "id");
        return Objects.requireNonNull(readTx.execute(status -> {
            ArtifactRecord record = requireTransferUpload(id);
            Operation operation = null;
            if (record.submission() instanceof ArtifactSubmission.SubmittedAs submitted) {
                operation = requireJournal().find(submitted.operationId()).orElse(null);
            }
            if (requiredOwner != null && (!matchesTransferOwner(record, requiredOwner) || (operation != null && !requiredOwner.equals(operation.owner())))) {
                throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_NOT_FOUND);
            }
            boolean expired = record.spec().retention() == ArtifactRetention.RELEASABLE && !clock.instant().isBefore(record.expiresAt());
            return new TransferStatusView(record, operation, expired);
        }), "status");
    }

    /** Verifies SHA-256 and submits an upload operation to the queue, or returns the already-submitted operation idempotently. */
    public Operation finishUpload(ArtifactId id, OwnerId owner) {
        return finishUpload(id, owner, false);
    }

    /** Verifies SHA-256 and submits an upload operation, enforcing transfer ownership when {@code enforceOwner} is true. */
    public Operation finishUpload(ArtifactId id, OwnerId owner, boolean enforceOwner) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(owner, "owner");
        ArtifactRecord record = Objects.requireNonNull(readTx.execute(status -> {
            requireOpen();
            ArtifactRecord found = requireTransferUpload(id);
            if (enforceOwner && !matchesTransferOwner(found, owner)) {
                throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_NOT_FOUND);
            }
            return found;
        }), "record");
        if (record.submission() instanceof ArtifactSubmission.SubmittedAs submitted) {
            Operation existing = requireJournal().find(submitted.operationId())
                .orElseThrow(() -> new RequestRefusedException(ArtifactErrorCode.ARTIFACT_REQUEST_UNAVAILABLE));
            if (enforceOwner && !owner.equals(existing.owner())) {
                throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_NOT_FOUND);
            }
            return existing;
        }
        requireNotExpired(record, ArtifactErrorCode.ARTIFACT_EXPIRED);
        if (record.receivedBytes() != record.spec().sizeBytes()) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_INCOMPLETE);
        }
        if (!(record.spec().destination() instanceof ArtifactDestination.Assigned assigned)) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_INTERNAL_ERROR);
        }
        ResolvedTarget resolved = targets.requireAt(assigned.targetId(), assigned.targetRevision());
        ArtifactRecord ready = record;
        if (record.state() == ArtifactState.STAGING) {
            Digest actual = hashStoredBytes(record);
            ready = Objects.requireNonNull(writeTx.execute(status -> registry.markReady(id, actual)), "ready");
        } else if (record.state() != ArtifactState.READY) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_NOT_READY);
        }
        Digest sealedDigest = ((ContentDigest.Sealed) ready.content()).sha256();
        RequestKey requestKey = requestKeyFor(id);
        UploadInput input = new UploadInput(
            id,
            assigned.path(),
            ready.spec().fileName(),
            ready.spec().sizeBytes(),
            sealedDigest,
            ready.spec().overwrite(),
            ready.spec().elevation(),
            new FileBinding.Bound(new FileTargetBinding(resolved.target().id(), resolved.revision())),
            ready.spec().protocol()
        );
        NewOperation newOp = NewOperation.of(digester, requestKey, owner, resolved.target().id(), resolved.revision(),
            resolved.target().writeProfile(), input, new ConflictKey.Of("upload:" + digester.digestUtf8(assigned.path().value()).hex()),
            new Deadline.None());
        OperationId admitted = requireAdmission().admit(newOp, operationIds.next());
        writeTx.executeWithoutResult(status -> registry.submit(id, admitted));
        return requireJournal().find(admitted)
            .orElseThrow(() -> new RequestRefusedException(ArtifactErrorCode.ARTIFACT_REQUEST_UNAVAILABLE));
    }

    /** Reads one Base64 page of a completed download operation's artifact. */
    public ArtifactPage readDownloadPage(OperationId operationId, long offsetBytes, int maxBytes) {
        return readDownloadPage(operationId, offsetBytes, maxBytes, null);
    }

    /** Reads one Base64 page of a completed download operation's artifact, enforcing {@code requiredOwner} when non-null. */
    public ArtifactPage readDownloadPage(OperationId operationId, long offsetBytes, int maxBytes, OwnerId requiredOwner) {
        Objects.requireNonNull(operationId, "operationId");
        if (offsetBytes < 0 || maxBytes < 1 || maxBytes > ChunkDigest.MAX_CHUNK_BYTES) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_INVALID_RANGE);
        }
        record DownloadSnapshot(Operation operation, ArtifactRecord artifact) {
        }
        DownloadSnapshot snapshot = Objects.requireNonNull(readTx.execute(status -> {
            Operation op = requireJournal().find(operationId)
                .orElseThrow(() -> new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND));
            if (requiredOwner != null && !requiredOwner.equals(op.owner())) {
                throw new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND);
            }
            if (op.kind() != OperationKind.DOWNLOAD || op.state() != OperationState.COMPLETED) {
                throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_NOT_READY);
            }
            targets.requireAt(op.targetId(), op.targetRevision());
            ArtifactRecord record = registry.findByOperation(operationId)
                .orElseThrow(() -> new RequestRefusedException(ArtifactErrorCode.ARTIFACT_NOT_FOUND));
            return new DownloadSnapshot(op, record);
        }), "snapshot");
        ArtifactRecord artifact = snapshot.artifact();
        if (artifact.state() != ArtifactState.READY || !(artifact.content() instanceof ContentDigest.Sealed sealed)) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_NOT_READY);
        }
        requireNotExpired(artifact, ArtifactErrorCode.ARTIFACT_EXPIRED);
        long total = artifact.spec().sizeBytes();
        if (offsetBytes > total) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_INVALID_RANGE);
        }
        int toRead = (int) Math.min(maxBytes, total - offsetBytes);
        byte[] pageBytes = readRange(artifact.id(), offsetBytes, toRead, total);
        long nextOffset = offsetBytes + pageBytes.length;
        boolean eof = nextOffset >= total;
        return new ArtifactPage(
            operationId.value(),
            artifact.id().value(),
            artifact.spec().fileName().value(),
            ArtifactPage.BASE64_ENCODING,
            Base64.getEncoder().encodeToString(pageBytes),
            offsetBytes,
            pageBytes.length,
            nextOffset,
            total,
            sealed.sha256().hex(),
            eof,
            artifact.expiresAt().toEpochMilli()
        );
    }

    /** Finds and validates a completed download's artifact for capability download streaming. */
    public VerifiedDownload requireVerifiedDownload(OperationId operationId) {
        return requireVerifiedDownload(operationId, null);
    }

    /** Finds and validates a completed download's artifact, enforcing {@code requiredOwner} when non-null. */
    public VerifiedDownload requireVerifiedDownload(OperationId operationId, OwnerId requiredOwner) {
        Objects.requireNonNull(operationId, "operationId");
        ArtifactRecord artifact = Objects.requireNonNull(readTx.execute(status -> {
            Operation op = requireJournal().find(operationId)
                .orElseThrow(() -> new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND));
            if (requiredOwner != null && !requiredOwner.equals(op.owner())) {
                throw new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND);
            }
            if (op.kind() != OperationKind.DOWNLOAD || op.state() != OperationState.COMPLETED) {
                throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_NOT_READY);
            }
            return registry.findByOperation(operationId)
                .orElseThrow(() -> new RequestRefusedException(ArtifactErrorCode.ARTIFACT_NOT_FOUND));
        }), "artifact");
        if (artifact.state() != ArtifactState.READY || !(artifact.content() instanceof ContentDigest.Sealed sealed)) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_NOT_READY);
        }
        requireNotExpired(artifact, ArtifactErrorCode.ARTIFACT_EXPIRED);
        return new VerifiedDownload(artifact, sealed.sha256(), payloads.open(artifact.id()));
    }

    private static boolean matchesTransferOwner(ArtifactRecord record, OwnerId requiredOwner) {
        return record.spec().origin() instanceof ArtifactOrigin.Transfer transfer
            && requiredOwner.equals(transfer.owner());
    }

    /** Parses and validates a target remote path using the target's OS path syntax. */
    public RemotePath parseRemotePath(ResolvedTarget target, String rawPath) {
        try {
            return platforms.platformOf(target.target().os()).pathSyntax().path(rawPath);
        } catch (IllegalArgumentException e) {
            throw new RequestRefusedException(ArtifactErrorCode.INVALID_REMOTE_PATH, e);
        }
    }

    private ArtifactRecord requireTransferUpload(ArtifactId id) {
        ArtifactRecord record = registry.find(id)
            .orElseThrow(() -> new RequestRefusedException(ArtifactErrorCode.ARTIFACT_NOT_FOUND));
        if (!(record.spec().origin() instanceof ArtifactOrigin.Transfer) || record.spec().direction() != ArtifactDirection.UPLOAD) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_NOT_FOUND);
        }
        return record;
    }

    private void requireOpen() {
        if (maintenance.occupied()) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_MAINTENANCE);
        }
    }

    private void requireNotExpired(ArtifactRecord record, ArtifactErrorCode code) {
        if (record.spec().retention() == ArtifactRetention.RELEASABLE && !clock.instant().isBefore(record.expiresAt())) {
            throw new RequestRefusedException(code);
        }
    }

    private Digest hashStoredBytes(ArtifactRecord record) {
        StreamDigest whole = StreamDigest.sha256();
        if (record.spec().sizeBytes() == 0) {
            return whole.finishSha256();
        }
        try (PayloadRead read = payloads.open(record.id())) {
            ByteBuffer buffer = ByteBuffer.allocate(ChunkDigest.MAX_CHUNK_BYTES);
            long remaining = record.spec().sizeBytes();
            while (remaining > 0 && read.channel().read(buffer) >= 0) {
                buffer.flip();
                int take = (int) Math.min(buffer.remaining(), remaining);
                whole.update(buffer.array(), 0, take);
                remaining -= take;
                buffer.clear();
            }
        } catch (IOException e) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR, e);
        }
        return whole.finishSha256();
    }

    private byte[] readRange(ArtifactId id, long offsetBytes, int length, long totalBytes) {
        if (length == 0 || totalBytes == 0) {
            return new byte[0];
        }
        try (PayloadRead read = payloads.open(id)) {
            skipFully(read.channel(), offsetBytes);
            ByteArrayOutputStream out = new ByteArrayOutputStream(length);
            ByteBuffer buffer = ByteBuffer.allocate(Math.min(65536, length));
            int remaining = length;
            while (remaining > 0) {
                buffer.clear();
                if (buffer.capacity() > remaining) {
                    buffer.limit(remaining);
                }
                int n = read.channel().read(buffer);
                if (n <= 0) {
                    break;
                }
                buffer.flip();
                out.write(buffer.array(), 0, n);
                remaining -= n;
            }
            return out.toByteArray();
        } catch (IOException e) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_READ_UNAVAILABLE, e);
        }
    }

    private static void skipFully(ReadableByteChannel channel, long bytesToSkip) throws IOException {
        if (bytesToSkip <= 0) {
            return;
        }
        if (channel instanceof SeekableByteChannel seekable) {
            seekable.position(bytesToSkip);
            return;
        }
        ByteBuffer scratch = ByteBuffer.allocate((int) Math.min(16384L, bytesToSkip));
        long remaining = bytesToSkip;
        while (remaining > 0) {
            scratch.clear();
            if (scratch.capacity() > remaining) {
                scratch.limit((int) remaining);
            }
            int read = channel.read(scratch);
            if (read < 0) {
                break;
            }
            remaining -= read;
        }
    }

    private UploadAdmission requireAdmission() {
        UploadAdmission admission = admissionProvider.getIfAvailable();
        if (admission == null) {
            throw new RequestRefusedException(RequestErrorCode.OPERATIONS_UNAVAILABLE);
        }
        return admission;
    }

    private OperationJournal requireJournal() {
        OperationJournal journal = journalProvider.getIfAvailable();
        if (journal == null) {
            throw new RequestRefusedException(RequestErrorCode.OPERATIONS_UNAVAILABLE);
        }
        return journal;
    }

    public sealed interface DirectBegin permits DirectBegin.Begun, DirectBegin.Refused {
        record Begun(ArtifactRecord artifact) implements DirectBegin {
        }

        record Refused(ArtifactRefusal refusal) implements DirectBegin {
        }
    }

    public record TransferStatusView(ArtifactRecord artifact, Operation operation, boolean expired) {
    }

    public record VerifiedDownload(ArtifactRecord artifact, Digest sha256, PayloadRead payload) implements AutoCloseable {
        @Override
        public void close() throws IOException {
            payload.close();
        }
    }
}
