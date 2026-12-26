package io.github.jaeseongs95.opermand.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import io.github.jaeseongs95.opermand.app.audit.AuditAction;
import io.github.jaeseongs95.opermand.app.audit.AuditActorKind;
import io.github.jaeseongs95.opermand.app.audit.RefusalStreakKind;
import io.github.jaeseongs95.opermand.domain.attachment.AttachmentRole;
import io.github.jaeseongs95.opermand.domain.error.DispatchReason;
import io.github.jaeseongs95.opermand.domain.error.DispatchStage;
import io.github.jaeseongs95.opermand.domain.operation.ApprovalMode;
import io.github.jaeseongs95.opermand.domain.operation.DecisionKind;
import io.github.jaeseongs95.opermand.domain.operation.DecisionReason;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionReason;
import io.github.jaeseongs95.opermand.domain.operation.OperationKind;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.operation.OutcomeCertainty;
import io.github.jaeseongs95.opermand.domain.operation.RecoveryReason;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthClientAuthMethod;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthKeyState;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthRegistrationKind;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthRevocationReason;
import io.github.jaeseongs95.opermand.domain.operation.RemoteState;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * S2-DB-02: the CHECK constraints of the enum columns. For each column, the fixture's value is changed to an unlisted value, which must be rejected.
 * For columns mapped one-to-one to a domain enum, every enum constant is tested and must be accepted.
 * This catches any constant missing from the CHECK constraint. Primary key, foreign key, and unique constraints are tested at the end.
 */
@VeridgerKind("INT")
@StoreTest
class SchemaChecksTest {

    private static final String OP = "a".repeat(48);
    private static final String ARTIFACT = "b".repeat(48);
    private static final String OUTPUT = "c".repeat(48);
    private static final String ATT = "f".repeat(48);
    private static final String HEX = "0".repeat(64);
    private static final String STAMP = "TIMESTAMP '2026-11-12 00:00:00'";
    private static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[a-z][a-z0-9_]*$");

    private static String requireSafeIdentifier(String identifier) {
        if (identifier == null || !SAFE_IDENTIFIER.matcher(identifier).matches()) {
            throw new IllegalArgumentException("Unsafe SQL identifier in schema test: " + identifier);
        }
        return identifier;
    }

    private final JdbcTemplate jdbc;
    private final TestSavepoints savepoints;

    SchemaChecksTest(JdbcTemplate jdbc, TestSavepoints savepoints) {
        this.jdbc = jdbc;
        this.savepoints = savepoints;
    }

    /**
     * A statement that the schema must refuse, in its own savepoint: PostgreSQL rejects every later statement of a transaction after the first failed one (SQL state
     * 25P02), so each refusal is rolled back before the next statement runs (S2-DB-17). On H2 the savepoint changes nothing.
     */
    private void inSavepoint(String sql) {
        savepoints.run(() -> jdbc.update(sql));
    }

    @BeforeEach
    void rows() {
        jdbc.update("INSERT INTO operation (id, request_key, owner_id, target_id, target_revision, kind, state, version, approval_mode, profile, contract_digest, created_at,"
            + " updated_at, recovery_reason, audit_failure, outcome_certainty, reconciliation) VALUES ('" + OP + "', 'request-key-000001', 'owner', 'alpha', '" + HEX
            + "', 'COMMAND', 'QUEUED', 1, 'OWNER', 'default', '" + HEX + "', " + STAMP + ", " + STAMP + ", 'NONE', 'NONE', 'EXITED', 'NOT_REQUIRED')");
        jdbc.update("INSERT INTO operation_event (operation_id, version, state, occurred_at) VALUES ('" + OP + "', 1, 'QUEUED', " + STAMP + ")");
        jdbc.update("INSERT INTO attachment (id, role, size_bytes, sha256, created_at) VALUES ('" + ATT + "', 'COMMAND_TEXT', 4, '" + HEX + "', " + STAMP + ")");
        jdbc.update("INSERT INTO operation_command (operation_id, command_text_attachment_id, caller_context_attachment_id, display_context_attachment_id) VALUES ('"
            + OP + "', '" + ATT + "', '" + ATT + "', '" + ATT + "')");
        jdbc.update("INSERT INTO operation_source (operation_id, plan_digest, source_sha256, source_bytes, cwd, elevation, environment_revision, "
            + "launcher_command_attachment_id, argv_json_attachment_id, caller_context_attachment_id, display_context_attachment_id) VALUES ('" + OP + "', '" + HEX
            + "', '" + HEX + "', 5, '/tmp', 'NONE', '" + HEX + "', '" + ATT + "', '" + ATT + "', '" + ATT + "', '" + ATT + "')");
        jdbc.update("INSERT INTO operation_upload (operation_id, artifact_id, remote_path, file_name, size_bytes, sha256, overwrite_mode, elevation, upload_protocol)"
            + " VALUES ('" + OP + "', '" + ARTIFACT + "', '/tmp/a', 'a', 1, '" + HEX + "', 'REPLACE', 'NONE', 'UNSPECIFIED')");
        jdbc.update("INSERT INTO operation_download (operation_id, remote_path, elevation, caller_context_attachment_id, display_context_attachment_id) VALUES ('"
            + OP + "', '/tmp/a', 'NONE', '" + ATT + "', '" + ATT + "')");
        jdbc.update("INSERT INTO operation_decision (operation_id, decision, reason_code, review_reason, policy_revision) VALUES ('" + OP
            + "', 'EXECUTE', 'COMMAND_SET', 'NONE', 0)");
        jdbc.update("INSERT INTO operation_result (operation_id, result_kind, result_flag, exec_reason, remote_state, exit_kind, exit_code, signal_delivery, cleanup,"
            + " exec_reconciliation, output_state, capture, stdout_truncated, stderr_truncated, failure_kind, failure_stage, failure_code, failure_remote_outcome, dispatch_kind,"
            + " dispatch_reason, dispatch_stage, evidence_kind, evidence_exit_code, result_texts_attachment_id) VALUES ('" + OP + "', 'EXECUTED', 'OK', 'EXIT', 'EXITED', 'EXITED', 0,"
            + " 'NOT_SENT', 'COMPLETE', 'NOT_REQUIRED', 'COMPLETE', 'OK', 'COMPLETE', 'COMPLETE', 'CLASSIFIED', 'SSH_CONNECT', 'SSH_CONNECT_FAILED', 'NOT_STARTED', NULL, NULL,"
            + " NULL, 'COMMAND_EXITED', 0, '" + ATT + "')");
        jdbc.update("INSERT INTO operation_slot (scope, slot_no, operation_id) VALUES ('GLOBAL', 1, '" + OP + "')");
        jdbc.update("INSERT INTO operation_fence (target_id, target_revision, conflict_digest, operation_id) VALUES ('alpha', '" + HEX + "', '" + HEX + "', '" + OP + "')");
        jdbc.update("INSERT INTO artifact (id, direction, purpose, state, file_name, size_bytes, received_bytes, chunk_count, file_target_binding, upload_protocol,"
            + " overwrite_mode, elevation, retention, expires_at, version, created_at, consume_reason) VALUES ('" + ARTIFACT + "', 'UPLOAD', 'TRANSFER', 'READY', 'a', 1, 1, 1,"
            + " 'UNBOUND', 'UNSPECIFIED', 'REPLACE', 'NONE', 'PINNED', " + STAMP + ", 1, " + STAMP + ", 'MOVED')");
        jdbc.update("INSERT INTO artifact_chunk (artifact_id, chunk_no, size_bytes, sha256) VALUES ('" + ARTIFACT + "', 1, 1, '" + HEX + "')");
        jdbc.update("INSERT INTO staged_action (artifact_id, operation_key, request_key, input_digest, request_id, action, state, target_id, target_revision, remote_path,"
            + " overwrite_mode, elevation) VALUES ('" + ARTIFACT + "', 'operation-key-00001', 'request-key-000001', '" + HEX + "', '" + OP + "', 'COPY', 'RESERVED', 'alpha', '" + HEX
            + "', '/tmp/a', 'REPLACE', 'NONE')");
        jdbc.update("INSERT INTO command_output (id, execution_id, state, expires_at, charge_bytes, stream_state, stream_truncated, version) VALUES ('" + OUTPUT + "', '" + OP
            + "', 'PENDING', " + STAMP + ", 1, 'OPEN', 'COMPLETE', 1)");
        jdbc.update("INSERT INTO command_output_format (output_id, format, offset_bytes, size_bytes, sha256) VALUES ('" + OUTPUT + "', 'JSON', 0, 1, '" + HEX + "')");
        jdbc.update("INSERT INTO command_policy_rule (target_id, target_connection, rule_revision, profile, os, automatic_uploads,"
            + " automatic_downloads, automatic_sudo, test_server, source_contract) VALUES ('alpha', '" + HEX + "', 1, 'default', 'LINUX', 'OFF', 'OFF',"
            + " 'OFF', 'OFF', 'NONE')");
        jdbc.update("INSERT INTO command_policy_name (target_id, list_kind, position, command_name) VALUES ('alpha', 'ALLOWED', 1, 'ls')");
        jdbc.update("INSERT INTO audit_record (id, occurred_at, action, subject_kind, subject_id, correlation_key, actor_kind, note) VALUES ('" + "9".repeat(48) + "', " + STAMP
            + ", 'SUBMITTED', 'OPERATION', '" + OP + "', 'corr-1', 'OWNER', 'submitted')");
        jdbc.update("INSERT INTO audit_refusal_streak (kind, source_key, subject_key, streak_no, attempt_count, first_at, last_at, state, open_flag) VALUES ('ADMIN_LOGIN_REFUSED', '127.0.0.1',"
            + " 'admin', 1, 1, " + STAMP + ", " + STAMP + ", 'OPEN', 1)");
        jdbc.update("INSERT INTO managed_target_state (id, version, updated_at) VALUES (1, 1, " + STAMP + ")");
        jdbc.update("INSERT INTO managed_profile (alias, owner_target_id, origin, host, port, username, auth_method, access_mode, tty_mode, cert_flag, updated_at)"
            + " VALUES ('alpha_ro', 'alpha', 'MANAGED', '10.0.0.1', 22, 'ops', 'KEY', 'READ_ONLY', 'NO_TTY', 0, " + STAMP + ")");
        jdbc.update("INSERT INTO managed_profile (alias, owner_target_id, origin, host, port, username, auth_method, access_mode, tty_mode, cert_flag, updated_at)"
            + " VALUES ('alpha_rw', 'alpha', 'MANAGED', '10.0.0.1', 22, 'ops', 'KEY', 'READ_WRITE', 'NO_TTY', 0, " + STAMP + ")");
        jdbc.update("INSERT INTO managed_target (id, display_name, origin, read_profile, write_profile, credential_revision, enabled_flag, os,"
            + " desktop_backend, desktop_enabled, updated_at) VALUES ('alpha', 'Alpha', 'MANAGED', 'alpha_ro', 'alpha_rw', 'v1', 1, 'LINUX', 'NONE', 0, " + STAMP + ")");
        jdbc.update("INSERT INTO oauth_client (client_id, client_name, redirect_uris_json, reg_kind, auth_method, created_at, created_by)"
            + " VALUES ('oc_schema_1', 'Schema Client', '[\"https://client.example/cb\"]', 'MANUAL', 'NONE', " + STAMP + ", 'owner')");
        jdbc.update("INSERT INTO oauth_signing_key (key_id, public_key, key_state, active_flag, created_at)"
            + " VALUES ('ok_schema_1', 'AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA', 'ACTIVE', 1, " + STAMP + ")");
        jdbc.update("INSERT INTO oauth_token_family (family_id, client_id, owner_id, resource_uri, granted_scopes, approved_by, created_at, expires_at, revocation_reason)"
            + " VALUES ('11111111-1111-4111-8111-111111111111', 'oc_schema_1', 'oauth:schema', 'https://mcp.example/mcp', 'mcp:tools', 'owner', " + STAMP + ", " + STAMP + ", 'OWNER_REVOKED')");
        jdbc.update("INSERT INTO oauth_auth_code (id, handoff_hash, client_id, redirect_uri, code_challenge, resource_uri, granted_scopes, issued_at, handoff_expires_at)"
            + " VALUES ('22222222-2222-4222-8222-222222222222', '" + HEX + "', 'oc_schema_1', 'https://client.example/cb', 'AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA', 'https://mcp.example/mcp', 'mcp:tools', " + STAMP + ", " + STAMP + ")");
        jdbc.update("INSERT INTO oauth_refresh_token (token_hash, family_id, issued_at)"
            + " VALUES ('" + HEX + "', '11111111-1111-4111-8111-111111111111', " + STAMP + ")");
        jdbc.update("INSERT INTO operation_reconciliation (operation_id, outcome, evidence_kind, confirmed_at, reconciled_by)"
            + " VALUES ('" + OP + "', 'COMPLETED', 'OWNER_CONFIRMED', " + STAMP + ", 'OWNER')");
        jdbc.update("INSERT INTO desktop_lease (session_id, operation_key, owner_id, input_digest, target_id, target_revision, backend, epoch, state, opened_at, expires_at, version)"
            + " VALUES ('33333333-3333-4333-8333-333333333333', 'desk-op-00000001', 'owner', '" + HEX + "', 'alpha', '" + HEX + "', 'XVNC', 1, 'OPEN', " + STAMP + ", " + STAMP + ", 1)");
        jdbc.update("INSERT INTO staged_remove (artifact_id, operation_key, input_digest, state)"
            + " VALUES ('" + ARTIFACT + "', 'rm-op-0000000001', '" + HEX + "', 'RESERVED')");
        jdbc.update("INSERT INTO operation_execution_timeline (operation_id, phase, occurred_at)"
            + " VALUES ('" + OP + "', 'CONNECTED', " + STAMP + ")");
        jdbc.update("INSERT INTO admin_session_family (family_id, principal_subject, auth_mode, config_fingerprint, csrf_token, client_family, client_hash, created_at, last_seen_at, auth_time, expires_at, revocation_reason)"
            + " VALUES ('44444444-4444-4444-8444-444444444444', 'owner', 'token', '" + HEX + "', '" + HEX + "', 'Chrome', '" + HEX + "', " + STAMP + ", " + STAMP + ", " + STAMP + ", " + STAMP + ", 'LOGOUT')");
    }

    /** One enum column of the fixture: the table and the column. */
    record Column(String table, String column) {
        Column {
            requireSafeIdentifier(table);
            requireSafeIdentifier(column);
        }
    }

    static Stream<Column> enumColumns() {
        return Stream.of(new Column("operation", "kind"), new Column("operation", "state"), new Column("operation", "approval_mode"),
            new Column("operation", "outcome_certainty"), new Column("operation", "reconciliation"), new Column("operation", "recovery_reason"),
            new Column("operation", "audit_failure"), new Column("operation_event", "state"), new Column("attachment", "role"), new Column("operation_source", "elevation"),
            new Column("operation_upload", "overwrite_mode"), new Column("operation_upload", "elevation"), new Column("operation_upload", "upload_protocol"),
            new Column("operation_download", "elevation"), new Column("operation_decision", "decision"), new Column("operation_decision", "reason_code"),
            new Column("operation_decision", "review_reason"), new Column("operation_result", "result_kind"),
            new Column("operation_result", "result_flag"), new Column("operation_result", "exec_reason"), new Column("operation_result", "remote_state"),
            new Column("operation_result", "exit_kind"), new Column("operation_result", "signal_delivery"), new Column("operation_result", "cleanup"),
            new Column("operation_result", "exec_reconciliation"), new Column("operation_result", "output_state"), new Column("operation_result", "capture"),
            new Column("operation_result", "stdout_truncated"), new Column("operation_result", "stderr_truncated"), new Column("operation_result", "failure_kind"),
            new Column("operation_result", "failure_stage"), new Column("operation_result", "failure_code"), new Column("operation_result", "failure_remote_outcome"),
            new Column("operation_result", "evidence_kind"), new Column("artifact", "direction"), new Column("artifact", "purpose"), new Column("artifact", "state"),
            new Column("artifact", "file_target_binding"), new Column("artifact", "upload_protocol"), new Column("artifact", "overwrite_mode"),
            new Column("artifact", "elevation"), new Column("artifact", "retention"), new Column("artifact", "consume_reason"), new Column("staged_action", "action"),
            new Column("staged_action", "state"), new Column("staged_action", "overwrite_mode"), new Column("staged_action", "elevation"),
            new Column("command_output", "state"), new Column("command_output", "stream_state"), new Column("command_output", "stream_truncated"),
            new Column("command_output_format", "format"), new Column("command_policy_rule", "os"),
            new Column("command_policy_rule", "automatic_uploads"),
            new Column("command_policy_rule", "automatic_downloads"), new Column("command_policy_rule", "automatic_sudo"), new Column("command_policy_rule", "test_server"),
            new Column("command_policy_rule", "source_contract"), new Column("command_policy_name", "list_kind"),
            new Column("audit_record", "action"),
            new Column("audit_record", "subject_kind"), new Column("audit_record", "actor_kind"),
            new Column("audit_refusal_streak", "kind"), new Column("audit_refusal_streak", "state"),
            new Column("managed_profile", "origin"), new Column("managed_profile", "auth_method"),
            new Column("managed_profile", "access_mode"), new Column("managed_profile", "tty_mode"),
            new Column("managed_target", "origin"), new Column("managed_target", "os"),
            new Column("managed_target", "desktop_backend"),
            new Column("oauth_client", "reg_kind"),
            new Column("oauth_client", "auth_method"),
            new Column("oauth_token_family", "revocation_reason"),
            new Column("oauth_signing_key", "key_state"),
            new Column("operation_reconciliation", "outcome"),
            new Column("desktop_lease", "backend"),
            new Column("desktop_lease", "state"),
            new Column("staged_remove", "state"),
            new Column("operation_execution_timeline", "phase"),
            new Column("admin_session_family", "auth_mode"),
            new Column("admin_session_family", "revocation_reason"),
            new Column("storage_budget", "scope"));
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0538")
    @ParameterizedTest(name = "{0}")
    @MethodSource("enumColumns")
    @DisplayName("S2-DB-02: a value that is in no list is refused by the CHECK of every enum column, and the value of the fixture is accepted")
    void everyEnumColumnRefusesAnUnknownValue(Column column) {
        String table = requireSafeIdentifier(column.table());
        String col = requireSafeIdentifier(column.column());
        assertThat(jdbc.update("UPDATE " + table + " SET " + col + " = " + col)).isGreaterThanOrEqualTo(1);
        assertThatThrownBy(() -> inSavepoint("UPDATE " + table + " SET " + col + " = 'X'")).as(column.toString())
            .isInstanceOf(DataIntegrityViolationException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0539")
    @Test
    @DisplayName("S2-DB-02: every constant of the domain enums that map to a column is accepted by that column's CHECK")
    void everyDomainConstantIsAccepted() {
        acceptAll("operation", "kind", Stream.of(OperationKind.values()).map(Enum::name).toList());
        assertThatThrownBy(() -> inSavepoint("UPDATE operation SET kind = 'AGENT_CLI'")).as("AGENT_CLI kind removed in V17")
            .isInstanceOf(DataIntegrityViolationException.class);
        acceptAll("operation", "approval_mode", Stream.of(ApprovalMode.values()).map(Enum::name).toList());
        acceptAll("operation", "outcome_certainty", Stream.of(OutcomeCertainty.values()).map(Enum::name).toList());
        acceptAll("operation", "recovery_reason", Stream.of(RecoveryReason.values()).map(Enum::name).toList());
        acceptAll("operation_event", "state", Stream.of(OperationState.values()).map(Enum::name).toList());
        acceptAll("attachment", "role", Stream.of(AttachmentRole.values()).map(Enum::name).toList());
        acceptAll("operation_decision", "decision", Stream.of(DecisionKind.values()).map(Enum::name).toList());
        acceptAll("operation_decision", "reason_code", Stream.of(DecisionReason.values()).map(Enum::name).toList());
        acceptAll("operation_result", "exec_reason", Stream.of(ExecutionReason.values()).map(Enum::name).toList());
        acceptAll("operation_result", "remote_state", Stream.of(RemoteState.values()).map(Enum::name).toList());
        acceptAll("audit_record", "action", Stream.of(AuditAction.values()).map(Enum::name).toList());
        acceptAll("audit_record", "actor_kind", Stream.of(AuditActorKind.values()).map(Enum::name).toList());
        acceptAll("audit_refusal_streak", "kind", Stream.of(RefusalStreakKind.values()).map(Enum::name).toList());
        acceptAll("oauth_client", "reg_kind", Stream.of(OAuthRegistrationKind.values()).map(Enum::name).toList());
        for (OAuthClientAuthMethod authMethod : OAuthClientAuthMethod.values()) {
            String secretSql = authMethod == OAuthClientAuthMethod.NONE ? "NULL" : "'" + HEX + "'";
            assertThat(jdbc.update("UPDATE oauth_client SET auth_method = '" + authMethod.name() + "', secret_hash = " + secretSql))
                .as("oauth_client.auth_method = " + authMethod).isGreaterThanOrEqualTo(1);
        }
        acceptAll("oauth_token_family", "revocation_reason", Stream.of(OAuthRevocationReason.values()).map(Enum::name).toList());
        for (OAuthKeyState keyState : OAuthKeyState.values()) {
            String activeSql = keyState == OAuthKeyState.ACTIVE ? "1" : "NULL";
            assertThat(jdbc.update("UPDATE oauth_signing_key SET key_state = '" + keyState.name() + "', active_flag = " + activeSql))
                .as("oauth_signing_key.key_state = " + keyState).isGreaterThanOrEqualTo(1);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0540")
    @Test
    @DisplayName("S2-DB-02: the dispatch reasons and stages of the domain are accepted by the columns of a refused result")
    void dispatchReasonsAndStagesAreAccepted() {
        jdbc.update("DELETE FROM operation_result");
        int inserted = 0;
        for (DispatchReason reason : DispatchReason.values()) {
            for (DispatchStage stage : DispatchStage.values()) {
                inserted += jdbc.update("INSERT INTO operation_result (operation_id, result_kind, result_flag, exit_kind, failure_kind, dispatch_kind, dispatch_reason, dispatch_stage,"
                    + " evidence_kind, result_texts_attachment_id) VALUES ('" + OP + "', 'REFUSED', 'FAILED', 'NO_EXIT', 'NONE', 'REFUSED', '" + reason.name() + "', '" + stage.name()
                    + "', 'NO_EVIDENCE', '" + ATT + "')");
                jdbc.update("DELETE FROM operation_result");
            }
        }
        assertThat(inserted).isEqualTo(DispatchReason.values().length * DispatchStage.values().length);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0541")
    @Test
    @DisplayName("S2-DB-02: ranges and shapes are enforced: a version below 1, a slot number below 1, a size over 64 MiB, a policy id other than 1")
    void rangesAndShapesAreEnforced() {
        assertThatThrownBy(() -> inSavepoint("UPDATE operation SET version = 0")).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("UPDATE operation_slot SET slot_no = 0")).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("UPDATE artifact SET size_bytes = 67108865")).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("UPDATE artifact_chunk SET size_bytes = 262145")).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("UPDATE command_policy SET id = 2")).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("UPDATE command_policy_rule SET rule_revision = 0")).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("UPDATE operation_result SET exit_kind = 'SIGNALED'")).as("a signal exit needs a signal name").isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("UPDATE operation SET input_digest = '" + HEX + "'")).as("input_digest is always NULL after V17")
            .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("UPDATE attachment SET size_bytes = -1")).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("UPDATE attachment SET size_bytes = 1048577")).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("UPDATE audit_record SET subject_kind = 'NONE'")).as("NONE subject forbids non-null subject_id")
            .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("UPDATE audit_record SET subject_id = NULL")).as("OPERATION subject requires subject_id")
            .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("UPDATE audit_refusal_streak SET streak_no = 0")).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("UPDATE audit_refusal_streak SET attempt_count = 0")).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("UPDATE audit_refusal_streak SET last_at = TIMESTAMP '2026-11-11 23:59:59'"))
            .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("UPDATE audit_refusal_streak SET open_flag = NULL"))
            .as("OPEN streak requires open_flag = 1")
            .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("UPDATE audit_refusal_streak SET state = 'DONE'"))
            .as("DONE streak requires open_flag IS NULL")
            .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("UPDATE managed_target_state SET id = 2")).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("UPDATE managed_target_state SET version = 0")).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("UPDATE managed_profile SET port = 0")).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("UPDATE managed_profile SET cert_flag = 2")).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("UPDATE managed_target SET enabled_flag = 2")).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("UPDATE managed_target SET read_profile = 'alpha_rw'")).isInstanceOf(DataIntegrityViolationException.class);
        acceptAll("audit_record", "subject_kind", List.of("OPERATION", "DEVICE", "TARGET", "OAUTH"));
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0542")
    @Test
    @DisplayName("there is no accepted and no evaluating state: neither the operation nor its events can hold them, and every state of the domain is accepted")
    void noStateBeforeTheJudgement() {
        for (String state : new String[] {"ACCEPTED", "EVALUATING"}) {
            assertThatThrownBy(() -> inSavepoint("UPDATE operation SET state = '" + state + "'")).as(state).isInstanceOf(DataIntegrityViolationException.class);
            assertThatThrownBy(() -> inSavepoint("UPDATE operation_event SET state = '" + state + "'")).as(state).isInstanceOf(DataIntegrityViolationException.class);
        }
        for (io.github.jaeseongs95.opermand.domain.operation.OperationState state : io.github.jaeseongs95.opermand.domain.operation.OperationState.values()) {
            inSavepoint("UPDATE operation SET state = '" + state.name() + "'");
            inSavepoint("UPDATE operation_event SET state = '" + state.name() + "'");
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0543")
    @Test
    @DisplayName("TC-D0122-01: every decision reason of the domain is accepted, and removed 2.x model-evaluation values are rejected")
    void everyDecisionReasonIsAccepted() {
        for (io.github.jaeseongs95.opermand.domain.operation.DecisionReason reason : io.github.jaeseongs95.opermand.domain.operation.DecisionReason.values()) {
            jdbc.update("DELETE FROM operation_decision");
            jdbc.update("INSERT INTO operation_decision (operation_id, decision, reason_code, review_reason, policy_revision) VALUES ('" + OP + "', '" + reason.kind().name()
                + "', '" + reason.name() + "', 'NONE', 0)");
        }
        for (String removedReason : new String[] {"MODEL_PASSED", "MODEL_REVIEW", "EVALUATION_FAILED", "BUDGET_EXHAUSTED", "DISCLOSURE_NOT_ENABLED", "AGENT_CLI_REVIEW"}) {
            assertThatThrownBy(() -> inSavepoint("UPDATE operation_decision SET reason_code = '" + removedReason + "'")).as(removedReason)
                .isInstanceOf(DataIntegrityViolationException.class);
        }
        for (String removedReview : new String[] {"EXECUTION_DISABLED", "THRESHOLD_MISSING", "MODEL_MISMATCH", "HIGH_RISK", "BELOW_THRESHOLD"}) {
            assertThatThrownBy(() -> inSavepoint("UPDATE operation_decision SET review_reason = '" + removedReview + "'")).as(removedReview)
                .isInstanceOf(DataIntegrityViolationException.class);
        }
        for (String removedStage : new String[] {"EVALUATION_PERSISTENCE", "CLI_GUARD"}) {
            assertThatThrownBy(() -> inSavepoint("INSERT INTO operation_result (operation_id, result_kind, result_flag, exit_kind, failure_kind, dispatch_kind, dispatch_reason,"
                + " dispatch_stage, evidence_kind, result_texts_attachment_id) VALUES ('" + OP + "', 'REFUSED', 'FAILED', 'NO_EXIT', 'NONE', 'REFUSED', 'PERSISTENCE_FAILED',"
                + " '" + removedStage + "', 'NO_EVIDENCE', '" + ATT + "')")).as(removedStage).isInstanceOf(DataIntegrityViolationException.class);
        }
        assertThatThrownBy(() -> inSavepoint("INSERT INTO operation_result (operation_id, result_kind, result_flag, exit_kind, failure_kind, dispatch_kind, dispatch_reason,"
            + " dispatch_stage, evidence_kind, result_texts_attachment_id) VALUES ('" + OP + "', 'REFUSED', 'FAILED', 'NO_EXIT', 'NONE', 'REFUSED', 'PLAN_EXPIRED',"
            + " 'UNKNOWN', 'NO_EVIDENCE', '" + ATT + "')")).as("PLAN_EXPIRED").isInstanceOf(DataIntegrityViolationException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0544")
    @Test
    @DisplayName("S2-DB-02: keys are enforced: a second operation with the same request key, a second row for one slot, a child without its parent")
    void keysAreEnforced() {
        assertThatThrownBy(() -> inSavepoint("INSERT INTO operation (id, request_key, owner_id, target_id, target_revision, kind, state, version, approval_mode, profile,"
            + " contract_digest, created_at, updated_at, recovery_reason, audit_failure) VALUES ('" + "d".repeat(48) + "', 'request-key-000001', 'o', 'alpha', '" + HEX
            + "', 'COMMAND', 'PENDING', 1, 'NOT_DECIDED', 'default', '" + HEX + "', " + STAMP + ", " + STAMP + ", 'NONE', 'NONE')")).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("INSERT INTO operation_slot (scope, slot_no, operation_id) VALUES ('GLOBAL', 1, '" + OP + "')"))
            .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("INSERT INTO operation_command (operation_id, command_text_attachment_id, caller_context_attachment_id,"
            + " display_context_attachment_id) VALUES ('" + "e".repeat(48) + "', '" + ATT + "', '" + ATT + "', '" + ATT + "')"))
            .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("INSERT INTO operation_fence (target_id, target_revision, conflict_digest, operation_id) VALUES ('alpha', '" + HEX + "', '" + HEX
            + "', '" + OP + "')")).as("a conflict key is held by one operation").isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("DELETE FROM operation")).as("an operation with rows below it cannot be deleted").isInstanceOf(DataIntegrityViolationException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0545")
    @Test
    @DisplayName("OAuth schema non-enum CHECK, UNIQUE, FK constraints and V22 first_authorized_at and consent audit actions are enforced")
    void oauthNonEnumConstraintsAndV22ColumnsAreEnforced() {
        String hex2 = "1".repeat(64);
        String hex3 = "2".repeat(64);

        // oauth_signing_key: uq_oauth_skey_one_active, ck_oauth_skey_id_len, ck_oauth_skey_pub_len, ck_oauth_skey_active_flag
        assertThatThrownBy(() -> inSavepoint("INSERT INTO oauth_signing_key (key_id, public_key, key_state, active_flag, created_at)"
            + " VALUES ('ok_schema_2', 'BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB', 'ACTIVE', 1, " + STAMP + ")"))
            .as("uq_oauth_skey_one_active").isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("INSERT INTO oauth_signing_key (key_id, public_key, key_state, active_flag, created_at)"
            + " VALUES ('k_1', 'BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB', 'VERIFY_ONLY', NULL, " + STAMP + ")"))
            .as("ck_oauth_skey_id_len").isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("UPDATE oauth_signing_key SET public_key = 'short_pub_key'"))
            .as("ck_oauth_skey_pub_len").isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("UPDATE oauth_signing_key SET active_flag = NULL"))
            .as("ck_oauth_skey_active_flag: ACTIVE requires active_flag = 1").isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("UPDATE oauth_signing_key SET active_flag = 2"))
            .as("ck_oauth_skey_active_flag: ACTIVE forbids active_flag <> 1").isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("UPDATE oauth_signing_key SET key_state = 'VERIFY_ONLY'"))
            .as("ck_oauth_skey_active_flag: non-ACTIVE requires active_flag IS NULL").isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("INSERT INTO oauth_signing_key (key_id, public_key, key_state, active_flag, created_at)"
            + " VALUES ('ok_schema_3', 'BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB', 'RETIRED', 2, " + STAMP + ")"))
            .as("ck_oauth_skey_active_flag: RETIRED forbids non-null active_flag").isInstanceOf(DataIntegrityViolationException.class);

        // oauth_client: ck_oauth_client_id_len, ck_oauth_client_name_len, ck_oauth_client_secret_req
        assertThatThrownBy(() -> inSavepoint("INSERT INTO oauth_client (client_id, client_name, redirect_uris_json, reg_kind, auth_method, created_at, created_by)"
            + " VALUES ('oc_short10', 'Short', '[\"https://client.example/cb\"]', 'MANUAL', 'NONE', " + STAMP + ", 'owner')"))
            .as("ck_oauth_client_id_len").isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("UPDATE oauth_client SET client_name = ''"))
            .as("ck_oauth_client_name_len").isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("UPDATE oauth_client SET secret_hash = '" + HEX + "'"))
            .as("ck_oauth_client_secret_req: NONE forbids secret_hash").isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("UPDATE oauth_client SET auth_method = 'CLIENT_SECRET_POST'"))
            .as("ck_oauth_client_secret_req: confidential method requires secret_hash").isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("UPDATE oauth_client SET auth_method = 'CLIENT_SECRET_BASIC', secret_hash = 'too_short_hash'"))
            .as("ck_oauth_client_secret_req: confidential secret_hash must be 64 chars").isInstanceOf(DataIntegrityViolationException.class);

        // oauth_auth_code: fk_oauth_acode_client, uq_oauth_acode_handoff, uq_oauth_acode_code, ck_oauth_acode_id_len, ck_oauth_acode_hoff_len, ck_oauth_acode_code_len
        assertThatThrownBy(() -> inSavepoint("INSERT INTO oauth_auth_code (id, handoff_hash, client_id, redirect_uri, code_challenge, resource_uri, granted_scopes, issued_at, handoff_expires_at)"
            + " VALUES ('33333333-3333-4333-8333-333333333333', '" + hex2 + "', 'oc_missing_1', 'https://client.example/cb', 'AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA', 'https://mcp.example/mcp', 'mcp:tools', " + STAMP + ", " + STAMP + ")"))
            .as("fk_oauth_acode_client").isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("INSERT INTO oauth_auth_code (id, handoff_hash, client_id, redirect_uri, code_challenge, resource_uri, granted_scopes, issued_at, handoff_expires_at)"
            + " VALUES ('33333333-3333-4333-8333-333333333333', '" + HEX + "', 'oc_schema_1', 'https://client.example/cb', 'AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA', 'https://mcp.example/mcp', 'mcp:tools', " + STAMP + ", " + STAMP + ")"))
            .as("uq_oauth_acode_handoff").isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbc.update("UPDATE oauth_auth_code SET code_hash = '" + hex2 + "' WHERE id = '22222222-2222-4222-8222-222222222222'")).isEqualTo(1);
        assertThatThrownBy(() -> inSavepoint("INSERT INTO oauth_auth_code (id, handoff_hash, code_hash, client_id, redirect_uri, code_challenge, resource_uri, granted_scopes, issued_at, handoff_expires_at)"
            + " VALUES ('33333333-3333-4333-8333-333333333333', '" + hex3 + "', '" + hex2 + "', 'oc_schema_1', 'https://client.example/cb', 'AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA', 'https://mcp.example/mcp', 'mcp:tools', " + STAMP + ", " + STAMP + ")"))
            .as("uq_oauth_acode_code").isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("INSERT INTO oauth_auth_code (id, handoff_hash, client_id, redirect_uri, code_challenge, resource_uri, granted_scopes, issued_at, handoff_expires_at)"
            + " VALUES ('short-auth-code-id', '" + hex3 + "', 'oc_schema_1', 'https://client.example/cb', 'AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA', 'https://mcp.example/mcp', 'mcp:tools', " + STAMP + ", " + STAMP + ")"))
            .as("ck_oauth_acode_id_len").isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("UPDATE oauth_auth_code SET handoff_hash = 'short_hoff'"))
            .as("ck_oauth_acode_hoff_len").isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("UPDATE oauth_auth_code SET code_hash = 'short_code'"))
            .as("ck_oauth_acode_code_len").isInstanceOf(DataIntegrityViolationException.class);

        // oauth_token_family: fk_oauth_tfam_client, ck_oauth_tfam_id_len
        assertThatThrownBy(() -> inSavepoint("INSERT INTO oauth_token_family (family_id, client_id, owner_id, resource_uri, granted_scopes, approved_by, created_at, expires_at)"
            + " VALUES ('44444444-4444-4444-8444-444444444444', 'oc_missing_1', 'oauth:schema', 'https://mcp.example/mcp', 'mcp:tools', 'owner', " + STAMP + ", " + STAMP + ")"))
            .as("fk_oauth_tfam_client").isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("INSERT INTO oauth_token_family (family_id, client_id, owner_id, resource_uri, granted_scopes, approved_by, created_at, expires_at)"
            + " VALUES ('short-family-id', 'oc_schema_1', 'oauth:schema', 'https://mcp.example/mcp', 'mcp:tools', 'owner', " + STAMP + ", " + STAMP + ")"))
            .as("ck_oauth_tfam_id_len").isInstanceOf(DataIntegrityViolationException.class);

        // oauth_refresh_token: fk_oauth_rtok_family, ck_oauth_rtok_hash_len
        assertThatThrownBy(() -> inSavepoint("INSERT INTO oauth_refresh_token (token_hash, family_id, issued_at)"
            + " VALUES ('" + hex2 + "', '99999999-9999-4999-8999-999999999999', " + STAMP + ")"))
            .as("fk_oauth_rtok_family").isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> inSavepoint("INSERT INTO oauth_refresh_token (token_hash, family_id, issued_at)"
            + " VALUES ('short_refresh_hash', '11111111-1111-4111-8111-111111111111', " + STAMP + ")"))
            .as("ck_oauth_rtok_hash_len").isInstanceOf(DataIntegrityViolationException.class);

        // V22: oauth_client.first_authorized_at and consent audit actions
        assertThat(jdbc.queryForObject("SELECT first_authorized_at FROM oauth_client WHERE client_id = 'oc_schema_1'", Object.class)).isNull();
        assertThat(jdbc.update("UPDATE oauth_client SET first_authorized_at = " + STAMP + " WHERE client_id = 'oc_schema_1'")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT first_authorized_at FROM oauth_client WHERE client_id = 'oc_schema_1'", Object.class)).isNotNull();
        acceptAll("audit_record", "action", List.of(AuditAction.OAUTH_CONSENT_APPROVED.name(), AuditAction.OAUTH_CONSENT_DENIED.name()));
    }

    private void acceptAll(String table, String column, List<String> values) {
        String safeTable = requireSafeIdentifier(table);
        String safeColumn = requireSafeIdentifier(column);
        for (String value : values) {
            // The row is read back after the change, so that the statement exercises the CHECK constraint, not a statement that matched no row.
            assertThat(jdbc.update("UPDATE " + safeTable + " SET " + safeColumn + " = ?", value)).as(safeTable + "." + safeColumn + " = " + value).isGreaterThanOrEqualTo(1);
        }
        jdbc.update("UPDATE " + safeTable + " SET " + safeColumn + " = " + safeColumn);
    }
}
