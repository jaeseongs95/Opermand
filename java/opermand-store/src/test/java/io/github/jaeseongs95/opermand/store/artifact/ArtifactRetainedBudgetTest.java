package io.github.jaeseongs95.opermand.store.artifact;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.FileSystemUtils;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactPayloadStore;
import io.github.jaeseongs95.opermand.app.artifact.QuarantineNotice;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRecord;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRegistry;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactReservation;
import io.github.jaeseongs95.opermand.app.artifact.ReleaseReason;
import io.github.jaeseongs95.opermand.app.storage.DiskCheck;
import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
import io.github.jaeseongs95.opermand.store.StorageRoots;
import io.github.jaeseongs95.opermand.store.StoreTest;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * The staging budget with bytes in quarantine (the held bytes of recovered legacy payloads are shown apart and are not charged to the staging budget,
 * because nothing deletes them; design 13.6 counted them and is replaced). The budget is 32 bytes. The start-up check is not called inside a transaction, so the class runs without the slice's rollback and
 * each test removes its rows and its files.
 *
 * <p>What 2.x reported and 3.0 does not have: the recovery status object ({@code recoveryStatus.reservedBytes}, {@code liveReservedBytes}, {@code unsafeEntries}, a
 * {@code resumable} flag) and the {@code reservedBytes} the legacy metadata claimed (16 for a one byte file). The 3.0 store quarantines a payload that has no row and
 * counts the bytes it really holds; the live part is the rows' ({@link ArtifactRegistry#holding()}), the held part is the files'. The inode and the change time of
 * the 2.x case are not compared: the Java file API gives neither on every file system, so the bytes and the modification time stand for "not rewritten".
 */
@VeridgerKind("INT")
@StoreTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({JdbcArtifactRegistry.class, ArtifactMapper.class, ArtifactStartupCheck.class, QuarantineNotice.class, ArtifactTestStorage.class})
@org.junit.jupiter.api.parallel.ResourceLock("store-db")
class ArtifactRetainedBudgetTest {

    private static final Logger LOG = LoggerFactory.getLogger(ArtifactRetainedBudgetTest.class);

    @TestConfiguration(proxyBeanMethods = false)
    static class Limits {
        @Bean
        ArtifactLimits artifactLimits() {
            return new ArtifactLimits(32L, 32L, ArtifactLimits.CHUNK_BYTES, ArtifactLimits.UPLOAD_TTL, 0L);
        }
    }

    private final ArtifactFixtures fixtures = new ArtifactFixtures();
    private final ArtifactRegistry registry;
    private final ArtifactPayloadStore payloads;
    private final ArtifactStartupCheck startup;
    private final StorageRoots roots;
    private final StagedActionRowRepository actions;
    private final ArtifactChunkRowRepository chunks;
    private final ArtifactRowRepository artifacts;
    private final TransactionTemplate tx;

    ArtifactRetainedBudgetTest(ArtifactRegistry registry, ArtifactPayloadStore payloads, ArtifactStartupCheck startup, StorageRoots roots,
                               StagedActionRowRepository actions, ArtifactChunkRowRepository chunks, ArtifactRowRepository artifacts,
                               PlatformTransactionManager transactionManager) {
        this.registry = registry;
        this.payloads = payloads;
        this.startup = startup;
        this.roots = roots;
        this.actions = actions;
        this.chunks = chunks;
        this.artifacts = artifacts;
        this.tx = new TransactionTemplate(transactionManager);
    }

    @AfterEach
    void removeRowsAndFiles() {
        actions.deleteAll();
        chunks.deleteAll();
        artifacts.deleteAll();
        tx.executeWithoutResult(status -> registry.reconcileBudget());
        try {
            FileSystemUtils.deleteRecursively(roots.artifacts());
        } catch (IOException e) {
            LOG.error("The test folder {} could not be removed", roots.artifacts(), e);
            throw new IllegalStateException("The test folder could not be removed", e);
        }
    }

    private Path orphans() {
        return roots.artifacts().resolve("orphans");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0555")
    @Test
    @DisplayName("(replaces): a recovered legacy payload over the budget is shown as 33 retained bytes and charges nothing: a 1 byte begin is accepted, a reap and a second start keep the bytes")
    void quarantinedBytesOverTheBudgetAreShownAndDoNotBlock() throws IOException {
        ArtifactId legacy = new ArtifactId("1".repeat(48));
        byte[] bytes = fixtures.bytes(33, 'L');
        payloads.append(legacy, 0, bytes);
        byte[] rawLegacy = Files.readAllBytes(roots.artifacts().resolve(legacy.value()));

        assertThat(startup.reconcile().quarantined()).containsExactly(legacy);

        assertThat(registry.budget().retainedBytes()).as("retained").isEqualTo(33);
        assertThat(registry.budget().chargedBytes()).as("not charged").isZero();
        assertThat(registry.holding()).as("nothing live is reserved").isEmpty();
        ArtifactId live = fixtures.reservedId(registry.reserve(fixtures.upload(1), fixtures.at(), DiskCheck.measure(payloads::usable)));
        assertThat(registry.budget().chargedBytes()).as("only the new transfer is charged").isEqualTo(1);
        registry.release(live, ReleaseReason.REFUSED);
        assertThat(registry.expired(ArtifactFixtures.T0.plus(Duration.ofHours(2)))).isEmpty();
        assertThat(Files.readAllBytes(orphans().resolve(legacy.value()))).as("the reap does not touch the bytes").isEqualTo(rawLegacy);
        assertThat(startup.reconcile().quarantined()).as("a second start finds nothing new").isEmpty();
        assertThat(registry.budget().retainedBytes()).as("and still holds 33").isEqualTo(33);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0556")
    @Test
    @DisplayName("(replaces): eight one byte legacy payloads are 8 retained bytes and charge nothing: two live begins of 16 fill the budget of 32, a third is refused with the live 32 only, and a second start, a release and a reap leave the 8 and the files as they were")
    void quarantinedBytesAreChargedWithTheLiveReservationAndNotRewritten() throws IOException {
        List<ArtifactId> legacy = new ArrayList<>();
        List<byte[]> rawLegacy = new ArrayList<>();
        for (int i = 1; i <= 8; i++) {
            ArtifactId id = new ArtifactId(String.format("%048x", i));
            legacy.add(id);
            payloads.append(id, 0, new byte[] {(byte) i});
            rawLegacy.add(Files.readAllBytes(roots.artifacts().resolve(id.value())));
        }
        assertThat(startup.reconcile().quarantined()).containsExactlyInAnyOrderElementsOf(legacy);
        List<FileTime> modified = new ArrayList<>();
        for (ArtifactId id : legacy) {
            modified.add(Files.getLastModifiedTime(orphans().resolve(id.value())));
        }

        assertThat(registry.budget().retainedBytes()).as("retained").isEqualTo(8);
        assertThat(registry.budget().chargedBytes()).as("not charged").isZero();
        assertThat(registry.holding()).as("live reserved 0").isEmpty();
        ArtifactId live = fixtures.reservedId(registry.reserve(fixtures.upload(16), fixtures.at(), DiskCheck.measure(payloads::usable)));
        ArtifactId second = fixtures.reservedId(registry.reserve(fixtures.upload(16), fixtures.at(), DiskCheck.measure(payloads::usable)));
        assertThat(registry.budget().chargedBytes()).as("16 and 16 live fill the budget, the 8 held do not count").isEqualTo(32);
        assertThat(registry.budget().remainingBytes()).isZero();
        assertThat(registry.reserve(fixtures.upload(1), fixtures.at(), DiskCheck.measure(payloads::usable))).isEqualTo(new ArtifactReservation.BudgetExceeded(1, 32, 32));
        assertThat(startup.reconcile().quarantined()).as("the second start").isEmpty();
        assertThat(registry.budget().chargedBytes()).isEqualTo(32);
        assertThat(registry.budget().retainedBytes()).isEqualTo(8);

        registry.release(live, ReleaseReason.REFUSED);
        registry.release(second, ReleaseReason.REFUSED);
        assertThat(registry.budget().chargedBytes()).as("after the live ones are removed").isZero();
        List<ArtifactRecord> expired = registry.expired(ArtifactFixtures.T0.plus(Duration.ofHours(2)));
        assertThat(expired).isEmpty();
        assertThat(registry.budget().retainedBytes()).as("a reap keeps the held bytes").isEqualTo(8);
        for (int i = 0; i < legacy.size(); i++) {
            Path file = orphans().resolve(legacy.get(i).value());
            assertThat(Files.readAllBytes(file)).isEqualTo(rawLegacy.get(i));
            assertThat(Files.getLastModifiedTime(file)).as("modification time of " + file.getFileName()).isEqualTo(modified.get(i));
        }
    }
}
