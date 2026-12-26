package io.github.jaeseongs95.opermand.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Sort;
import org.springframework.data.jdbc.core.JdbcAggregateOperations;
import org.springframework.data.relational.core.query.Criteria;
import org.springframework.data.relational.core.query.Query;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.jaeseongs95.opermand.domain.operation.ApprovalMode;
import io.github.jaeseongs95.opermand.domain.operation.AuditState;
import io.github.jaeseongs95.opermand.domain.operation.OperationKind;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.operation.RecoveryReason;
import io.github.jaeseongs95.opermand.store.journal.OperationRow;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * S2-DB-11 to S2-DB-15 and S2-DB-17 (the savepoint helper; the stores that use it are tested with their own cases): what the storage must do on every DBMS the product supports (H2, PostgreSQL, MariaDB, MySQL), written as the part of the behavior that these DBMSs
 * agree on, and run on the embedded H2 database only (the product does not test other DBMSs: Principles 7.3, the driver is the user's part). Each test asserts what the migration
 * scripts and the adapters rely on, not what one DBMS happens to do; where DBMSs differ (case folding, padding of CHAR, rounding below a microsecond) the assertion is the part
 * they agree on, and the difference is named in the test.
 *
 * <p>Neighboring cases of the store suite, by their ids, that state the same agreement of the DBMSs and run on H2 only like this class (the suite has no external DBMS since
 * ): S2-DB-02 ({@code SchemaChecksTest}: the CASE form of CHECK refuses a value that is in no list, on every enum column), S2-DB-03
 * ({@code JdbcOperationJournalTest}: the second writer of a version loses, optimistic locking by the version check), S2-DB-05 and S2-DB-06 ({@code JdbcClaimStoreTest},
 * {@code JdbcClaimStoreConcurrencyTest}: slot and fence collisions between claims). Where a case reads what the driver says about its database (the folding of unquoted names in
 * {@code unquotedNamesAreFoldedAndFound}), only the branch of H2 is run here; the other branch is written for the user's driver and is not tested.
 */
@VeridgerKind("INT")
@StoreTest
class DbmsPortabilityTest {

    private static final String OP_A = "a".repeat(48);
    private static final String OP_B = "b".repeat(48);
    private static final String HEX = "0".repeat(64);
    private static final String STAMP = "TIMESTAMP '2026-11-12 00:00:00'";

    /** The default schema of the embedded H2 database. */
    private static final String H2_DEFAULT_SCHEMA = "PUBLIC";

    private final JdbcTemplate jdbc;
    private final JdbcAggregateOperations aggregates;
    private final PlatformTransactionManager transactions;
    private final TestSavepoints savepoints;

    DbmsPortabilityTest(JdbcTemplate jdbc, JdbcAggregateOperations aggregates, PlatformTransactionManager transactions, TestSavepoints savepoints) {
        this.savepoints = savepoints;
        this.jdbc = jdbc;
        this.aggregates = aggregates;
        this.transactions = transactions;
    }

    private static OperationRow row(String id, String requestKey, Instant createdAt, Instant updatedAt) {
        return new OperationRow(id, requestKey, "owner", "alpha", HEX, OperationKind.COMMAND, OperationState.PENDING, 1L, ApprovalMode.NOT_DECIDED, "default", null, HEX, null, null,
            createdAt, updatedAt, null, null, null, null, null, null, null, RecoveryReason.NONE, AuditState.NONE);
    }

    private void insertOperation(String id, String requestKey) {
        jdbc.update("INSERT INTO operation (id, request_key, owner_id, target_id, target_revision, kind, state, version, approval_mode, profile, contract_digest, created_at,"
            + " updated_at, recovery_reason, audit_failure) VALUES (?, ?, 'owner', 'alpha', ?, 'COMMAND', 'PENDING', 1, 'NOT_DECIDED', 'default', ?, " + STAMP + ", " + STAMP
            + ", 'NONE', 'NONE')", id, requestKey, HEX, HEX);
    }

    // ---- S2-DB-11: unquoted names ----

    @VeridgerCase("SSH_PORTAL-TC-INT-0529")
    @Test
    @DisplayName("S2-DB-11: tables and columns are created from unquoted names, so the DBMS folds them by its own rule and every statement, written or generated, finds them")
    void unquotedNamesAreFoldedAndFound() {
        insertOperation(OP_A, "request-key-000001");

        // Written in another case than the script: an unquoted name is folded the same way in the script and in the statement.
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM Operation WHERE Request_Key = 'request-key-000001' AND OPERATION.State = 'PENDING'", Long.class)).isEqualTo(1L);

        // The stored name is the folded one (upper case in H2, lower case in PostgreSQL): a quoted name in the DBMS's own folding is the table; the folding is read from the driver.
        String[] folding = jdbc.execute((ConnectionCallback<String[]>) connection -> {
            var metadata = connection.getMetaData();
            String quote = metadata.getIdentifierQuoteString();
            if (!quote.equals("\"") && !quote.equals("`") && !quote.isBlank()) {
                throw new IllegalStateException("Unexpected JDBC identifier quote string: " + quote);
            }
            String q = quote.isBlank() ? "" : quote;
            String table = metadata.storesUpperCaseIdentifiers() ? "OPERATION" : "operation";
            String column = metadata.storesUpperCaseIdentifiers() ? "REQUEST_KEY" : "request_key";
            return new String[] {q + table + q, q + column + q};
        });
        assertThat(folding).isNotNull().hasSize(2);
        String foldedTable = switch (folding[0]) {
            case "OPERATION" -> "OPERATION";
            case "\"OPERATION\"" -> "\"OPERATION\"";
            case "`OPERATION`" -> "`OPERATION`";
            case "operation" -> "operation";
            case "\"operation\"" -> "\"operation\"";
            case "`operation`" -> "`operation`";
            default -> throw new IllegalStateException("Unexpected folded table identifier: " + folding[0]);
        };
        String foldedColumn = switch (folding[1]) {
            case "REQUEST_KEY" -> "REQUEST_KEY";
            case "\"REQUEST_KEY\"" -> "\"REQUEST_KEY\"";
            case "`REQUEST_KEY`" -> "`REQUEST_KEY`";
            case "request_key" -> "request_key";
            case "\"request_key\"" -> "\"request_key\"";
            case "`request_key`" -> "`request_key`";
            default -> throw new IllegalStateException("Unexpected folded column identifier: " + folding[1]);
        };
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + foldedTable + " WHERE " + foldedColumn + " = 'request-key-000001'", Long.class)).isEqualTo(1L);

        // The statements of Spring Data JDBC (quoting is off, IdentifierQuoting): insert, select by id, select by criteria, update, count, delete.
        OperationRow second = row(OP_B, "request-key-000002", Instant.parse("2026-11-12T01:00:00Z"), Instant.parse("2026-11-12T01:00:00Z"));
        aggregates.insert(second);
        assertThat(aggregates.findById(OP_B, OperationRow.class)).isEqualTo(second);
        assertThat(aggregates.findAll(Query.query(Criteria.where("requestKey").is("request-key-000002")), OperationRow.class)).containsExactly(second);
        OperationRow changed = row(OP_B, "request-key-000002", second.createdAt(), Instant.parse("2026-11-12T02:00:00Z"));
        aggregates.update(changed);
        assertThat(aggregates.findById(OP_B, OperationRow.class)).isEqualTo(changed);
        assertThat(aggregates.count(OperationRow.class)).isEqualTo(2L);
        aggregates.delete(changed);
        assertThat(aggregates.count(OperationRow.class)).isEqualTo(1L);
    }

    // ---- S2-DB-12: savepoint ----

    @VeridgerCase("SSH_PORTAL-TC-INT-0530")
    @Test
    @DisplayName("S2-DB-12: a slot collision inside a nested transaction is rolled back to its savepoint, and the surrounding transaction goes on (on PostgreSQL it would be aborted otherwise)")
    void aSlotCollisionIsRolledBackToItsSavepoint() {
        insertOperation(OP_A, "request-key-000001");
        insertOperation(OP_B, "request-key-000002");
        jdbc.update("INSERT INTO operation_slot (scope, slot_no, operation_id) VALUES ('GLOBAL', 1, ?)", OP_A);

        TransactionTemplate nested = new TransactionTemplate(transactions);
        nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        assertThatThrownBy(() -> nested.executeWithoutResult(status -> {
            assertThat(status.hasSavepoint()).as("the nested transaction is a savepoint of the surrounding one").isTrue();
            jdbc.update("INSERT INTO operation_slot (scope, slot_no, operation_id) VALUES ('GLOBAL', 1, ?)", OP_B);
        })).isInstanceOf(DuplicateKeyException.class);

        // The surrounding transaction is alive: it reads, and it writes the slot the loser takes next.
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM operation_slot", Long.class)).isEqualTo(1L);
        jdbc.update("INSERT INTO operation_slot (scope, slot_no, operation_id) VALUES ('GLOBAL', 2, ?)", OP_B);
        List<Integer> slots = jdbc.queryForList("SELECT slot_no FROM operation_slot WHERE scope = 'GLOBAL' ORDER BY slot_no", Integer.class);
        assertThat(slots).containsExactly(1, 2);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0531")
    @Test
    @DisplayName("S2-DB-17: Savepoints undoes all statements of a refused body and no others, rethrows the refusal, and the surrounding transaction goes on")
    void savepointsUndoOnlyTheRefusedBody() {
        insertOperation(OP_A, "request-key-000001");
        insertOperation(OP_B, "request-key-000002");
        jdbc.update("INSERT INTO operation_slot (scope, slot_no, operation_id) VALUES ('GLOBAL', 1, ?)", OP_A);

        assertThatThrownBy(() -> savepoints.run(() -> {
            jdbc.update("INSERT INTO operation_slot (scope, slot_no, operation_id) VALUES ('TARGET:alpha', 1, ?)", OP_B);
            jdbc.update("INSERT INTO operation_slot (scope, slot_no, operation_id) VALUES ('GLOBAL', 1, ?)", OP_B);
        })).isInstanceOf(DuplicateKeyException.class);

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM operation_slot", Long.class)).as("the first statement of the body is undone with the second").isEqualTo(1L);
        assertThat(savepoints.call(() -> jdbc.update("INSERT INTO operation_slot (scope, slot_no, operation_id) VALUES ('TARGET:alpha', 1, ?)", OP_B))).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM operation_slot", Long.class)).isEqualTo(2L);
    }

    // ---- S2-DB-13: TIMESTAMP(6) ----

    @VeridgerCase("SSH_PORTAL-TC-INT-0532")
    @Test
    @DisplayName("S2-DB-13: an Instant with microseconds is stored in TIMESTAMP(6) and read back unchanged, found by equality, and ordered by the microsecond")
    void microsecondsSurviveTheRoundTrip() {
        Instant micro = Instant.parse("2026-11-12T01:02:03.123456Z");
        Instant nextMicro = micro.plusNanos(1_000);
        aggregates.insert(row(OP_A, "request-key-000001", micro, micro));
        aggregates.insert(row(OP_B, "request-key-000002", nextMicro, nextMicro));

        assertThat(Objects.requireNonNull(aggregates.findById(OP_A, OperationRow.class)).createdAt()).isEqualTo(micro);
        assertThat(Objects.requireNonNull(aggregates.findById(OP_B, OperationRow.class)).createdAt()).isEqualTo(nextMicro);
        assertThat(aggregates.count(Query.query(Criteria.where("createdAt").is(micro)), OperationRow.class)).as("equality on the microsecond (the keyset of the history)").isEqualTo(1L);
        assertThat(aggregates.count(Query.query(Criteria.where("createdAt").lessThan(nextMicro)), OperationRow.class)).as("one microsecond is an order").isEqualTo(1L);
        List<String> ascending = aggregates.findAll(Query.query(Criteria.empty()).sort(Sort.by("createdAt")), OperationRow.class).stream().map(OperationRow::id).toList();
        assertThat(ascending).containsExactly(OP_A, OP_B);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0533")
    @Test
    @DisplayName("S2-DB-13: a time finer than a microsecond is cut to the microsecond (H2 and PostgreSQL round it, MariaDB cuts it): the stored value is within one microsecond")
    void belowAMicrosecondIsCut() {
        Instant micro = Instant.parse("2026-11-12T01:02:03.123456Z");
        Instant fine = micro.plusNanos(789);
        aggregates.insert(row(OP_A, "request-key-000001", fine, fine));

        assertThat(Objects.requireNonNull(aggregates.findById(OP_A, OperationRow.class)).createdAt()).isBetween(micro, micro.plusNanos(1_000));
    }

    // ---- S2-DB-14: CHAR ----

    @VeridgerCase("SSH_PORTAL-TC-INT-0534")
    @Test
    @DisplayName("S2-DB-14: a CHAR column keeps a short value and compares equal to it: the padding is blanks only, equality and a join ignore it, and a value over the width is refused")
    void shortValuesInCharColumnsCompareByTheirContent() {
        String insert = "INSERT INTO command_policy_rule (target_id, target_connection, rule_revision, profile, os, automatic_uploads, automatic_downloads, automatic_sudo, test_server, source_contract) "
            + "VALUES (?, ?, 1, 'default', 'LINUX', 'OFF', 'OFF', 'OFF', 'OFF', 'NONE')";
        jdbc.update(insert, "char-a", "abc");
        jdbc.update(insert, "char-b", "abc");

        String stored = jdbc.queryForObject("SELECT target_connection FROM command_policy_rule WHERE target_id = 'char-a'", String.class);
        assertThat(stored).isNotNull().startsWith("abc");
        assertThat(Objects.requireNonNull(stored).substring(3)).isBlank();
        assertThat(stored.stripTrailing()).isEqualTo("abc");

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM command_policy_rule WHERE target_id = 'char-a' AND target_connection = ?", Long.class, "abc")).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM command_policy_rule WHERE target_id = 'char-a' AND target_connection = ?", Long.class, "abd")).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM command_policy_rule a JOIN command_policy_rule b ON a.target_connection = b.target_connection WHERE a.target_id = 'char-a' AND b.target_id = 'char-b'", Long.class)).isEqualTo(1L);

        String exact = "f".repeat(64);
        jdbc.update("UPDATE command_policy_rule SET target_connection = ? WHERE target_id = 'char-a'", exact);
        assertThat(jdbc.queryForObject("SELECT target_connection FROM command_policy_rule WHERE target_id = 'char-a'", String.class)).isEqualTo(exact);
        assertThatThrownBy(() -> jdbc.update("UPDATE command_policy_rule SET target_connection = ? WHERE target_id = 'char-a'", "f".repeat(65))).isInstanceOf(DataIntegrityViolationException.class);
    }

    // ---- S2-DB-15: migration scripts and schema ----

    @VeridgerCase("SSH_PORTAL-TC-INT-0535")
    @Test
    @DisplayName("S2-DB-15: the migration applied the 22 scripts of db/expand once each and in order (one folder for every DBMS), in the schema the connection works in")
    void theMigrationAndTheSchemaAreTheOnesInUse() {
        List<String> scripts = jdbc.queryForList("SELECT script FROM portal_meta.expand_history WHERE outcome = 'SUCCEEDED' ORDER BY version", String.class);
        assertThat(scripts).hasSize(22);
        for (int number = 1; number <= 22; number++) {
            assertThat(scripts.get(number - 1)).startsWith("V" + number + "__").endsWith(".sql");
        }

        // The tables are in the schema the connection works in (SchemaMigrationTest counts them there): the embedded database has PUBLIC.
        assertThat(jdbc.queryForObject("SELECT CURRENT_SCHEMA", String.class)).isEqualToIgnoringCase(H2_DEFAULT_SCHEMA);
    }
}
