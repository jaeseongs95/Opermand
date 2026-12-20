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
}
