package io.github.jaeseongs95.opermand.store.migration;

import static io.github.jaeseongs95.opermand.store.migration.MigrationTestSupport.CLOCK;
import static io.github.jaeseongs95.opermand.store.migration.MigrationTestSupport.count;
import static io.github.jaeseongs95.opermand.store.migration.MigrationTestSupport.freshDatabase;
import static io.github.jaeseongs95.opermand.store.migration.MigrationTestSupport.freshUrl;
import static io.github.jaeseongs95.opermand.store.migration.MigrationTestSupport.history;
import static io.github.jaeseongs95.opermand.store.migration.MigrationTestSupport.tableExists;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.LongStream;

import javax.sql.DataSource;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.core.JdbcTemplate;

import io.github.jaeseongs95.opermand.store.migration.MigrationRunner.Phase;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * the scripts of the product as they are in the jar. They are ANSI SQL in one folder ({@code db/expand}, no folder per DBMS),
 * numbered from 1 without a gap, and the whole set applies on an embedded H2 database without a compatibility mode. There are zero
 * {@code ${long_text}}, CLOB, BLOB, BYTEA, or unbounded text columns, and every string column has length at most 4096.
 */
@VeridgerKind("MIG")
class ProductScriptsTest {

    private static final PathMatchingResourcePatternResolver RESOURCES = new PathMatchingResourcePatternResolver();
    private static final Pattern DIRECT_CHILD = Pattern.compile(".*/db/expand/V\\d+__[^/]+\\.sql");
    private static final Pattern VENDOR_TYPE = Pattern.compile("(?i)\\b(CLOB|MEDIUMTEXT|LONGTEXT|TEXT|BLOB|BYTEA|VARBINARY)\\b");
    private static final Pattern NON_PORTABLE_LENGTH = Pattern.compile("(?i)(?<!CHAR_)\\bLENGTH\\s*\\(");

    private static String code(Resource script) throws IOException {
        String text = new String(script.getContentAsByteArray(), StandardCharsets.UTF_8);
        return text.replaceAll("--[^\\n]*", "").replaceAll("'[^']*'", "''");
    }

    @VeridgerCase("SSH_PORTAL-TC-MIG-0251")
    @Test
    @DisplayName("the scripts are directly under db/expand, numbered 1 to 22 without a gap; there is no db/migration, no folder per DBMS, and no contract script yet")
    void theScriptsAreOneFolderOfConsecutiveNumbers() throws IOException {
        assertThat(MigrationScript.load(Phase.EXPAND.location())).extracting(MigrationScript::version).containsExactlyElementsOf(LongStream.rangeClosed(1, 22).boxed().toList());

        List<String> scripts = new ArrayList<>();
        for (Resource script : RESOURCES.getResources("classpath*:db/expand/**/*.sql")) {
            scripts.add(script.getURL().getPath());
        }
        assertThat(scripts).hasSize(22).allMatch(path -> DIRECT_CHILD.matcher(path).matches());
        assertThat(RESOURCES.getResources("classpath*:db/migration/**")).as("no Flyway-era folder, no folder per DBMS").isEmpty();
        assertThat(MigrationScript.load(Phase.CONTRACT.location())).as("the product has no contract script yet").isEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-MIG-0252")
    @Test
    @DisplayName("on an embedded H2 database without a compatibility mode the whole set applies: mode REGULAR, 22 scripts, 43 tables, and no Flyway table")
    void theWholeSetAppliesOnPlainH2() {
        assertThat(freshUrl()).doesNotContain("MODE=");
        DataSource database = freshDatabase();
        JdbcTemplate jdbc = new JdbcTemplate(database);

        assertThat(new MigrationRunner(CLOCK, database).run(Phase.EXPAND)).isEqualTo(22);

        assertThat(jdbc.queryForObject("SELECT SETTING_VALUE FROM INFORMATION_SCHEMA.SETTINGS WHERE SETTING_NAME = 'MODE'", String.class)).isEqualTo("REGULAR");
        assertThat(history(jdbc, Phase.EXPAND)).containsExactly("1/1/SUCCEEDED", "2/1/SUCCEEDED", "3/1/SUCCEEDED", "4/1/SUCCEEDED", "5/1/SUCCEEDED", "6/1/SUCCEEDED",
            "7/1/SUCCEEDED", "8/1/SUCCEEDED", "9/1/SUCCEEDED", "10/1/SUCCEEDED", "11/1/SUCCEEDED", "12/1/SUCCEEDED", "13/1/SUCCEEDED", "14/1/SUCCEEDED", "15/1/SUCCEEDED",
            "16/1/SUCCEEDED", "17/1/SUCCEEDED", "18/1/SUCCEEDED", "19/1/SUCCEEDED", "20/1/SUCCEEDED", "21/1/SUCCEEDED", "22/1/SUCCEEDED");
        assertThat(count(jdbc, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA = 'PUBLIC' AND TABLE_TYPE = 'BASE TABLE'")).isEqualTo(43);
        assertThat(tableExists(jdbc, "PUBLIC", "managed_target")).isTrue();
        assertThat(tableExists(jdbc, "PUBLIC", "agent_cli_request")).isFalse();
        assertThat(tableExists(jdbc, "PUBLIC", "flyway_schema_history")).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-MIG-0253")
    @Test
    @DisplayName("upgrading from V1..V16 to V17 drops agent_cli_request, removes legacy AGENT_CLI rows, normalizes surviving decision/result rows, and preserves COMMAND rows")
    void upgradingFromV16ToV17RemovesAgentCliDataSafely() {
        List<MigrationScript> all = MigrationScript.load(Phase.EXPAND.location());
        assertThat(all).hasSize(22);
        DataSource database = freshDatabase();
        JdbcTemplate jdbc = new JdbcTemplate(database);
        assertThat(new MigrationRunner(CLOCK, database).run(Phase.EXPAND, all.subList(0, 16))).isEqualTo(16);

        String hex = "a".repeat(64);
        String att = "b".repeat(48);
        String cliOp = "1".repeat(48);
        String cmdOp = "2".repeat(48);
        String outCli = "3".repeat(48);
        String stamp = "TIMESTAMP '2026-11-15 00:00:00'";

        jdbc.update("INSERT INTO attachment (id, role, size_bytes, sha256, created_at) VALUES ('" + att
            + "', 'COMMAND_TEXT', 1, '" + hex + "', " + stamp + ")");
        jdbc.update("INSERT INTO operation (id, request_key, owner_id, target_id, target_revision, kind, state, version, approval_mode, profile, input_digest,"
            + " contract_digest, created_at, updated_at, recovery_reason, audit_failure) VALUES ('" + cliOp + "', 'request-key-cli-001', 'o', 'alpha', '" + hex
            + "', 'AGENT_CLI', 'FAILED', 1, 'OWNER', 'default', '" + hex + "', '" + hex + "', " + stamp + ", " + stamp + ", 'NONE', 'NONE')");
        jdbc.update("INSERT INTO agent_cli_request (operation_id, provider, action, package_name, release_version, release_tarball, release_integrity, release_digest,"
            + " expected_installation_revision, intent_digest, plan_expires_at, remote_state, remote_error) VALUES ('" + cliOp
            + "', 'CODEX', 'INSTALL', 'p', '1.0.0', 'https://x', 'sha512-x', 'sha256:" + hex + "', '" + hex + "', 'sha256:" + hex + "', " + stamp
            + ", 'FAILED', 'INSTALL_FAILED')");
        jdbc.update("INSERT INTO operation_event (operation_id, version, state, occurred_at) VALUES ('" + cliOp + "', 1, 'PENDING', " + stamp + ")");
        jdbc.update("INSERT INTO operation_decision (operation_id, decision, reason_code, review_reason, policy_revision) VALUES ('" + cliOp
            + "', 'REVIEW', 'AGENT_CLI_REVIEW', 'NONE', 1)");
        jdbc.update("INSERT INTO operation_result (operation_id, result_kind, result_flag, exit_kind, failure_kind, dispatch_kind, dispatch_reason,"
            + " dispatch_stage, evidence_kind, result_texts_attachment_id) VALUES ('" + cliOp
            + "', 'REFUSED', 'FAILED', 'NO_EXIT', 'NONE', 'REFUSED', 'POLICY_DENIED', 'CLI_GUARD', 'NO_EVIDENCE', '" + att + "')");
        jdbc.update("INSERT INTO operation_reconciliation (operation_id, outcome, evidence_kind, confirmed_at, reconciled_by) VALUES ('" + cliOp
            + "', 'FAILED', NULL, " + stamp + ", 'OWNER')");
        jdbc.update("INSERT INTO operation_execution_timeline (operation_id, phase, occurred_at) VALUES ('" + cliOp + "', 'CONNECTED', " + stamp + ")");
        jdbc.update("INSERT INTO operation_slot (scope, slot_no, operation_id) VALUES ('GLOBAL', 1, '" + cliOp + "')");
        jdbc.update("INSERT INTO operation_fence (target_id, target_revision, conflict_digest, operation_id) VALUES ('alpha', '" + hex + "', '" + hex + "', '" + cliOp + "')");
        jdbc.update("INSERT INTO command_output (id, execution_id, state, expires_at, charge_bytes, stream_state, stream_truncated, version) VALUES ('" + outCli
            + "', '" + cliOp + "', 'PENDING', " + stamp + ", 1, 'OPEN', 'COMPLETE', 1)");
        jdbc.update("INSERT INTO command_output_format (output_id, format, offset_bytes, size_bytes, sha256) VALUES ('" + outCli + "', 'JSON', 0, 1, '" + hex + "')");
        jdbc.update("INSERT INTO command_output_page (output_id, format, page_no, sha256) VALUES ('" + outCli + "', 'JSON', 0, '" + hex + "')");

        jdbc.update("INSERT INTO operation (id, request_key, owner_id, target_id, target_revision, kind, state, version, approval_mode, profile, input_digest,"
            + " contract_digest, created_at, updated_at, recovery_reason, audit_failure) VALUES ('" + cmdOp + "', 'request-key-cmd-001', 'o', 'alpha', '" + hex
            + "', 'COMMAND', 'FAILED', 1, 'OWNER', 'default', NULL, '" + hex + "', " + stamp + ", " + stamp + ", 'NONE', 'NONE')");
        jdbc.update("INSERT INTO operation_command (operation_id, command_text_attachment_id, caller_context_attachment_id, display_context_attachment_id)"
            + " VALUES ('" + cmdOp + "', '" + att + "', '" + att + "', '" + att + "')");
        jdbc.update("INSERT INTO operation_decision (operation_id, decision, reason_code, review_reason, policy_revision) VALUES ('" + cmdOp
            + "', 'REVIEW', 'AGENT_CLI_REVIEW', 'NONE', 1)");
        jdbc.update("INSERT INTO operation_result (operation_id, result_kind, result_flag, exit_kind, failure_kind, dispatch_kind, dispatch_reason,"
            + " dispatch_stage, evidence_kind, result_texts_attachment_id) VALUES ('" + cmdOp
            + "', 'REFUSED', 'FAILED', 'NO_EXIT', 'NONE', 'REFUSED', 'PLAN_EXPIRED', 'CLI_GUARD', 'NO_EVIDENCE', '" + att + "')");

        assertThat(new MigrationRunner(CLOCK, database).run(Phase.EXPAND, all)).isEqualTo(6);

        assertThat(tableExists(jdbc, "PUBLIC", "agent_cli_request")).isFalse();
        assertThat(count(jdbc, "SELECT COUNT(*) FROM operation")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT id FROM operation", String.class)).isEqualTo(cmdOp);
        assertThat(count(jdbc, "SELECT COUNT(*) FROM command_output")).isZero();
        assertThat(count(jdbc, "SELECT COUNT(*) FROM operation_reconciliation")).isZero();
        assertThat(count(jdbc, "SELECT COUNT(*) FROM operation_execution_timeline")).isZero();
        assertThat(jdbc.queryForObject("SELECT reason_code FROM operation_decision WHERE operation_id = ?", String.class, cmdOp)).isEqualTo("NO_MATCHING_RULE");
        assertThat(jdbc.queryForObject("SELECT dispatch_reason FROM operation_result WHERE operation_id = ?", String.class, cmdOp)).isEqualTo("UNKNOWN");
        assertThat(jdbc.queryForObject("SELECT dispatch_stage FROM operation_result WHERE operation_id = ?", String.class, cmdOp)).isEqualTo("UNKNOWN");
    }

    @VeridgerCase("SSH_PORTAL-TC-MIG-0254")
    @Test
    @DisplayName("upgrading from V21 to V22 backfills first_authorized_at for clients with families or issued codes and leaves never-authorized clients null")
    void upgradingFromV21ToV22BackfillsFirstAuthorizedAt() {
        List<MigrationScript> all = MigrationScript.load(Phase.EXPAND.location());
        assertThat(all).hasSize(22);
        DataSource database = freshDatabase();
        JdbcTemplate jdbc = new JdbcTemplate(database);
        assertThat(new MigrationRunner(CLOCK, database).run(Phase.EXPAND, all.subList(0, 21))).isEqualTo(21);

        String stamp = "TIMESTAMP '2026-12-10 00:00:00'";
        String hex1 = "1".repeat(64);
        String hex2 = "2".repeat(64);
        String hex3 = "3".repeat(64);
        jdbc.update("INSERT INTO oauth_client (client_id, client_name, redirect_uris_json, reg_kind, auth_method, created_at, created_by)"
            + " VALUES ('oc_v22_fam1', 'With Family', '[\"http://127.0.0.1/cb\"]', 'DCR', 'NONE', " + stamp + ", 'dcr')");
        jdbc.update("INSERT INTO oauth_client (client_id, client_name, redirect_uris_json, reg_kind, auth_method, created_at, created_by)"
            + " VALUES ('oc_v22_code', 'With Code', '[\"http://127.0.0.1/cb\"]', 'DCR', 'NONE', " + stamp + ", 'dcr')");
        jdbc.update("INSERT INTO oauth_client (client_id, client_name, redirect_uris_json, reg_kind, auth_method, created_at, created_by)"
            + " VALUES ('oc_v22_pend', 'Pending Only', '[\"http://127.0.0.1/cb\"]', 'DCR', 'NONE', " + stamp + ", 'dcr')");
        jdbc.update("INSERT INTO oauth_token_family (family_id, client_id, owner_id, resource_uri, granted_scopes, approved_by, created_at, expires_at)"
            + " VALUES ('11111111-1111-4111-8111-111111111111', 'oc_v22_fam1', 'oauth:u1', 'https://mcp.example/mcp', 'mcp:tools', 'owner', " + stamp + ", " + stamp + ")");
        jdbc.update("INSERT INTO oauth_auth_code (id, handoff_hash, code_hash, client_id, redirect_uri, code_challenge, resource_uri, granted_scopes, issued_at, handoff_expires_at)"
            + " VALUES ('22222222-2222-4222-8222-222222222222', '" + hex1 + "', '" + hex2 + "', 'oc_v22_code', 'http://127.0.0.1/cb', 'AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA', 'https://mcp.example/mcp', 'mcp:tools', " + stamp + ", " + stamp + ")");
        jdbc.update("INSERT INTO oauth_auth_code (id, handoff_hash, code_hash, client_id, redirect_uri, code_challenge, resource_uri, granted_scopes, issued_at, handoff_expires_at)"
            + " VALUES ('33333333-3333-4333-8333-333333333333', '" + hex3 + "', NULL, 'oc_v22_pend', 'http://127.0.0.1/cb', 'AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA', 'https://mcp.example/mcp', 'mcp:tools', " + stamp + ", " + stamp + ")");

        assertThat(new MigrationRunner(CLOCK, database).run(Phase.EXPAND, all)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT first_authorized_at FROM oauth_client WHERE client_id = 'oc_v22_fam1'", Object.class)).isNotNull();
        assertThat(jdbc.queryForObject("SELECT first_authorized_at FROM oauth_client WHERE client_id = 'oc_v22_code'", Object.class)).isNotNull();
        assertThat(jdbc.queryForObject("SELECT first_authorized_at FROM oauth_client WHERE client_id = 'oc_v22_pend'", Object.class)).isNull();
    }

    @VeridgerCase("SSH_PORTAL-TC-MIG-0255")
    @Test
    @DisplayName("product scripts contain zero ${long_text}/CLOB/BLOB/BYTEA columns and every remaining character column has max length <= 4096")
    void noLongTextOrLobColumnsRemainInProductScripts() throws IOException {
        List<String> offenders = new ArrayList<>();
        int placeholders = 0;
        for (Resource script : RESOURCES.getResources("classpath*:db/expand/**/*.sql")) {
            String code = code(script);
            if (VENDOR_TYPE.matcher(code.replace("${long_text}", "")).find() || NON_PORTABLE_LENGTH.matcher(code).find()) {
                offenders.add(script.getFilename());
            }
            placeholders += code.split(Pattern.quote("${long_text}"), -1).length - 1;
        }
        assertThat(offenders).isEmpty();
        assertThat(placeholders).as("all 10 long-text columns moved to encrypted attachments").isZero();

        DataSource database = freshDatabase();
        new MigrationRunner(CLOCK, database).run(Phase.EXPAND);
        JdbcTemplate jdbc = new JdbcTemplate(database);
        List<String> lobColumns = jdbc.query("SELECT LOWER(TABLE_NAME) || '.' || LOWER(COLUMN_NAME), DATA_TYPE FROM INFORMATION_SCHEMA.COLUMNS "
            + "WHERE TABLE_SCHEMA = 'PUBLIC' ORDER BY 1",
            (rows, number) -> rows.getString(2).contains("LARGE OBJECT") || rows.getString(2).contains("BINARY") ? rows.getString(1) + ":" + rows.getString(2) : null)
            .stream().filter(java.util.Objects::nonNull).toList();
        assertThat(lobColumns).as("no CLOB/BLOB/BINARY columns in schema").isEmpty();

        List<String> oversizedCharColumns = jdbc.query("SELECT LOWER(TABLE_NAME) || '.' || LOWER(COLUMN_NAME), CHARACTER_MAXIMUM_LENGTH FROM INFORMATION_SCHEMA.COLUMNS "
            + "WHERE TABLE_SCHEMA = 'PUBLIC' AND CHARACTER_MAXIMUM_LENGTH IS NOT NULL ORDER BY 1",
            (rows, number) -> rows.getLong(2) > 4096L ? rows.getString(1) + "(" + rows.getLong(2) + ")" : null)
            .stream().filter(java.util.Objects::nonNull).toList();
        assertThat(oversizedCharColumns).as("every string column in V1..V8 is bounded to <= 4096 characters").isEmpty();
    }
}
