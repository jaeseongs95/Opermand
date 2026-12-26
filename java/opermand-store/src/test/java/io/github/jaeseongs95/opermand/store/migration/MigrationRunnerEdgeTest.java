package io.github.jaeseongs95.opermand.store.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import com.zaxxer.hikari.HikariDataSource;

import io.github.jaeseongs95.opermand.store.migration.MigrationException.Reason;
import io.github.jaeseongs95.opermand.store.migration.MigrationRunner.Phase;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Edge-case tests for {@link MigrationRunner}, {@link MigrationScript}, and {@link Migrations}:
 * SQL statement splitting, schema/table creation races, peer digest conflicts, compensating DDL cleanup errors,
 * and schema-qualified resume detection.
 */
@VeridgerKind("MIG")
class MigrationRunnerEdgeTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-01T00:00:00Z"), ZoneOffset.UTC);

    @VeridgerCase("SSH_PORTAL-TC-MIG-0227")
    @Test
    @DisplayName("splitStatements handles escaped quotes, comments at EOF, single hyphens/slashes, and empty statements")
    void splitStatementsCoversLexicalEdgeCases() {
        String sql = ";;"
                + "INSERT INTO t VALUES ('a''b;c', 10 - 2 / 1);\n"
                + "CREATE TABLE \"q\"\"t\" (id INT); -- trailing comment without newline";
        List<String> parts = MigrationRunner.splitStatements(sql);
        assertThat(parts).containsExactly(
                "INSERT INTO t VALUES ('a''b;c', 10 - 2 / 1)",
                "CREATE TABLE \"q\"\"t\" (id INT)");

        String withBlockComments = "SELECT /* star * inside */ 1; /* unclosed block comment";
        assertThat(MigrationRunner.splitStatements(withBlockComments)).containsExactly("SELECT   1");

        String trailingTokens = "SELECT 1 - ; SELECT 2 / ; SELECT 'open;quote";
        assertThat(MigrationRunner.splitStatements(trailingTokens)).containsExactly(
                "SELECT 1 -",
                "SELECT 2 /",
                "SELECT 'open;quote");
    }

    @VeridgerCase("SSH_PORTAL-TC-MIG-0228")
    @Test
    @DisplayName("Wraps top-level connection SQLException as MIGRATION_FAILED and exposes Migrations.contract()")
    void wrapsConnectionSqlExceptionAndRunsContractPhase() throws SQLException {
        DataSource failingDs = Mockito.mock(DataSource.class);
        Mockito.when(failingDs.getConnection()).thenThrow(new SQLException("cannot connect"));

        MigrationRunner runner = new MigrationRunner(CLOCK, failingDs);
        assertThatThrownBy(() -> runner.run(Phase.EXPAND, List.of()))
                .isInstanceOfSatisfying(MigrationException.class, e -> assertThat(e.reason()).isEqualTo(Reason.MIGRATION_FAILED));

        try (HikariDataSource ds = freshH2()) {
            Migrations migrations = new Migrations(CLOCK, ds);
            assertThat(migrations.contract()).isZero();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-MIG-0229")
    @Test
    @DisplayName("Recovers when a peer creates the history schema/table concurrently and fails when the object still does not exist")
    void handlesConcurrentCreateRaceInEnsureHistory() {
        try (HikariDataSource real = freshH2()) {
            AtomicBoolean injectedSchemaRace = new AtomicBoolean(false);
            DataSource racingSchemaDs = interceptExecute(real, sql -> {
                if (sql.equals("CREATE SCHEMA " + Migrations.SCHEMA) && injectedSchemaRace.compareAndSet(false, true)) {
                    try (Connection peer = real.getConnection(); Statement s = peer.createStatement()) {
                        s.execute("CREATE SCHEMA " + Migrations.SCHEMA);
                    }
                    throw new SQLException("Simulated concurrent schema creation");
                }
            });
            MigrationScript v1 = MigrationScript.of(1L, "V1__init.sql", "CREATE TABLE race_demo (id INT);".getBytes(StandardCharsets.UTF_8));
            assertThat(new MigrationRunner(CLOCK, racingSchemaDs).run(Phase.EXPAND, List.of(v1))).isEqualTo(1);
        }

        try (HikariDataSource real = freshH2()) {
            DataSource failingCreateDs = interceptExecute(real, sql -> {
                if (sql.equals("CREATE SCHEMA " + Migrations.SCHEMA)) {
                    throw new SQLException("Permission denied creating schema");
                }
            });
            MigrationScript v1 = MigrationScript.of(1L, "V1__init.sql", "CREATE TABLE fail_demo (id INT);".getBytes(StandardCharsets.UTF_8));
            assertThatThrownBy(() -> new MigrationRunner(CLOCK, failingCreateDs).run(Phase.EXPAND, List.of(v1)))
                    .isInstanceOfSatisfying(MigrationException.class, e -> assertThat(e.reason()).isEqualTo(Reason.MIGRATION_FAILED));
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-MIG-0230")
    @Test
    @DisplayName("Resumes schema-qualified tables after a prior failure and captures compensating DDL and rollback failures as suppressed exceptions")
    void resumesSchemaQualifiedTablesAndCapturesCompensationFailures() {
        try (HikariDataSource real = freshH2()) {
            MigrationRunner runner = new MigrationRunner(CLOCK, real);
            // First attempt creates a table and an index, then fails on invalid SQL -> triggers compensation for index + table
            MigrationScript failingWithIndex = MigrationScript.of(1L, "V1__idx_fail.sql",
                    "CREATE TABLE comp_tbl (id INT); CREATE INDEX idx_comp ON comp_tbl (id); BROKEN SQL SYNTAX;"
                            .getBytes(StandardCharsets.UTF_8));
            // Intercept DROP INDEX and rollback to cover cleanupFailure + rollbackFailure suppression
            AtomicInteger dropFailures = new AtomicInteger();
            DataSource failingCleanupDs = interceptExecuteAndRollback(real, sql -> {
                if (sql.startsWith("DROP INDEX ") || sql.startsWith("DROP TABLE ")) {
                    dropFailures.incrementAndGet();
                    throw new SQLException("Simulated drop failure for " + sql);
                }
            }, () -> dropFailures.get() > 0);

            assertThatThrownBy(() -> new MigrationRunner(CLOCK, failingCleanupDs).run(Phase.EXPAND, List.of(failingWithIndex)))
                    .isInstanceOfSatisfying(MigrationException.class, e -> {
                        assertThat(e.reason()).isEqualTo(Reason.MIGRATION_FAILED);
                        assertThat(e.getCause().getSuppressed()).isNotEmpty();
                    });

            // Now resume with a valid script referencing schema-qualified table PUBLIC.comp_tbl that already exists from the failed attempt
            MigrationScript resumeScript = MigrationScript.of(1L, "V1__idx_fail.sql",
                    "CREATE TABLE PUBLIC.comp_tbl (id INT); CREATE TABLE comp_tbl_2 (id INT);"
                            .getBytes(StandardCharsets.UTF_8));
            assertThat(runner.run(Phase.EXPAND, List.of(resumeScript))).isEqualTo(1);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-MIG-0231")
    @Test
    @DisplayName("Resumes existing indexes and duplicate seed inserts after a prior failure while failing on non-duplicate insert errors")
    void resumesExistingIndexesAndDuplicateSeedInsertsWhileFailingOnNonDuplicateInsertError() throws Exception {
        try (HikariDataSource real = freshH2()) {
            // Attempt 1: creates table, index, seed row (committed by the subsequent CREATE TABLE DDL in H2), then fails with broken compensation
            MigrationScript firstAttempt = MigrationScript.of(1L, "V1__seed_resume.sql",
                    ("CREATE TABLE seed_tbl (id INT PRIMARY KEY, label VARCHAR(32) NOT NULL);"
                            + "CREATE INDEX idx_seed_label ON seed_tbl (label);"
                            + "INSERT INTO seed_tbl (id, label) VALUES (1, 'seed');"
                            + "CREATE TABLE seed_aux (id INT PRIMARY KEY);"
                            + "BROKEN SQL SYNTAX;").getBytes(StandardCharsets.UTF_8));
            DataSource brokenCleanupDs = interceptExecute(real, sql -> {
                if (sql.startsWith("DROP INDEX ") || sql.startsWith("DROP TABLE ")) {
                    throw new SQLException("Simulated drop failure for " + sql);
                }
            });
            assertThatThrownBy(() -> new MigrationRunner(CLOCK, brokenCleanupDs).run(Phase.EXPAND, List.of(firstAttempt)))
                    .isInstanceOfSatisfying(MigrationException.class, e -> assertThat(e.reason()).isEqualTo(Reason.MIGRATION_FAILED));

            // Attempt 2: skips existing table + existing index, creates new index, skips duplicate seed insert, but fails on NOT NULL violation
            MigrationScript badInsertResume = MigrationScript.of(1L, "V1__seed_resume.sql",
                    ("CREATE TABLE seed_tbl (id INT PRIMARY KEY, label VARCHAR(32) NOT NULL);"
                            + "CREATE INDEX idx_seed_label ON seed_tbl (label);"
                            + "CREATE INDEX idx_seed_new ON seed_tbl (id, label);"
                            + "INSERT INTO seed_tbl (id, label) VALUES (1, 'seed');"
                            + "INSERT INTO seed_tbl (id, label) VALUES (2, NULL);").getBytes(StandardCharsets.UTF_8));
            MigrationRunner runner = new MigrationRunner(CLOCK, real);
            assertThatThrownBy(() -> runner.run(Phase.EXPAND, List.of(badInsertResume)))
                    .isInstanceOfSatisfying(MigrationException.class, e -> assertThat(e.reason()).isEqualTo(Reason.MIGRATION_FAILED));

            // Attempt 3: succeeds end-to-end, preserving existing seed row and inserting the remaining row
            MigrationScript validResume = MigrationScript.of(1L, "V1__seed_resume.sql",
                    ("CREATE TABLE seed_tbl (id INT PRIMARY KEY, label VARCHAR(32) NOT NULL);"
                            + "CREATE INDEX idx_seed_label ON seed_tbl (label);"
                            + "CREATE INDEX idx_seed_new ON seed_tbl (id, label);"
                            + "INSERT INTO seed_tbl (id, label) VALUES (1, 'seed');"
                            + "INSERT INTO seed_tbl (id, label) VALUES (2, 'second');").getBytes(StandardCharsets.UTF_8));
            assertThat(runner.run(Phase.EXPAND, List.of(validResume))).isEqualTo(1);

            try (Connection c = real.getConnection(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM seed_tbl")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(2);
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-MIG-0232")
    @Test
    @DisplayName("Resumes already-applied ALTER TABLE ADD COLUMN and DROP CONSTRAINT statements after a prior non-transactional failure")
    void resumesAlterTableAddColumnAndDropConstraintAfterPriorFailure() throws Exception {
        try (HikariDataSource real = freshH2()) {
            MigrationRunner runner = new MigrationRunner(CLOCK, real);
            MigrationScript v1 = MigrationScript.of(1L, "V1__base.sql",
                "CREATE TABLE alter_tbl (id INT PRIMARY KEY, code VARCHAR(16) NOT NULL, CONSTRAINT uq_alter_code UNIQUE (code));"
                    .getBytes(StandardCharsets.UTF_8));
            assertThat(runner.run(Phase.EXPAND, List.of(v1))).isEqualTo(1);

            // Attempt 1 applies ALTER TABLE ADD COLUMN and DROP CONSTRAINT (both auto-committed in H2), then fails on broken SQL
            MigrationScript v2Fail = MigrationScript.of(2L, "V2__alter_resume.sql",
                ("ALTER TABLE alter_tbl ADD COLUMN extra_label VARCHAR(32);"
                    + "ALTER TABLE alter_tbl DROP CONSTRAINT uq_alter_code;"
                    + "BROKEN SQL SYNTAX;").getBytes(StandardCharsets.UTF_8));
            assertThatThrownBy(() -> runner.run(Phase.EXPAND, List.of(v1, v2Fail)))
                .isInstanceOfSatisfying(MigrationException.class, e -> assertThat(e.reason()).isEqualTo(Reason.MIGRATION_FAILED));

            // Attempt 2 resumes idempotently: skips already-added column & already-dropped constraint, and adds the second column
            MigrationScript v2Fixed = MigrationScript.of(2L, "V2__alter_resume.sql",
                ("ALTER TABLE alter_tbl ADD COLUMN extra_label VARCHAR(32);"
                    + "ALTER TABLE alter_tbl DROP CONSTRAINT uq_alter_code;"
                    + "ALTER TABLE alter_tbl ADD COLUMN second_label VARCHAR(32);").getBytes(StandardCharsets.UTF_8));
            assertThat(runner.run(Phase.EXPAND, List.of(v1, v2Fixed))).isEqualTo(1);

            try (Connection c = real.getConnection(); Statement s = c.createStatement()) {
                s.execute("INSERT INTO alter_tbl (id, code, extra_label, second_label) VALUES (1, 'dup', 'a', 'b')");
                s.execute("INSERT INTO alter_tbl (id, code, extra_label, second_label) VALUES (2, 'dup', 'c', 'd')");
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-MIG-0233")
    @Test
    @DisplayName("Transactional-DDL dialect skips non-transactional object tracking, resume skips, and compensating DROP statements")
    void transactionalDdlDialectSkipsNonTransactionalTrackingAndCompensation() {
        try (HikariDataSource real = freshH2()) {
            List<String> executedSql = new ArrayList<>();
            DataSource postgresEmulatedDs = asPostgreSql(real, executedSql::add);
            MigrationRunner runner = new MigrationRunner(CLOCK, postgresEmulatedDs);

            MigrationScript v1 = MigrationScript.of(1L, "V1__pg_ok.sql",
                    "CREATE TABLE pg_tx_tbl (id INT PRIMARY KEY);".getBytes(StandardCharsets.UTF_8));
            assertThat(runner.run(Phase.EXPAND, List.of(v1))).isEqualTo(1);

            executedSql.clear();
            MigrationScript v2Fail = MigrationScript.of(2L, "V2__pg_fail.sql",
                    "CREATE TABLE pg_tx_fail (id INT PRIMARY KEY); INSERT INTO pg_tx_fail (id) VALUES (1); BROKEN SQL;".getBytes(StandardCharsets.UTF_8));
            assertThatThrownBy(() -> runner.run(Phase.EXPAND, List.of(v1, v2Fail)))
                    .isInstanceOfSatisfying(MigrationException.class, e -> assertThat(e.reason()).isEqualTo(Reason.MIGRATION_FAILED));

            assertThat(executedSql).noneMatch(sql -> sql.startsWith("DROP TABLE ") || sql.startsWith("DROP INDEX "));
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-MIG-0234")
    @Test
    @DisplayName("Refuses with MIGRATION_CHANGED when a peer succeeds on the same version with a different script digest, and propagates non-duplicate record errors")
    void refusesPeerDigestMismatchAndNonDuplicateRecordErrors() {
        try (HikariDataSource real = freshH2()) {
            // Initialize history table with empty script list first
            new MigrationRunner(CLOCK, real).run(Phase.EXPAND, List.of());

            MigrationScript peerV1 = MigrationScript.of(1L, "V1__peer.sql", "CREATE TABLE peer_tbl (id INT);".getBytes(StandardCharsets.UTF_8));
            MigrationScript localV1 = MigrationScript.of(1L, "V1__peer.sql", "CREATE TABLE peer_tbl (id BIGINT);".getBytes(StandardCharsets.UTF_8));

            AtomicBoolean peerInserted = new AtomicBoolean(false);
            DataSource racingPeerDs = interceptPrepare(real, sql -> {
                if (sql.startsWith("INSERT INTO portal_meta.expand_history") && peerInserted.compareAndSet(false, true)) {
                    // Peer commits V1 with a different digest just before local runner inserts attempt 1
                    new MigrationRunner(CLOCK, real).run(Phase.EXPAND, List.of(peerV1));
                }
            });

            assertThatThrownBy(() -> new MigrationRunner(CLOCK, racingPeerDs).run(Phase.EXPAND, List.of(localV1)))
                    .isInstanceOfSatisfying(MigrationException.class, e -> assertThat(e.reason()).isEqualTo(Reason.MIGRATION_CHANGED));
        }

        // Non-duplicate SQLException during history INSERT rethrows and wraps as MIGRATION_FAILED
        try (HikariDataSource real = freshH2()) {
            new MigrationRunner(CLOCK, real).run(Phase.EXPAND, List.of());
            DataSource failingInsertDs = interceptPrepare(real, sql -> {
                if (sql.startsWith("INSERT INTO portal_meta.expand_history")) {
                    throw new SQLException("Transient I/O error on insert", "08006", 99999);
                }
            });
            MigrationScript v1 = MigrationScript.of(1L, "V1__io.sql", "CREATE TABLE io_tbl (id INT);".getBytes(StandardCharsets.UTF_8));
            assertThatThrownBy(() -> new MigrationRunner(CLOCK, failingInsertDs).run(Phase.EXPAND, List.of(v1)))
                    .isInstanceOfSatisfying(MigrationException.class, e -> assertThat(e.reason()).isEqualTo(Reason.MIGRATION_FAILED));
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-MIG-0235")
    @Test
    @DisplayName("MigrationScript equals, hashCode, and toString compare version, file, bytes, and digest")
    void migrationScriptValueSemantics() {
        MigrationScript a = MigrationScript.of(1L, "V1__a.sql", "SELECT 1;".getBytes(StandardCharsets.UTF_8));
        MigrationScript b = MigrationScript.of(1L, "V1__a.sql", "SELECT 1;".getBytes(StandardCharsets.UTF_8));
        MigrationScript c = MigrationScript.of(2L, "V2__b.sql", "SELECT 2;".getBytes(StandardCharsets.UTF_8));

        assertThat(a).isEqualTo(b).hasSameHashCodeAs(b);
        assertThat(a).isNotEqualTo(c);
        Object otherType = new Object();
        assertThat(a.equals(otherType)).isFalse();
        assertThat(a.toString()).contains("V1__a.sql");
    }

    private HikariDataSource freshH2() {
        HikariDataSource ds = new HikariDataSource();
        ds.setJdbcUrl("jdbc:h2:mem:migedge_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1");
        ds.setUsername("sa");
        ds.setMaximumPoolSize(4);
        return ds;
    }

    @FunctionalInterface
    private interface SqlHook {
        void before(String sql) throws SQLException;
    }

    private DataSource interceptExecute(DataSource delegate, SqlHook beforeExecute) {
        return interceptExecuteAndRollback(delegate, beforeExecute, () -> false);
    }

    private DataSource interceptExecuteAndRollback(DataSource delegate, SqlHook beforeExecute, java.util.function.BooleanSupplier failRollback) {
        return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, (_, m, args) -> {
            Object res = invoke(delegate, m, args);
            if ("getConnection".equals(m.getName()) && res instanceof Connection conn) {
                return wrapConnection(conn, beforeExecute, null, failRollback);
            }
            return res;
        });
    }

    private DataSource interceptPrepare(DataSource delegate, SqlHook beforePrepare) {
        return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, (_, m, args) -> {
            Object res = invoke(delegate, m, args);
            if ("getConnection".equals(m.getName()) && res instanceof Connection conn) {
                return wrapConnection(conn, null, beforePrepare, () -> false);
            }
            return res;
        });
    }

    private DataSource asPostgreSql(DataSource delegate, SqlHook onExecute) {
        return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, (_, m, args) -> {
            Object res = invoke(delegate, m, args);
            if ("getConnection".equals(m.getName()) && res instanceof Connection conn) {
                return Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (_, cm, cargs) -> {
                    Object cres = invoke(conn, cm, cargs);
                    if ("getMetaData".equals(cm.getName()) && cres instanceof DatabaseMetaData meta) {
                        return Proxy.newProxyInstance(DatabaseMetaData.class.getClassLoader(), new Class<?>[] {DatabaseMetaData.class}, (_, mm, margs) -> {
                            if ("getDatabaseProductName".equals(mm.getName())) {
                                return "PostgreSQL";
                            }
                            return invoke(meta, mm, margs);
                        });
                    }
                    if ("createStatement".equals(cm.getName()) && cres instanceof Statement stmt) {
                        return Proxy.newProxyInstance(Statement.class.getClassLoader(), new Class<?>[] {Statement.class}, (_, sm, sargs) -> {
                            if ("execute".equals(sm.getName()) && sargs != null && sargs.length >= 1 && sargs[0] instanceof String sql) {
                                onExecute.before(sql);
                            }
                            return invoke(stmt, sm, sargs);
                        });
                    }
                    return cres;
                });
            }
            return res;
        });
    }

    private Connection wrapConnection(Connection conn, SqlHook beforeExecute, SqlHook beforePrepare, java.util.function.BooleanSupplier failRollback) {
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (_, m, args) -> {
            if ("rollback".equals(m.getName()) && failRollback.getAsBoolean()) {
                throw new SQLException("Simulated rollback failure");
            }
            if ("prepareStatement".equals(m.getName()) && beforePrepare != null && args != null && args.length >= 1 && args[0] instanceof String sql) {
                beforePrepare.before(sql);
            }
            Object res = invoke(conn, m, args);
            if ("createStatement".equals(m.getName()) && beforeExecute != null && res instanceof Statement stmt) {
                return Proxy.newProxyInstance(Statement.class.getClassLoader(), new Class<?>[] {Statement.class}, (_, sm, sargs) -> {
                    if ("execute".equals(sm.getName()) && sargs != null && sargs.length >= 1 && sargs[0] instanceof String sql) {
                        beforeExecute.before(sql);
                    }
                    return invoke(stmt, sm, sargs);
                });
            }
            return res;
        });
    }

    private static Object invoke(Object target, java.lang.reflect.Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (java.lang.reflect.InvocationTargetException e) {
            throw e.getTargetException();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-MIG-0256")
    @Test
    @DisplayName("H2 non-transactional DDL resume skips already-applied ALTER TABLE ADD CONSTRAINT statements")
    void resumeSkipsAlreadyAppliedAddConstraintOnNonTransactionalDdl() throws Exception {
        DataSource h2 = MigrationTestSupport.freshDatabase();
        MigrationRunner runner = new MigrationRunner(MigrationTestSupport.CLOCK, h2);
        MigrationScript v1 = MigrationScript.of(1, "V1__base.sql",
            "CREATE TABLE t_resume (id VARCHAR(16) NOT NULL PRIMARY KEY, state VARCHAR(16) NOT NULL);\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        runner.run(Phase.EXPAND, List.of(v1));

        // First attempt commits ADD CONSTRAINT on H2 (non-transactional DDL), then fails on the next statement.
        java.util.concurrent.atomic.AtomicBoolean failedOnce = new java.util.concurrent.atomic.AtomicBoolean(false);
        DataSource failingDs = (DataSource) Proxy.newProxyInstance(
            DataSource.class.getClassLoader(),
            new Class<?>[] {DataSource.class},
            (_, m, args) -> {
                Object res = invoke(h2, m, args);
                if ("getConnection".equals(m.getName()) && res instanceof Connection conn) {
                    return wrapConnection(conn, sql -> {
                        if (sql.contains("INSERT INTO t_resume") && failedOnce.compareAndSet(false, true)) {
                            throw new SQLException("Simulated crash after ADD CONSTRAINT");
                        }
                    }, null, () -> false);
                }
                return res;
            }
        );
        MigrationScript v2 = MigrationScript.of(2, "V2__add_constraint.sql",
            ("ALTER TABLE t_resume ADD CONSTRAINT ck_t_resume_state CHECK (state IN ('A', 'B'));\n"
                + "INSERT INTO t_resume (id, state) VALUES ('r1', 'A');\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertThatThrownBy(() -> new MigrationRunner(MigrationTestSupport.CLOCK, failingDs).run(Phase.EXPAND, List.of(v1, v2)))
            .isInstanceOf(MigrationException.class);
        assertThat(failedOnce.get()).isTrue();

        // Resuming must skip the already-committed ADD CONSTRAINT and converge cleanly.
        runner.run(Phase.EXPAND, List.of(v1, v2));
        org.springframework.jdbc.core.JdbcTemplate jdbc = new org.springframework.jdbc.core.JdbcTemplate(h2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM t_resume WHERE id = 'r1'", Integer.class)).isEqualTo(1);
    }

    @VeridgerCase("SSH_PORTAL-TC-MIG-0257")
    @Test
    @DisplayName("H2 non-transactional DDL resume skips already-applied DROP TABLE statements")
    void resumeSkipsAlreadyAppliedDropTableOnNonTransactionalDdl() throws Exception {
        DataSource h2 = MigrationTestSupport.freshDatabase();
        MigrationRunner runner = new MigrationRunner(MigrationTestSupport.CLOCK, h2);
        MigrationScript v1 = MigrationScript.of(1, "V1__base.sql",
            ("CREATE TABLE t_legacy (id VARCHAR(16) NOT NULL PRIMARY KEY);\n"
                + "CREATE TABLE t_keep (id VARCHAR(16) NOT NULL PRIMARY KEY);\n").getBytes(StandardCharsets.UTF_8));
        runner.run(Phase.EXPAND, List.of(v1));

        // First attempt drops t_legacy on H2 (non-tx DDL, committed immediately), then fails on the follow-up INSERT.
        AtomicBoolean failedOnce = new AtomicBoolean(false);
        DataSource failingDs = (DataSource) Proxy.newProxyInstance(
            DataSource.class.getClassLoader(),
            new Class<?>[] {DataSource.class},
            (_, m, args) -> {
                Object res = invoke(h2, m, args);
                if ("getConnection".equals(m.getName()) && res instanceof Connection conn) {
                    return wrapConnection(conn, sql -> {
                        if (sql.contains("INSERT INTO t_keep") && failedOnce.compareAndSet(false, true)) {
                            throw new SQLException("Simulated crash after DROP TABLE");
                        }
                    }, null, () -> false);
                }
                return res;
            }
        );
        MigrationScript v2 = MigrationScript.of(2, "V2__drop_legacy.sql",
            ("DROP TABLE t_legacy;\n"
                + "INSERT INTO t_keep (id) VALUES ('ok');\n").getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> new MigrationRunner(MigrationTestSupport.CLOCK, failingDs).run(Phase.EXPAND, List.of(v1, v2)))
            .isInstanceOf(MigrationException.class);
        assertThat(failedOnce.get()).isTrue();

        // Resuming must skip the already-dropped table and finish applying t_keep.
        runner.run(Phase.EXPAND, List.of(v1, v2));
        org.springframework.jdbc.core.JdbcTemplate jdbc = new org.springframework.jdbc.core.JdbcTemplate(h2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM t_keep WHERE id = 'ok'", Integer.class)).isEqualTo(1);
    }
}
