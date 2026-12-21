package io.github.jaeseongs95.opermand.store.audit;

import static org.assertj.core.api.Assertions.assertThatCode;

import java.sql.SQLException;
import java.time.Instant;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.mockito.Mockito;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;

import io.github.jaeseongs95.opermand.app.audit.RefusalStreakKind;
import io.github.jaeseongs95.opermand.store.UtcTimestamps;

/**
 * Edge-case unit tests for {@link JdbcRefusalStreakLog}: explicit overflow source pass-through and race retry exhaustion.
 */
class JdbcRefusalStreakLogEdgeTest {

    private static final Instant T0 = Instant.parse("2026-12-01T00:00:00Z");

    @Test
    @DisplayName("Accepts explicit overflow source without rate lookup and logs gracefully when concurrent insert races exhaust retries")
    void handlesOverflowSourceAndRaceRetryExhaustion() {
        JdbcClient jdbc = Mockito.mock(JdbcClient.class);
        JdbcClient.StatementSpec extendSpec = Mockito.mock(JdbcClient.StatementSpec.class, Answers.RETURNS_SELF);
        JdbcClient.StatementSpec closeExpiredSpec = Mockito.mock(JdbcClient.StatementSpec.class, Answers.RETURNS_SELF);
        JdbcClient.StatementSpec nextNoSpec = Mockito.mock(JdbcClient.StatementSpec.class, Answers.RETURNS_SELF);
        JdbcClient.MappedQuerySpec<Long> mappedLong = Mockito.mock();
        JdbcClient.StatementSpec insertSpec = Mockito.mock(JdbcClient.StatementSpec.class, Answers.RETURNS_SELF);

        Mockito.when(jdbc.sql(Mockito.contains("SET attempt_count"))).thenReturn(extendSpec);
        Mockito.when(extendSpec.update()).thenReturn(0);

        Mockito.when(jdbc.sql(Mockito.contains("AND last_at < :cutoff"))).thenReturn(closeExpiredSpec);
        Mockito.when(closeExpiredSpec.update()).thenReturn(0);

        Mockito.when(jdbc.sql(Mockito.contains("COALESCE(MAX(streak_no)"))).thenReturn(nextNoSpec);
        Mockito.when(nextNoSpec.query(Long.class)).thenReturn(mappedLong);
        Mockito.when(mappedLong.single()).thenReturn(1L);

        Mockito.when(jdbc.sql(Mockito.contains("INSERT INTO audit_refusal_streak"))).thenReturn(insertSpec);
        Mockito.when(insertSpec.update()).thenThrow(new DuplicateKeyException("unique race"));

        JdbcRefusalStreakLog log = new JdbcRefusalStreakLog(jdbc, new UtcTimestamps());
        assertThatCode(() -> log.record(RefusalStreakKind.ADMIN_LOGIN_REFUSED, JdbcRefusalStreakLog.OVERFLOW_SOURCE, "subject-1", T0))
                .doesNotThrowAnyException();

        Mockito.verify(insertSpec, Mockito.times(32)).update();
    }

    @Test
    @DisplayName("Does not retry non-duplicate DataIntegrityViolationException and retries SQLState 23505 causes")
    void retriesOnlyUniqueViolations() {
        JdbcClient jdbc = Mockito.mock(JdbcClient.class);
        JdbcClient.StatementSpec extendSpec = Mockito.mock(JdbcClient.StatementSpec.class, Answers.RETURNS_SELF);
        JdbcClient.StatementSpec closeExpiredSpec = Mockito.mock(JdbcClient.StatementSpec.class, Answers.RETURNS_SELF);
        JdbcClient.StatementSpec nextNoSpec = Mockito.mock(JdbcClient.StatementSpec.class, Answers.RETURNS_SELF);
        JdbcClient.MappedQuerySpec<Long> mappedLong = Mockito.mock();
        JdbcClient.StatementSpec insertSpec = Mockito.mock(JdbcClient.StatementSpec.class, Answers.RETURNS_SELF);

        Mockito.when(jdbc.sql(Mockito.contains("SET attempt_count"))).thenReturn(extendSpec);
        Mockito.when(extendSpec.update()).thenReturn(0);
        Mockito.when(jdbc.sql(Mockito.contains("AND last_at < :cutoff"))).thenReturn(closeExpiredSpec);
        Mockito.when(closeExpiredSpec.update()).thenReturn(0);
        Mockito.when(jdbc.sql(Mockito.contains("COALESCE(MAX(streak_no)"))).thenReturn(nextNoSpec);
        Mockito.when(nextNoSpec.query(Long.class)).thenReturn(mappedLong);
        Mockito.when(mappedLong.single()).thenReturn(1L);
        Mockito.when(jdbc.sql(Mockito.contains("INSERT INTO audit_refusal_streak"))).thenReturn(insertSpec);

        // Non-unique constraint violation must fail on the very first attempt without retry storm.
        Mockito.when(insertSpec.update()).thenThrow(new DataIntegrityViolationException("check constraint violated"));
        JdbcRefusalStreakLog log = new JdbcRefusalStreakLog(jdbc, new UtcTimestamps());
        assertThatCode(() -> log.record(RefusalStreakKind.ADMIN_LOGIN_REFUSED, JdbcRefusalStreakLog.OVERFLOW_SOURCE, "subject-non-dup", T0))
            .doesNotThrowAnyException();
        Mockito.verify(insertSpec, Mockito.times(1)).update();

        // DataIntegrityViolationException wrapping SQLState 23505 is treated as a unique race and retried.
        Mockito.clearInvocations(insertSpec);
        Mockito.doThrow(
            new DataIntegrityViolationException("duplicate key", new SQLException("Key already exists", "23505"))
        ).when(insertSpec).update();
        assertThatCode(() -> log.record(RefusalStreakKind.ADMIN_LOGIN_REFUSED, JdbcRefusalStreakLog.OVERFLOW_SOURCE, "subject-dup-state", T0))
            .doesNotThrowAnyException();
        Mockito.verify(insertSpec, Mockito.times(32)).update();
    }

    @Test
    @DisplayName("Savepoint constructor rolls back and releases savepoints on non-duplicate SQL errors in record() and closeOpen(), and retries 23505 on insert")
    void savepointConstructorIsolatesAllSqlErrorsAndRetriesUniqueRace() throws Exception {
        JdbcClient jdbc = Mockito.mock(JdbcClient.class);
        org.springframework.jdbc.core.JdbcOperations ops = Mockito.mock(org.springframework.jdbc.core.JdbcOperations.class);
        java.sql.Connection conn = Mockito.mock(java.sql.Connection.class);
        java.sql.Savepoint outerSp = Mockito.mock(java.sql.Savepoint.class);
        java.sql.Savepoint innerSp = Mockito.mock(java.sql.Savepoint.class);
        java.sql.PreparedStatement extendPs = Mockito.mock(java.sql.PreparedStatement.class);
        java.sql.PreparedStatement closeExpiredPs = Mockito.mock(java.sql.PreparedStatement.class);
        java.sql.PreparedStatement nextNoPs = Mockito.mock(java.sql.PreparedStatement.class);
        java.sql.ResultSet nextNoRs = Mockito.mock(java.sql.ResultSet.class);
        java.sql.PreparedStatement insertPs = Mockito.mock(java.sql.PreparedStatement.class);
        java.sql.PreparedStatement closeOpenPs = Mockito.mock(java.sql.PreparedStatement.class);

        Mockito.when(conn.getAutoCommit()).thenReturn(false);
        Mockito.when(ops.execute(Mockito.<org.springframework.jdbc.core.ConnectionCallback<Object>>any()))
            .thenAnswer(inv -> {
                org.springframework.jdbc.core.ConnectionCallback<Object> cb = inv.getArgument(0);
                try {
                    return cb.doInConnection(conn);
                } catch (SQLException ex) {
                    throw new org.springframework.jdbc.UncategorizedSQLException("test", "sql", ex);
                }
            });

        // 1. Non-duplicate SQLException on EXTEND_OPEN rolls back and releases outer savepoint without throwing.
        Mockito.when(conn.setSavepoint()).thenReturn(outerSp);
        Mockito.when(conn.prepareStatement(Mockito.contains("SET attempt_count"))).thenReturn(extendPs);
        Mockito.when(extendPs.executeUpdate()).thenThrow(new SQLException("invalid byte sequence", "22021"));

        JdbcRefusalStreakLog log = new JdbcRefusalStreakLog(jdbc, ops, new UtcTimestamps());
        assertThatCode(() -> log.record(RefusalStreakKind.ADMIN_LOGIN_REFUSED, JdbcRefusalStreakLog.OVERFLOW_SOURCE, "bad-subj", T0))
            .doesNotThrowAnyException();
        Mockito.verify(conn).rollback(outerSp);
        Mockito.verify(conn).releaseSavepoint(outerSp);

        // 2. Non-duplicate SQLException on closeOpen rolls back and releases outer savepoint without throwing.
        Mockito.clearInvocations(conn);
        Mockito.when(conn.setSavepoint()).thenReturn(outerSp);
        Mockito.when(conn.prepareStatement(Mockito.contains("SET state = 'DONE'"))).thenReturn(closeOpenPs);
        Mockito.when(closeOpenPs.executeUpdate()).thenThrow(new SQLException("invalid byte sequence", "22021"));
        assertThatCode(() -> log.closeOpen(RefusalStreakKind.ADMIN_LOGIN_REFUSED, "src-bad", T0))
            .doesNotThrowAnyException();
        Mockito.verify(conn).rollback(outerSp);
        Mockito.verify(conn).releaseSavepoint(outerSp);

        // 3. Unique violation (23505) on INSERT rolls back and releases inner savepoint, then retries cleanly.
        Mockito.clearInvocations((Object) conn);
        Mockito.reset(extendPs);
        Mockito.when(conn.setSavepoint()).thenReturn(outerSp, innerSp);
        Mockito.when(conn.prepareStatement(Mockito.contains("SET attempt_count"))).thenReturn(extendPs);
        Mockito.when(extendPs.executeUpdate()).thenReturn(0, 0, 1);
        Mockito.when(conn.prepareStatement(Mockito.contains("AND last_at < ?"))).thenReturn(closeExpiredPs);
        Mockito.when(conn.prepareStatement(Mockito.contains("COALESCE(MAX(streak_no)"))).thenReturn(nextNoPs);
        Mockito.when(nextNoPs.executeQuery()).thenReturn(nextNoRs);
        Mockito.when(nextNoRs.next()).thenReturn(true);
        Mockito.when(nextNoRs.getLong(1)).thenReturn(1L);
        Mockito.when(conn.prepareStatement(Mockito.contains("INSERT INTO audit_refusal_streak"))).thenReturn(insertPs);
        Mockito.when(insertPs.executeUpdate()).thenThrow(new SQLException("dup", "23505"));

        assertThatCode(() -> log.record(RefusalStreakKind.ADMIN_LOGIN_REFUSED, JdbcRefusalStreakLog.OVERFLOW_SOURCE, "race-subj", T0))
            .doesNotThrowAnyException();
        Mockito.verify(conn).rollback(innerSp);
        Mockito.verify(conn).releaseSavepoint(innerSp);
        Mockito.verify(conn).releaseSavepoint(outerSp);
        Mockito.verifyNoInteractions(jdbc);
    }
}
