package io.github.jaeseongs95.opermand.app.recovery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import io.github.jaeseongs95.opermand.app.event.OperationEvents;
import io.github.jaeseongs95.opermand.app.execution.ExecutionDispatcher;
import io.github.jaeseongs95.opermand.app.journal.OperationQueueView;
import io.github.jaeseongs95.opermand.app.journal.RestartRecovery;
import io.github.jaeseongs95.opermand.app.operation.ExpiryTimers;
import io.github.jaeseongs95.opermand.app.operation.TerminalNotifier;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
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
import io.github.jaeseongs95.opermand.domain.schedule.ConcurrencyLimits;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class StartupRecoveryTest {

    private static final Instant NOW = Instant.parse("2026-11-17T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Sha256Digester DIGESTER = new Sha256Digester();

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4071")
    @Test
    @DisplayName("recover rethrows PortalException directly, skips terminal notification for non-terminal changed items, and arms timers for queued items")
    void recoverHandlesPortalExceptionNonTerminalAndQueuedTimers() {
        RestartRecovery restart = mock(RestartRecovery.class);
        OperationQueueView queueView = mock(OperationQueueView.class);
        OperationEvents events = mock(OperationEvents.class);
        TerminalNotifier terminal = mock(TerminalNotifier.class);
        SettlementRecovery settlements = mock(SettlementRecovery.class);
        ExpiryTimers timers = mock(ExpiryTimers.class);
        ExecutionDispatcher dispatcher = mock(ExecutionDispatcher.class);

        PlatformTransactionManager txManager = new PlatformTransactionManager() {
            @Override
            public @NonNull TransactionStatus getTransaction(TransactionDefinition definition) {
                return new SimpleTransactionStatus();
            }

            @Override
            public void commit(@NonNull TransactionStatus status) {
            }

            @Override
            public void rollback(@NonNull TransactionStatus status) {
            }
        };
        StartupRecovery startup = new StartupRecovery(restart, queueView, events, terminal, settlements, timers, dispatcher,
            ConcurrencyLimits.defaults(), CLOCK, txManager);

        RequestRefusedException portalErr = new RequestRefusedException(OperationErrorCode.OPERATION_STORE_FAILED);
        when(restart.recoverAfterRestart(NOW)).thenThrow(portalErr);
        assertThatThrownBy(startup::recover).isSameAs(portalErr);
        verify(dispatcher, never()).open();

        NewOperation spec = NewOperation.of(DIGESTER, new RequestKey("startup-rec-key-1234"), new OwnerId("owner"),
            new TargetId("linux-1"), new TargetRevision(DIGESTER.digestUtf8("rev")), new ProfileAlias("rw"),
            new CommandInput(new CommandText("id"), new Utf8Text(""), new Utf8Text("")), new ConflictKey.None(), new Deadline.None());
        Operation queued = Operation.admit(spec, new OperationId("a".repeat(48)), NOW, Admission.of(DecisionReason.NO_MATCHING_RULE, spec.kind(), 0L))
            .enqueue(new StartAuthority.Owner(), NOW);

        org.mockito.Mockito.doReturn(List.of(queued)).when(restart).recoverAfterRestart(NOW);
        when(queueView.fetchInStates(any(), any(), anyInt())).thenReturn(() -> List.of(queued));

        assertThat(startup.recover()).containsExactly(queued);
        verify(events).changed(queued);
        verify(terminal, never()).ended(queued);
        verify(timers).arm(queued);
        verify(dispatcher).open();
    }
}
