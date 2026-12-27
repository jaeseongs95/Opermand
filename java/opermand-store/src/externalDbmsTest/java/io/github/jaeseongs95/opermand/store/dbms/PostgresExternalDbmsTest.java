package io.github.jaeseongs95.opermand.store.dbms;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

import javax.sql.DataSource;

import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.data.jdbc.repository.config.AbstractJdbcConfiguration;
import org.springframework.data.jdbc.repository.config.EnableJdbcRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcOperations;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.jaeseongs95.opermand.app.artifact.StagedRemoveRecord;
import io.github.jaeseongs95.opermand.app.artifact.StagedRemoveState;
import io.github.jaeseongs95.opermand.app.artifact.StagedRemoveStore;
import io.github.jaeseongs95.opermand.app.audit.AuditAction;
import io.github.jaeseongs95.opermand.app.audit.AuditActorKind;
import io.github.jaeseongs95.opermand.app.audit.AuditEvent;
import io.github.jaeseongs95.opermand.app.audit.AuditSubject;
import io.github.jaeseongs95.opermand.app.audit.RefusalStreakKind;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseBackend;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseRecord;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseState;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseStore;
import io.github.jaeseongs95.opermand.app.session.AdminSessionFamily;
import io.github.jaeseongs95.opermand.app.session.AdminSessionPolicy;
import io.github.jaeseongs95.opermand.app.session.AdminSessionRevocationReason;
import io.github.jaeseongs95.opermand.app.session.AdminSessionToken;
import io.github.jaeseongs95.opermand.domain.device.DeviceToken;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenId;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenSecretDigest;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.store.StoreJdbcConfiguration;
import io.github.jaeseongs95.opermand.store.UtcTimestamps;
import io.github.jaeseongs95.opermand.store.artifact.StagedRemoveTestAccess;
import io.github.jaeseongs95.opermand.store.audit.JdbcAuditLog;
import io.github.jaeseongs95.opermand.store.audit.JdbcRefusalStreakLog;
import io.github.jaeseongs95.opermand.store.desktop.DesktopLeaseRowRepository;
import io.github.jaeseongs95.opermand.store.desktop.JdbcDesktopLeaseStore;
import io.github.jaeseongs95.opermand.store.device.JdbcDeviceTokenStore;
import io.github.jaeseongs95.opermand.store.migration.Migrations;
import io.github.jaeseongs95.opermand.store.session.JdbcAdminSessionStore;
import io.github.jaeseongs95.opermand.store.sql.SqlBuilder;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Opt-in integration verification against the local Docker Compose PostgreSQL 18 instance
 * ({@code dev/test-db/compose.yaml}). Never included on the product or default H2 unit-test classpath.
 */
@VeridgerKind("INT")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PostgresExternalDbmsTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-20T05:00:00.123456Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
    private static final int EXPECTED_EXPAND_MIGRATIONS = 22;
    private static final Pattern SAFE_IDENT = Pattern.compile("[a-zA-Z_][a-zA-Z0-9_]*");

    private String baseJdbcUrl;
    private String ownerUser;
    private String ownerPassword;
    private String appUser;
    private String appPassword;
    private String isolatedDbName;
    private String isolatedJdbcUrl;
    private DriverManagerDataSource ownerDataSource;
    private DriverManagerDataSource appDataSource;

    @BeforeAll
    void createIsolatedDatabase() throws IOException, SQLException {
        baseJdbcUrl = requireProperty("opermand.test.db.jdbc-url");
        ownerUser = requireProperty("opermand.test.db.user");
        ownerPassword = readPasswordFile(requireProperty("opermand.test.db.password-file"));
        appUser = requireProperty("opermand.test.db.app-user");
        appPassword = readPasswordFile(requireProperty("opermand.test.db.app-password-file"));

        byte[] suffix = new byte[4];
        new SecureRandom().nextBytes(suffix);
        isolatedDbName = "opermand_it_" + Instant.now().getEpochSecond() + "_" + HexFormat.of().formatHex(suffix);
        isolatedJdbcUrl = replaceDatabaseName(baseJdbcUrl, isolatedDbName);
        String qDb = quoteIdent(isolatedDbName);
        String qOwner = quoteIdent(ownerUser);
        String qApp = quoteIdent(appUser);

        try (Connection conn = openConnection(baseJdbcUrl, ownerUser, ownerPassword);
             Statement stmt = conn.createStatement()) {
            stmt.execute(
                "CREATE DATABASE " + qDb
                    + " OWNER " + qOwner
                    + " ENCODING 'UTF8' TEMPLATE template0 LC_COLLATE 'C.UTF-8' LC_CTYPE 'C.UTF-8'"
            );
        } catch (SQLException ex) {
            throw new IllegalStateException(
                "Failed to connect to local PostgreSQL test DB at " + baseJdbcUrl
                    + ". Start it with: docker compose -f dev/test-db/compose.yaml up -d --wait",
                ex
            );
        }
        try (Connection conn = openConnection(isolatedJdbcUrl, ownerUser, ownerPassword);
             Statement stmt = conn.createStatement()) {
            stmt.execute("REVOKE ALL ON DATABASE " + qDb + " FROM PUBLIC");
            stmt.execute("GRANT CONNECT, TEMPORARY, CREATE ON DATABASE " + qDb + " TO " + qOwner);
            stmt.execute("GRANT CONNECT, TEMPORARY ON DATABASE " + qDb + " TO " + qApp);
            stmt.execute("ALTER SCHEMA public OWNER TO " + qOwner);
            stmt.execute("REVOKE ALL ON SCHEMA public FROM PUBLIC");
            stmt.execute("GRANT USAGE, CREATE ON SCHEMA public TO " + qOwner);
            stmt.execute("GRANT USAGE ON SCHEMA public TO " + qApp);
            stmt.execute(
                "ALTER DEFAULT PRIVILEGES FOR ROLE " + qOwner
                    + " IN SCHEMA public GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO " + qApp
            );
            stmt.execute(
                "ALTER DEFAULT PRIVILEGES FOR ROLE " + qOwner
                    + " IN SCHEMA public GRANT USAGE, SELECT ON SEQUENCES TO " + qApp
            );
        }

        ownerDataSource = new DriverManagerDataSource(isolatedJdbcUrl, ownerUser, ownerPassword);
        appDataSource = new DriverManagerDataSource(isolatedJdbcUrl, appUser, appPassword);
    }

    @AfterAll
    void dropIsolatedDatabase() throws SQLException {
        if (isolatedDbName == null || baseJdbcUrl == null) {
            return;
        }
        try (Connection conn = openConnection(baseJdbcUrl, ownerUser, ownerPassword);
             Statement stmt = conn.createStatement()) {
            stmt.execute("DROP DATABASE IF EXISTS " + quoteIdent(isolatedDbName) + " WITH (FORCE)");
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0528")
    @Test
    @DisplayName("Enforces scram-sha-256 auth, UTC server defaults, UTF-8 encoding, append-only grants, 22 migrations, and core stores on PostgreSQL 18")
    void verifiesAuthMigrationsAndStoresOnPostgres18() throws Exception {
        // 1. Wrong password must be rejected with SQLState 28P01 (scram-sha-256 enforced, no trust auth).
        assertThatThrownBy(() -> openConnection(isolatedJdbcUrl, ownerUser, ownerPassword + "-wrong").close())
            .isInstanceOf(SQLException.class)
            .satisfies(ex -> assertThat(extractSqlState(ex)).isEqualTo("28P01"));

        // 2. Verify UTF8 encoding, C/C.UTF-8 collation, server UTC log_timezone, and timezone startup behavior.
        try (Connection appConn = appDataSource.getConnection();
             Statement stmt = appConn.createStatement();
             ResultSet rs = stmt.executeQuery(
                 "SELECT current_user, current_setting('server_encoding'), "
                     + "(SELECT datcollate FROM pg_database WHERE datname = current_database()), "
                     + "(SELECT datctype FROM pg_database WHERE datname = current_database()), "
                     + "(SELECT setting FROM pg_settings WHERE name = 'log_timezone'), "
                     + "(SELECT source FROM pg_settings WHERE name = 'log_timezone'), "
                     + "(SELECT setting FROM pg_settings WHERE name = 'TimeZone'), "
                     + "(SELECT boot_val FROM pg_settings WHERE name = 'TimeZone'), "
                     + "(SELECT source FROM pg_settings WHERE name = 'TimeZone')"
             )) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).isEqualTo(appUser);
            assertThat(rs.getString(2)).isEqualTo("UTF8");
            assertThat(rs.getString(3)).isIn("C", "C.UTF-8");
            assertThat(rs.getString(4)).isIn("C", "C.UTF-8");
            assertThat(rs.getString(5)).isEqualTo("UTC");
            assertThat(rs.getString(6)).isNotEqualTo("client");
            String tzSetting = rs.getString(7);
            String tzBoot = rs.getString(8);
            String tzSource = rs.getString(9);
            assertThat(tzBoot).isIn("GMT", "UTC");
            if ("client".equals(tzSource)) {
                // pgjdbc sends the JVM default zone in the startup packet, overriding the server default for the session.
                assertThat(ZoneId.of(tzSetting).getRules()).isEqualTo(ZoneId.systemDefault().getRules());
            } else {
                assertThat(tzSetting).isIn("UTC", "GMT");
            }
        }

        // Verify explicit session TimeZone=UTC is accepted on PostgreSQL 18.
        try (Connection utcConn = openConnection(isolatedJdbcUrl, appUser, appPassword);
             Statement stmt = utcConn.createStatement()) {
            stmt.execute("SET TIME ZONE 'UTC'");
            try (ResultSet rs = stmt.executeQuery("SELECT current_setting('timezone')")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString(1)).isEqualTo("UTC");
            }
        }

        // 3. Apply all expand migrations (V1 through V22) and verify exact history count & idempotent second execution.
        Migrations migrations = new Migrations(FIXED_CLOCK, ownerDataSource);
        assertThat(migrations.expand()).isEqualTo(EXPECTED_EXPAND_MIGRATIONS);
        assertThat(migrations.expand()).isZero();

        // Revoke UPDATE/DELETE on all append-only tables post-migration as required by least-privilege setup.
        try (Connection ownerConn = ownerDataSource.getConnection();
             Statement stmt = ownerConn.createStatement()) {
            stmt.execute("REVOKE UPDATE, DELETE ON TABLE audit_record, operation_execution_timeline, device_token, device_token_revocation, operation_event FROM " + quoteIdent(appUser));
        }

        // 4. Verify PostgreSQL SqlBuilder catalog & Korean encoding probe queries.
        JdbcTemplate ownerJdbc = new JdbcTemplate(ownerDataSource);
        assertThat(ownerJdbc.queryForObject(
            "SELECT COUNT(*) FROM portal_meta.expand_history WHERE outcome = 'SUCCEEDED'", Long.class
        )).isEqualTo(EXPECTED_EXPAND_MIGRATIONS);
        assertThat(ownerJdbc.queryForObject("SELECT COUNT(*) FROM portal_meta.expand_history", Long.class))
            .isEqualTo(EXPECTED_EXPAND_MIGRATIONS);

        assertThat(ownerJdbc.queryForObject(SqlBuilder.generateSchemaExistsQuery(SqlBuilder.Database.POSTGRESQL), Integer.class, "public"))
            .isGreaterThanOrEqualTo(1);
        assertThat(ownerJdbc.queryForObject(
            SqlBuilder.generateTableExistsQuery(SqlBuilder.Database.POSTGRESQL), Integer.class, "public", "audit_record"
        )).isEqualTo(1);
        assertThat(ownerJdbc.queryForObject(
            SqlBuilder.generateCurrentSchemaTableExistsQuery(SqlBuilder.Database.POSTGRESQL), Integer.class, "desktop_lease"
        )).isEqualTo(1);
        try (Connection conn = ownerDataSource.getConnection();
             PreparedStatement probe = conn.prepareStatement(SqlBuilder.generateEncodingProbe(SqlBuilder.Database.POSTGRESQL))) {
            probe.setString(1, "가나다");
            probe.setString(2, "가나다");
            try (ResultSet rs = probe.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(3);
                assertThat(rs.getString(2)).isEqualTo("가나다");
            }
        }

        // 5. Verify JdbcAuditLog round-trip (Korean UTF-8, microsecond UTC timestamp, tx rollback/commit) via app role.
        UtcTimestamps timestamps = new UtcTimestamps();
        JdbcClient appClient = JdbcClient.create(appDataSource);
        JdbcTemplate appJdbc = new JdbcTemplate(appDataSource);
        JdbcAuditLog auditLog = new JdbcAuditLog(appClient, FIXED_CLOCK, timestamps);
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(appDataSource));
        OperationId op = new OperationId("a".repeat(48));

        tx.executeWithoutResult(status -> {
            auditLog.append(new AuditEvent(AuditAction.SUBMITTED, op, "롤백 검증"));
            status.setRollbackOnly();
        });
        assertThat(appClient.sql("SELECT COUNT(*) FROM audit_record").query(Long.class).single()).isZero();

        String koreanNote = "PostgreSQL 18 감사 기록 검증";
        tx.executeWithoutResult(_ ->
            auditLog.append(new AuditEvent(
                AuditAction.DEVICE_TOKEN_ISSUED,
                new AuditSubject.DeviceSubject("pg-laptop"),
                AuditActorKind.OWNER,
                "corr-pg-18",
                koreanNote
            ))
        );

        String storedNote = appClient.sql("SELECT note FROM audit_record WHERE correlation_key = :k")
            .param("k", "corr-pg-18")
            .query(String.class)
            .single();
        assertThat(storedNote).isEqualTo(koreanNote);

        LocalDateTime storedAt = appClient.sql("SELECT occurred_at FROM audit_record WHERE correlation_key = :k")
            .param("k", "corr-pg-18")
            .query((rs, _) -> rs.getObject(1, LocalDateTime.class))
            .single();
        assertThat(storedAt).isEqualTo(LocalDateTime.ofInstant(FIXED_NOW, ZoneOffset.UTC));
        assertThat(timestamps.read(storedAt)).isEqualTo(FIXED_NOW);

        // 6. Verify JdbcDeviceTokenStore insert, lookup, list, and idempotent revocation via app role.
        JdbcDeviceTokenStore tokenStore = new JdbcDeviceTokenStore(appClient, appJdbc, timestamps);
        DeviceTokenId tokenId = new DeviceTokenId("pgDevToken000000000001");
        DeviceToken token = new DeviceToken(
            tokenId,
            "postgres-device",
            new DeviceTokenSecretDigest("b".repeat(64)),
            FIXED_NOW,
            "owner",
            null,
            null
        );
        tokenStore.insert(token);
        Optional<DeviceToken> loaded = tokenStore.findById(tokenId);
        assertThat(loaded).isPresent();
        assertThat(loaded.orElseThrow().createdAt()).isEqualTo(FIXED_NOW);
        assertThat(tokenStore.listAll()).extracting(s -> s.id().value()).containsExactly("pgDevToken000000000001");
        assertThat(tokenStore.appendRevocationIfAbsent(tokenId, FIXED_NOW.plusSeconds(10), "owner")).isTrue();
        assertThat(tokenStore.appendRevocationIfAbsent(tokenId, FIXED_NOW.plusSeconds(20), "owner")).isFalse();

        // 7. Verify SQL CHECK constraint (23514), least-privilege DDL/append-only denials (42501).
        assertThatThrownBy(() -> appClient.sql(
            "INSERT INTO audit_record (id, occurred_at, action, subject_kind, actor_kind, note) "
                + "VALUES (:id, :at, 'NOT_AN_ACTION', 'NONE', 'SYSTEM', 'bad')"
        ).param("id", "c".repeat(48)).param("at", timestamps.write(FIXED_NOW)).update())
            .isInstanceOf(DataAccessException.class)
            .satisfies(ex -> assertThat(extractSqlState(ex)).isEqualTo("23514"));
        assertThatThrownBy(() -> appClient.sql("CREATE TABLE forbidden_app_ddl (id INT)").update())
            .isInstanceOf(DataAccessException.class)
            .satisfies(ex -> assertThat(extractSqlState(ex)).isEqualTo("42501"));
        assertThatThrownBy(() -> appClient.sql("UPDATE audit_record SET note = 'tampered' WHERE correlation_key = 'corr-pg-18'").update())
            .isInstanceOf(DataAccessException.class)
            .satisfies(ex -> assertThat(extractSqlState(ex)).isEqualTo("42501"));
        assertThatThrownBy(() -> appClient.sql("DELETE FROM audit_record WHERE correlation_key = 'corr-pg-18'").update())
            .isInstanceOf(DataAccessException.class)
            .satisfies(ex -> assertThat(extractSqlState(ex)).isEqualTo("42501"));

        // Verify append-only enforcement on operation_execution_timeline.
        String timelineOpId = "9".repeat(48);
        String hex64 = "0".repeat(64);
        appClient.sql(
            "INSERT INTO operation (id, request_key, owner_id, target_id, target_revision, kind, state, version, approval_mode, profile, contract_digest, created_at, updated_at, recovery_reason, audit_failure) "
                + "VALUES (:id, 'req-pg-timeline-001', 'o', 'lin', :hex, 'COMMAND', 'RUNNING', 1, 'OWNER', 'lin_rw', :hex, :at, :at, 'NONE', 'NONE')"
        ).param("id", timelineOpId).param("hex", hex64).param("at", timestamps.write(FIXED_NOW)).update();
        appClient.sql(
            "INSERT INTO operation_execution_timeline (operation_id, phase, occurred_at) VALUES (:id, 'CONNECTED', :at)"
        ).param("id", timelineOpId).param("at", timestamps.write(FIXED_NOW)).update();
        assertThat(appClient.sql("SELECT COUNT(*) FROM operation_execution_timeline WHERE operation_id = :id")
            .param("id", timelineOpId).query(Long.class).single()).isEqualTo(1L);
        assertThatThrownBy(() -> appClient.sql(
            "UPDATE operation_execution_timeline SET phase = 'CLOSED' WHERE operation_id = :id"
        ).param("id", timelineOpId).update())
            .isInstanceOf(DataAccessException.class)
            .satisfies(ex -> assertThat(extractSqlState(ex)).isEqualTo("42501"));
        assertThatThrownBy(() -> appClient.sql(
            "DELETE FROM operation_execution_timeline WHERE operation_id = :id"
        ).param("id", timelineOpId).update())
            .isInstanceOf(DataAccessException.class)
            .satisfies(ex -> assertThat(extractSqlState(ex)).isEqualTo("42501"));

        // Verify append-only enforcement on device_token, device_token_revocation, and operation_event.
        assertThatThrownBy(() -> appClient.sql(
            "UPDATE device_token SET name = 'tampered' WHERE id = :id"
        ).param("id", tokenId.value()).update())
            .isInstanceOf(DataAccessException.class)
            .satisfies(ex -> assertThat(extractSqlState(ex)).isEqualTo("42501"));
        assertThatThrownBy(() -> appClient.sql(
            "DELETE FROM device_token WHERE id = :id"
        ).param("id", tokenId.value()).update())
            .isInstanceOf(DataAccessException.class)
            .satisfies(ex -> assertThat(extractSqlState(ex)).isEqualTo("42501"));
        assertThatThrownBy(() -> appClient.sql(
            "UPDATE device_token_revocation SET revoked_by = 'tampered' WHERE token_id = :id"
        ).param("id", tokenId.value()).update())
            .isInstanceOf(DataAccessException.class)
            .satisfies(ex -> assertThat(extractSqlState(ex)).isEqualTo("42501"));
        assertThatThrownBy(() -> appClient.sql(
            "DELETE FROM device_token_revocation WHERE token_id = :id"
        ).param("id", tokenId.value()).update())
            .isInstanceOf(DataAccessException.class)
            .satisfies(ex -> assertThat(extractSqlState(ex)).isEqualTo("42501"));

        appClient.sql(
            "INSERT INTO operation_event (operation_id, version, state, occurred_at) VALUES (:id, 1, 'RUNNING', :at)"
        ).param("id", timelineOpId).param("at", timestamps.write(FIXED_NOW)).update();
        assertThat(appClient.sql("SELECT COUNT(*) FROM operation_event WHERE operation_id = :id AND version = 1")
            .param("id", timelineOpId).query(Long.class).single()).isEqualTo(1L);
        assertThatThrownBy(() -> appClient.sql(
            "UPDATE operation_event SET state = 'FAILED' WHERE operation_id = :id AND version = 1"
        ).param("id", timelineOpId).update())
            .isInstanceOf(DataAccessException.class)
            .satisfies(ex -> assertThat(extractSqlState(ex)).isEqualTo("42501"));
        assertThatThrownBy(() -> appClient.sql(
            "DELETE FROM operation_event WHERE operation_id = :id AND version = 1"
        ).param("id", timelineOpId).update())
            .isInstanceOf(DataAccessException.class)
            .satisfies(ex -> assertThat(extractSqlState(ex)).isEqualTo("42501"));

        // 8. Verify Spring Data JDBC @Query Instant stores (DesktopLeaseStore, StagedRemoveStore) + non-empty LIMIT.
        verifySpringDataStoresAndLimitOnPostgres18(hex64, timestamps);

        // 9. Verify JdbcAdminSessionStore (Savepoint savePolicy inside tx + session lifecycle).
        verifyAdminSessionStoreOnPostgres18(appClient, appJdbc, timestamps, tx);

        // 10. Verify JdbcRefusalStreakLog (concurrent non-tx race + Savepoint protection inside active tx).
        verifyRefusalStreakLogOnPostgres18(appJdbc, timestamps, tx);

        // 11. Verify JdbcOAuthRepository (UNION ALL + EXPLAIN), JdbcManagedTargetStore, and operation_fence PK-leading lookup.
        verifyOAuthTargetAndFenceOnPostgres18(appDataSource, appClient, appJdbc, timestamps, tx, hex64);

        List<String> tables = appClient.sql(
            "SELECT table_name FROM information_schema.tables WHERE table_schema = 'public' ORDER BY table_name"
        ).query(String.class).list();
        assertThat(tables).contains("audit_record", "device_token", "desktop_lease", "oauth_client", "operation");
    }

    private void verifySpringDataStoresAndLimitOnPostgres18(String hex64, UtcTimestamps timestamps) throws Exception {
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.registerBean("dataSource", DataSource.class, () -> appDataSource);
            ctx.register(PgSpringDataConfig.class);
            ctx.refresh();

            DesktopLeaseStore leases = ctx.getBean(DesktopLeaseStore.class);
            StagedRemoveStore stagedRemoves = ctx.getBean(StagedRemoveStore.class);

            String sess1 = UUID.randomUUID().toString();
            String sess2 = UUID.randomUUID().toString();
            Instant opened1 = FIXED_NOW;
            Instant opened2 = FIXED_NOW.plusSeconds(1);
            leases.insert(new DesktopLeaseRecord(
                sess1, new RequestKey("pg-desk-op-00001"), new Digest(hex64), new TargetId("lin"), TargetRevision.of(hex64),
                DesktopLeaseBackend.XVNC, 1L, DesktopLeaseState.OPEN, opened1, opened1.plusSeconds(300), null, 1L, new OwnerId("owner")
            ));
            leases.insert(new DesktopLeaseRecord(
                sess2, new RequestKey("pg-desk-op-00002"), new Digest(hex64), new TargetId("lin"), TargetRevision.of(hex64),
                DesktopLeaseBackend.XVNC, 1L, DesktopLeaseState.OPEN, opened2, opened2.plusSeconds(300), null, 1L, new OwnerId("owner")
            ));
            assertThat(leases.countOpen()).isEqualTo(2L);
            assertThat(leases.countOpenForTarget(new TargetId("lin"))).isEqualTo(2L);
            assertThat(leases.findBySessionId(sess1).orElseThrow().openedAt()).isEqualTo(opened1);
            assertThat(leases.findByOperationKey(new RequestKey("pg-desk-op-00002")).orElseThrow().sessionId()).isEqualTo(sess2);

            // Non-empty LIMIT verification: 2 rows exist, LIMIT 1 returns exactly 1 row.
            JdbcClient appClient = JdbcClient.create(appDataSource);
            List<String> limited = appClient.sql(
                "SELECT session_id FROM desktop_lease ORDER BY opened_at " + new SqlBuilder(appDataSource).generateLimit(":lim")
            ).param("lim", 1).query(String.class).list();
            assertThat(limited).containsExactly(sess1);

            // Concurrent close/expire race on sess1: exactly one wins and microsecond closedAt is preserved.
            Instant closedAt = FIXED_NOW.plusSeconds(60);
            assertThat(leases.closeIfOpen(sess1, 99L, closedAt)).isFalse();
            CyclicBarrier barrier = new CyclicBarrier(2);
            try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
                try {
                    Future<Boolean> closeFuture = pool.submit(() -> {
                        barrier.await(5, TimeUnit.SECONDS);
                        return leases.closeIfOpen(sess1, 1L, closedAt);
                    });
                    Future<Boolean> expireFuture = pool.submit(() -> {
                        barrier.await(5, TimeUnit.SECONDS);
                        return leases.expireIfOpen(sess1, 1L, closedAt.plusSeconds(5));
                    });
                    assertThat(List.of(closeFuture.get(10, TimeUnit.SECONDS), expireFuture.get(10, TimeUnit.SECONDS)))
                        .containsExactlyInAnyOrder(true, false);
                } finally {
                    pool.shutdownNow();
                }
            }
            assertThat(leases.findBySessionId(sess1).orElseThrow().closedAt())
                .isIn(closedAt, closedAt.plusSeconds(5));

            Instant expireAllAt = FIXED_NOW.plusSeconds(120);
            assertThat(leases.expireAllOpen(expireAllAt)).isEqualTo(1);
            assertThat(leases.findBySessionId(sess2).orElseThrow().closedAt()).isEqualTo(expireAllAt);

            // StagedRemoveStore @Query Instant round-trip and duplicate conflict check.
            String artifactHex = "d".repeat(48);
            appClient.sql(
                "INSERT INTO artifact (id, direction, purpose, state, public_uuid, owner_id, operation_key, file_name, "
                    + "size_bytes, received_bytes, chunk_count, file_target_binding, upload_protocol, overwrite_mode, "
                    + "elevation, retention, expires_at, version, created_at) "
                    + "VALUES (:id, 'UPLOAD', 'STAGED', 'READY', :uuid, 'owner-pg', 'op-pg-art-1', 'sample.bin', "
                    + "10, 10, 1, 'UNBOUND', 'MCP_JSON_V1', 'REPLACE', 'NONE', 'RELEASABLE', :exp, 1, :at)"
            ).param("id", artifactHex).param("uuid", UUID.randomUUID().toString())
                .param("exp", timestamps.write(FIXED_NOW.plusSeconds(3600))).param("at", timestamps.write(FIXED_NOW)).update();
            ArtifactId artifactId = new ArtifactId(artifactHex);
            StagedRemoveRecord record = new StagedRemoveRecord(artifactId, "rm-op-1", new Digest(hex64), StagedRemoveState.RESERVED, null);
            stagedRemoves.reserve(record);
            assertThatThrownBy(() -> stagedRemoves.reserve(record))
                .isInstanceOfSatisfying(RequestRefusedException.class,
                    ex -> assertThat(ex.code()).isEqualTo(RequestErrorCode.OPERATION_KEY_CONFLICT));
            Instant settledAt = FIXED_NOW.plusSeconds(42);
            stagedRemoves.markSettled(artifactId, "rm-op-1", settledAt);
            StagedRemoveRecord loaded = stagedRemoves.find(artifactId, "rm-op-1").orElseThrow();
            assertThat(loaded.state()).isEqualTo(StagedRemoveState.SETTLED);
            assertThat(loaded.settledAt()).isEqualTo(settledAt);
        }
    }

    private void verifyAdminSessionStoreOnPostgres18(JdbcClient appClient, JdbcTemplate appJdbc, UtcTimestamps timestamps, TransactionTemplate tx) {
        JdbcAdminSessionStore sessions = new JdbcAdminSessionStore(appClient, appJdbc, timestamps);
        // Real two-connection 23505 race inside an active PG18 transaction: table starts empty so Connection 1's real
        // UPDATE affects 0 rows, Connection 2 commits row id=1 just before Connection 1 prepares INSERT, and Connection 1
        // recovers via Savepoint rollback + release + UPDATE without poisoning the outer transaction (no 25P02).
        appJdbc.update("DELETE FROM admin_session_policy");
        AtomicBoolean peerInserted = new AtomicBoolean(false);
        JdbcAdminSessionStore racingSessions = createRacingAdminSessionStore(appClient, timestamps, peerInserted);
        AdminSessionPolicy updated = tx.execute(_ -> {
            AdminSessionPolicy res = racingSessions.savePolicy(240, "pg-race", FIXED_NOW.plusSeconds(10));
            assertThat(appJdbc.queryForObject("SELECT COUNT(*) FROM admin_session_policy", Long.class)).isEqualTo(1L);
            return res;
        });
        assertThat(peerInserted).isTrue();
        assertThat(updated).isNotNull();
        assertThat(updated.ttlMinutes()).isEqualTo(240);
        assertThat(updated.updatedBy()).isEqualTo("pg-race");

        // Non-duplicate PG18 error (22021 invalid UTF-8 NUL byte) inside savePolicy must roll back savepoint without poisoning outer tx (no 25P02).
        appJdbc.update("DELETE FROM admin_session_policy");
        Long countAfterBadSave = tx.execute(_ -> {
            assertThatThrownBy(() -> sessions.savePolicy(180, "bad\0by", FIXED_NOW.plusSeconds(20)))
                .isInstanceOf(DataAccessException.class)
                .satisfies(ex -> assertThat(extractSqlState(ex)).isEqualTo("22021"));
            return appJdbc.queryForObject("SELECT COUNT(*) FROM admin_session_policy", Long.class);
        });
        assertThat(countAfterBadSave).isZero();
        sessions.savePolicy(120, "pg-seed", FIXED_NOW);

        String familyId = UUID.randomUUID().toString();
        String tokenHash = "e".repeat(64);
        sessions.insertFamily(new AdminSessionFamily(
            familyId, "pg-admin", "token", "2".repeat(64), "3".repeat(64), "Chrome", "1".repeat(64),
            FIXED_NOW, FIXED_NOW, FIXED_NOW, FIXED_NOW.plusSeconds(600), null, null
        ));
        sessions.insertToken(new AdminSessionToken(tokenHash, familyId, FIXED_NOW, null));
        assertThat(sessions.markTokenRotated(tokenHash, FIXED_NOW.plusSeconds(5))).isTrue();
        assertThat(sessions.revokeFamily(familyId, FIXED_NOW.plusSeconds(10), AdminSessionRevocationReason.REVOKED)).isTrue();
        Integer pruned = tx.execute(_ -> sessions.pruneExpired(FIXED_NOW.plusSeconds(10)));
        assertThat(pruned).isEqualTo(1);
        assertThat(sessions.findFamily(familyId)).isEmpty();
    }

    private void verifyRefusalStreakLogOnPostgres18(JdbcTemplate appJdbc, UtcTimestamps timestamps, TransactionTemplate tx) throws Exception {
        // 1. Concurrent 4-thread race outside transaction aggregates cleanly into one OPEN streak.
        JdbcRefusalStreakLog streaks = new JdbcRefusalStreakLog(appJdbc, timestamps);
        CyclicBarrier barrier = new CyclicBarrier(4);
        try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
            try {
                List<Future<Void>> futures = new ArrayList<>(4);
                for (int i = 0; i < 4; i++) {
                    final Instant at = FIXED_NOW.plusMillis(i);
                    futures.add(pool.submit(() -> {
                        barrier.await(5, TimeUnit.SECONDS);
                        streaks.record(RefusalStreakKind.ADMIN_LOGIN_REFUSED, "10.0.0.50", "pg-concurrent", at);
                        return null;
                    }));
                }
                for (Future<Void> f : futures) {
                    f.get(10, TimeUnit.SECONDS);
                }
            } finally {
                pool.shutdownNow();
            }
        }
        assertThat(appJdbc.queryForObject(
            "SELECT attempt_count FROM audit_refusal_streak WHERE source_key = '10.0.0.50' AND subject_key = 'pg-concurrent'",
            Long.class
        )).isEqualTo(4L);

        // 2. Cross-connection unique-key race inside an active PG18 transaction must NOT poison the transaction (no 25P02).
        AtomicBoolean injected = new AtomicBoolean(false);
        JdbcRefusalStreakLog racingStreaks = createRacingRefusalStreakLog(timestamps, injected);
        Long followUpCount = tx.execute(_ -> {
            racingStreaks.record(RefusalStreakKind.ADMIN_LOGIN_REFUSED, "10.0.0.55", "tx-owner", FIXED_NOW.plusSeconds(1));
            return appJdbc.queryForObject(
                "SELECT attempt_count FROM audit_refusal_streak WHERE source_key = '10.0.0.55' AND subject_key = 'tx-owner'",
                Long.class
            );
        });
        assertThat(injected).isTrue();
        assertThat(followUpCount).isEqualTo(2L);

        // 3. Defense-in-depth: NUL bytes and unpaired surrogates are sanitized in bound() so PG18 audit records are never lost.
        String sanitizedSubject = tx.execute(_ -> {
            streaks.record(RefusalStreakKind.ADMIN_LOGIN_REFUSED, "10.0.0.56", "bad\0subject", FIXED_NOW.plusSeconds(2));
            streaks.record(RefusalStreakKind.ADMIN_LOGIN_REFUSED, "10.0.0.57", "lone\uD83Dhigh", FIXED_NOW.plusSeconds(2));
            return appJdbc.queryForObject(
                "SELECT subject_key FROM audit_refusal_streak WHERE source_key = '10.0.0.56'",
                String.class
            );
        });
        assertThat(sanitizedSubject).isEqualTo("bad\uFFFDsubject");
        assertThat(appJdbc.queryForObject(
            "SELECT subject_key FROM audit_refusal_streak WHERE source_key = '10.0.0.57'",
            String.class
        )).isEqualTo("lone\uFFFDhigh");

        // 4. Genuine server-side PG18 22021 error (bypassing bound()) inside record() and closeOpen() must NOT poison outer tx (no 25P02).
        JdbcRefusalStreakLog failingPgStreaks = createRawNulFailingStreaks(appDataSource, timestamps);
        Long countAfterBadStreak = tx.execute(_ -> {
            failingPgStreaks.record(RefusalStreakKind.ADMIN_LOGIN_REFUSED, "10.0.0.58", "trigger-raw-nul", FIXED_NOW.plusSeconds(3));
            failingPgStreaks.closeOpen(RefusalStreakKind.ADMIN_LOGIN_REFUSED, "10.0.0.58", FIXED_NOW.plusSeconds(4));
            return appJdbc.queryForObject(
                "SELECT attempt_count FROM audit_refusal_streak WHERE source_key = '10.0.0.55' AND subject_key = 'tx-owner'",
                Long.class
            );
        });
        assertThat(countAfterBadStreak).isEqualTo(2L);
    }

    private static JdbcRefusalStreakLog createRawNulFailingStreaks(
        DataSource appDataSource,
        UtcTimestamps timestamps
    ) {
        org.springframework.jdbc.core.JdbcOperations rawNulOps = new JdbcTemplate(appDataSource) {
            @Override
            public <T> T execute(org.springframework.jdbc.core.@NonNull ConnectionCallback<T> action) {
                return super.execute((org.springframework.jdbc.core.ConnectionCallback<T>) conn -> action.doInConnection(injectingRawNulConnection(conn)));
            }
        };
        return new JdbcRefusalStreakLog(rawNulOps, timestamps);
    }

    private static Connection injectingRawNulConnection(Connection delegate) {
        return (Connection) java.lang.reflect.Proxy.newProxyInstance(
            Connection.class.getClassLoader(),
            new Class<?>[] {Connection.class},
            (_, method, args) -> {
                Object result;
                try {
                    result = method.invoke(delegate, args);
                } catch (java.lang.reflect.InvocationTargetException ex) {
                    throw ex.getTargetException();
                }
                if ("prepareStatement".equals(method.getName()) && result instanceof PreparedStatement ps
                    && args != null && args.length >= 1 && args[0] instanceof String sql
                    && (sql.contains("SET attempt_count") || sql.contains("SET state = 'DONE'"))) {
                    return java.lang.reflect.Proxy.newProxyInstance(
                        PreparedStatement.class.getClassLoader(),
                        new Class<?>[] {PreparedStatement.class},
                        (_, psMethod, psArgs) -> {
                            Object[] nextArgs = psArgs;
                            if ("setString".equals(psMethod.getName()) && psArgs != null && psArgs.length == 2
                                && psArgs[1] instanceof String s && (s.equals("trigger-raw-nul") || s.equals("10.0.0.58"))) {
                                nextArgs = new Object[] {psArgs[0], "raw\0nul"};
                            }
                            try {
                                return psMethod.invoke(ps, nextArgs);
                            } catch (java.lang.reflect.InvocationTargetException ex) {
                                throw ex.getTargetException();
                            }
                        }
                    );
                }
                return result;
            }
        );
    }

    private static Connection interceptingConnection(Connection delegate, java.util.function.Consumer<String> onPrepare) {
        return (Connection) java.lang.reflect.Proxy.newProxyInstance(
            Connection.class.getClassLoader(),
            new Class<?>[] {Connection.class},
            (_, method, args) -> {
                if ("prepareStatement".equals(method.getName()) && args != null && args.length >= 1 && args[0] instanceof String sql) {
                    onPrepare.accept(sql);
                }
                try {
                    return method.invoke(delegate, args);
                } catch (java.lang.reflect.InvocationTargetException ex) {
                    throw ex.getTargetException();
                }
            }
        );
    }

    private static String extractSqlState(Throwable ex) {
        Throwable current = ex;
        for (int depth = 0; current != null && depth < 16; depth++) {
            if (current instanceof SQLException sqlEx && sqlEx.getSQLState() != null) {
                return sqlEx.getSQLState();
            }
            current = current.getCause();
        }
        return null;
    }

    private static String quoteIdent(String identifier) {
        if (identifier == null || !SAFE_IDENT.matcher(identifier).matches()) {
            throw new IllegalArgumentException("Unsafe SQL identifier: " + identifier);
        }
        return "\"" + identifier + "\"";
    }

    @Configuration(proxyBeanMethods = false)
    @Import({StoreJdbcConfiguration.class, StagedRemoveTestAccess.class})
    @EnableJdbcRepositories(basePackages = {
        "io.github.jaeseongs95.opermand.store.desktop",
        "io.github.jaeseongs95.opermand.store.artifact"
    })
    static class PgSpringDataConfig extends AbstractJdbcConfiguration {

        @Bean
        JdbcDesktopLeaseStore jdbcDesktopLeaseStore(
            DesktopLeaseRowRepository rows,
            org.springframework.data.jdbc.core.JdbcAggregateOperations aggregates
        ) {
            return new JdbcDesktopLeaseStore(rows, aggregates);
        }

        @Bean
        NamedParameterJdbcOperations namedParameterJdbcOperations(ObjectProvider<DataSource> dataSourceProvider) {
            return new NamedParameterJdbcTemplate(dataSourceProvider.getObject());
        }

        @Bean
        PlatformTransactionManager transactionManager(ObjectProvider<DataSource> dataSourceProvider) {
            return new DataSourceTransactionManager(dataSourceProvider.getObject());
        }
    }

    private static Connection openConnection(String url, String user, String password) throws SQLException {
        return DriverManager.getConnection(url, user, password);
    }

    private static String requireProperty(String key) {
        String value = System.getProperty(key);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Missing required system property: " + key);
        }
        return value.trim();
    }

    private static String readPasswordFile(String rawPath) throws IOException {
        Path path = Path.of(rawPath);
        String firstLine = Files.readAllLines(path, StandardCharsets.UTF_8).stream()
            .findFirst()
            .orElseThrow(() -> new IllegalStateException("Empty password file: " + path));
        return firstLine.replace("\r", "");
    }

    private static String replaceDatabaseName(String jdbcUrl, String newDbName) {
        int queryStart = jdbcUrl.indexOf('?');
        String base = queryStart >= 0 ? jdbcUrl.substring(0, queryStart) : jdbcUrl;
        String query = queryStart >= 0 ? jdbcUrl.substring(queryStart) : "";
        int lastSlash = base.lastIndexOf('/');
        if (lastSlash < 0) {
            throw new IllegalArgumentException("Invalid PostgreSQL JDBC URL: " + jdbcUrl);
        }
        return base.substring(0, lastSlash + 1) + newDbName + query;
    }

    private JdbcAdminSessionStore createRacingAdminSessionStore(JdbcClient appClient, UtcTimestamps timestamps, AtomicBoolean peerInserted) {
        org.springframework.jdbc.core.JdbcOperations raceOps = new JdbcTemplate(appDataSource) {
            @Override
            public <T> T execute(org.springframework.jdbc.core.@NonNull ConnectionCallback<T> action) {
                return super.execute((org.springframework.jdbc.core.ConnectionCallback<T>) conn -> action.doInConnection(interceptingConnection(conn, sql -> {
                    if (sql.contains("INSERT INTO admin_session_policy") && peerInserted.compareAndSet(false, true)) {
                        try (Connection peer = openConnection(isolatedJdbcUrl, appUser, appPassword);
                             PreparedStatement ps = peer.prepareStatement(
                                 "INSERT INTO admin_session_policy (id, ttl_minutes, updated_by, updated_at) VALUES (1, 120, 'pg-peer', ?)"
                             )) {
                            ps.setObject(1, timestamps.write(FIXED_NOW));
                            ps.executeUpdate();
                        } catch (SQLException ex) {
                            throw new IllegalStateException("External peer policy insert failed", ex);
                        }
                    }
                })));
            }
        };
        return new JdbcAdminSessionStore(appClient, raceOps, timestamps);
    }

    private void verifyOAuthTargetAndFenceOnPostgres18(
        DataSource appDataSource,
        JdbcClient appClient,
        JdbcTemplate appJdbc,
        UtcTimestamps timestamps,
        TransactionTemplate tx,
        String hex64
    ) {
        var namedJdbc = new org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate(appDataSource);
        var oauthRepo = new io.github.jaeseongs95.opermand.store.oauth.JdbcOAuthRepository(
            namedJdbc, timestamps, tools.jackson.databind.json.JsonMapper.builder().build(), new SqlBuilder(appDataSource)
        );
        var clientId = new io.github.jaeseongs95.opermand.domain.oauth.OAuthClientId("oc_pg18_union");
        Instant cutoff = FIXED_NOW.plusSeconds(3600);
        Instant past = FIXED_NOW.plusSeconds(60);
        Instant future = FIXED_NOW.plusSeconds(7200);
        oauthRepo.insertClient(new io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.ClientRow(
            clientId, null, "PG18 Client", List.of("http://127.0.0.1/cb"),
            io.github.jaeseongs95.opermand.domain.oauth.OAuthRegistrationKind.MANUAL,
            io.github.jaeseongs95.opermand.domain.oauth.OAuthClientAuthMethod.NONE,
            FIXED_NOW, "owner", null, null, FIXED_NOW
        ));
        var revFam = io.github.jaeseongs95.opermand.domain.oauth.OAuthFamilyId.random();
        var expFam = io.github.jaeseongs95.opermand.domain.oauth.OAuthFamilyId.random();
        var bothFam = io.github.jaeseongs95.opermand.domain.oauth.OAuthFamilyId.random();
        oauthRepo.insertTokenFamily(new io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.TokenFamilyRow(
            revFam, clientId, "oauth:pg", "https://mcp.example/mcp", "mcp:tools", "owner", FIXED_NOW, null, future, past, "owner",
            io.github.jaeseongs95.opermand.domain.oauth.OAuthRevocationReason.OWNER_REVOKED
        ));
        oauthRepo.insertTokenFamily(new io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.TokenFamilyRow(
            expFam, clientId, "oauth:pg", "https://mcp.example/mcp", "mcp:tools", "owner", FIXED_NOW, null, past, null, null, null
        ));
        oauthRepo.insertTokenFamily(new io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.TokenFamilyRow(
            bothFam, clientId, "oauth:pg", "https://mcp.example/mcp", "mcp:tools", "owner", FIXED_NOW, null, past, past, "owner",
            io.github.jaeseongs95.opermand.domain.oauth.OAuthRevocationReason.OWNER_REVOKED
        ));
        String hRev = io.github.jaeseongs95.opermand.app.oauth.OAuthTokens.sha256Hex("pg-rev");
        String hExp = io.github.jaeseongs95.opermand.app.oauth.OAuthTokens.sha256Hex("pg-exp");
        String hBoth = io.github.jaeseongs95.opermand.app.oauth.OAuthTokens.sha256Hex("pg-both");
        oauthRepo.insertRefreshToken(new io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.RefreshTokenRow(hRev, revFam, FIXED_NOW, null));
        oauthRepo.insertRefreshToken(new io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.RefreshTokenRow(hExp, expFam, FIXED_NOW, null));
        oauthRepo.insertRefreshToken(new io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.RefreshTokenRow(hBoth, bothFam, FIXED_NOW, null));

        assertThat(oauthRepo.findPrunableRefreshTokenHashes(cutoff, 10)).containsExactlyInAnyOrder(hRev, hExp, hBoth);
        assertThat(oauthRepo.listClients()).isNotEmpty();
        assertThat(oauthRepo.listSigningKeys()).isEmpty();
        assertThat(oauthRepo.listActiveTokenFamilies(FIXED_NOW)).hasSize(1);
        assertThat(oauthRepo.listActiveTokenFamilies(cutoff)).isEmpty();
        // Seed high-selectivity active rows + ANALYZE so PG18 chooses real index scans rather than tiny-table Seq Scan.
        for (int i = 0; i < 400; i++) {
            var bulkFam = io.github.jaeseongs95.opermand.domain.oauth.OAuthFamilyId.random();
            oauthRepo.insertTokenFamily(new io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.TokenFamilyRow(
                bulkFam, clientId, "oauth:pg", "https://mcp.example/mcp", "mcp:tools", "owner", FIXED_NOW, null, future, null, null, null
            ));
            oauthRepo.insertRefreshToken(new io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.RefreshTokenRow(
                io.github.jaeseongs95.opermand.app.oauth.OAuthTokens.sha256Hex("pg-live-" + i), bulkFam, FIXED_NOW, null
            ));
        }
        appJdbc.execute("ANALYZE oauth_token_family");
        appJdbc.execute("ANALYZE oauth_refresh_token");
        String oauthPlan = String.join("\n", namedJdbc.queryForList(
            "EXPLAIN " + io.github.jaeseongs95.opermand.store.oauth.JdbcOAuthRepository.FIND_PRUNABLE_REFRESH_TOKEN_HASHES_SQL,
            java.util.Map.of("cutoff", timestamps.write(cutoff)), String.class
        ));
        assertThat(oauthPlan)
            .contains("Append")
            .doesNotContain("Unique")
            .containsIgnoringCase("ix_oauth_tfam_rev_exp");

        // JdbcManagedTargetStore round-trip on PG18.
        var targetStore = new io.github.jaeseongs95.opermand.store.target.JdbcManagedTargetStore(appClient, appJdbc, timestamps);
        tx.executeWithoutResult(_ -> targetStore.initializeSeed(new io.github.jaeseongs95.opermand.app.target.ManagedTargetSnapshot(1L, FIXED_NOW, List.of(), List.of())));
        assertThat(targetStore.loadAll().version()).isEqualTo(1L);

        // operation_fence PK-leading index scan check on PG18 with realistic volume + ANALYZE.
        for (int i = 0; i < 400; i++) {
            String opId = "op-fence-" + i;
            String target = "target-" + (i % 50);
            String digest = io.github.jaeseongs95.opermand.app.oauth.OAuthTokens.sha256Hex("fence-" + i);
            appJdbc.update(
                "INSERT INTO operation_fence (target_id, target_revision, conflict_digest, operation_id) VALUES (?, 1, ?, ?)",
                target, digest, opId
            );
        }
        appJdbc.execute("ANALYZE operation_fence");
        String fencePlan = String.join("\n", appJdbc.queryForList(
            "EXPLAIN SELECT target_id, target_revision, conflict_digest FROM operation_fence WHERE target_id IN ('alpha') AND conflict_digest IN ('" + hex64 + "')",
            String.class
        ));
        assertThat(fencePlan)
            .containsIgnoringCase("pk_operation_fence")
            .doesNotContain("Seq Scan");
    }

    private JdbcRefusalStreakLog createRacingRefusalStreakLog(UtcTimestamps timestamps, AtomicBoolean injected) {
        org.springframework.jdbc.core.JdbcOperations raceOps = new org.springframework.jdbc.core.JdbcTemplate(appDataSource) {
            @Override
            public <T> T execute(org.springframework.jdbc.core.@NonNull ConnectionCallback<T> action) {
                return super.execute((org.springframework.jdbc.core.ConnectionCallback<T>) conn -> action.doInConnection(interceptingConnection(conn, sql -> {
                    if (sql.contains("COALESCE(MAX(streak_no)") && injected.compareAndSet(false, true)) {
                        try (Connection ext = openConnection(isolatedJdbcUrl, appUser, appPassword);
                             PreparedStatement ps = ext.prepareStatement(
                                 "INSERT INTO audit_refusal_streak (kind, source_key, subject_key, streak_no, attempt_count, first_at, last_at, state, open_flag) "
                                     + "VALUES ('ADMIN_LOGIN_REFUSED', '10.0.0.55', 'tx-owner', 1, 1, ?, ?, 'OPEN', 1)"
                             )) {
                            ps.setObject(1, timestamps.write(FIXED_NOW));
                            ps.setObject(2, timestamps.write(FIXED_NOW));
                            ps.executeUpdate();
                        } catch (SQLException ex) {
                            throw new IllegalStateException("External race insert failed", ex);
                        }
                    }
                })));
            }
        };
        return new JdbcRefusalStreakLog(raceOps, timestamps);
    }
}
