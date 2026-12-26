package io.github.jaeseongs95.opermand.store.journal;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.jaeseongs95.opermand.app.journal.ClaimResult;
import io.github.jaeseongs95.opermand.domain.capacity.Capacity;
import io.github.jaeseongs95.opermand.domain.error.ExecutionAttempt;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.operation.ConflictKey;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.schedule.ConcurrencyLimits;
import io.github.jaeseongs95.opermand.domain.schedule.SaturationReason;
import io.github.jaeseongs95.opermand.store.H2LockWaits;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * S2-DB-06: claims from two threads. The slice does not wrap these tests in a transaction (each call runs inside a caller-owned transaction via {@link TransactionTemplate},
 * matching the service-layer boundary in Principles 4.4), so the rows are removed after each test.
 */
@VeridgerKind("INT")
@JournalTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@org.junit.jupiter.api.parallel.ResourceLock("store-db")
class JdbcClaimStoreConcurrencyTest {

    private static final ConcurrencyLimits ONE_AT_A_TIME = ConcurrencyLimits.defaults().withGlobalConcurrency(new Capacity(1)).withTargetConcurrency(new Capacity(5));
    private static final int ROUNDS = 1;

    private final JdbcOperationJournal journal;
    private final JdbcClaimStore claims;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final JournalFixture fx = new JournalFixture();

    JdbcClaimStoreConcurrencyTest(JdbcOperationJournal journal, JdbcClaimStore claims, JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this.journal = journal;
        this.claims = claims;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactionManager);
    }

    @AfterEach
    void removeTheRows() {
        for (String table : List.of("operation_slot", "operation_fence", "operation_event", "operation_decision", "operation_command", "operation", "attachment")) {
            jdbc.update("DELETE FROM " + table);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0654")
    @Test
    @DisplayName("S2-DB-06: two threads claim two different operations at the same instant under a global limit of 1: exactly one is Claimed")
    void exactlyOneOfTwoDifferentOperationsIsClaimed() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            Operation a = fx.queued(journal, fx.command("a" + round, "alpha", "echo a", new ConflictKey.None()));
            Operation b = fx.queued(journal, fx.command("b" + round, "beta", "echo b", new ConflictKey.None()));

            List<ClaimResult> results = raceTwoClaimsWithLockWait(a, b);

            assertThat(results.stream().filter(ClaimResult.Claimed.class::isInstance).count()).as("round " + round).isEqualTo(1);
            assertThat(results.stream().filter(result -> !(result instanceof ClaimResult.Claimed)).toList()).as("the loser of round " + round)
                .allSatisfy(result -> assertThat(result).isIn(new ClaimResult.Contended(), new ClaimResult.Saturated(SaturationReason.GLOBAL_CONCURRENCY)));
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM operation_slot WHERE scope = 'GLOBAL'", Long.class)).as("round " + round).isEqualTo(1);
            removeTheRows();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0655")
    @Test
    @DisplayName("S2-DB-06: two threads claim the same operation at the same instant: exactly one is Claimed, the other is told it is no longer queued or lost the race")
    void exactlyOneOfTwoClaimsOfTheSameOperationWins() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            Operation queued = fx.queued(journal, fx.command("same" + round, "alpha", "echo", new ConflictKey.None()));

            List<ClaimResult> results = raceTwoClaimsWithLockWait(queued, queued);

            assertThat(results.stream().filter(ClaimResult.Claimed.class::isInstance).count()).as("round " + round).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM operation_slot WHERE scope = 'GLOBAL'", Long.class)).as("round " + round).isEqualTo(1);
            removeTheRows();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0656")
    @Test
    @DisplayName("S2-DB-06: two operations with the same conflict key claimed when slot 1 is taken: the second fails on operation_fence and rolls back its slot")
    void exactlyOneOfTwoOperationsOfAConflictKeyIsClaimed() {
        ConcurrencyLimits roomy = ConcurrencyLimits.defaults().withGlobalConcurrency(new Capacity(10)).withTargetConcurrency(new Capacity(10));
        Operation a = fx.queued(journal, fx.command("fa0", "alpha", "echo a", new ConflictKey.Of("installer")));
        Operation b = fx.queued(journal, fx.command("fb0", "alpha", "echo b", new ConflictKey.Of("installer")));

        // Commit operation A first so slot 1 (GLOBAL and TARGET:alpha) and the operation_fence row are visible;
        // operation B then acquires slot 2 without slot contention and collides directly on operation_fence.
        ClaimResult first = tx.execute(_ -> claims.claim(a.id(), a.version(), roomy, JournalFixture.NOW.plusSeconds(10)));
        assertThat(first).isInstanceOf(ClaimResult.Claimed.class);

        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
            tx.execute(_ -> claims.claim(b.id(), b.version(), roomy, JournalFixture.NOW.plusSeconds(10)))
        ).isInstanceOf(DuplicateKeyException.class)
            .hasMessageContaining("OPERATION_FENCE");

        assertThat(journal.find(b.id())).map(Operation::state).contains(io.github.jaeseongs95.opermand.domain.operation.OperationState.QUEUED);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM operation_slot WHERE scope = 'GLOBAL'", Long.class)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM operation_fence", Long.class)).isEqualTo(1L);
        removeTheRows();
    }

    private List<ClaimResult> raceTwoClaimsWithLockWait(Operation first, Operation second)
            throws InterruptedException, ExecutionException, TimeoutException {
        CountDownLatch holderReady = new CountDownLatch(1);
        CountDownLatch releaseHolder = new CountDownLatch(1);
        AtomicLong holderSession = new AtomicLong(-1L);
        ConcurrencyLimits limits = ONE_AT_A_TIME;
        String waitedTable = "operation_slot";
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            try {
                Future<ClaimResult> firstFuture = pool.submit(() -> tx.execute(_ -> {
                    ClaimResult claimed = claims.claim(first.id(), first.version(), limits, JournalFixture.NOW.plusSeconds(10));
                    holderSession.set(H2LockWaits.currentSessionId(jdbc));
                    holderReady.countDown();
                    H2LockWaits.awaitRelease(releaseHolder);
                    return claimed;
                }));
                assertThat(holderReady.await(H2LockWaits.DEADLINE.toSeconds(), TimeUnit.SECONDS)).isTrue();
                Future<ClaimResult> secondFuture = pool.submit(() -> {
                    try {
                        return tx.execute(_ -> claims.claim(second.id(), second.version(), limits, JournalFixture.NOW.plusSeconds(10)));
                    } catch (DuplicateKeyException e) {
                        return new ClaimResult.Contended();
                    } catch (RequestRefusedException e) {
                        if (e.code() == OperationErrorCode.OPERATION_VERSION_CONFLICT) {
                            return new ClaimResult.NotQueued();
                        }
                        throw e;
                    }
                });
                try {
                    H2LockWaits.awaitWaiting(jdbc, holderSession.get(), waitedTable, 1, secondFuture);
                } finally {
                    releaseHolder.countDown();
                }
                return List.of(
                    firstFuture.get(H2LockWaits.DEADLINE.toSeconds(), TimeUnit.SECONDS),
                    secondFuture.get(H2LockWaits.DEADLINE.toSeconds(), TimeUnit.SECONDS)
                );
            } finally {
                releaseHolder.countDown();
                pool.shutdownNow();
            }
        }
    }

    private static final io.github.jaeseongs95.opermand.domain.operation.Admission QUEUED = io.github.jaeseongs95.opermand.domain.operation.Admission.of(
        io.github.jaeseongs95.opermand.domain.operation.DecisionReason.COMMAND_SET, io.github.jaeseongs95.opermand.domain.operation.OperationKind.COMMAND, 0L);

    private static io.github.jaeseongs95.opermand.domain.id.OperationId id(int number) {
        return new io.github.jaeseongs95.opermand.domain.id.OperationId(String.format("%048x", number));
    }

    private Object accept(String key, int number, Runnable beforeInsert) {
        io.github.jaeseongs95.opermand.domain.operation.NewOperation spec = fx.command(key, "alpha", "touch " + key, new io.github.jaeseongs95.opermand.domain.operation.ConflictKey.None());
        try {
            return tx.execute(_ -> journal.accept(spec, QUEUED, id(number), JournalFixture.NOW, beforeInsert));
        } catch (DuplicateKeyException e) {
            return new RequestRefusedException(OperationErrorCode.OPERATION_VERSION_CONFLICT, true, ExecutionAttempt.NOT_ATTEMPTED, e);
        } catch (RequestRefusedException refused) {
            return refused;
        }
    }

    /** The answer of an insert or a write that lost its place: nothing was stored, nothing was attempted, and sending it again is safe. */
    private static void assertRetryableConflict(io.github.jaeseongs95.opermand.domain.error.RequestRefusedException refused) {
        assertThat(refused.code()).isEqualTo(io.github.jaeseongs95.opermand.domain.error.OperationErrorCode.OPERATION_VERSION_CONFLICT);
        assertThat(refused.retryable()).as("a client that does not resend what it cannot place would lose the request").isTrue();
        assertThat(refused.attempt()).isEqualTo(io.github.jaeseongs95.opermand.domain.error.ExecutionAttempt.NOT_ATTEMPTED);
    }

    private long queuedRows() {
        return Objects.requireNonNull(jdbc.queryForObject("SELECT COUNT(*) FROM operation WHERE state = 'QUEUED'", Long.class));
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0657")
    @Test
    @DisplayName("two queued inserts that took the same place meet at the unique ready position deterministically: one is stored, the other is told OPERATION_VERSION_CONFLICT, never OPERATION_STORE_FAILED")
    void twoQueuedInsertsForTheSamePlaceConflictDeterministically() throws Exception {
        // Both reach the check with the place they read, and neither inserts before both are there: the same place is taken twice, whatever the timing of the threads.
        CyclicBarrier met = new CyclicBarrier(2);
        Runnable meet = () -> {
            try {
                met.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            try {
                Future<Object> first = pool.submit(() -> accept("same-place-0", 1, meet));
                Future<Object> second = pool.submit(() -> accept("same-place-1", 2, meet));
                List<Object> answers = List.of(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS));

                assertThat(answers.stream().filter(answer -> answer instanceof io.github.jaeseongs95.opermand.app.journal.JournalInsert.Inserted)).hasSize(1);
                assertThat(answers.stream().filter(answer -> answer instanceof io.github.jaeseongs95.opermand.domain.error.RequestRefusedException)).hasSize(1)
                    .allSatisfy(answer -> assertRetryableConflict((io.github.jaeseongs95.opermand.domain.error.RequestRefusedException) answer));
                assertThat(queuedRows()).isEqualTo(1);
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0658")
    @Test
    @DisplayName("an insert that commits between the count of the queue and the insert of another cannot take the queue over its room: the late one loses the place and is told OPERATION_VERSION_CONFLICT")
    void aCommitBetweenTheCountAndTheInsertCannotExceedTheRoom() throws Exception {
        // The room is one. B counts the queue (0) and waits inside the check; A counts (0), is stored and commits; B goes on. With the place read after the count B would take the
        // next place after A's and both would be queued (two in a queue of one); read before the count, B holds the place A took and loses it.
        Runnable roomOfOne = () -> {
            if (queuedRows() >= 1) {
                throw new io.github.jaeseongs95.opermand.domain.error.RequestRefusedException(io.github.jaeseongs95.opermand.domain.error.OperationErrorCode.OPERATION_QUEUE_FULL);
            }
        };
        java.util.concurrent.CountDownLatch counted = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch otherStored = new java.util.concurrent.CountDownLatch(1);
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            try {
                Future<Object> late = pool.submit(() -> accept("late-after-count", 2, () -> {
                    roomOfOne.run();
                    counted.countDown();
                    try {
                        if (!otherStored.await(20, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("Timed out waiting for concurrent insert");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("Interrupted while waiting for concurrent insert", e);
                    }
                }));
                assertThat(counted.await(20, TimeUnit.SECONDS)).isTrue();

                Object early = accept("early-before-insert", 1, roomOfOne);
                otherStored.countDown();

                assertThat(early).isInstanceOf(io.github.jaeseongs95.opermand.app.journal.JournalInsert.Inserted.class);
                assertThat(late.get(30, TimeUnit.SECONDS)).isInstanceOfSatisfying(io.github.jaeseongs95.opermand.domain.error.RequestRefusedException.class,
                    JdbcClaimStoreConcurrencyTest::assertRetryableConflict);
                assertThat(queuedRows()).as("the room of one was not exceeded").isEqualTo(1);
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0659")
    @Test
    @DisplayName("an owner's approval reads its place before it counts the queue: an intake that commits in between cannot push the queue over its room, the approval is told a retryable conflict and the operation stays pending")
    void anApprovalCannotExceedTheRoomEither() throws Exception {
        io.github.jaeseongs95.opermand.domain.operation.Operation pending = fx.pending(journal, fx.command("waiting-for-the-owner", "alpha", "touch owner", new io.github.jaeseongs95.opermand.domain.operation.ConflictKey.None()));
        Runnable roomOfOne = () -> {
            if (queuedRows() >= 1) {
                throw new io.github.jaeseongs95.opermand.domain.error.RequestRefusedException(io.github.jaeseongs95.opermand.domain.error.OperationErrorCode.OPERATION_QUEUE_FULL);
            }
        };
        java.util.concurrent.CountDownLatch counted = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch intakeStored = new java.util.concurrent.CountDownLatch(1);
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            try {
                Future<Object> approval = pool.submit(() -> {
                    try {
                        return tx.execute(_ -> journal.save(pending.enqueue(new io.github.jaeseongs95.opermand.domain.operation.StartAuthority.Owner(), JournalFixture.NOW.plusSeconds(1)), pending.version(), () -> {
                            roomOfOne.run();
                            counted.countDown();
                            try {
                                if (!intakeStored.await(20, TimeUnit.SECONDS)) {
                                    throw new IllegalStateException("Timed out waiting for concurrent intake");
                                }
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                throw new IllegalStateException("Interrupted while waiting for concurrent intake", e);
                            }
                        }));
                    } catch (io.github.jaeseongs95.opermand.domain.error.RequestRefusedException refused) {
                        return refused;
                    }
                });
                assertThat(counted.await(20, TimeUnit.SECONDS)).isTrue();

                Object intake = accept("intake-between", 1, roomOfOne);
                intakeStored.countDown();

                assertThat(intake).isInstanceOf(io.github.jaeseongs95.opermand.app.journal.JournalInsert.Inserted.class);
                assertThat(approval.get(30, TimeUnit.SECONDS)).isInstanceOfSatisfying(io.github.jaeseongs95.opermand.domain.error.RequestRefusedException.class,
                    JdbcClaimStoreConcurrencyTest::assertRetryableConflict);
                assertThat(queuedRows()).as("the room of one was not exceeded").isEqualTo(1);
                assertThat(journal.find(pending.id()).orElseThrow().state()).as("the approval did not happen, so the owner may press the button again")
                    .isEqualTo(io.github.jaeseongs95.opermand.domain.operation.OperationState.PENDING);
            } finally {
                pool.shutdownNow();
            }
        }
    }
}
