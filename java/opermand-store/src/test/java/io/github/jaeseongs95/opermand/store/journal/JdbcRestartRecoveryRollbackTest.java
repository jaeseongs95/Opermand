package io.github.jaeseongs95.opermand.store.journal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Objects;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.operation.ConflictKey;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/** the recovery is one caller-owned transaction (Principles 4.4). This class runs without the slice's own transaction, so that the rollback of the recovery's transaction is the one tested. */
@VeridgerKind("INT")
@JournalTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@org.junit.jupiter.api.parallel.ResourceLock("store-db")
class JdbcRestartRecoveryRollbackTest {

    private final JdbcOperationJournal journal;
    private final JdbcRestartRecovery recovery;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final JournalFixture fx = new JournalFixture();

    JdbcRestartRecoveryRollbackTest(JdbcOperationJournal journal, JdbcRestartRecovery recovery, JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this.journal = journal;
        this.recovery = recovery;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactionManager);
    }

    @AfterEach
    void removeTheRows() {
        for (String table : List.of("operation_event", "operation_decision", "operation_command", "operation", "attachment")) {
            jdbc.update("DELETE FROM " + table);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0697")
    @Test
    @DisplayName("when one stored operation cannot be recovered, none is: the journal is as it was before the recovery")
    void aFailureRollsBackEveryChange() {
        // Two operations that wait for the owner: the recovery expires both (a queued operation would be left alone and could not show a rollback).
        Operation first = tx.execute(status -> fx.pending(journal, fx.command("first", "alpha", "echo 1", new ConflictKey.None())));
        Operation second = tx.execute(status -> fx.pending(journal, fx.command("second", "alpha", "echo 2", new ConflictKey.None())));
        jdbc.update("DELETE FROM operation_command WHERE operation_id = ?", second.id().value());
        long events = Objects.requireNonNull(jdbc.queryForObject("SELECT COUNT(*) FROM operation_event", Long.class));

        assertThatThrownBy(() -> tx.executeWithoutResult(status -> recovery.recoverAfterRestart(JournalFixture.NOW.plusSeconds(60))))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(OperationErrorCode.INVALID_OPERATION_RECORD));

        assertThat(jdbc.queryForList("SELECT state FROM operation", String.class)).containsExactly("PENDING", "PENDING");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM operation_event", Long.class)).isEqualTo(events);
        assertThat(first.state().name()).isEqualTo("PENDING");
    }
}
