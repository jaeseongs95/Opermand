package io.github.jaeseongs95.opermand.store.maintenance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.jaeseongs95.opermand.domain.error.ErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.store.H2LockWaits;
import io.github.jaeseongs95.opermand.store.StoreTest;
import io.github.jaeseongs95.opermand.store.TestSavepoints;

@StoreTest
@Import(JdbcMaintenanceStore.class)
class JdbcMaintenanceStoreTest {

    private static final Instant T1 = Instant.parse("2026-11-19T00:00:00Z");
    private static final Instant T2 = Instant.parse("2026-11-19T00:05:00Z");
    private static final long WAIT_SECONDS = 30L;

    private final JdbcMaintenanceStore store;
    private final TestSavepoints savepoints;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    JdbcMaintenanceStoreTest(JdbcMaintenanceStore store, TestSavepoints savepoints, JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this.store = store;
        this.savepoints = savepoints;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactionManager);
    }

    private void refusedReservation(Instant at) {
        assertThatThrownBy(() -> savepoints.run(() -> store.reserve(at))).isInstanceOfSatisfying(RequestRefusedException.class,
            e -> assertThat(e.code()).isEqualTo(RequestErrorCode.MAINTENANCE_ACTIVE));
    }

    @Test
    @DisplayName("TC-D0124-01: a single reservation excludes duplicates with MAINTENANCE_ACTIVE, and release frees it for reuse")
    void reservationExcludesDuplicatesAndReleasesCleanly() {
        assertThat(store.occupied()).isFalse();
        assertThat(store.reservedAt()).isEmpty();
        assertThatThrownBy(() -> savepoints.run(() -> store.release())).isInstanceOfSatisfying(RequestRefusedException.class,
            e -> assertThat(e.code()).isEqualTo(RequestErrorCode.REQUEST_REFUSED));

        store.reserve(T1);
        assertThat(store.occupied()).isTrue();
        assertThat(store.reservedAt()).contains(T1);
        refusedReservation(T2);

        store.release();
        assertThat(store.occupied()).isFalse();
        assertThat(store.reservedAt()).isEmpty();

        store.reserve(T2);
        assertThat(store.occupied()).isTrue();
        assertThat(store.reservedAt()).contains(T2);
    }

    @Test
    @DisplayName("TC-D0124-02 / S2-DB-17: a refused reservation leaves the same transaction usable: it reads, releases and reserves again")
    void aRefusedReservationLeavesTheTransactionUsable() {
        store.reserve(T1);
        refusedReservation(T2);
        refusedReservation(T2);

        assertThat(store.occupied()).isTrue();
        store.release();
        assertThat(store.occupied()).isFalse();
        store.reserve(T2);
        assertThat(store.occupied()).isTrue();
        store.release();
        assertThat(store.occupied()).isFalse();

        // Persist owner and preservation baseline across reads; enforce owner check on atomic release
        store.reserve(T1, "alice");
        assertThat(store.reservation()).contains(new io.github.jaeseongs95.opermand.app.maintenance.MaintenanceStore.Reservation(
            T1, "alice", null, null));
        store.saveBaseline("alice", T2, "{}");
        assertThat(store.reservation()).contains(new io.github.jaeseongs95.opermand.app.maintenance.MaintenanceStore.Reservation(
            T1, "alice", T2, "{}"));
        assertThatThrownBy(() -> savepoints.run(() -> store.saveBaseline("bob", T2, "{}")))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(RequestErrorCode.REQUEST_REFUSED));
        assertThatThrownBy(() -> savepoints.run(() -> store.release("bob")))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(RequestErrorCode.REQUEST_REFUSED));
        store.release("alice");
        assertThat(store.occupied()).isFalse();
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @DisplayName("concurrent release blocks on the row lock and allows exactly one transaction to succeed")
    void concurrentReleaseBlocksOnRowLockAndAllowsExactlyOneWinner() throws Exception {
        try {
            tx.executeWithoutResult(status -> store.reserve(T1));
            CountDownLatch holderReady = new CountDownLatch(1);
            CountDownLatch releaseHolder = new CountDownLatch(1);
            AtomicLong holderSession = new AtomicLong(-1L);

            try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
                Future<Optional<ErrorCode>> first = pool.submit(() -> tx.execute(status -> {
                    store.release();
                    holderSession.set(H2LockWaits.currentSessionId(jdbc));
                    holderReady.countDown();
                    H2LockWaits.awaitRelease(releaseHolder);
                    return Optional.empty();
                }));
                assertThat(holderReady.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();

                Future<Optional<ErrorCode>> second = pool.submit(() -> attemptRelease());
                try {
                    H2LockWaits.awaitWaiting(jdbc, holderSession.get(), "maintenance_reservation", 1, second);
                } finally {
                    releaseHolder.countDown();
                }

                List<Optional<ErrorCode>> outcomes = List.of(
                    first.get(WAIT_SECONDS, TimeUnit.SECONDS),
                    second.get(WAIT_SECONDS, TimeUnit.SECONDS)
                );
                assertThat(outcomes.stream().filter(Optional::isEmpty).count()).isEqualTo(1L);
                assertThat(outcomes.stream().flatMap(Optional::stream).toList()).containsExactly(RequestErrorCode.REQUEST_REFUSED);
                assertThat(store.occupied()).isFalse();
            }
        } finally {
            jdbc.update("DELETE FROM maintenance_reservation");
        }
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @DisplayName("multi-threaded simultaneous release calls allow exactly one winner per round")
    void multiThreadedSimultaneousReleaseAllowsExactlyOneWinnerPerRound() throws Exception {
        int threads = 4;
        int rounds = 10;
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (int round = 0; round < rounds; round++) {
                tx.executeWithoutResult(status -> store.reserve(T1));
                CyclicBarrier barrier = new CyclicBarrier(threads);
                List<Future<Optional<ErrorCode>>> futures = new ArrayList<>(threads);
                for (int i = 0; i < threads; i++) {
                    futures.add(pool.submit(() -> {
                        barrier.await(WAIT_SECONDS, TimeUnit.SECONDS);
                        return attemptRelease();
                    }));
                }
                List<Optional<ErrorCode>> outcomes = new ArrayList<>(threads);
                for (Future<Optional<ErrorCode>> future : futures) {
                    outcomes.add(future.get(WAIT_SECONDS, TimeUnit.SECONDS));
                }
                long winners = outcomes.stream().filter(Optional::isEmpty).count();
                List<ErrorCode> refusals = outcomes.stream().flatMap(Optional::stream).toList();
                assertThat(winners).as("round %d winners", round).isEqualTo(1L);
                assertThat(refusals).as("round %d refusals", round).hasSize(threads - 1).containsOnly(RequestErrorCode.REQUEST_REFUSED);
                assertThat(store.occupied()).isFalse();
            }
        } finally {
            jdbc.update("DELETE FROM maintenance_reservation");
        }
    }

    private Optional<ErrorCode> attemptRelease() {
        try {
            tx.executeWithoutResult(status -> store.release());
            return Optional.empty();
        } catch (RequestRefusedException e) {
            return Optional.of(e.code());
        }
    }
}
