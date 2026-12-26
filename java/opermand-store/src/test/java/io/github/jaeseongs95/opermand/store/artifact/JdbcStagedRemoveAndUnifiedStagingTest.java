package io.github.jaeseongs95.opermand.store.artifact;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactDestination;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactDirection;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactOrigin;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRecord;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRetention;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactSpec;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactState;
import io.github.jaeseongs95.opermand.app.artifact.ChunkDigest;
import io.github.jaeseongs95.opermand.app.artifact.ConsumeReason;
import io.github.jaeseongs95.opermand.app.artifact.ContentDigest;
import io.github.jaeseongs95.opermand.app.artifact.ReleaseReason;
import io.github.jaeseongs95.opermand.app.artifact.StagedRemoveRecord;
import io.github.jaeseongs95.opermand.app.artifact.StagedRemoveState;
import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.file.FileName;
import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
import io.github.jaeseongs95.opermand.domain.id.ArtifactUuid;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.operation.Elevation;
import io.github.jaeseongs95.opermand.domain.operation.OverwriteMode;
import io.github.jaeseongs95.opermand.domain.operation.UploadProtocol;
import io.github.jaeseongs95.opermand.store.StoreTest;
import io.github.jaeseongs95.opermand.store.TestSavepoints;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/** Store-level verification for {@link JdbcStagedRemoveStore} and unified staging features in {@link JdbcArtifactRegistry}. */
@VeridgerKind("INT")
@StoreTest
@Import({JdbcArtifactRegistry.class, JdbcStagedRemoveStore.class, ArtifactMapper.class, ArtifactTestStorage.class})
class JdbcStagedRemoveAndUnifiedStagingTest {

    @TestConfiguration(proxyBeanMethods = false)
    static class Limits {
        @Bean
        ArtifactLimits artifactLimits() {
            return new ArtifactLimits(ArtifactLimits.DEFAULT_BUDGET_BYTES, ArtifactLimits.MAX_FILE_BYTES, ArtifactLimits.CHUNK_BYTES,
                ArtifactLimits.UPLOAD_TTL, 0L);
        }
    }

    private final ArtifactFixtures fixtures = new ArtifactFixtures();
    private final JdbcArtifactRegistry registry;
    private final JdbcStagedRemoveStore removes;
    private final TestSavepoints savepoints;

    JdbcStagedRemoveAndUnifiedStagingTest(JdbcArtifactRegistry registry, JdbcStagedRemoveStore removes, TestSavepoints savepoints) {
        this.registry = registry;
        this.removes = removes;
        this.savepoints = savepoints;
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0635")
    @Test
    @DisplayName("declared expectedSha256 is verified on markReady, duplicate chunks are idempotent, and chunk uploads extend expiresAt")
    void unifiedStagingChecksExpectedHashAndReplaysChunks() {
        byte[] payload = {10, 20, 30, 40};
        Digest wrongDigest = fixtures.digest(new byte[] {1, 2, 3, 4});
        Digest actualDigest = fixtures.digest(payload);
        Instant t0 = fixtures.at();

        ArtifactSpec mismatchSpec = stagedSpec("mismatch-key-00001", payload.length, wrongDigest);
        ArtifactId mismatchId = fixtures.reservedId(registry.reserve(mismatchSpec, t0, ArtifactFixtures.UNLIMITED_DISK));
        assertThat(registry.find(mismatchId).orElseThrow().content()).isEqualTo(new ContentDigest.Pending());
        registry.appendIdempotent(mismatchId, 0, fixtures.chunk(payload), t0.plusSeconds(120));
        assertThatThrownBy(() -> registry.markReady(mismatchId, actualDigest))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(ArtifactErrorCode.ARTIFACT_HASH_MISMATCH));

        ArtifactSpec goodSpec = stagedSpec("good-staged-key-0001", payload.length, actualDigest);
        ArtifactId goodId = fixtures.reservedId(registry.reserve(goodSpec, t0, ArtifactFixtures.UNLIMITED_DISK));
        ChunkDigest firstChunk = fixtures.chunk(new byte[] {10, 20});
        ChunkDigest secondChunk = fixtures.chunk(new byte[] {30, 40});
        ArtifactRecord afterChunk0 = registry.appendIdempotent(goodId, 0, firstChunk, t0.plus(Duration.ofMinutes(20)));
        assertThat(afterChunk0.expiresAt()).isEqualTo(t0.plus(Duration.ofMinutes(20)));

        ArtifactRecord replayed = registry.appendIdempotent(goodId, 0, firstChunk, t0.plus(Duration.ofMinutes(25)));
        assertThat(replayed.chunkCount()).isEqualTo(1);
        assertThat(replayed.expiresAt()).isEqualTo(t0.plus(Duration.ofMinutes(25)));

        assertThatThrownBy(() -> registry.appendIdempotent(goodId, 0, secondChunk, t0.plus(Duration.ofMinutes(30))))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(ArtifactErrorCode.ARTIFACT_CHUNK_CONFLICT));

        registry.appendIdempotent(goodId, 1, secondChunk, t0.plus(Duration.ofMinutes(25)));
        ArtifactRecord ready = registry.markReady(goodId, actualDigest);
        assertThat(ready.state()).isEqualTo(ArtifactState.READY);
        assertThat(ready.content()).isEqualTo(new ContentDigest.Sealed(actualDigest));
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0636")
    @Test
    @DisplayName("staged_remove records reserve/settle lifecycle and cleans up on artifact release")
    void stagedRemoveLifecycleAndReleaseCleanup() {
        byte[] payload = {1, 2, 3};
        ArtifactSpec spec = stagedSpec("remove-key-0000001", payload.length, fixtures.digest(payload));
        ArtifactId id = fixtures.reservedId(registry.reserve(spec, fixtures.at(), ArtifactFixtures.UNLIMITED_DISK));
        Digest removeDigest = fixtures.digest(payload);

        removes.reserve(new StagedRemoveRecord(id, "remove-op-key-00001", removeDigest, StagedRemoveState.RESERVED, null));
        assertThat(removes.find(id, "remove-op-key-00001")).isPresent();
        assertThatThrownBy(() -> savepoints.run(() -> removes.reserve(
            new StagedRemoveRecord(id, "remove-op-key-00001", removeDigest, StagedRemoveState.RESERVED, null))))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(RequestErrorCode.OPERATION_KEY_CONFLICT));

        removes.markSettled(id, "remove-op-key-00001", fixtures.at().plusSeconds(5));
        assertThat(removes.find(id, "remove-op-key-00001")).get().extracting(StagedRemoveRecord::state).isEqualTo(StagedRemoveState.SETTLED);
        registry.beginConsume(id, ConsumeReason.REMOVED);
        registry.completeConsume(id, ConsumeReason.REMOVED);
        registry.release(id, ReleaseReason.EXPIRED);
        assertThat(removes.find(id, "remove-op-key-00001")).isEmpty();
        assertThat(registry.find(id)).isEmpty();
    }

    private ArtifactSpec stagedSpec(String operationKey, long size, Digest expectedSha256) {
        ArtifactUuid uuid = ArtifactUuid.parse("11111111-1111-4111-8111-" + operationKey.substring(0, 12).replace('-', '0').replaceAll("[^a-f0-9]", "a"));
        return new ArtifactSpec(ArtifactDirection.UPLOAD, new FileName("test.bin"), size,
            new ArtifactOrigin.Staged(uuid, new OwnerId("owner"), operationKey), new ArtifactDestination.Unassigned(),
            OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1, ArtifactRetention.RELEASABLE, Duration.ofMinutes(10), expectedSha256);
    }
}
