package io.github.jaeseongs95.opermand.store.audit;

import java.security.SecureRandom;
import java.time.Clock;
import java.util.HexFormat;
import java.util.Objects;

import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import io.github.jaeseongs95.opermand.app.audit.AuditEvent;
import io.github.jaeseongs95.opermand.app.audit.AuditFailedException;
import io.github.jaeseongs95.opermand.app.audit.AuditLog;
import io.github.jaeseongs95.opermand.store.UtcTimestamps;

/**
 * Append-only {@link AuditLog} over the {@code audit_record} table (stage 4 design B-12, SSH_PORTAL-D-0115).
 * Declares no transactions (Principles 4.4): joins an active service transaction when present, or auto-commits otherwise.
 * Contains only {@code INSERT}; update and delete SQL against {@code audit_record} are forbidden by ArchUnit (S4-AS-02).
 */
@Repository
public class JdbcAuditLog implements AuditLog {

    private static final int ID_BYTES = 24;
    private static final HexFormat HEX = HexFormat.of();
    private static final String INSERT_SQL = """
        INSERT INTO audit_record (id, occurred_at, action, subject_kind, subject_id, correlation_key, actor_kind, note)
        VALUES (:id, :occurredAt, :action, :subjectKind, :subjectId, :correlationKey, :actorKind, :note)
        """;

    private final JdbcClient jdbc;
    private final Clock clock;
    private final UtcTimestamps timestamps;
    private final SecureRandom random = new SecureRandom();

    public JdbcAuditLog(JdbcClient jdbc, Clock clock, UtcTimestamps timestamps) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.timestamps = Objects.requireNonNull(timestamps, "timestamps");
    }

    @Override
    public void append(AuditEvent event) {
        Objects.requireNonNull(event, "event");
        try {
            jdbc.sql(INSERT_SQL)
                .param("id", nextId())
                .param("occurredAt", timestamps.write(clock.instant()))
                .param("action", event.action().name())
                .param("subjectKind", event.subject().kind().name())
                .param("subjectId", event.subject().subjectId())
                .param("correlationKey", event.correlationKey())
                .param("actorKind", event.actor().name())
                .param("note", event.note())
                .update();
        } catch (DataAccessException ex) {
            throw new AuditFailedException("Failed to append audit record for " + event.action(), ex);
        }
    }

    private String nextId() {
        byte[] bytes = new byte[ID_BYTES];
        random.nextBytes(bytes);
        return HEX.formatHex(bytes);
    }
}
