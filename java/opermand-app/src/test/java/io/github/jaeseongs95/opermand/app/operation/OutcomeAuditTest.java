package io.github.jaeseongs95.opermand.app.operation;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.app.audit.AuditEvent;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.Admission;
import io.github.jaeseongs95.opermand.domain.operation.CommandInput;
import io.github.jaeseongs95.opermand.domain.operation.ConflictKey;
import io.github.jaeseongs95.opermand.domain.operation.Deadline;
import io.github.jaeseongs95.opermand.domain.operation.DecisionReason;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionOutcome;
import io.github.jaeseongs95.opermand.domain.operation.NewOperation;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.StartAuthority;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class OutcomeAuditTest {

    private static final Instant NOW = Instant.parse("2026-11-17T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Sha256Digester DIGESTER = new Sha256Digester();

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4056")
    @Test
    @DisplayName("recordOutcome rejects non-terminal operations and swallows journal errors when recording audit failure")
    void recordOutcomeRejectsNonTerminalAndHandlesJournalSaveFailure() {
        AuditGate gate = mock(AuditGate.class);
        OperationJournal journal = mock(OperationJournal.class);
        OutcomeAudit audit = new OutcomeAudit(gate, journal, CLOCK);

        OperationId id = new OperationId("d".repeat(48));
        NewOperation spec = NewOperation.of(DIGESTER, new RequestKey("outcome-audit-key-12"), new OwnerId("owner"),
            new TargetId("linux-1"), new TargetRevision(DIGESTER.digestUtf8("rev")), new ProfileAlias("rw"),
            new CommandInput(new CommandText("id"), new Utf8Text(""), new Utf8Text("")), new ConflictKey.None(), new Deadline.None());
        Operation pending = Operation.admit(spec, id, NOW, Admission.of(DecisionReason.NO_MATCHING_RULE, spec.kind(), 0L));
        Operation completed = pending.enqueue(new StartAuthority.Owner(), NOW).claim(NOW).markRunning(NOW)
            .settle(ExecutionOutcome.exited(0, List.of()), NOW);

        assertThatThrownBy(() -> audit.recordOutcome(pending))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("has no outcome to audit");

        when(gate.appendAfter(any(AuditEvent.class))).thenReturn(false);
        doThrow(new IllegalStateException("journal down")).when(journal).save(any(), eq(completed.version()));
        audit.recordOutcome(completed);
        verify(journal).save(any(), eq(completed.version()));
    }
}
