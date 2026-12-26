package io.github.jaeseongs95.opermand.app.artifact;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.domain.file.FileName;
import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
import io.github.jaeseongs95.opermand.domain.id.ArtifactUuid;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.Elevation;
import io.github.jaeseongs95.opermand.domain.operation.OverwriteMode;
import io.github.jaeseongs95.opermand.domain.operation.UploadProtocol;
import io.github.jaeseongs95.opermand.domain.path.PosixRemotePath;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class ArtifactModelValidationTest {

    private static final Instant NOW = Instant.parse("2026-11-17T00:00:00Z");
    private static final Sha256Digester DIGESTER = new Sha256Digester();

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3946")
    @Test
    @DisplayName("ArtifactSpec, ArtifactRecord, StagingTimes, ArtifactBudget, and ArtifactProvenance enforce invariants")
    void artifactValueTypesEnforceInvariants() {
        FileName name = new FileName("data.bin");
        ArtifactOrigin.Staged stagedOrigin = new ArtifactOrigin.Staged(new ArtifactUuid(UUID.randomUUID()), new OwnerId("owner"), "key-1234567890123456");
        ArtifactDestination.Assigned assigned = new ArtifactDestination.Assigned(new PosixRemotePath("/tmp/data.bin"),
            new TargetId("linux-1"), new TargetRevision(DIGESTER.digestUtf8("rev")), BindingKind.BOUND);

        assertThatThrownBy(() -> new ArtifactSpec(ArtifactDirection.UPLOAD, name, -1L, new ArtifactOrigin.Transfer(),
            new ArtifactDestination.Unassigned(), OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1,
            ArtifactRetention.RELEASABLE, Duration.ofMinutes(5))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ArtifactSpec(ArtifactDirection.UPLOAD, name, 10L, new ArtifactOrigin.Transfer(),
            new ArtifactDestination.Unassigned(), OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1,
            ArtifactRetention.RELEASABLE, Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ArtifactSpec(ArtifactDirection.UPLOAD, name, 10L, new ArtifactOrigin.Transfer(),
            new ArtifactDestination.Unassigned(), OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1,
            ArtifactRetention.RELEASABLE, Duration.ofSeconds(-1))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ArtifactSpec(ArtifactDirection.UPLOAD, name, 10L, stagedOrigin,
            assigned, OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1,
            ArtifactRetention.RELEASABLE, Duration.ofMinutes(5))).isInstanceOf(IllegalArgumentException.class);

        ArtifactSpec valid = new ArtifactSpec(ArtifactDirection.UPLOAD, name, 10L, new ArtifactOrigin.Transfer(),
            new ArtifactDestination.Unassigned(), OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1,
            ArtifactRetention.RELEASABLE, Duration.ofMinutes(5));
        ArtifactId id = new ArtifactId("a".repeat(48));

        assertThatThrownBy(() -> new ArtifactRecord(id, valid, ArtifactState.STAGING, -1L, 0, new ContentDigest.Pending(),
            new ArtifactSubmission.NotSubmitted(), new ArtifactProvenance.NoProvenance(), new ConsumeState.NotConsumed(), 1L, NOW, NOW.plusSeconds(60)))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ArtifactRecord(id, valid, ArtifactState.STAGING, 11L, 0, new ContentDigest.Pending(),
            new ArtifactSubmission.NotSubmitted(), new ArtifactProvenance.NoProvenance(), new ConsumeState.NotConsumed(), 1L, NOW, NOW.plusSeconds(60)))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ArtifactRecord(id, valid, ArtifactState.STAGING, 5L, -1, new ContentDigest.Pending(),
            new ArtifactSubmission.NotSubmitted(), new ArtifactProvenance.NoProvenance(), new ConsumeState.NotConsumed(), 1L, NOW, NOW.plusSeconds(60)))
            .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new StagingTimes(Duration.ZERO, Duration.ofMinutes(1))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StagingTimes(Duration.ofSeconds(-1), Duration.ofMinutes(1))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StagingTimes(Duration.ofMinutes(1), Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StagingTimes(Duration.ofMinutes(1), Duration.ofSeconds(-1))).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new ArtifactBudget(-1, 0, 0, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ArtifactBudget(1, -1, 0, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ArtifactBudget(1, 0, -1, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ArtifactBudget(1, 0, 0, -1)).isInstanceOf(IllegalArgumentException.class);
        assertThat(new ArtifactBudget(100, 30, 2, 50).remainingBytes()).isEqualTo(70);

        ArtifactProvenance.DerivedFrom derived = new ArtifactProvenance.DerivedFrom(
            new ArtifactUuid(UUID.randomUUID()), new OwnerId("owner"), new OperationId("b".repeat(48)));
        assertThat(derived.owner()).isEqualTo(new OwnerId("owner"));
    }
}
