package io.github.jaeseongs95.opermand.app.artifact;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.app.storage.ReapGate;
import io.github.jaeseongs95.opermand.app.storage.ReapPermission;
import io.github.jaeseongs95.opermand.app.storage.ReapReport;
import io.github.jaeseongs95.opermand.domain.file.FileName;
import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
import io.github.jaeseongs95.opermand.domain.operation.Elevation;
import io.github.jaeseongs95.opermand.domain.operation.OverwriteMode;
import io.github.jaeseongs95.opermand.domain.operation.UploadProtocol;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class ArtifactReaperDeduplicationTest {

    private static final Instant NOW = Instant.parse("2026-12-10T00:00:00Z");

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3947")
    @Test
    @DisplayName("reap deduplicates artifacts returned by both deleting/consuming and expired lists")
    void reapDeduplicatesOverlappingArtifactIds() {
        ArtifactRegistry registry = mock(ArtifactRegistry.class);
        ArtifactPayloadStore payloads = mock(ArtifactPayloadStore.class);
        ReapGate gate = mock(ReapGate.class);
        QuarantineNotice quarantine = mock(QuarantineNotice.class);
        when(gate.permission()).thenReturn(new ReapPermission.Allowed());

        ArtifactSpec spec = new ArtifactSpec(
            ArtifactDirection.UPLOAD,
            new FileName("dup.bin"),
            10L,
            new ArtifactOrigin.Transfer(),
            new ArtifactDestination.Unassigned(),
            OverwriteMode.REPLACE,
            Elevation.NONE,
            UploadProtocol.MCP_JSON_V1,
            ArtifactRetention.RELEASABLE,
            Duration.ofMinutes(5)
        );
        ArtifactId deletingId = new ArtifactId("a".repeat(48));
        ArtifactRecord deletingRow = new ArtifactRecord(
            deletingId, spec, ArtifactState.DELETING, 0L, 0,
            new ContentDigest.Pending(), new ArtifactSubmission.NotSubmitted(),
            new ArtifactProvenance.NoProvenance(), new ConsumeState.NotConsumed(),
            1L, NOW.minusSeconds(600), NOW.minusSeconds(60)
        );
        ArtifactId consumingId = new ArtifactId("b".repeat(48));
        ArtifactRecord consumingRow = new ArtifactRecord(
            consumingId, spec, ArtifactState.CONSUMING, 0L, 0,
            new ContentDigest.Pending(), new ArtifactSubmission.NotSubmitted(),
            new ArtifactProvenance.NoProvenance(), new ConsumeState.Consuming(ConsumeReason.MOVED),
            1L, NOW.minusSeconds(600), NOW.minusSeconds(60)
        );

        when(registry.deleting()).thenReturn(List.of(deletingRow));
        when(registry.consuming()).thenReturn(List.of(consumingRow));
        when(registry.expired(NOW)).thenReturn(List.of(deletingRow, consumingRow));
        when(registry.beginDeleteIfPresent(deletingId)).thenReturn(true);

        ArtifactReaper reaper = new ArtifactReaper(registry, payloads, gate, Clock.fixed(NOW, ZoneOffset.UTC), quarantine);
        ReapReport report = reaper.reap();

        assertThat(report).isEqualTo(new ReapReport.Reaped(2, 0));
        verify(payloads, times(1)).delete(deletingId);
        verify(registry, times(1)).release(deletingId, ReleaseReason.ABANDONED);
        verify(payloads, times(1)).delete(consumingId);
        verify(registry, times(1)).completeConsume(consumingId, ConsumeReason.MOVED);
    }
}
