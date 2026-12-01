package io.github.jaeseongs95.opermand.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Deterministic H2 2.4.240 lock-wait observation helpers using {@code INFORMATION_SCHEMA.SESSIONS} and Awaitility
 * (zero {@code Thread.sleep}), matching {@code MigrationConcurrencyTest}.
 */
public final class H2LockWaits {

    public static final Duration DEADLINE = Duration.ofSeconds(30);

    private H2LockWaits() {
    }

    /** Returns the current JDBC connection's H2 {@code SESSION_ID()}. Must be called inside the transaction/session holding locks. */
    public static long currentSessionId(JdbcTemplate jdbc) {
        return Objects.requireNonNull(jdbc.queryForObject("SELECT SESSION_ID()", Long.class), "SESSION_ID()");
    }

    /**
     * Waits until H2 reports at least {@code expectedWaiters} other sessions genuinely blocked by {@code holderSessionId}
     * (either via {@code BLOCKER_ID} for UPDATE/DELETE row locks, or an executing INSERT on {@code tableNameLower} while
     * the holder retains uncommitted writes) and asserts the waiter future has not finished yet.
     */
    public static void awaitWaiting(JdbcTemplate jdbc, long holderSessionId, String tableNameLower, int expectedWaiters, Future<?>... waiterFutures) {
        String insertPattern = "insert into %" + tableNameLower + "%";
        String query = "SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS "
            + "WHERE SESSION_ID <> ? "
            + "AND (BLOCKER_ID = ? "
            + "OR (LOWER(EXECUTING_STATEMENT) LIKE ? "
            + "AND EXISTS (SELECT 1 FROM INFORMATION_SCHEMA.SESSIONS holder "
            + "WHERE holder.SESSION_ID = ? AND holder.CONTAINS_UNCOMMITTED)))";
        await().atMost(DEADLINE).pollInterval(Duration.ofMillis(20)).untilAsserted(() -> {
            Long waiting = jdbc.queryForObject(query, Long.class, holderSessionId, holderSessionId, insertPattern, holderSessionId);
            assertThat(waiting).as("sessions waiting on H2 lock held by session %s (%s)", holderSessionId, tableNameLower)
                .isGreaterThanOrEqualTo(expectedWaiters);
        });
        for (Future<?> future : waiterFutures) {
            assertThat(future.isDone()).as("blocked waiter must still be suspended on the DB lock before holder release").isFalse();
        }
    }

    /** Awaits {@code latch} cleanly inside a holder transaction, throwing an AssertionError if interrupted or timed out. */
    public static void awaitRelease(CountDownLatch latch) {
        try {
            if (!latch.await(DEADLINE.toSeconds(), TimeUnit.SECONDS)) {
                throw new AssertionError("Holder transaction timed out waiting for test release");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while holding lock transaction", e);
        }
    }
}
