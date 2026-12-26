package io.github.jaeseongs95.opermand.store.migration;

import static io.github.jaeseongs95.opermand.store.migration.MigrationTestSupport.CLOCK;
import static io.github.jaeseongs95.opermand.store.migration.MigrationTestSupport.freshDatabase;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.regex.Pattern;

import javax.sql.DataSource;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import io.github.jaeseongs95.opermand.store.migration.MigrationRunner.Phase;
import io.github.jaeseongs95.opermand.store.sql.SqlBuilder;
import io.github.jaeseongs95.opermand.store.sql.SqlBuilder.Database;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Verifies runtime DDL dialect translation in {@link SqlBuilder#translateMigrationDdl} across all seven DBMS products
 * without modifying raw {@code db/expand/V1..V14} script bytes or SHA-256 digests.
 */
@VeridgerKind("MIG")
class MigrationDdlPortabilityTest {

    private static final Pattern BARE_RESERVED = Pattern.compile("(?<![\"`\\[])\\b(?:position|scope)\\b(?![\"`\\]])", Pattern.CASE_INSENSITIVE);
    private static final Pattern ADD_COLUMN = Pattern.compile("(?i)\\bADD\\s+COLUMN\\b");
    private static final Pattern ANY_TIMESTAMP = Pattern.compile("(?i)\\bTIMESTAMP(?:\\s*\\(\\s*6\\s*\\))?");

    @VeridgerCase("SSH_PORTAL-TC-MIG-0217")
    @Test
    @DisplayName("V1..V22 scripts translate cleanly for all seven Database dialects without altering raw script digests")
    void translatesAllExpandScriptsAcrossSevenDialects() {
        List<MigrationScript> scripts = MigrationScript.load(Phase.EXPAND.location());
        assertThat(scripts).hasSize(22);

        for (MigrationScript script : scripts) {
            String rawText = script.text("TEXT");
            String digestBefore = script.digest();
            assertThat(digestBefore).hasSize(64);

            for (Database db : Database.values()) {
                String translated = translateScript(db, rawText);
                String unquotedAndNoStrings = stripStringsAndComments(translated);

                switch (db) {
                    case ORACLE -> {
                        assertThat(ADD_COLUMN.matcher(unquotedAndNoStrings).find())
                            .as("Oracle must not keep ADD COLUMN in " + script.file()).isFalse();
                        if (script.file().startsWith("V7__")) {
                            assertThat(translated).contains("ALTER TABLE operation_result ADD (exec_connected_at TIMESTAMP(6) NULL)");
                        }
                        if (script.file().startsWith("V22__")) {
                            assertThat(translated).contains("ALTER TABLE oauth_client ADD (first_authorized_at TIMESTAMP(6) NULL)");
                        }
                        if (hasScopeColumn(script)) {
                            assertThat(translated).contains("\"SCOPE\"");
                        }
                        if (script.file().startsWith("V4__")) {
                            assertThat(translated).contains("\"POSITION\"");
                        }
                        if (script.file().startsWith("V1__")) {
                            assertThat(translated).contains("CLOB");
                            assertThat(translated).contains("LENGTH(target_revision)");
                        }
                    }
                    case SQLSERVER -> {
                        assertThat(ADD_COLUMN.matcher(unquotedAndNoStrings).find())
                            .as("SQL Server must not keep ADD COLUMN in " + script.file()).isFalse();
                        assertThat(ANY_TIMESTAMP.matcher(unquotedAndNoStrings).find())
                            .as("SQL Server must use DATETIME2(6) instead of TIMESTAMP in " + script.file()).isFalse();
                        if (script.file().startsWith("V1__")) {
                            assertThat(translated).contains("LEN(target_revision)");
                            assertThat(translated).contains("CREATE UNIQUE INDEX uq_operation_ready_sequence ON operation (ready_sequence) WHERE ready_sequence IS NOT NULL");
                        }
                        if (script.file().startsWith("V2__")) {
                            assertThat(translated).contains("CREATE UNIQUE INDEX uq_artifact_owner_key ON artifact (owner_id, operation_key) WHERE owner_id IS NOT NULL AND operation_key IS NOT NULL");
                        }
                        if (script.file().startsWith("V7__")) {
                            assertThat(translated).contains("ALTER TABLE operation_result ADD exec_connected_at DATETIME2(6) NULL");
                        }
                        if (script.file().startsWith("V22__")) {
                            assertThat(translated).contains("ALTER TABLE oauth_client ADD first_authorized_at DATETIME2(6) NULL");
                        }
                        if (hasScopeColumn(script)) {
                            assertThat(translated).contains("[scope]");
                        }
                        if (script.file().startsWith("V4__")) {
                            assertThat(translated).contains("[position]");
                        }
                    }
                    case MARIADB, MYSQL -> {
                        assertThat(ANY_TIMESTAMP.matcher(unquotedAndNoStrings).find())
                            .as(db + " must use DATETIME(6) instead of TIMESTAMP in " + script.file()).isFalse();
                        if (script.file().startsWith("V7__")) {
                            assertThat(translated).contains("ALTER TABLE operation_result ADD COLUMN exec_connected_at DATETIME(6) NULL");
                        }
                        if (script.file().startsWith("V22__")) {
                            assertThat(translated).contains("ALTER TABLE oauth_client ADD COLUMN first_authorized_at DATETIME(6) NULL");
                        }
                        if (hasScopeColumn(script)) {
                            assertThat(translated).contains("`scope`");
                        }
                        if (script.file().startsWith("V4__")) {
                            assertThat(translated).contains("`position`");
                        }
                    }
                    case POSTGRESQL -> {
                        if (hasScopeColumn(script)) {
                            assertThat(translated).contains("\"scope\"");
                        }
                        if (script.file().startsWith("V4__")) {
                            assertThat(translated).contains("\"position\"");
                        }
                    }
                    case DB2 -> {
                        if (hasScopeColumn(script)) {
                            assertThat(translated).contains("\"SCOPE\"");
                        }
                        if (script.file().startsWith("V1__")) {
                            assertThat(translated).contains("CHARACTER_LENGTH(target_revision USING CODEUNITS32)");
                            assertThat(translated).contains("CREATE UNIQUE INDEX uq_operation_ready_sequence ON operation (ready_sequence) EXCLUDE NULL KEYS");
                        }
                        if (script.file().startsWith("V4__")) {
                            assertThat(translated).contains("\"POSITION\"");
                        }
                    }
                    case H2 -> {
                        if (hasScopeColumn(script)) {
                            assertThat(translated).contains("\"SCOPE\"");
                        }
                        if (script.file().startsWith("V4__")) {
                            assertThat(translated).contains("\"POSITION\"");
                        }
                    }
                }

                assertThat(BARE_RESERVED.matcher(unquotedAndNoStrings).find())
                    .as(db + " must quote bare position/scope identifiers in " + script.file()).isFalse();
            }
            assertThat(script.digest()).isEqualTo(digestBefore);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-MIG-0218")
    @Test
    @DisplayName("String literals and compound identifiers are never altered by dialect DDL translation")
    void preservesLiteralsCommentsAndCompoundNames() {
        String sql = "INSERT INTO audit_log (scope, position_note, payload) VALUES ('scope TIMESTAMP(6) ADD COLUMN position', 'position', 'TIMESTAMP')";
        for (Database db : Database.values()) {
            String translated = SqlBuilder.translateMigrationDdl(db, sql);
            assertThat(translated).contains("'scope TIMESTAMP(6) ADD COLUMN position'");
            assertThat(translated).contains("'position'");
            assertThat(translated).contains("'TIMESTAMP'");
            assertThat(translated).contains("position_note");
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-MIG-0219")
    @Test
    @DisplayName("V1..V14 translated DDL executes end-to-end on H2 while preserving unquoted DML queries and script digests")
    void h2ExecutesTranslatedDdlAndUnquotedQueries() {
        DataSource db = freshDatabase();
        MigrationRunner runner = new MigrationRunner(CLOCK, db);
        assertThat(runner.run(Phase.EXPAND)).isEqualTo(22);

        JdbcTemplate jdbc = new JdbcTemplate(db);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM storage_budget WHERE scope = 'ARTIFACT'", Long.class)).isEqualTo(1L);
        assertThat(jdbc.queryForList("SELECT position FROM command_policy_name ORDER BY position", Integer.class)).isEmpty();
        assertThat(jdbc.queryForList("SELECT scope FROM operation_slot", String.class)).isEmpty();
    }

    private static boolean hasScopeColumn(MigrationScript script) {
        return script.file().startsWith("V1__") || script.file().startsWith("V8__");
    }

    private static String translateScript(Database db, String script) {
        StringBuilder out = new StringBuilder();
        for (String statement : MigrationRunner.splitStatements(script)) {
            for (String translated : SqlBuilder.translateMigrationStatements(db, statement)) {
                out.append(translated).append(";\n");
            }
        }
        return out.toString();
    }

    private static String stripStringsAndComments(String sql) {
        return sql.replaceAll("--[^\\n]*", "")
            .replaceAll("(?s)/\\*.*?\\*/", "")
            .replaceAll("'([^']|'')*'", "''");
    }
}
