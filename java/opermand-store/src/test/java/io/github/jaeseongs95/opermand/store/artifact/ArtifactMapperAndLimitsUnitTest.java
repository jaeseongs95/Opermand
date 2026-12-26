package io.github.jaeseongs95.opermand.store.artifact;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactDirection;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactProvenance;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRecord;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRetention;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactState;
import io.github.jaeseongs95.opermand.app.artifact.BindingKind;
import io.github.jaeseongs95.opermand.domain.id.ArtifactUuid;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.operation.Elevation;
import io.github.jaeseongs95.opermand.domain.operation.OverwriteMode;
import io.github.jaeseongs95.opermand.domain.operation.UploadProtocol;
import io.github.jaeseongs95.opermand.store.StorageRoots;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Unit tests for {@link ArtifactMapper}, {@link ArtifactLimits}, {@link ArtifactRow}, {@link RetainedPayloads.Held}, and {@link StorageRoots}.
 */
@VeridgerKind("UNIT")
class ArtifactMapperAndLimitsUnitTest {

    private static final Instant T0 = Instant.parse("2026-12-01T00:00:00Z");
    private static final Instant T1 = T0.plusSeconds(300);
    private static final String ARTIFACT_ID = "a".repeat(48);
    private static final String DIGEST_HEX = "0".repeat(64);
    private static final String UUID_TEXT = UUID.fromString("11111111-2222-4333-8444-555555555555").toString();

    private final ArtifactMapper mapper = new ArtifactMapper();

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4124")
    @Test
    @DisplayName("ArtifactMapper rejects non-positive TTL, partial destination, and partial provenance, and maps full provenance")
    void artifactMapperValidatesRowInvariantsAndMapsProvenance() {
        // Non-positive TTL (equal and negative)
        ArtifactRow zeroTtl = row(T0, T0, null, null, null, null, null, null);
        assertThatThrownBy(() -> mapper.toRecord(zeroTtl)).isInstanceOf(IllegalStateException.class);
        ArtifactRow negativeTtl = row(T1, T0, null, null, null, null, null, null);
        assertThatThrownBy(() -> mapper.toRecord(negativeTtl)).isInstanceOf(IllegalStateException.class);

        // Partial destination combinations (1 or 2 of 3 populated)
        String[][] partialDestinations = {
            {"/tmp/a", null, null},
            {null, "target-1", null},
            {null, null, DIGEST_HEX},
            {"/tmp/a", "target-1", null},
            {"/tmp/a", null, DIGEST_HEX},
            {null, "target-1", DIGEST_HEX}
        };
        for (String[] dest : partialDestinations) {
            ArtifactRow partial = row(T0, T1, dest[0], dest[1], dest[2], null, null, null);
            assertThatThrownBy(() -> mapper.toRecord(partial)).isInstanceOf(IllegalStateException.class);
        }

        // Partial provenance combinations (1 or 2 of 3 populated)
        String[][] partialProvenances = {
            {UUID_TEXT, null, null},
            {null, "owner-1", null},
            {null, null, "b".repeat(48)},
            {UUID_TEXT, "owner-1", null},
            {UUID_TEXT, null, "b".repeat(48)},
            {null, "owner-1", "b".repeat(48)}
        };
        for (String[] prov : partialProvenances) {
            ArtifactRow partial = row(T0, T1, null, null, null, prov[0], prov[1], prov[2]);
            assertThatThrownBy(() -> mapper.toRecord(partial)).isInstanceOf(IllegalStateException.class);
        }

        // Full provenance maps to DerivedFrom
        String opId = "c".repeat(48);
        ArtifactRow withProvenance = row(T0, T1, null, null, null, UUID_TEXT, "owner-1", opId);
        ArtifactRecord record = mapper.toRecord(withProvenance);
        assertThat(record.provenance()).isEqualTo(
                new ArtifactProvenance.DerivedFrom(ArtifactUuid.parse(UUID_TEXT), new OwnerId("owner-1"), new OperationId(opId)));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4125")
    @Test
    @DisplayName("ArtifactRow.withExtendedExpiry only advances expiry when nextExpiresAt is strictly later")
    void artifactRowWithExtendedExpiryAdvancesOnlyWhenLater() {
        ArtifactRow base = row(T0, T1, null, null, null, null, null, null);

        assertThat(base.withExtendedExpiry(null, 2L).expiresAt()).isEqualTo(T1);
        assertThat(base.withExtendedExpiry(T0, 2L).expiresAt()).isEqualTo(T1);
        assertThat(base.withExtendedExpiry(T1, 2L).expiresAt()).isEqualTo(T1);
        Instant later = T1.plusSeconds(60);
        assertThat(base.withExtendedExpiry(later, 2L).expiresAt()).isEqualTo(later);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4126")
    @Test
    @DisplayName("ArtifactLimits rejects out-of-range file size, chunk size, and upload TTL bounds")
    void artifactLimitsRejectsInvalidBounds() {
        assertThatThrownBy(() -> new ArtifactLimits(ArtifactLimits.DEFAULT_BUDGET_BYTES, 0L, 1024, Duration.ofMinutes(1), 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ArtifactLimits(ArtifactLimits.DEFAULT_BUDGET_BYTES, ArtifactLimits.MAX_FILE_BYTES + 1L, 1024, Duration.ofMinutes(1), 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ArtifactLimits(ArtifactLimits.DEFAULT_BUDGET_BYTES, 1024L, 0, Duration.ofMinutes(1), 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ArtifactLimits(ArtifactLimits.DEFAULT_BUDGET_BYTES, 1024L, ArtifactLimits.CHUNK_BYTES + 1, Duration.ofMinutes(1), 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ArtifactLimits(ArtifactLimits.DEFAULT_BUDGET_BYTES, 1024L, 1024, Duration.ZERO, 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ArtifactLimits(ArtifactLimits.DEFAULT_BUDGET_BYTES, 1024L, 1024, Duration.ofSeconds(-1), 0L))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4127")
    @Test
    @DisplayName("RetainedPayloads.Held rejects negative file count or byte count")
    void retainedPayloadsHeldRejectsNegativeCounts() {
        assertThatThrownBy(() -> new RetainedPayloads.Held(-1L, 0L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RetainedPayloads.Held(0L, -1L)).isInstanceOf(IllegalArgumentException.class);
        assertThat(new RetainedPayloads.Held(0L, 0L)).isEqualTo(new RetainedPayloads.Held(0L, 0L));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4128")
    @Test
    @DisplayName("StorageRoots derives sibling folders when artifacts is named 'artifacts' and child folders otherwise")
    void storageRootsDerivesSiblingOrChildFolders() {
        Path base = Path.of("data").toAbsolutePath();
        StorageRoots named = new StorageRoots(base.resolve("artifacts"), base.resolve("outputs"));
        assertThat(named.attachments()).isEqualTo(base.resolve("attachments"));
        assertThat(named.keyring()).isEqualTo(base.resolve("keyring"));

        StorageRoots custom = new StorageRoots(base.resolve("custom-dir"), base.resolve("outputs"));
        assertThat(custom.attachments()).isEqualTo(base.resolve("custom-dir").resolve("attachments"));
        assertThat(custom.keyring()).isEqualTo(base.resolve("custom-dir").resolve("keyring"));
    }

    private ArtifactRow row(Instant createdAt, Instant expiresAt, String remotePath, String targetId, String targetRevision,
                            String provUuid, String provOwner, String provReq) {
        return new ArtifactRow(ARTIFACT_ID, ArtifactDirection.UPLOAD, ArtifactPurpose.TRANSFER, ArtifactState.STAGING, null, "owner-1",
                null, "sample.txt", remotePath, 16L, 0L, 0, null, targetId, targetRevision, BindingKind.UNBOUND, UploadProtocol.UNSPECIFIED,
                OverwriteMode.FAIL_IF_EXISTS, Elevation.NONE, ArtifactRetention.RELEASABLE, expiresAt, null, null, provUuid, provOwner,
                provReq, 0L, createdAt);
    }
}
