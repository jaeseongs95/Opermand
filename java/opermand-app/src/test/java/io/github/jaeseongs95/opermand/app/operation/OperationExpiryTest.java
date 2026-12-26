package io.github.jaeseongs95.opermand.app.operation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.app.event.OperationEvents;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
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
class OperationExpiryTest {

    private static final Instant NOW = Instant.parse("2026-11-17T00:05:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Sha256Digester DIGESTER = new Sha256Digester();
    private static final OperationId OP_ID = new OperationId("c".repeat(48));

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4050")
    @Test
    @DisplayName("expireIfDue returns false when missing, not pre-dispatch, before deadline, or version-conflicted, and rethrows other refusals")
    void expireIfDueCoversAllGuardAndConflictBranches() {
        OperationJournal journal = mock(OperationJournal.class);
        OperationEvents events = mock(OperationEvents.class);
        TerminalNotifier terminal = mock(TerminalNotifier.class);
        OutcomeAudit outcomes = mock(OutcomeAudit.class);
        OperationExpiry expiry = new OperationExpiry(journal, events, terminal, outcomes, CLOCK);

        // 1. Missing
        when(journal.find(OP_ID)).thenReturn(Optional.empty());
        assertThat(expiry.expireIfDue(OP_ID)).isFalse();

        CommandInput idCommand = new CommandInput(new CommandText("id"), new Utf8Text(""), new Utf8Text(""));

        // 2. Pre-dispatch but deadline not reached
        NewOperation futureSpec = NewOperation.of(DIGESTER, new RequestKey("exp-future-key-12345"), new OwnerId("owner"),
            new TargetId("linux-1"), new TargetRevision(DIGESTER.digestUtf8("rev")), new ProfileAlias("rw"),
            idCommand, new ConflictKey.None(), new Deadline.At(NOW.plusSeconds(60)));
        Operation notDue = Operation.admit(futureSpec, OP_ID, NOW, Admission.of(DecisionReason.NO_MATCHING_RULE, futureSpec.kind(), 0L));
        when(journal.find(OP_ID)).thenReturn(Optional.of(notDue));
        assertThat(expiry.expireIfDue(OP_ID)).isFalse();

        // 3. Past deadline, but already STARTING (not pre-dispatch)
        NewOperation dueSpec = NewOperation.of(DIGESTER, new RequestKey("exp-due-key-12345678"), new OwnerId("owner"),
            new TargetId("linux-1"), new TargetRevision(DIGESTER.digestUtf8("rev")), new ProfileAlias("rw"),
            idCommand, new ConflictKey.None(), new Deadline.At(NOW.minusSeconds(10)));
        Operation duePending = Operation.admit(dueSpec, OP_ID, NOW.minusSeconds(30), Admission.of(DecisionReason.NO_MATCHING_RULE, dueSpec.kind(), 0L));
        Operation starting = duePending.enqueue(new StartAuthority.Owner(), NOW.minusSeconds(20)).claim(NOW.minusSeconds(15));
        when(journal.find(OP_ID)).thenReturn(Optional.of(starting));
        assertThat(expiry.expireIfDue(OP_ID)).isFalse();

        // 4. Version conflict -> false
        when(journal.find(OP_ID)).thenReturn(Optional.of(duePending));
        doThrow(new RequestRefusedException(OperationErrorCode.OPERATION_VERSION_CONFLICT))
            .when(journal).save(any(), eq(duePending.version()));
        assertThat(expiry.expireIfDue(OP_ID)).isFalse();

        // 5. Other RequestRefusedException -> rethrown
        doThrow(new RequestRefusedException(RequestErrorCode.OPERATIONS_UNAVAILABLE))
            .when(journal).save(any(), eq(duePending.version()));
        assertThatThrownBy(() -> expiry.expireIfDue(OP_ID))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(RequestErrorCode.OPERATIONS_UNAVAILABLE);
    }
}
