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
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.jaeseongs95.opermand.app.audit.AuditAction;
import io.github.jaeseongs95.opermand.app.audit.AuditActorKind;
import io.github.jaeseongs95.opermand.app.audit.AuditEvent;
import io.github.jaeseongs95.opermand.app.audit.AuditSubject;
import io.github.jaeseongs95.opermand.domain.device.DeviceToken;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenId;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenSecretDigest;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.store.UtcTimestamps;
import io.github.jaeseongs95.opermand.store.audit.JdbcAuditLog;
import io.github.jaeseongs95.opermand.store.device.JdbcDeviceTokenStore;
import io.github.jaeseongs95.opermand.store.migration.Migrations;
import io.github.jaeseongs95.opermand.store.sql.SqlBuilder;

/**
 * Opt-in integration verification against the local Docker Compose PostgreSQL 18 instance
 * ({@code dev/test-db/compose.yaml}). Never included on the product or default H2 unit-test classpath.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PostgresExternalDbmsTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-20T05:00:00.123456Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

    private String baseJdbcUrl;
    private String ownerUser;
    private String ownerPassword;
    private String appUser;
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
        String appPassword = readPasswordFile(requireProperty("opermand.test.db.app-password-file"));

        byte[] suffix = new byte[4];
        new SecureRandom().nextBytes(suffix);
        isolatedDbName = "opermand_it_" + FIXED_NOW.getEpochSecond() + "_" + HexFormat.of().formatHex(suffix);
        isolatedJdbcUrl = replaceDatabaseName(baseJdbcUrl, isolatedDbName);

        try (Connection conn = openConnection(baseJdbcUrl, ownerUser, ownerPassword);
             Statement stmt = conn.createStatement()) {
            stmt.execute(
                "CREATE DATABASE " + isolatedDbName
                    + " OWNER " + ownerUser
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
            stmt.execute("REVOKE ALL ON DATABASE " + isolatedDbName + " FROM PUBLIC");
            stmt.execute("GRANT CONNECT, TEMPORARY, CREATE ON DATABASE " + isolatedDbName + " TO " + ownerUser);
            stmt.execute("GRANT CONNECT, TEMPORARY ON DATABASE " + isolatedDbName + " TO " + appUser);
            stmt.execute("ALTER SCHEMA public OWNER TO " + ownerUser);
            stmt.execute("REVOKE ALL ON SCHEMA public FROM PUBLIC");
            stmt.execute("GRANT USAGE, CREATE ON SCHEMA public TO " + ownerUser);
            stmt.execute("GRANT USAGE ON SCHEMA public TO " + appUser);
            stmt.execute(
                "ALTER DEFAULT PRIVILEGES FOR ROLE " + ownerUser
                    + " IN SCHEMA public GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO " + appUser
            );
            stmt.execute(
                "ALTER DEFAULT PRIVILEGES FOR ROLE " + ownerUser
                    + " IN SCHEMA public GRANT USAGE, SELECT ON SEQUENCES TO " + appUser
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
            stmt.execute("DROP DATABASE IF EXISTS " + isolatedDbName + " WITH (FORCE)");
        }
    }

    @Test
    @DisplayName("Enforces password authentication, UTC timezone, UTF-8 encoding, and applies all 22 expand migrations idempotently on PostgreSQL 18")
    void verifiesAuthMigrationsAndStoresOnPostgres18() throws SQLException {
        // 1. Wrong password must be rejected (trust auth is disabled).
        assertThatThrownBy(() -> {
            try (Connection _ = openConnection(isolatedJdbcUrl, ownerUser, ownerPassword + "-wrong")) {
                // Expected to fail authentication before returning a connection.
            }
        })
            .isInstanceOf(SQLException.class)
            .satisfies(ex -> assertThat(((SQLException) ex).getSQLState()).isEqualTo("28P01"));

        // 2. App role authenticates cleanly with UTF8 encoding and C.UTF-8 collation.
        // pgjdbc sends the JVM default TimeZone in its startup packet, so session timezone may differ from
        // the server default (UTC); step 5 verifies UTC microsecond round-tripping regardless of session zone.
        try (Connection appConn = appDataSource.getConnection();
             Statement stmt = appConn.createStatement();
             ResultSet rs = stmt.executeQuery(
                 "SELECT current_user, current_setting('server_encoding'), "
                     + "(SELECT datcollate FROM pg_database WHERE datname = current_database()), "
                     + "(SELECT datctype FROM pg_database WHERE datname = current_database()), current_setting('timezone')"
             )) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).isEqualTo(appUser);
            assertThat(rs.getString(2)).isEqualTo("UTF8");
            assertThat(rs.getString(3)).isIn("C", "C.UTF-8");
            assertThat(rs.getString(4)).isIn("C", "C.UTF-8");
            assertThat(rs.getString(5)).isNotBlank();
        }

        // 3. Apply all expand migrations (V1..V22) and verify idempotent second execution.
        Migrations migrations = new Migrations(FIXED_CLOCK, ownerDataSource);
        migrations.expand();
        migrations.expand();

        // 4. Verify PostgreSQL SqlBuilder catalog & Korean encoding probe queries.
        JdbcTemplate ownerJdbc = new JdbcTemplate(ownerDataSource);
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
        JdbcDeviceTokenStore tokenStore = new JdbcDeviceTokenStore(appClient, timestamps);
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

        // 7. Verify SQL CHECK constraints, dialect LIMIT clause, and least-privilege app role.
        assertThatThrownBy(() -> appClient.sql(
            "INSERT INTO audit_record (id, occurred_at, action, subject_kind, actor_kind, note) "
                + "VALUES (:id, :at, 'NOT_AN_ACTION', 'NONE', 'SYSTEM', 'bad')"
        ).param("id", "c".repeat(48)).param("at", timestamps.write(FIXED_NOW)).update())
            .isInstanceOf(DataAccessException.class);
        assertThat(appClient.sql(
            "SELECT session_id FROM desktop_lease " + new SqlBuilder(appDataSource).generateLimit(":lim")
        ).param("lim", 1).query(String.class).list()).isEmpty();
        assertThatThrownBy(() -> appClient.sql("CREATE TABLE forbidden_app_ddl (id INT)").update())
            .isInstanceOf(DataAccessException.class);

        List<String> tables = appClient.sql(
            "SELECT table_name FROM information_schema.tables WHERE table_schema = 'public' ORDER BY table_name"
        ).query(String.class).list();
        assertThat(tables).contains("audit_record", "device_token", "desktop_lease", "oauth_client", "operation");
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
}
