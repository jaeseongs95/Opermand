package io.github.jaeseongs95.opermand.store.artifact;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactRegistry;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRecord;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactState;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactSubmission;
import io.github.jaeseongs95.opermand.app.artifact.ConsumeReason;
import io.github.jaeseongs95.opermand.app.artifact.ConsumeState;
import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.store.H2LockWaits;
import io.github.jaeseongs95.opermand.store.StoreTest;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Two callers on two connections: the optimistic lock of {@code artifact.version} decides who wins. The slice's rollback transaction would hide the race, so the
 * class runs without it ({@code NOT_SUPPORTED}) and removes its rows itself.
 */
@VeridgerKind("INT")
@StoreTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({JdbcArtifactRegistry.class, ArtifactMapper.class, ArtifactTestStorage.class})
@org.junit.jupiter.api.parallel.ResourceLock("store-db")
class JdbcArtifactRegistryConcurrencyTest {

    private static final Logger LOG = LoggerFactory.getLogger(JdbcArtifactRegistryConcurrencyTest.class);
    private static final long WAIT_SECONDS = 30L;

    @TestConfiguration(proxyBeanMethods = false)
    static class Limits {
        @Bean
        ArtifactLimits artifactLimits() {
            return new ArtifactLimits(ArtifactLimits.DEFAULT_BUDGET_BYTES, ArtifactLimits.MAX_FILE_BYTES, ArtifactLimits.CHUNK_BYTES, ArtifactLimits.UPLOAD_TTL, 0L);
        }
    }

    private final ArtifactFixtures fixtures = new ArtifactFixtures();
    private final ArtifactRegistry registry;
    private final StagedActionRowRepository actions;
    private final ArtifactChunkRowRepository chunks;
    private final ArtifactRowRepository artifacts;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    JdbcArtifactRegistryConcurrencyTest(ArtifactRegistry registry, StagedActionRowRepository actions, ArtifactChunkRowRepository chunks,
                                        ArtifactRowRepository artifacts, JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this.registry = registry;
        this.actions = actions;
        this.chunks = chunks;
        this.artifacts = artifacts;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactionManager);
    }

    @AfterEach
    void removeRows() {
        actions.deleteAll();
        chunks.deleteAll();
        artifacts.deleteAll();
        tx.executeWithoutResult(_ -> registry.reconcileBudget());
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0603")
    @Test
    @DisplayName("two callers that complete the same consumption at once: second waits on DB lock, both get tombstone, and storage_budget charges one byte once")
    void aDuplicateRemovalChargesOnce() throws Exception {
        ArtifactId id = fixtures.readyArtifact(registry, fixtures.stagedFile(4), fixtures.bytes(4, 5));
        registry.beginConsume(id, ConsumeReason.REMOVED);

        List<Optional<ErrorCode>> outcomes = raceWithLockWait(
            () -> registry.completeConsume(id, ConsumeReason.REMOVED),
            () -> registry.completeConsume(id, ConsumeReason.REMOVED),
            "artifact"
        );

        assertThat(successes(outcomes)).isEqualTo(2L);
        ArtifactRecord record = registry.find(id).orElseThrow();
        assertThat(record.state()).isEqualTo(ArtifactState.CONSUMED);
        assertThat(record.consumption()).isEqualTo(new ConsumeState.ConsumedBecause(ConsumeReason.REMOVED));
        assertThat(registry.budget().chargedBytes()).isEqualTo(1);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0604")
    @Test
    @DisplayName("two callers that acknowledge the same chunk number at once: second waits on DB lock then gets ARTIFACT_CHUNK_CONFLICT")
    void theSameChunkNumberIsAcknowledgedOnce() throws Exception {
        ArtifactId id = fixtures.reservedId(tx.execute(_ -> registry.reserve(fixtures.upload(8), fixtures.at(), ArtifactFixtures.UNLIMITED_DISK)));

        List<Optional<ErrorCode>> outcomes = raceWithLockWait(
            () -> registry.append(id, 0, fixtures.chunk(fixtures.bytes(4, 1))),
            () -> registry.append(id, 0, fixtures.chunk(fixtures.bytes(4, 1))),
            "artifact_chunk"
        );

        assertThat(successes(outcomes)).isEqualTo(1L);
        assertThat(refusals(outcomes)).containsExactly(ArtifactErrorCode.ARTIFACT_CHUNK_CONFLICT);
        ArtifactRecord record = registry.find(id).orElseThrow();
        assertThat(record.receivedBytes()).isEqualTo(4);
        assertThat(record.chunkCount()).isEqualTo(1);
        assertThat(registry.chunks(id)).hasSize(1);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0605")
    @Test
    @DisplayName("two operations submitted from one upload at once: second waits on DB lock then gets ARTIFACT_ALREADY_SUBMITTED")
    void onlyOneOperationIsBoundToAnUpload() throws Exception {
        ArtifactId id = fixtures.readyArtifact(registry, fixtures.upload(4), fixtures.bytes(4, 2));
        OperationId first = new OperationId("a".repeat(48));
        OperationId second = new OperationId("b".repeat(48));

        List<Optional<ErrorCode>> outcomes = raceWithLockWait(
            () -> registry.submit(id, first),
            () -> registry.submit(id, second),
            "artifact"
        );

        assertThat(successes(outcomes)).isEqualTo(1L);
        assertThat(refusals(outcomes)).containsExactly(ArtifactErrorCode.ARTIFACT_ALREADY_SUBMITTED);
        ArtifactSubmission submission = registry.find(id).orElseThrow().submission();
        assertThat(submission).isIn(new ArtifactSubmission.SubmittedAs(first), new ArtifactSubmission.SubmittedAs(second));
    }

    /** Holds transaction 1 uncommitted until H2 reports transaction 2 blocked on the DB lock, then commits transaction 1. */
    private List<Optional<ErrorCode>> raceWithLockWait(Runnable first, Runnable second, String contendedTable) throws Exception {
        CountDownLatch holderReady = new CountDownLatch(1);
        CountDownLatch releaseHolder = new CountDownLatch(1);
        AtomicLong holderSession = new AtomicLong(-1L);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            try {
                Future<Optional<ErrorCode>> one = pool.submit(() -> tx.execute(_ -> {
                    first.run();
                    holderSession.set(H2LockWaits.currentSessionId(jdbc));
                    holderReady.countDown();
                    H2LockWaits.awaitRelease(releaseHolder);
                    return Optional.empty();
                }));
                assertThat(holderReady.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
                Future<Optional<ErrorCode>> two = pool.submit(() -> attempt(second));
                try {
                    H2LockWaits.awaitWaiting(jdbc, holderSession.get(), contendedTable, 1, two);
                } finally {
                    releaseHolder.countDown();
                }
                return List.of(one.get(WAIT_SECONDS, TimeUnit.SECONDS), two.get(WAIT_SECONDS, TimeUnit.SECONDS));
            } finally {
                releaseHolder.countDown();
                pool.shutdownNow();
            }
        }
    }

    private long successes(List<Optional<ErrorCode>> outcomes) {
        return outcomes.stream().filter(Optional::isEmpty).count();
    }

    private List<ErrorCode> refusals(List<Optional<ErrorCode>> outcomes) {
        return outcomes.stream().flatMap(Optional::stream).toList();
    }

    private Optional<ErrorCode> attempt(Runnable call) {
        try {
            tx.executeWithoutResult(_ -> call.run());
            return Optional.empty();
        } catch (RequestRefusedException e) {
            LOG.debug("The call was refused", e);
            return Optional.of(e.code());
        }
    }
}
