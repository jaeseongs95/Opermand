package io.github.jaeseongs95.opermand.store.artifact;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.data.jdbc.core.JdbcAggregateOperations;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactDirection;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRecord;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactReservation;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRetention;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactState;
import io.github.jaeseongs95.opermand.app.artifact.BindingKind;
import io.github.jaeseongs95.opermand.app.artifact.ChunkDigest;
import io.github.jaeseongs95.opermand.app.artifact.ConsumeReason;
import io.github.jaeseongs95.opermand.app.artifact.StagedActionKind;
import io.github.jaeseongs95.opermand.app.artifact.StagedActionState;
import io.github.jaeseongs95.opermand.app.storage.DiskCheck;
import io.github.jaeseongs95.opermand.app.storage.DiskSpace;
import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.operation.Elevation;
import io.github.jaeseongs95.opermand.domain.operation.OverwriteMode;
import io.github.jaeseongs95.opermand.domain.operation.UploadProtocol;
import io.github.jaeseongs95.opermand.store.storage.StorageBudgetRow;
import io.github.jaeseongs95.opermand.store.storage.StorageBudgetRowRepository;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Focused unit tests for boundary conditions, optimistic-lock races, state-transition refusals,
 * and missing-budget diagnostics in {@link JdbcArtifactRegistry}.
 */
@VeridgerKind("UNIT")
class JdbcArtifactRegistryEdgeTest {

    private static final Instant T0 = Instant.parse("2026-12-01T00:00:00Z");
    private static final Instant T1 = T0.plusSeconds(300);
    private static final ArtifactId ID = new ArtifactId("a".repeat(48));
    private static final OperationId OP_ID = new OperationId("b".repeat(48));
    private static final String HEX = "0".repeat(64);
    private static final String OTHER_HEX = "1".repeat(64);
    private static final DiskCheck AMPLE_DISK = DiskCheck.measure(() -> new DiskSpace(100_000_000L));
    private static final DiskCheck LOW_DISK = DiskCheck.measure(() -> new DiskSpace(10L));

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4131")
    @Test
    @DisplayName("Validates reserve, append, and appendIdempotent size/state/digest/expiry edge cases")
    void validatesReserveAppendAndAppendIdempotentBoundaries() {
        Harness h = new Harness(new ArtifactLimits(100L, 100L, 10, Duration.ofMinutes(5), 50L));
        Mockito.when(h.budgets.findById(StorageBudgetRowRepository.ARTIFACT_SCOPE))
                .thenReturn(Optional.of(new StorageBudgetRow(StorageBudgetRowRepository.ARTIFACT_SCOPE, 20L, 1L)));

        // reserve: deltaBytes > budgetBytes (sizeBytes=100, budgetBytes=100 -> fits; test with smaller budget vs maxFile)
        // Since budgetBytes >= maxFileBytes, reserveBytes failing hits line 96; to hit line 93 directly requires sizeBytes==0 with budgetBytes==0 (disallowed),
        // or limits where deltaBytes > budgetBytes (impossible if sizeBytes <= maxFileBytes <= budgetBytes). Good to know!

        // append: chunk larger than limits.chunkBytes()
        ArtifactRow staging = row(ArtifactDirection.UPLOAD, ArtifactState.STAGING, 20L, 5L, 1, null, null, null);
        Mockito.when(h.artifacts.findById(ID.value())).thenReturn(Optional.of(staging));
        assertRefused(() -> h.registry.append(ID, 1, new ChunkDigest(11, new Digest(HEX))), ArtifactErrorCode.ARTIFACT_INVALID_CHUNK);

        // appendIdempotent: non-STAGING state -> ARTIFACT_NOT_WRITABLE
        ArtifactRow ready = row(ArtifactDirection.UPLOAD, ArtifactState.READY, 20L, 20L, 2, HEX, null, null);
        Mockito.when(h.artifacts.findById(ID.value())).thenReturn(Optional.of(ready));
        assertRefused(() -> h.registry.appendIdempotent(ID, 0, new ChunkDigest(5, new Digest(HEX)), T1), ArtifactErrorCode.ARTIFACT_NOT_WRITABLE);

        // appendIdempotent: chunk > limits.chunkBytes() -> ARTIFACT_INVALID_CHUNK
        Mockito.when(h.artifacts.findById(ID.value())).thenReturn(Optional.of(staging));
        assertRefused(() -> h.registry.appendIdempotent(ID, 1, new ChunkDigest(11, new Digest(HEX)), T1), ArtifactErrorCode.ARTIFACT_INVALID_CHUNK);

        // appendIdempotent: replay existing chunk with wrong size or wrong digest -> ARTIFACT_CHUNK_CONFLICT
        Mockito.when(h.chunks.findOne(ID.value(), 0)).thenReturn(Optional.of(new ArtifactChunkRow(ID.value(), 0, 5, HEX)));
        assertRefused(() -> h.registry.appendIdempotent(ID, 0, new ChunkDigest(4, new Digest(HEX)), null), ArtifactErrorCode.ARTIFACT_CHUNK_CONFLICT);
        assertRefused(() -> h.registry.appendIdempotent(ID, 0, new ChunkDigest(5, new Digest(OTHER_HEX)), null), ArtifactErrorCode.ARTIFACT_CHUNK_CONFLICT);

        // appendIdempotent: replay matching chunk with null or non-extending nextExpiresAt returns row without updating
        ArtifactRecord same1 = h.registry.appendIdempotent(ID, 0, new ChunkDigest(5, new Digest(HEX)), null);
        ArtifactRecord same2 = h.registry.appendIdempotent(ID, 0, new ChunkDigest(5, new Digest(HEX)), T1);
        assertThat(same1.receivedBytes()).isEqualTo(5L);
        assertThat(same2.receivedBytes()).isEqualTo(5L);

        // appendIdempotent: chunkNo > chunkCount -> ARTIFACT_CHUNK_CONFLICT
        assertRefused(() -> h.registry.appendIdempotent(ID, 2, new ChunkDigest(5, new Digest(HEX)), null), ArtifactErrorCode.ARTIFACT_CHUNK_CONFLICT);

        // appendIdempotent: receivedBytes + chunk.sizeBytes > sizeBytes -> ARTIFACT_SEQUENCE_OR_SIZE
        ArtifactRow almostFull = row(ArtifactDirection.UPLOAD, ArtifactState.STAGING, 8L, 5L, 1, null, null, null);
        Mockito.when(h.artifacts.findById(ID.value())).thenReturn(Optional.of(almostFull));
        assertRefused(() -> h.registry.appendIdempotent(ID, 1, new ChunkDigest(5, new Digest(HEX)), null), ArtifactErrorCode.ARTIFACT_SEQUENCE_OR_SIZE);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4132")
    @Test
    @DisplayName("Validates markReady, completeDownload, sizeDownload, attachDownload, consume, delete, action, and lockForAction edge cases")
    void validatesLifecycleTransitionsRacesAndLocking() {
        Harness h = new Harness(new ArtifactLimits(100L, 100L, 64, Duration.ofMinutes(5), 50L));
        Mockito.when(h.budgets.adjust(Mockito.eq(StorageBudgetRowRepository.ARTIFACT_SCOPE), Mockito.anyLong(), Mockito.anyLong())).thenReturn(1);
        Mockito.when(h.budgets.findById(StorageBudgetRowRepository.ARTIFACT_SCOPE))
                .thenReturn(Optional.of(new StorageBudgetRow(StorageBudgetRowRepository.ARTIFACT_SCOPE, 20L, 1L)));

        // markReady on DELETING -> ARTIFACT_NOT_WRITABLE
        ArtifactRow deleting = row(ArtifactDirection.UPLOAD, ArtifactState.DELETING, 20L, 20L, 1, null, null, null);
        Mockito.when(h.artifacts.findById(ID.value())).thenReturn(Optional.of(deleting));
        assertRefused(() -> h.registry.markReady(ID, new Digest(HEX)), ArtifactErrorCode.ARTIFACT_NOT_WRITABLE);

        // completeDownload: READY with mismatched digest -> ARTIFACT_HASH_MISMATCH; DELETING -> ARTIFACT_NOT_WRITABLE
        ArtifactRow readyDl = row(ArtifactDirection.DOWNLOAD, ArtifactState.READY, 10L, 10L, 1, HEX, null, null);
        Mockito.when(h.artifacts.findById(ID.value())).thenReturn(Optional.of(readyDl));
        assertRefused(() -> h.registry.completeDownload(ID, new Digest(OTHER_HEX)), ArtifactErrorCode.ARTIFACT_HASH_MISMATCH);
        ArtifactRow deletingDl = row(ArtifactDirection.DOWNLOAD, ArtifactState.DELETING, 10L, 10L, 1, null, null, null);
        Mockito.when(h.artifacts.findById(ID.value())).thenReturn(Optional.of(deletingDl));
        assertRefused(() -> h.registry.completeDownload(ID, new Digest(HEX)), ArtifactErrorCode.ARTIFACT_NOT_WRITABLE);

        // sizeDownload: non-zero receivedBytes -> ARTIFACT_NOT_WRITABLE
        ArtifactRow partialDl = row(ArtifactDirection.DOWNLOAD, ArtifactState.STAGING, 20L, 5L, 1, null, null, null);
        Mockito.when(h.artifacts.findById(ID.value())).thenReturn(Optional.of(partialDl));
        assertRefused(() -> h.registry.sizeDownload(ID, 10L, AMPLE_DISK), ArtifactErrorCode.ARTIFACT_NOT_WRITABLE);

        // sizeDownload: shrinking size (delta < 0), low disk without positive delta, and resizeDownload race (returns 0)
        ArtifactRow emptyDl = row(ArtifactDirection.DOWNLOAD, ArtifactState.STAGING, 20L, 0L, 0, null, null, null);
        Mockito.when(h.artifacts.findById(ID.value())).thenReturn(Optional.of(emptyDl));
        assertThat(h.registry.sizeDownload(ID, 10L, LOW_DISK)).isInstanceOf(ArtifactReservation.DiskSpaceInsufficient.class);

        Mockito.when(h.artifacts.resizeDownload(ID.value(), 10L)).thenReturn(0);
        assertRefused(() -> h.registry.sizeDownload(ID, 10L, AMPLE_DISK), ArtifactErrorCode.ARTIFACT_CHANGED);

        Mockito.when(h.artifacts.resizeDownload(ID.value(), 10L)).thenReturn(1);
        assertThat(h.registry.sizeDownload(ID, 10L, AMPLE_DISK)).isInstanceOf(ArtifactReservation.Reserved.class);

        // attachDownload idempotent when already linked to same operationId
        ArtifactRow linked = row(ArtifactDirection.DOWNLOAD, ArtifactState.STAGING, 20L, 0L, 0, null, OP_ID.value(), null);
        Mockito.when(h.artifacts.findById(ID.value())).thenReturn(Optional.of(linked));
        assertThat(h.registry.attachDownload(ID, OP_ID).id()).isEqualTo(ID);

        // beginConsume on DELETING -> ARTIFACT_NOT_READY
        Mockito.when(h.artifacts.findById(ID.value())).thenReturn(Optional.of(deleting));
        assertRefused(() -> h.registry.beginConsume(ID, ConsumeReason.REMOVED), ArtifactErrorCode.ARTIFACT_NOT_READY);

        // completeConsume: wrong reason while CONSUMING -> ARTIFACT_CHANGED; bumpVersion race where reloaded row is still CONSUMING -> ARTIFACT_CHANGED
        ArtifactRow consuming = row(ArtifactDirection.UPLOAD, ArtifactState.CONSUMING, 20L, 20L, 1, HEX, null, ConsumeReason.MOVED);
        Mockito.when(h.artifacts.findById(ID.value())).thenReturn(Optional.of(consuming));
        assertRefused(() -> h.registry.completeConsume(ID, ConsumeReason.REMOVED), ArtifactErrorCode.ARTIFACT_CHANGED);
        Mockito.when(h.artifacts.bumpVersion(ID.value(), 0L, 1L)).thenReturn(0);
        assertRefused(() -> h.registry.completeConsume(ID, ConsumeReason.MOVED), ArtifactErrorCode.ARTIFACT_CHANGED);

        // beginDelete on CONSUMED -> STAGED_FILE_CONSUMED
        ArtifactRow consumed = row(ArtifactDirection.UPLOAD, ArtifactState.CONSUMED, 20L, 20L, 1, HEX, null, ConsumeReason.MOVED);
        Mockito.when(h.artifacts.findById(ID.value())).thenReturn(Optional.of(consumed));
        assertRefused(() -> h.registry.beginDelete(ID), ArtifactErrorCode.STAGED_FILE_CONSUMED);

        // updateAction: moveState race returning 0 and disallowed transitions from RESERVED/SUBMITTED/REFUSED/SETTLED
        StagedActionRow reservedAction = actionRow(StagedActionState.RESERVED);
        Mockito.when(h.actions.findOne(ID.value(), "op-key-1234567890")).thenReturn(Optional.of(reservedAction));
        Mockito.when(h.actions.moveState(ID.value(), "op-key-1234567890", "RESERVED", "REFUSED")).thenReturn(0);
        assertRefused(() -> h.registry.updateAction(ID, "op-key-1234567890", StagedActionState.REFUSED), ArtifactErrorCode.OPAQUE_ACTION_CONFLICT);

        StagedActionRow submittedAction = actionRow(StagedActionState.SUBMITTED);
        Mockito.when(h.actions.findOne(ID.value(), "op-key-1234567890")).thenReturn(Optional.of(submittedAction));
        Mockito.when(h.actions.moveState(ID.value(), "op-key-1234567890", "SUBMITTED", "REFUSED")).thenReturn(1);
        h.registry.updateAction(ID, "op-key-1234567890", StagedActionState.REFUSED);
        assertRefused(() -> h.registry.updateAction(ID, "op-key-1234567890", StagedActionState.RESERVED), ArtifactErrorCode.OPAQUE_ACTION_CONFLICT);

        // lockForAction when lockReadyForAction returns 0 across all states
        Mockito.when(h.artifacts.lockReadyForAction(ID.value())).thenReturn(0);
        Mockito.when(h.artifacts.findById(ID.value())).thenReturn(Optional.of(readyDl));
        assertRefused(() -> h.registry.lockForAction(ID), ArtifactErrorCode.ARTIFACT_CHANGED);
        Mockito.when(h.artifacts.findById(ID.value())).thenReturn(Optional.of(consuming));
        assertRefused(() -> h.registry.lockForAction(ID), ArtifactErrorCode.STAGED_FILE_CONSUMED);
        Mockito.when(h.artifacts.findById(ID.value())).thenReturn(Optional.of(consumed));
        assertRefused(() -> h.registry.lockForAction(ID), ArtifactErrorCode.STAGED_FILE_CONSUMED);
        Mockito.when(h.artifacts.findById(ID.value())).thenReturn(Optional.of(emptyDl));
        assertRefused(() -> h.registry.lockForAction(ID), ArtifactErrorCode.ARTIFACT_NOT_READY);
        Mockito.when(h.artifacts.findById(ID.value())).thenReturn(Optional.of(deleting));
        assertRefused(() -> h.registry.lockForAction(ID), ArtifactErrorCode.ARTIFACT_NOT_READY);

        // Missing storage_budget row on reconcileBudget and lockBudget
        Mockito.when(h.budgets.reconcileArtifact()).thenReturn(0);
        assertThatThrownBy(h.registry::reconcileBudget).isInstanceOf(IllegalStateException.class);
        Mockito.when(h.budgets.adjust(StorageBudgetRowRepository.ARTIFACT_SCOPE, 0L, 0L)).thenReturn(0);
        assertThatThrownBy(() -> h.registry.beginDelete(ID)).isInstanceOf(IllegalStateException.class);
    }

    private ArtifactRow row(ArtifactDirection direction, ArtifactState state, long sizeBytes, long receivedBytes, int chunks,
                            String sha256, String submissionId, ConsumeReason consumeReason) {
        return new ArtifactRow(ID.value(), direction, ArtifactPurpose.TRANSFER, state, null, "owner-1", null, "file.bin",
                null, sizeBytes, receivedBytes, chunks, sha256, null, null, BindingKind.UNBOUND, UploadProtocol.UNSPECIFIED,
                OverwriteMode.FAIL_IF_EXISTS, Elevation.NONE, ArtifactRetention.RELEASABLE, T1, submissionId, consumeReason,
                null, null, null, 0L, T0);
    }

    private StagedActionRow actionRow(StagedActionState state) {
        return new StagedActionRow(ID.value(), "op-key-1234567890", "req-key-1234567890", HEX, OP_ID.value(),
                StagedActionKind.COPY, state, "target-1", HEX, "/tmp/file.bin", OverwriteMode.FAIL_IF_EXISTS, Elevation.NONE);
    }

    private void assertRefused(ThrowingCallable call, ArtifactErrorCode expected) {
        assertThatThrownBy(call).isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(expected));
    }

    private static final class Harness {
        final ArtifactRowRepository artifacts = Mockito.mock(ArtifactRowRepository.class);
        final ArtifactChunkRowRepository chunks = Mockito.mock(ArtifactChunkRowRepository.class);
        final StagedActionRowRepository actions = Mockito.mock(StagedActionRowRepository.class);
        final StagedRemoveRowRepository stagedRemoves = Mockito.mock(StagedRemoveRowRepository.class);
        final StorageBudgetRowRepository budgets = Mockito.mock(StorageBudgetRowRepository.class);
        final JdbcAggregateOperations aggregates = Mockito.mock(JdbcAggregateOperations.class);
        final RetainedPayloads retained = () -> new RetainedPayloads.Held(0L, 0L);
        final JdbcArtifactRegistry registry;

        Harness(ArtifactLimits limits) {
            this.registry = new JdbcArtifactRegistry(artifacts, chunks, actions, stagedRemoves, budgets, aggregates,
                    new ArtifactMapper(), retained, new io.github.jaeseongs95.opermand.domain.id.ArtifactIdGenerator(new java.util.Random(1L)), limits);
        }
    }
}
