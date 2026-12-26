package io.github.jaeseongs95.opermand.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import javax.sql.DataSource;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import io.github.jaeseongs95.opermand.store.migration.Migrations;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Verifies the real product migration runner ({@code ...store.migration}, {@code db/expand} V1 through V22) on an empty
 * embedded H2 database: all 43 schema tables exist, the history records V1 through V22 as attempt 1, and a second run changes nothing.
 */
@VeridgerKind("MIG")
@StoreTest
class SchemaMigrationTest {

    /** All 43 tables present after applying V1 through V22. */
    static final Set<String> TABLES = Set.of("operation", "operation_event", "attachment", "operation_command", "operation_source", "operation_upload", "operation_download",
        "operation_decision", "operation_result", "operation_reconciliation", "operation_execution_timeline", "operation_slot", "operation_fence",
        "artifact", "artifact_chunk", "staged_action", "staged_remove", "command_output", "command_output_format", "command_output_page", "command_policy", "command_policy_rule",
        "command_policy_name", "maintenance_reservation", "runtime_capacity",
        "runtime_capacity_target", "storage_budget", "audit_record", "audit_refusal_streak", "device_token", "device_token_revocation", "desktop_lease",
        "admin_session_policy", "admin_session_family", "admin_session_token",
        "managed_target_state", "managed_profile", "managed_target",
        "oauth_signing_key", "oauth_client", "oauth_auth_code", "oauth_token_family", "oauth_refresh_token");

    private final JdbcTemplate jdbc;
    private final DataSource dataSource;

    SchemaMigrationTest(JdbcTemplate jdbc, DataSource dataSource) {
        this.jdbc = jdbc;
        this.dataSource = dataSource;
    }

    @VeridgerCase("SSH_PORTAL-TC-MIG-0208")
    @Test
    @DisplayName("Migration of an empty database creates all 43 tables")
    void createsAllSchemaTables() {
        List<String> names = jdbc.queryForList(
            "SELECT LOWER(TABLE_NAME) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA = CURRENT_SCHEMA AND TABLE_TYPE = 'BASE TABLE'", String.class);
        Set<String> product = new TreeSet<>(names);

        assertThat(TABLES).hasSize(43);
        assertThat(product).isEqualTo(new TreeSet<>(TABLES));
    }

    @VeridgerCase("SSH_PORTAL-TC-MIG-0209")
    @Test
    @DisplayName("Applied scripts are V1 to V22, each once as attempt 1, and a second migration runs nothing")
    void aSecondRunChangesNothing() {
        List<String> applied = jdbc.query("SELECT version, attempt, outcome FROM portal_meta.expand_history ORDER BY version, attempt",
            (rows, number) -> rows.getLong("version") + "/" + rows.getInt("attempt") + "/" + rows.getString("outcome"));
        assertThat(applied).containsExactly("1/1/SUCCEEDED", "2/1/SUCCEEDED", "3/1/SUCCEEDED", "4/1/SUCCEEDED", "5/1/SUCCEEDED", "6/1/SUCCEEDED", "7/1/SUCCEEDED", "8/1/SUCCEEDED",
            "9/1/SUCCEEDED", "10/1/SUCCEEDED", "11/1/SUCCEEDED", "12/1/SUCCEEDED", "13/1/SUCCEEDED", "14/1/SUCCEEDED", "15/1/SUCCEEDED", "16/1/SUCCEEDED", "17/1/SUCCEEDED",
            "18/1/SUCCEEDED", "19/1/SUCCEEDED", "20/1/SUCCEEDED", "21/1/SUCCEEDED", "22/1/SUCCEEDED");

        assertThat(new Migrations(Clock.systemUTC(), dataSource).expand()).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM portal_meta.expand_history", Long.class)).isEqualTo(22L);
    }

    @VeridgerCase("SSH_PORTAL-TC-MIG-0210")
    @Test
    @DisplayName("S2-DB-01: the command policy exists after the migration at revision 0")
    void thePolicySeedRowExists() {
        assertThat(jdbc.queryForObject("SELECT revision FROM command_policy WHERE id = 1", Long.class)).isZero();
    }

    @VeridgerCase("SSH_PORTAL-TC-MIG-0211")
    @Test
    @DisplayName("S2-DB-01: every table of the schema is empty except the policy seed and the two rows of the budget gate (V8)")
    void theTablesAreEmpty() {
        for (String table : TABLES) {
            long expected = switch (table) {
                case "command_policy" -> 1;
                case "storage_budget" -> 2;
                default -> 0;
            };
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class)).as(table).isEqualTo(expected);
        }
    }
}
