package io.github.jaeseongs95.opermand.app.attachment;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.app.maintenance.MaintenanceStore;
import io.github.jaeseongs95.opermand.app.storage.ProtectionCheck;
import io.github.jaeseongs95.opermand.app.storage.ReapGate;
import io.github.jaeseongs95.opermand.app.storage.ReapPermission;
import io.github.jaeseongs95.opermand.app.storage.ReapReport;
import io.github.jaeseongs95.opermand.app.storage.StorageArea;
import io.github.jaeseongs95.opermand.domain.attachment.AttachmentId;
import io.github.jaeseongs95.opermand.domain.attachment.AttachmentRole;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Unit tests for {@link AttachmentReaper}: ReapGate suspension, 1-hour grace window, referenced-attachment immunity, and quarantine fault isolation.
 */
@VeridgerKind("UNIT")
class AttachmentReaperTest {

    private static final Instant NOW = Instant.parse("2026-11-26T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3948")
    @Test
    @DisplayName("AttachmentReaper suspends without touching any files when maintenance is active or storage protection fails")
    void suspendsWhenReapGateDenies() {
        FakeAttachmentStore store = new FakeAttachmentStore();
        AttachmentId stale = new AttachmentId("1".repeat(48));
        store.disk.put(stale, NOW.minus(Duration.ofHours(3)));

        ReapGate maintenanceGate = new ReapGate(new StubMaintenance(true), ProtectionCheck.Protected::new);
        assertThat(new AttachmentReaper(store, maintenanceGate, CLOCK).reap())
            .isEqualTo(new ReapReport.Suspended(ReapPermission.SuspendReason.MAINTENANCE));
        assertThat(store.quarantined).isEmpty();

        ReapGate brokenStorageGate = new ReapGate(new StubMaintenance(false),
            () -> new ProtectionCheck.Unprotected(StorageArea.ATTACHMENTS, new IOException("unprotected")));
        assertThat(new AttachmentReaper(store, brokenStorageGate, CLOCK).reap())
            .isEqualTo(new ReapReport.Suspended(ReapPermission.SuspendReason.PROTECTION_FAILED));
        assertThat(store.quarantined).isEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3949")
    @Test
    @DisplayName("AttachmentReaper never quarantines referenced files or files inside the 1-hour grace window, and isolates individual quarantine errors")
    void quarantinesOnlyStaleUnreferencedFilesAndIsolatesErrors() {
        FakeAttachmentStore store = new FakeAttachmentStore();
        AttachmentId referenced = new AttachmentId("a".repeat(48));
        AttachmentId recent = new AttachmentId("b".repeat(48));
        AttachmentId staleOk = new AttachmentId("c".repeat(48));
        AttachmentId staleFailing = new AttachmentId("d".repeat(48));

        store.disk.put(referenced, NOW.minus(Duration.ofHours(24)));
        store.referenced.add(referenced);
        store.disk.put(recent, NOW.minus(Duration.ofMinutes(59)));
        store.disk.put(staleOk, NOW.minus(Duration.ofHours(1)));
        store.disk.put(staleFailing, NOW.minus(Duration.ofHours(2)));
        store.failingQuarantine.add(staleFailing);

        ReapGate openGate = new ReapGate(new StubMaintenance(false), ProtectionCheck.Protected::new);
        ReapReport report = new AttachmentReaper(store, openGate, CLOCK).reap();

        assertThat(report).isEqualTo(new ReapReport.Reaped(1, 1));
        assertThat(store.quarantined).containsExactly(staleOk);
        assertThat(store.quarantined).doesNotContain(referenced, recent);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3950")
    @Test
    @DisplayName("AttachmentReaper rejects negative gracePeriod, returns empty report when no stale candidates exist, and runs reapOnSchedule")
    void validatesGracePeriodHandlesEmptyCandidatesAndSchedule() {
        FakeAttachmentStore store = new FakeAttachmentStore();
        ReapGate openGate = new ReapGate(new StubMaintenance(false), ProtectionCheck.Protected::new);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new AttachmentReaper(store, openGate, CLOCK, Duration.ofSeconds(-1)))
            .isInstanceOf(IllegalArgumentException.class);

        AttachmentReaper custom = new AttachmentReaper(store, openGate, CLOCK, Duration.ofMinutes(10));
        assertThat(custom.reap()).isEqualTo(new ReapReport.Reaped(0, 0));

        AttachmentId stale = new AttachmentId("e".repeat(48));
        store.disk.put(stale, NOW.minus(Duration.ofMinutes(20)));
        custom.reapOnSchedule();
        assertThat(store.quarantined).containsExactly(stale);
    }

    private record StubMaintenance(boolean occupied) implements MaintenanceStore {
        @Override
        public boolean occupied() {
            return occupied;
        }

        @Override
        public Optional<Instant> reservedAt() {
            return occupied ? Optional.of(NOW) : Optional.empty();
        }

        @Override
        public void reserve(Instant reservedAt) {
        }

        @Override
        public void release() {
        }
    }

    private static final class FakeAttachmentStore implements AttachmentStore {
        final Map<AttachmentId, Instant> disk = new HashMap<>();
        final Set<AttachmentId> referenced = new HashSet<>();
        final Set<AttachmentId> quarantined = new HashSet<>();
        final Set<AttachmentId> failingQuarantine = new HashSet<>();

        @Override
        public PreparedAttachment prepare(AttachmentRole role, byte[] plaintext) {
            throw new IllegalStateException("unused");
        }

        @Override
        public void recordMetadata(AttachmentMetadata metadata) {
            referenced.add(metadata.id());
        }

        @Override
        public void discardPrepared(AttachmentId id) {
            disk.remove(id);
        }

        @Override
        public Optional<AttachmentMetadata> findMetadata(AttachmentId id) {
            return Optional.empty();
        }

        @Override
        public Map<AttachmentId, AttachmentMetadata> findMetadata(Collection<AttachmentId> ids) {
            return Map.of();
        }

        @Override
        public byte[] decrypt(AttachmentMetadata metadata, AttachmentRole expectedRole) {
            return new byte[0];
        }

        @Override
        public Set<AttachmentId> storedFilesOlderThan(Instant cutoff) {
            Set<AttachmentId> result = new HashSet<>();
            for (Map.Entry<AttachmentId, Instant> entry : disk.entrySet()) {
                if (!entry.getValue().isAfter(cutoff)) {
                    result.add(entry.getKey());
                }
            }
            return Set.copyOf(result);
        }

        @Override
        public Set<AttachmentId> existingMetadataIds(Collection<AttachmentId> candidates) {
            Set<AttachmentId> result = new HashSet<>();
            for (AttachmentId candidate : candidates) {
                if (referenced.contains(candidate)) {
                    result.add(candidate);
                }
            }
            return Set.copyOf(result);
        }

        @Override
        public void quarantine(AttachmentId id) {
            if (failingQuarantine.contains(id)) {
                throw new IllegalStateException("simulated I/O failure");
            }
            quarantined.add(id);
            disk.remove(id);
        }
    }
}
