package io.github.jaeseongs95.opermand.store.audit;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Savepoint;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.jdbc.core.simple.JdbcClient;

import io.github.jaeseongs95.opermand.app.audit.RefusalStreakKind;
import io.github.jaeseongs95.opermand.app.audit.RefusalStreakLog;
import io.github.jaeseongs95.opermand.store.UtcTimestamps;

/**
 * JDBC implementation of {@link RefusalStreakLog} over {@code audit_refusal_streak}.
 * Declares no transactions (Principles 4.4), never deletes rows, and never throws on storage failures so refusal paths stay fail-closed without turning into 500 errors.
 */
public class JdbcRefusalStreakLog implements RefusalStreakLog {

    public static final Duration STREAK_WINDOW = Duration.ofMinutes(15);
    public static final Duration RATE_WINDOW = Duration.ofMinutes(1);
    public static final int MAX_NEW_STREAKS_PER_MINUTE = 60;
    public static final String OVERFLOW_SOURCE = "*";

    private static final int MAX_SOURCE_CHARS = 64;
    private static final int MAX_SUBJECT_CHARS = 255;
    private static final int MAX_RACE_RETRIES = 32;
    private static final int MAX_CAUSE_DEPTH = 16;
    private static final String UNIQUE_VIOLATION_SQL_STATE = "23505";

    private static final Logger LOG = LoggerFactory.getLogger(JdbcRefusalStreakLog.class);

    private static final String EXTEND_OPEN_SQL = """
        UPDATE audit_refusal_streak
        SET attempt_count = attempt_count + 1,
            last_at = CASE WHEN last_at < :at THEN :at ELSE last_at END
        WHERE kind = :kind
          AND source_key = :sourceKey
          AND subject_key = :subjectKey
          AND state = 'OPEN'
          AND last_at >= :cutoff
        """;

    private static final String CLOSE_EXPIRED_SQL = """
        UPDATE audit_refusal_streak
        SET state = 'DONE',
            open_flag = NULL
        WHERE kind = :kind
          AND source_key = :sourceKey
          AND subject_key = :subjectKey
          AND state = 'OPEN'
          AND last_at < :cutoff
        """;

    private static final String COUNT_NEW_STREAKS_SQL = """
        SELECT COUNT(*)
        FROM audit_refusal_streak
        WHERE first_at >= :since
          AND source_key <> :overflowSource
        """;

    private static final String NEXT_STREAK_NO_SQL = """
        SELECT COALESCE(MAX(streak_no), 0) + 1
        FROM audit_refusal_streak
        WHERE kind = :kind
          AND source_key = :sourceKey
          AND subject_key = :subjectKey
        """;

    private static final String INSERT_STREAK_SQL = """
        INSERT INTO audit_refusal_streak (kind, source_key, subject_key, streak_no, attempt_count, first_at, last_at, state, open_flag)
        VALUES (:kind, :sourceKey, :subjectKey, :streakNo, 1, :at, :at, 'OPEN', 1)
        """;

    private static final String INSERT_STREAK_PS_SQL = """
        INSERT INTO audit_refusal_streak (kind, source_key, subject_key, streak_no, attempt_count, first_at, last_at, state, open_flag)
        VALUES (?, ?, ?, ?, 1, ?, ?, 'OPEN', 1)
        """;

    private static final String CLOSE_OPEN_SQL = """
        UPDATE audit_refusal_streak
        SET state = 'DONE',
            open_flag = NULL
        WHERE kind = :kind
          AND source_key = :sourceKey
          AND state = 'OPEN'
        """;

    private final JdbcClient jdbc;
    private final JdbcOperations jdbcOperations;
    private final UtcTimestamps timestamps;

    /**
     * Creates a logger without savepoint isolation (intended for auto-commit callers and unit tests).
     * Prefer {@link #JdbcRefusalStreakLog(JdbcClient, JdbcOperations, UtcTimestamps)} so unique-key races inside
     * an active PostgreSQL transaction never abort the surrounding transaction.
     */
    public JdbcRefusalStreakLog(JdbcClient jdbc, UtcTimestamps timestamps) {
        this(jdbc, null, timestamps);
    }

    public JdbcRefusalStreakLog(JdbcClient jdbc, JdbcOperations jdbcOperations, UtcTimestamps timestamps) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.jdbcOperations = jdbcOperations;
        this.timestamps = Objects.requireNonNull(timestamps, "timestamps");
    }

    @Override
    public void record(RefusalStreakKind kind, String sourceKey, String subjectKey, Instant at) {
        Objects.requireNonNull(kind, "kind");
        String boundedSource = bound(Objects.requireNonNull(sourceKey, "sourceKey"), MAX_SOURCE_CHARS);
        String boundedSubject = bound(Objects.requireNonNull(subjectKey, "subjectKey"), MAX_SUBJECT_CHARS);
        Objects.requireNonNull(at, "at");
        if (boundedSource.isEmpty() || boundedSubject.isEmpty()) {
            throw new IllegalArgumentException("sourceKey and subjectKey must not be empty");
        }

        LocalDateTime now = timestamps.write(at);
        LocalDateTime cutoff = timestamps.write(at.minus(STREAK_WINDOW));
        try {
            if (tryExtendOpen(kind, boundedSource, boundedSubject, now, cutoff)) {
                return;
            }
            String effectiveSource = chooseEffectiveSource(boundedSource, at);
            if (!effectiveSource.equals(boundedSource) && tryExtendOpen(kind, effectiveSource, boundedSubject, now, cutoff)) {
                return;
            }
            insertOrExtendOnRace(kind, effectiveSource, boundedSubject, now, cutoff);
        } catch (DataAccessException ex) {
            LOG.warn("Failed to record refusal streak for kind={} source={} error={} sqlState={}",
                kind, boundedSource, ex.getClass().getSimpleName(), extractSqlState(ex));
        }
    }

    /**
     * Marks open streaks for {@code (kind, sourceKey)} as {@code DONE}. {@code at} is validated non-null per the
     * {@link RefusalStreakLog} contract; {@code audit_refusal_streak} has no separate {@code closed_at} column, so
     * {@code last_at} is preserved as the last refusal timestamp and open rows are closed regardless of clock skew.
     */
    @Override
    public void closeOpen(RefusalStreakKind kind, String sourceKey, Instant at) {
        Objects.requireNonNull(kind, "kind");
        String boundedSource = bound(Objects.requireNonNull(sourceKey, "sourceKey"), MAX_SOURCE_CHARS);
        Objects.requireNonNull(at, "at");
        try {
            jdbc.sql(CLOSE_OPEN_SQL)
                .param("kind", kind.name())
                .param("sourceKey", boundedSource)
                .update();
        } catch (DataAccessException ex) {
            LOG.warn("Failed to close open refusal streak for kind={} source={} error={} sqlState={}",
                kind, boundedSource, ex.getClass().getSimpleName(), extractSqlState(ex));
        }
    }

    private boolean tryExtendOpen(RefusalStreakKind kind, String sourceKey, String subjectKey, LocalDateTime at, LocalDateTime cutoff) {
        int updated = jdbc.sql(EXTEND_OPEN_SQL)
            .param("at", at)
            .param("kind", kind.name())
            .param("sourceKey", sourceKey)
            .param("subjectKey", subjectKey)
            .param("cutoff", cutoff)
            .update();
        return updated > 0;
    }

    private String chooseEffectiveSource(String sourceKey, Instant at) {
        if (OVERFLOW_SOURCE.equals(sourceKey)) {
            return OVERFLOW_SOURCE;
        }
        LocalDateTime since = timestamps.write(at.minus(RATE_WINDOW));
        Long recentCount = jdbc.sql(COUNT_NEW_STREAKS_SQL)
            .param("since", since)
            .param("overflowSource", OVERFLOW_SOURCE)
            .query(Long.class)
            .single();
        return recentCount >= MAX_NEW_STREAKS_PER_MINUTE ? OVERFLOW_SOURCE : sourceKey;
    }

    private void insertOrExtendOnRace(RefusalStreakKind kind, String sourceKey, String subjectKey, LocalDateTime at, LocalDateTime cutoff) {
        for (int attempt = 0; attempt < MAX_RACE_RETRIES; attempt++) {
            if (tryExtendOpen(kind, sourceKey, subjectKey, at, cutoff)) {
                return;
            }
            jdbc.sql(CLOSE_EXPIRED_SQL)
                .param("kind", kind.name())
                .param("sourceKey", sourceKey)
                .param("subjectKey", subjectKey)
                .param("cutoff", cutoff)
                .update();
            long nextStreakNo = jdbc.sql(NEXT_STREAK_NO_SQL)
                .param("kind", kind.name())
                .param("sourceKey", sourceKey)
                .param("subjectKey", subjectKey)
                .query(Long.class)
                .single();
            if (tryInsertStreak(kind, sourceKey, subjectKey, nextStreakNo, at)) {
                return;
            }
            if (tryExtendOpen(kind, sourceKey, subjectKey, at, cutoff)) {
                return;
            }
        }
        LOG.warn("Exhausted {} race retries recording refusal streak for kind={} source={}", MAX_RACE_RETRIES, kind, sourceKey);
    }

    private boolean tryInsertStreak(RefusalStreakKind kind, String sourceKey, String subjectKey, long streakNo, LocalDateTime at) {
        if (jdbcOperations != null) {
            Boolean inserted = jdbcOperations.execute((ConnectionCallback<Boolean>) conn -> {
                Savepoint savepoint = conn.getAutoCommit() ? null : conn.setSavepoint();
                try (PreparedStatement ps = conn.prepareStatement(INSERT_STREAK_PS_SQL)) {
                    ps.setString(1, kind.name());
                    ps.setString(2, sourceKey);
                    ps.setString(3, subjectKey);
                    ps.setLong(4, streakNo);
                    ps.setObject(5, at, Types.TIMESTAMP);
                    ps.setObject(6, at, Types.TIMESTAMP);
                    ps.executeUpdate();
                    if (savepoint != null) {
                        releaseSavepointQuietly(conn, savepoint);
                    }
                    return Boolean.TRUE;
                } catch (SQLException ex) {
                    if (UNIQUE_VIOLATION_SQL_STATE.equals(ex.getSQLState())) {
                        if (savepoint != null) {
                            conn.rollback(savepoint);
                        }
                        return Boolean.FALSE;
                    }
                    if (savepoint != null) {
                        try {
                            conn.rollback(savepoint);
                        } catch (SQLException rollbackEx) {
                            ex.addSuppressed(rollbackEx);
                        }
                    }
                    throw ex;
                }
            });
            return Boolean.TRUE.equals(inserted);
        }
        try {
            jdbc.sql(INSERT_STREAK_SQL)
                .param("kind", kind.name())
                .param("sourceKey", sourceKey)
                .param("subjectKey", subjectKey)
                .param("streakNo", streakNo)
                .param("at", at)
                .update();
            return true;
        } catch (DuplicateKeyException race) {
            return false;
        } catch (DataIntegrityViolationException ex) {
            if (isUniqueViolation(ex)) {
                return false;
            }
            throw ex;
        }
    }

    private static void releaseSavepointQuietly(java.sql.Connection conn, Savepoint savepoint) throws SQLException {
        try {
            conn.releaseSavepoint(savepoint);
        } catch (SQLFeatureNotSupportedException ex) {
            LOG.debug("Savepoint release is unsupported by JDBC driver; commit cleans up");
        }
    }

    private static boolean isUniqueViolation(Throwable ex) {
        return UNIQUE_VIOLATION_SQL_STATE.equals(extractSqlState(ex));
    }

    private static String extractSqlState(Throwable ex) {
        Throwable current = ex;
        for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++) {
            if (current instanceof SQLException sqlEx && sqlEx.getSQLState() != null) {
                return sqlEx.getSQLState();
            }
            current = current.getCause();
        }
        return "unknown";
    }

    private static String bound(String value, int maxLength) {
        if (value.length() <= maxLength) {
            return value;
        }
        int end = maxLength;
        if (end > 0 && Character.isHighSurrogate(value.charAt(end - 1)) && Character.isLowSurrogate(value.charAt(end))) {
            end--;
        }
        return value.substring(0, end);
    }
}
