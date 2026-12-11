package io.github.jaeseongs95.opermand.store.artifact;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

import org.springframework.stereotype.Component;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactDestination;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactOrigin;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactProvenance;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRecord;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRegistry;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactSpec;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactState;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactSubmission;
import io.github.jaeseongs95.opermand.app.artifact.BindingKind;
import io.github.jaeseongs95.opermand.app.artifact.ChunkDigest;
import io.github.jaeseongs95.opermand.app.artifact.ConsumeState;
import io.github.jaeseongs95.opermand.app.artifact.ContentDigest;
import io.github.jaeseongs95.opermand.app.artifact.StagedAction;
import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.file.FileName;
import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
import io.github.jaeseongs95.opermand.domain.id.ArtifactUuid;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.path.RemotePath;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;

/**
 * Turns the persistence records of the artifact tables into the values of the port and back (design 8.4 {@code ArtifactMapper}). The null column groups of
 * {@link ArtifactRow} become sealed values: no destination, no submission, no consumption, no provenance, a pending digest. A row whose groups are only partly
 * filled is a damaged row and is reported as {@link IllegalStateException}; the table's CHECK constrains the staged group only.
 */
@Component
public class ArtifactMapper {

    /** The new row of a reservation, in state {@code STAGING}, version 0, expiring {@code timeToLive} after {@code at}. */
    public ArtifactRow toNewRow(ArtifactId id, ArtifactSpec spec, Instant at) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(at, "at");
        ArtifactPurpose purpose = switch (spec.origin()) {
            case ArtifactOrigin.Transfer transfer -> ArtifactPurpose.TRANSFER;
            case ArtifactOrigin.Staged staged -> ArtifactPurpose.STAGED;
        };
        String publicUuid = switch (spec.origin()) {
            case ArtifactOrigin.Transfer transfer -> null;
            case ArtifactOrigin.Staged staged -> staged.publicUuid().text();
        };
        String ownerId = switch (spec.origin()) {
            case ArtifactOrigin.Transfer transfer -> {
                if (transfer.owner() != null) {
                    yield transfer.owner().value();
                }
                yield transfer.operationKey() != null ? ArtifactRegistry.ANONYMOUS_TRANSFER_KEY_OWNER.value() : null;
            }
            case ArtifactOrigin.Staged staged -> staged.owner().value();
        };
        String operationKey = switch (spec.origin()) {
            case ArtifactOrigin.Transfer transfer -> transfer.operationKey() == null ? null : checkedKey(transfer.operationKey().value());
            case ArtifactOrigin.Staged staged -> checkedKey(staged.operationKey());
        };
        String remotePath = switch (spec.destination()) {
            case ArtifactDestination.Unassigned unassigned -> null;
            case ArtifactDestination.Assigned assigned -> assigned.path().value();
        };
        String targetId = switch (spec.destination()) {
            case ArtifactDestination.Unassigned unassigned -> null;
            case ArtifactDestination.Assigned assigned -> assigned.targetId().value();
        };
        String targetRevision = switch (spec.destination()) {
            case ArtifactDestination.Unassigned unassigned -> null;
            case ArtifactDestination.Assigned assigned -> assigned.targetRevision().hex();
        };
        BindingKind binding = switch (spec.destination()) {
            case ArtifactDestination.Unassigned unassigned -> BindingKind.UNBOUND;
            case ArtifactDestination.Assigned assigned -> assigned.binding();
        };
        return new ArtifactRow(id.value(), spec.direction(), purpose, ArtifactState.STAGING, publicUuid, ownerId, operationKey, spec.fileName().value(), remotePath,
            spec.sizeBytes(), 0L, 0, spec.expectedSha256() == null ? null : spec.expectedSha256().hex(), targetId, targetRevision, binding, spec.protocol(), spec.overwrite(),
            spec.elevation(), spec.retention(), at.plus(spec.timeToLive()), null, null, null, null, null, 0L, at);
    }

    public ArtifactRecord toRecord(ArtifactRow row) {
        Objects.requireNonNull(row, "row");
        return new ArtifactRecord(new ArtifactId(row.id()), toSpec(row), row.state(), row.receivedBytes(), row.chunkCount(), toContent(row), toSubmission(row),
            toProvenance(row), toConsumption(row), row.version(), row.createdAt(), row.expiresAt());
    }

    public ArtifactChunkRow toChunkRow(ArtifactId id, int chunkNo, ChunkDigest chunk) {
        return new ArtifactChunkRow(id.value(), chunkNo, chunk.sizeBytes(), chunk.sha256().hex());
    }

    public ChunkDigest toChunk(ArtifactChunkRow row) {
        return new ChunkDigest(row.sizeBytes(), new Digest(row.sha256()));
    }

    public StagedActionRow toActionRow(StagedAction action) {
        return new StagedActionRow(action.artifactId().value(), action.operationKey(), action.requestKey().value(), action.inputDigest().hex(),
            action.requestId().value(), action.kind(), action.state(), action.targetId().value(), action.targetRevision().hex(), action.remotePath().value(),
            action.overwrite(), action.elevation());
    }

    public StagedAction toAction(StagedActionRow row) {
        return new StagedAction(new ArtifactId(row.artifactId()), row.operationKey(), new RequestKey(row.requestKey()), new Digest(row.inputDigest()),
            new OperationId(row.requestId()), row.action(), row.state(), new TargetId(row.targetId()), TargetRevision.of(row.targetRevision()),
            RemotePath.parse(row.remotePath()), row.overwriteMode(), row.elevation());
    }

    /** The operation key of a staged file has the shape of a request key (16 to 128 characters, no line break); the store is the boundary that checks it. */
    private String checkedKey(String operationKey) {
        try {
            return new RequestKey(operationKey).value();
        } catch (IllegalArgumentException e) {
            throw new RequestRefusedException(ArtifactErrorCode.INVALID_OPERATION_KEY, e);
        }
    }

    /**
     * The time-to-live is not stored: it is the distance between the two stored instants, which the columns hold to the microsecond. A row whose expiry is not after its
     * creation has no positive time-to-live, which no reservation can make (a request is at least a microsecond long: below that the two instants round to the same
     * value), so such a row is a damaged row and is reported like the other damaged rows of this mapper, as {@link IllegalStateException}, and not as the
     * {@link IllegalArgumentException} of the value that refuses it.
     */
    private ArtifactSpec toSpec(ArtifactRow row) {
        Duration timeToLive = Duration.between(row.createdAt(), row.expiresAt());
        if (timeToLive.isNegative() || timeToLive.isZero()) {
            throw new IllegalStateException("Artifact row " + row.id() + " does not expire after it was created");
        }
        Digest expected = row.state() == ArtifactState.STAGING && row.sha256() != null ? new Digest(row.sha256()) : null;
        return new ArtifactSpec(row.direction(), new FileName(row.fileName()), row.sizeBytes(), toOrigin(row), toDestination(row), row.overwriteMode(),
            row.elevation(), row.uploadProtocol(), row.retention(), timeToLive, expected);
    }

    private ArtifactOrigin toOrigin(ArtifactRow row) {
        return switch (row.purpose()) {
            case TRANSFER -> {
                OwnerId owner = row.ownerId() == null || ArtifactRegistry.ANONYMOUS_TRANSFER_KEY_OWNER.value().equals(row.ownerId())
                    ? null
                    : new OwnerId(row.ownerId());
                RequestKey key = row.operationKey() == null ? null : new RequestKey(row.operationKey());
                yield new ArtifactOrigin.Transfer(owner, key);
            }
            case STAGED -> new ArtifactOrigin.Staged(ArtifactUuid.parse(row.publicUuid()), new OwnerId(row.ownerId()), row.operationKey());
        };
    }

    private ArtifactDestination toDestination(ArtifactRow row) {
        boolean path = row.remotePath() != null;
        boolean target = row.targetId() != null;
        boolean revision = row.targetRevision() != null;
        if (!path && !target && !revision) {
            return new ArtifactDestination.Unassigned();
        }
        if (!path || !target || !revision) {
            throw new IllegalStateException("Artifact row " + row.id() + " has a partial destination");
        }
        return new ArtifactDestination.Assigned(RemotePath.parse(row.remotePath()), new TargetId(row.targetId()), TargetRevision.of(row.targetRevision()),
            row.fileTargetBinding());
    }

    private ContentDigest toContent(ArtifactRow row) {
        if (row.state() == ArtifactState.STAGING || row.sha256() == null) {
            return new ContentDigest.Pending();
        }
        return new ContentDigest.Sealed(new Digest(row.sha256()));
    }

    private ArtifactSubmission toSubmission(ArtifactRow row) {
        return row.submissionId() == null ? new ArtifactSubmission.NotSubmitted() : new ArtifactSubmission.SubmittedAs(new OperationId(row.submissionId()));
    }

    private ArtifactProvenance toProvenance(ArtifactRow row) {
        boolean source = row.provenanceSourceUuid() != null;
        boolean owner = row.provenanceOwnerId() != null;
        boolean request = row.provenanceRequestId() != null;
        if (!source && !owner && !request) {
            return new ArtifactProvenance.NoProvenance();
        }
        if (!source || !owner || !request) {
            throw new IllegalStateException("Artifact row " + row.id() + " has a partial provenance");
        }
        return new ArtifactProvenance.DerivedFrom(ArtifactUuid.parse(row.provenanceSourceUuid()), new OwnerId(row.provenanceOwnerId()),
            new OperationId(row.provenanceRequestId()));
    }

    private ConsumeState toConsumption(ArtifactRow row) {
        if (row.consumeReason() == null) {
            return new ConsumeState.NotConsumed();
        }
        return row.state() == ArtifactState.CONSUMING ? new ConsumeState.Consuming(row.consumeReason()) : new ConsumeState.ConsumedBecause(row.consumeReason());
    }
}
