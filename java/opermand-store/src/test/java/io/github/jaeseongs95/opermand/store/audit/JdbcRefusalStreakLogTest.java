package io.github.jaeseongs95.opermand.store.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.jaeseongs95.opermand.app.audit.RefusalStreakKind;
import io.github.jaeseongs95.opermand.store.StoreTest;
import io.github.jaeseongs95.opermand.store.UtcTimestamps;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("SEC")
@StoreTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@org.junit.jupiter.api.parallel.ResourceLock("store-db")
class JdbcRefusalStreakLogTest {

    private static final Instant T0 = Instant.parse("2026-11-30T02:00:00Z");

    private final JdbcTemplate jdbc;
    private final UtcTimestamps timestamps;
    private final TransactionTemplate tx;

    JdbcRefusalStreakLogTest(JdbcTemplate jdbc, UtcTimestamps timestamps, PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.timestamps = timestamps;
        this.tx = new TransactionTemplate(txManager);
    }

    @AfterEach
    void cleanup() {
        jdbc.update("DELETE FROM audit_refusal_streak");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0533")
    @Test
    @Tag("stress")
    @DisplayName("100 concurrent refusals from the same source aggregate into one OPEN streak with attempt_count=100")
    void concurrentRefusalsAggregateIntoSingleStreak() throws Exception {
        JdbcRefusalStreakLog log = new JdbcRefusalStreakLog(jdbc, timestamps);
        int threads = 100;
        for (int round = 0; round < 5; round++) {
            String source = "198.51.100." + (10 + round);
            CyclicBarrier barrier = new CyclicBarrier(threads);
            try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                try {
                    List<Future<Void>> futures = new ArrayList<>(threads);
                    for (int i = 0; i < threads; i++) {
                        final Instant at = T0.plusMillis(i);
                        futures.add(pool.submit(() -> {
                            barrier.await();
                            log.record(RefusalStreakKind.ADMIN_LOGIN_REFUSED, source, "admin", at);
                            return null;
                        }));
                    }
                    for (Future<Void> future : futures) {
                        future.get();
                    }
                } finally {
                    pool.shutdownNow();
                }
            }

            List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT streak_no, attempt_count, state FROM audit_refusal_streak WHERE source_key = ?", source);
            assertThat(rows).as("round %d", round).hasSize(1);
            assertThat(((Number) rows.getFirst().get("STREAK_NO")).longValue()).isEqualTo(1L);
            assertThat(((Number) rows.getFirst().get("ATTEMPT_COUNT")).longValue()).isEqualTo(100L);
            assertThat(rows.getFirst().get("STATE")).isEqualTo("OPEN");
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0534")
    @Test
    @DisplayName("15-minute window expiry and closeOpen() mark prior streak DONE and open streak_no + 1")
    void windowExpiryAndCloseOpenStartNextStreak() {
        JdbcRefusalStreakLog log = new JdbcRefusalStreakLog(jdbc, timestamps);

        log.record(RefusalStreakKind.DEVICE_TOKEN_REFUSED, "10.0.0.5", "dev-1", T0);
        log.record(RefusalStreakKind.DEVICE_TOKEN_REFUSED, "10.0.0.5", "dev-1", T0.plusSeconds(60));
        // After 16 minutes from last_at (> 15-min window), streak 1 closes and streak 2 opens
        log.record(RefusalStreakKind.DEVICE_TOKEN_REFUSED, "10.0.0.5", "dev-1", T0.plusSeconds(60 + 16 * 60));

        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT streak_no, attempt_count, state FROM audit_refusal_streak WHERE source_key = '10.0.0.5' ORDER BY streak_no");
        assertThat(rows).hasSize(2);
        assertThat(((Number) rows.get(0).get("ATTEMPT_COUNT")).longValue()).isEqualTo(2L);
        assertThat(rows.get(0).get("STATE")).isEqualTo("DONE");
        assertThat(((Number) rows.get(1).get("STREAK_NO")).longValue()).isEqualTo(2L);
        assertThat(((Number) rows.get(1).get("ATTEMPT_COUNT")).longValue()).isEqualTo(1L);
        assertThat(rows.get(1).get("STATE")).isEqualTo("OPEN");

        log.closeOpen(RefusalStreakKind.DEVICE_TOKEN_REFUSED, "10.0.0.5", T0.plusSeconds(1100));
        assertThat(jdbc.queryForObject("SELECT state FROM audit_refusal_streak WHERE source_key = '10.0.0.5' AND streak_no = 2", String.class))
            .isEqualTo("DONE");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0535")
    @Test
    @DisplayName("global 60/min new-row cap routes excess distinct sources into overflow source '*'")
    void globalRateCapRoutesExcessToOverflowSource() {
        JdbcRefusalStreakLog log = new JdbcRefusalStreakLog(jdbc, timestamps);

        for (int i = 0; i < JdbcRefusalStreakLog.MAX_NEW_STREAKS_PER_MINUTE; i++) {
            log.record(RefusalStreakKind.ADMIN_LOGIN_REFUSED, "203.0.113." + i, "admin", T0.plusMillis(i));
        }
        for (int i = 0; i < 5; i++) {
            log.record(RefusalStreakKind.ADMIN_LOGIN_REFUSED, "192.0.2." + i, "admin", T0.plusSeconds(5).plusMillis(i));
        }

        Long normalRows = jdbc.queryForObject("SELECT COUNT(*) FROM audit_refusal_streak WHERE source_key <> '*'", Long.class);
        Long overflowCount = jdbc.queryForObject("SELECT attempt_count FROM audit_refusal_streak WHERE source_key = '*'", Long.class);
        assertThat(normalRows).isEqualTo(60L);
        assertThat(overflowCount).isEqualTo(5L);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0536")
    @Test
    @DisplayName("Bounds oversized keys, rejects empty keys, and swallows DB failures without throwing")
    void boundsKeysAndSwallowsDbErrors() {
        JdbcRefusalStreakLog log = new JdbcRefusalStreakLog(jdbc, timestamps);

        assertThatThrownBy(() -> log.record(RefusalStreakKind.ADMIN_LOGIN_REFUSED, "", "admin", T0))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> log.record(RefusalStreakKind.ADMIN_LOGIN_REFUSED, "127.0.0.1", "", T0))
            .isInstanceOf(IllegalArgumentException.class);

        log.record(RefusalStreakKind.ADMIN_LOGIN_REFUSED, "s".repeat(90), "u".repeat(300), T0);
        Map<String, Object> row = jdbc.queryForMap("SELECT source_key, subject_key FROM audit_refusal_streak");
        assertThat(((String) row.get("SOURCE_KEY"))).hasSize(64);
        assertThat(((String) row.get("SUBJECT_KEY"))).hasSize(255);

        SingleConnectionDataSource emptyDb = new SingleConnectionDataSource("jdbc:h2:mem:streak_fail_db;DB_CLOSE_DELAY=-1", "sa", "", true);
        try {
            JdbcRefusalStreakLog broken = new JdbcRefusalStreakLog(new JdbcTemplate(emptyDb), timestamps);
            broken.record(RefusalStreakKind.ADMIN_LOGIN_REFUSED, "127.0.0.1", "admin", T0);
            broken.closeOpen(RefusalStreakKind.ADMIN_LOGIN_REFUSED, "127.0.0.1", T0);
        } finally {
            emptyDb.destroy();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0537")
    @Test
    @DisplayName("bounds() never splits UTF-16 surrogate pairs when truncating oversized subject keys")
    void boundsNeverSplitsSurrogatePairs() {
        JdbcRefusalStreakLog log = new JdbcRefusalStreakLog(jdbc, timestamps);
        String emoji = "\uD83D\uDE00";
        String subjectWithBoundaryEmoji = "a".repeat(254) + emoji + "tail";
        log.record(RefusalStreakKind.ADMIN_LOGIN_REFUSED, "10.0.0.99", subjectWithBoundaryEmoji, T0);

        String stored = jdbc.queryForObject(
            "SELECT subject_key FROM audit_refusal_streak WHERE source_key = '10.0.0.99'",
            String.class
        );
        assertThat(stored).hasSize(254);
        assertThat(Character.isHighSurrogate(stored.charAt(stored.length() - 1))).isFalse();

        // NUL bytes and unpaired high/low surrogates are replaced with U+FFFD so PostgreSQL 22021 never drops audit records.
        log.record(RefusalStreakKind.ADMIN_LOGIN_REFUSED, "10.0.0.100", "bad\0subj\uD83Dmid\uDE00end", T0);
        String sanitized = jdbc.queryForObject(
            "SELECT subject_key FROM audit_refusal_streak WHERE source_key = '10.0.0.100'",
            String.class
        );
        assertThat(sanitized).isEqualTo("bad\uFFFDsubj\uFFFDmid\uFFFDend");

        // CR/LF/C1/line-separator control characters in source keys are sanitized before WARN logging.
        assertThat(new io.github.jaeseongs95.opermand.store.JdbcSavepoints(org.slf4j.LoggerFactory.getLogger(JdbcRefusalStreakLogTest.class)).sanitizeForLog("10.0.0.1\r\nFAKE\0LOG\u007F\u0085\u2028\u2029"))
            .isEqualTo("10.0.0.1??FAKE?LOG????");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0538")
    @Test
    @DisplayName("savepoint rollback preserves active transaction and extends row on concurrent insert race")
    void savepointProtectsActiveTransactionOnRace() {
        // Insert row via a separate committed statement once the racing caller selects NEXT_STREAK_NO
        java.util.concurrent.atomic.AtomicBoolean injected = new java.util.concurrent.atomic.AtomicBoolean(false);
        org.springframework.jdbc.core.JdbcOperations raceOps = MockitoJdbcClients.beforeNextStreakNo(jdbc, () -> {
            if (injected.compareAndSet(false, true)) {
                jdbc.update(
                    "INSERT INTO audit_refusal_streak (kind, source_key, subject_key, streak_no, attempt_count, first_at, last_at, state, open_flag) "
                        + "VALUES ('ADMIN_LOGIN_REFUSED', '10.0.0.55', 'tx-owner', 1, 1, ?, ?, 'OPEN', 1)",
                    timestamps.write(T0), timestamps.write(T0)
                );
            }
        });
        JdbcRefusalStreakLog racingLog = new JdbcRefusalStreakLog(raceOps, timestamps);
        Long countAfter = tx.execute(_ -> {
            // Force seed visibility only after initial miss via injected insert on same connection before INSERT attempt
            racingLog.record(RefusalStreakKind.ADMIN_LOGIN_REFUSED, "10.0.0.55", "tx-owner", T0.plusSeconds(1));
            return jdbc.queryForObject(
                "SELECT attempt_count FROM audit_refusal_streak WHERE source_key = '10.0.0.55' AND subject_key = 'tx-owner'",
                Long.class
            );
        });
        assertThat(injected).isTrue();
        assertThat(countAfter).isEqualTo(2L);

        // Verify record() persists bounded keys with U+2028/U+2029 line/paragraph separators replaced by U+FFFD.
        JdbcRefusalStreakLog boundedLog = new JdbcRefusalStreakLog(jdbc, timestamps);
        boundedLog.record(RefusalStreakKind.ADMIN_LOGIN_REFUSED, "10.0.0.56\u2028hdr", "subj\u2029line", T0.plusSeconds(2));
        Map<String, Object> sanitizedRow = jdbc.queryForMap(
            "SELECT source_key, subject_key FROM audit_refusal_streak WHERE source_key = ?",
            "10.0.0.56\uFFFDhdr"
        );
        assertThat(sanitizedRow.get("source_key")).isEqualTo("10.0.0.56\uFFFDhdr");
        assertThat(sanitizedRow.get("subject_key")).isEqualTo("subj\uFFFDline");
    }

    private static final class MockitoJdbcClients {
        static org.springframework.jdbc.core.JdbcOperations beforeNextStreakNo(
            org.springframework.jdbc.core.JdbcOperations delegate,
            Runnable hook
        ) {
            org.springframework.jdbc.core.JdbcOperations spy = org.mockito.Mockito.mock(org.springframework.jdbc.core.JdbcOperations.class);
            org.mockito.Mockito.when(spy.execute(org.mockito.ArgumentMatchers.<org.springframework.jdbc.core.ConnectionCallback<Object>>any()))
                .thenAnswer(inv -> {
                    org.springframework.jdbc.core.ConnectionCallback<Object> cb = inv.getArgument(0);
                    return delegate.execute((java.sql.Connection realConn) -> {
                        java.sql.Connection proxyConn = (java.sql.Connection) java.lang.reflect.Proxy.newProxyInstance(
                            java.sql.Connection.class.getClassLoader(),
                            new Class<?>[] { java.sql.Connection.class },
                            (_, method, args) -> {
                                if ("prepareStatement".equals(method.getName())
                                    && args != null
                                    && args.length > 0
                                    && args[0] instanceof String sql
                                    && sql.contains("COALESCE(MAX(streak_no)")) {
                                    hook.run();
                                }
                                try {
                                    return method.invoke(realConn, args);
                                } catch (java.lang.reflect.InvocationTargetException ex) {
                                    throw ex.getCause();
                                }
                            }
                        );
                        return cb.doInConnection(proxyConn);
                    });
                });
            return spy;
        }
    }
}
