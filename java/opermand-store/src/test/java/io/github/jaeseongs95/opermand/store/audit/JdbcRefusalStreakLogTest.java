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
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import io.github.jaeseongs95.opermand.app.audit.RefusalStreakKind;
import io.github.jaeseongs95.opermand.store.StoreTest;
import io.github.jaeseongs95.opermand.store.UtcTimestamps;

@StoreTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class JdbcRefusalStreakLogTest {

    private static final Instant T0 = Instant.parse("2026-11-30T02:00:00Z");

    private final JdbcClient jdbcClient;
    private final JdbcTemplate jdbc;
    private final UtcTimestamps timestamps;

    JdbcRefusalStreakLogTest(JdbcClient jdbcClient, JdbcTemplate jdbc, UtcTimestamps timestamps) {
        this.jdbcClient = jdbcClient;
        this.jdbc = jdbc;
        this.timestamps = timestamps;
    }

    @AfterEach
    void cleanup() {
        jdbc.update("DELETE FROM audit_refusal_streak");
    }

    @Test
    @DisplayName("S4-AS-05: 100 concurrent refusals from the same source aggregate into one OPEN streak with attempt_count=100")
    void concurrentRefusalsAggregateIntoSingleStreak() throws Exception {
        JdbcRefusalStreakLog log = new JdbcRefusalStreakLog(jdbcClient, timestamps);
        int threads = 100;
        for (int round = 0; round < 5; round++) {
            String source = "198.51.100." + (10 + round);
            CyclicBarrier barrier = new CyclicBarrier(threads);
            ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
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

            List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT streak_no, attempt_count, state FROM audit_refusal_streak WHERE source_key = ?", source);
            assertThat(rows).as("round %d", round).hasSize(1);
            assertThat(((Number) rows.get(0).get("STREAK_NO")).longValue()).isEqualTo(1L);
            assertThat(((Number) rows.get(0).get("ATTEMPT_COUNT")).longValue()).isEqualTo(100L);
            assertThat(rows.get(0).get("STATE")).isEqualTo("OPEN");
        }
    }

    @Test
    @DisplayName("S4-AS-05: 15-minute window expiry and closeOpen() mark prior streak DONE and open streak_no + 1")
    void windowExpiryAndCloseOpenStartNextStreak() {
        JdbcRefusalStreakLog log = new JdbcRefusalStreakLog(jdbcClient, timestamps);

        log.record(RefusalStreakKind.DEVICE_TOKEN_REFUSED, "10.0.0.5", "dev-1", T0);
        log.record(RefusalStreakKind.DEVICE_TOKEN_REFUSED, "10.0.0.5", "dev-1", T0.plusSeconds(60));
        // After 16 minutes from last_at (> 15 min window), streak 1 closes and streak 2 opens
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

    @Test
    @DisplayName("S4-AS-05: global 60/min new-row cap routes excess distinct sources into overflow source '*'")
    void globalRateCapRoutesExcessToOverflowSource() {
        JdbcRefusalStreakLog log = new JdbcRefusalStreakLog(jdbcClient, timestamps);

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

    @Test
    @DisplayName("Bounds oversized keys, rejects empty keys, and swallows DB failures without throwing")
    void boundsKeysAndSwallowsDbErrors() {
        JdbcRefusalStreakLog log = new JdbcRefusalStreakLog(jdbcClient, timestamps);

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
            JdbcRefusalStreakLog broken = new JdbcRefusalStreakLog(JdbcClient.create(emptyDb), timestamps);
            broken.record(RefusalStreakKind.ADMIN_LOGIN_REFUSED, "127.0.0.1", "admin", T0);
            broken.closeOpen(RefusalStreakKind.ADMIN_LOGIN_REFUSED, "127.0.0.1", T0);
        } finally {
            emptyDb.destroy();
        }
    }
}
