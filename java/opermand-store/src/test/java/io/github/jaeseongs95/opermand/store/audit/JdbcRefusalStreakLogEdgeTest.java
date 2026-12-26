package io.github.jaeseongs95.opermand.store.audit;

import static org.assertj.core.api.Assertions.assertThatCode;

import java.sql.SQLException;
import java.time.Instant;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.jdbc.core.simple.JdbcClient;

import io.github.jaeseongs95.opermand.app.audit.RefusalStreakKind;
import io.github.jaeseongs95.opermand.store.UtcTimestamps;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Edge-case unit tests for {@link JdbcRefusalStreakLog}: explicit overflow source pass-through and race retry exhaustion.
 */
@VeridgerKind("UNIT")
class JdbcRefusalStreakLogEdgeTest {

    private static final Instant T0 = Instant.parse("2026-12-01T00:00:00Z");

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4133")
    @Test
    @DisplayName("Accepts explicit overflow source without rate lookup and logs gracefully when concurrent insert races exhaust retries")
    void handlesOverflowSourceAndRaceRetryExhaustion() throws Exception {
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

        Mockito.when(conn.getAutoCommit()).thenReturn(false);
        Mockito.when(conn.setSavepoint()).thenReturn(outerSp, innerSp);
        Mockito.when(ops.execute(Mockito.<org.springframework.jdbc.core.ConnectionCallback<Object>>any()))
            .thenAnswer(inv -> {
                org.springframework.jdbc.core.ConnectionCallback<Object> cb = inv.getArgument(0);
                try {
                    return cb.doInConnection(conn);
                } catch (SQLException ex) {
                    throw new org.springframework.jdbc.UncategorizedSQLException("test", "sql", ex);
                }
            });
        Mockito.when(conn.prepareStatement(Mockito.contains("SET attempt_count"))).thenReturn(extendPs);
        Mockito.when(extendPs.executeUpdate()).thenReturn(0);
        Mockito.when(conn.prepareStatement(Mockito.contains("AND last_at < ?"))).thenReturn(closeExpiredPs);
        Mockito.when(closeExpiredPs.executeUpdate()).thenReturn(0);
        Mockito.when(conn.prepareStatement(Mockito.contains("COALESCE(MAX(streak_no)"))).thenReturn(nextNoPs);
        Mockito.when(nextNoPs.executeQuery()).thenReturn(nextNoRs);
        Mockito.when(nextNoRs.next()).thenReturn(true);
        Mockito.when(nextNoRs.getLong(1)).thenReturn(1L);
        Mockito.when(conn.prepareStatement(Mockito.contains("INSERT INTO audit_refusal_streak"))).thenReturn(insertPs);
        Mockito.when(insertPs.executeUpdate()).thenThrow(new SQLException("unique race", "23505"));

        JdbcRefusalStreakLog log = new JdbcRefusalStreakLog(jdbc, ops, new UtcTimestamps());
        assertThatCode(() -> log.record(RefusalStreakKind.ADMIN_LOGIN_REFUSED, JdbcRefusalStreakLog.OVERFLOW_SOURCE, "subject-1", T0))
                .doesNotThrowAnyException();

        Mockito.verify(insertPs, Mockito.times(32)).executeUpdate();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4134")
    @Test
    @DisplayName("Does not retry non-duplicate SQLException and retries SQLState 23505 causes")
    void retriesOnlyUniqueViolations() throws Exception {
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

        Mockito.when(conn.getAutoCommit()).thenReturn(false);
        Mockito.when(conn.setSavepoint()).thenReturn(outerSp, innerSp);
        Mockito.when(ops.execute(Mockito.<org.springframework.jdbc.core.ConnectionCallback<Object>>any()))
            .thenAnswer(inv -> {
                org.springframework.jdbc.core.ConnectionCallback<Object> cb = inv.getArgument(0);
                try {
                    return cb.doInConnection(conn);
                } catch (SQLException ex) {
                    throw new org.springframework.jdbc.UncategorizedSQLException("test", "sql", ex);
                }
            });
        Mockito.when(conn.prepareStatement(Mockito.contains("SET attempt_count"))).thenReturn(extendPs);
        Mockito.when(extendPs.executeUpdate()).thenReturn(0);
        Mockito.when(conn.prepareStatement(Mockito.contains("AND last_at < ?"))).thenReturn(closeExpiredPs);
        Mockito.when(closeExpiredPs.executeUpdate()).thenReturn(0);
        Mockito.when(conn.prepareStatement(Mockito.contains("COALESCE(MAX(streak_no)"))).thenReturn(nextNoPs);
        Mockito.when(nextNoPs.executeQuery()).thenReturn(nextNoRs);
        Mockito.when(nextNoRs.next()).thenReturn(true);
        Mockito.when(nextNoRs.getLong(1)).thenReturn(1L);
        Mockito.when(conn.prepareStatement(Mockito.contains("INSERT INTO audit_refusal_streak"))).thenReturn(insertPs);

        // Non-unique constraint violation must fail on the very first attempt without retry storm.
        Mockito.when(insertPs.executeUpdate()).thenThrow(new SQLException("check constraint violated", "23514"));
        JdbcRefusalStreakLog log = new JdbcRefusalStreakLog(jdbc, ops, new UtcTimestamps());
        assertThatCode(() -> log.record(RefusalStreakKind.ADMIN_LOGIN_REFUSED, JdbcRefusalStreakLog.OVERFLOW_SOURCE, "subject-non-dup", T0))
            .doesNotThrowAnyException();
        Mockito.verify(insertPs, Mockito.times(1)).executeUpdate();

        // SQLState 23505 is treated as a unique race and retried.
        Mockito.clearInvocations(insertPs);
        Mockito.when(conn.setSavepoint()).thenReturn(outerSp, innerSp);
        Mockito.doThrow(new SQLException("Key already exists", "23505")).when(insertPs).executeUpdate();
        assertThatCode(() -> log.record(RefusalStreakKind.ADMIN_LOGIN_REFUSED, JdbcRefusalStreakLog.OVERFLOW_SOURCE, "subject-dup-state", T0))
            .doesNotThrowAnyException();
        Mockito.verify(insertPs, Mockito.times(32)).executeUpdate();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4135")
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
