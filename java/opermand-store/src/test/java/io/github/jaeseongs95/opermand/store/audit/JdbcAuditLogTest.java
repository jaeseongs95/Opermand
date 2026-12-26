package io.github.jaeseongs95.opermand.store.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.jaeseongs95.opermand.app.audit.AuditAction;
import io.github.jaeseongs95.opermand.app.audit.AuditActorKind;
import io.github.jaeseongs95.opermand.app.audit.AuditEvent;
import io.github.jaeseongs95.opermand.app.audit.AuditFailedException;
import io.github.jaeseongs95.opermand.app.audit.AuditSubject;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.store.StoreTest;
import io.github.jaeseongs95.opermand.store.UtcTimestamps;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("SEC")
@StoreTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@org.junit.jupiter.api.parallel.ResourceLock("store-db")
class JdbcAuditLogTest {

    private static final Instant NOW = Instant.parse("2026-11-30T01:02:03.456789Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final OperationId OP = new OperationId("a".repeat(48));

    private final JdbcClient jdbcClient;
    private final JdbcTemplate jdbc;
    private final UtcTimestamps timestamps;
    private final PlatformTransactionManager txManager;

    JdbcAuditLogTest(JdbcClient jdbcClient, JdbcTemplate jdbc, UtcTimestamps timestamps, PlatformTransactionManager txManager) {
        this.jdbcClient = jdbcClient;
        this.jdbc = jdbc;
        this.timestamps = timestamps;
        this.txManager = txManager;
    }

    @AfterEach
    void cleanup() {
        jdbc.update("DELETE FROM audit_record");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0530")
    @Test
    @DisplayName("appends OPERATION, DEVICE, and NONE audit events with typed columns and 48-hex IDs")
    void appendsAllSubjectKinds() {
        JdbcAuditLog log = new JdbcAuditLog(jdbcClient, CLOCK, timestamps);

        log.append(new AuditEvent(AuditAction.SUBMITTED, OP, "command submitted"));
        log.append(new AuditEvent(AuditAction.DEVICE_TOKEN_ISSUED, new AuditSubject.DeviceSubject("dev-laptop"), AuditActorKind.OWNER, "corr-dev", "issued token"));
        log.append(new AuditEvent(AuditAction.FILES_STAT, new AuditSubject.NoSubject(), AuditActorKind.DEVICE, null, "stat files"));

        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, action, subject_kind, subject_id, correlation_key, actor_kind, note FROM audit_record ORDER BY action");
        assertThat(rows).hasSize(3);

        Map<String, Object> deviceRow = rows.getFirst();
        assertThat((String) deviceRow.get("ID")).matches("[0-9a-f]{48}");
        assertThat(deviceRow.get("ACTION")).isEqualTo("DEVICE_TOKEN_ISSUED");
        assertThat(deviceRow.get("SUBJECT_KIND")).isEqualTo("DEVICE");
        assertThat(deviceRow.get("SUBJECT_ID")).isEqualTo("dev-laptop");
        assertThat(deviceRow.get("CORRELATION_KEY")).isEqualTo("corr-dev");
        assertThat(deviceRow.get("ACTOR_KIND")).isEqualTo("OWNER");

        Map<String, Object> noneRow = rows.get(1);
        assertThat(noneRow.get("ACTION")).isEqualTo("FILES_STAT");
        assertThat(noneRow.get("SUBJECT_KIND")).isEqualTo("NONE");
        assertThat(noneRow.get("SUBJECT_ID")).isNull();
        assertThat(noneRow.get("ACTOR_KIND")).isEqualTo("DEVICE");

        Map<String, Object> opRow = rows.get(2);
        assertThat(opRow.get("ACTION")).isEqualTo("SUBMITTED");
        assertThat(opRow.get("SUBJECT_KIND")).isEqualTo("OPERATION");
        assertThat(opRow.get("SUBJECT_ID")).isEqualTo(OP.value());
        assertThat(opRow.get("ACTOR_KIND")).isEqualTo("SYSTEM");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0531")
    @Test
    @DisplayName("joins the caller's transaction so rollback removes the audit row and commit persists it")
    void joinsCallerTransaction() {
        JdbcAuditLog log = new JdbcAuditLog(jdbcClient, CLOCK, timestamps);
        TransactionTemplate tx = new TransactionTemplate(txManager);

        tx.executeWithoutResult(status -> {
            log.append(new AuditEvent(AuditAction.APPROVED, OP, "rolled back"));
            status.setRollbackOnly();
        });
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_record", Long.class)).isZero();

        tx.executeWithoutResult(_ -> log.append(new AuditEvent(AuditAction.APPROVED, OP, "committed")));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_record", Long.class)).isEqualTo(1L);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0532")
    @Test
    @DisplayName("Wraps storage DataAccessException in AuditFailedException")
    void wrapsDataAccessException() {
        SingleConnectionDataSource emptyDb = new SingleConnectionDataSource("jdbc:h2:mem:audit_fail_db;DB_CLOSE_DELAY=-1", "sa", "", true);
        try {
            JdbcAuditLog brokenLog = new JdbcAuditLog(JdbcClient.create(emptyDb), CLOCK, timestamps);
            assertThatThrownBy(() -> brokenLog.append(new AuditEvent(AuditAction.SUBMITTED, OP, "will fail")))
                .isInstanceOf(AuditFailedException.class)
                .hasMessageContaining("SUBMITTED")
                .hasCauseInstanceOf(org.springframework.dao.DataAccessException.class);
        } finally {
            emptyDb.destroy();
        }
    }
}
