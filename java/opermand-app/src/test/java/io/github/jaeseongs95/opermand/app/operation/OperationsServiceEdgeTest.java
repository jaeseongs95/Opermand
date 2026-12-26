package io.github.jaeseongs95.opermand.app.operation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.app.event.ChangeWaiters;
import io.github.jaeseongs95.opermand.app.event.WaitResult;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.app.remote.CancelSource;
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
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.operation.StartAuthority;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class OperationsServiceEdgeTest {

    private static final Instant NOW = Instant.parse("2026-11-17T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Sha256Digester DIGESTER = new Sha256Digester();
    private static final OperationId OP_ID = new OperationId("9".repeat(48));
    private static final TargetId TARGET_ID = new TargetId("linux-1");
    private static final TargetRevision REV = new TargetRevision(DIGESTER.digestUtf8("rev"));

    private OperationJournal journal;
    private ChangeWaiters waiters;
    private RunningExecutions running;
    private OperationWrites writes;
    private OutcomeAudit outcomes;
    private OperationsService service;

    @BeforeEach
    void setUp() {
        journal = mock(OperationJournal.class);
        CurrentTargets targets = mock(CurrentTargets.class);
        waiters = mock(ChangeWaiters.class);
        running = mock(RunningExecutions.class);
        writes = mock(OperationWrites.class);
        outcomes = mock(OutcomeAudit.class);
        service = new OperationsService(journal, targets, waiters, running, writes, outcomes, CLOCK);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4054")
    @Test
    @DisplayName("observe handles negative wait, terminal state, concurrent version advance during waiter registration, and unchanged non-terminal wake")
    void observeCoversRaceNegativeWaitAndTimedOutFlag() {
        NewOperation spec = NewOperation.of(DIGESTER, new RequestKey("ops-edge-key-1234567"), new OwnerId("owner"),
            TARGET_ID, REV, new ProfileAlias("rw"),
            new CommandInput(new CommandText("id"), new Utf8Text(""), new Utf8Text("")), new ConflictKey.None(), new Deadline.None());
        Operation pending = Operation.admit(spec, OP_ID, NOW, Admission.of(DecisionReason.NO_MATCHING_RULE, spec.kind(), 0L));
        Operation queued = pending.enqueue(new StartAuthority.Owner(), NOW);
        Operation completed = queued.claim(NOW).markRunning(NOW).settle(ExecutionOutcome.exited(0, List.of()), NOW);

        // 1. Negative wait -> returns immediately without waiting
        when(journal.fetch(OP_ID)).thenReturn(() -> Optional.of(pending));
        Observation negWait = service.observe(OP_ID, Duration.ofSeconds(-1), new CancelSource()).toCompletableFuture().join();
        assertThat(negWait.waitTimedOut()).isFalse();

        // 2. Terminal state with positive wait -> returns immediately without waiting
        when(journal.fetch(OP_ID)).thenReturn(() -> Optional.of(completed));
        Observation termObs = service.observe(OP_ID, Duration.ofSeconds(5), new CancelSource()).toCompletableFuture().join();
        assertThat(termObs.waitTimedOut()).isFalse();

        // 3. Version advanced between first fetch and re-fetch after registering waiter -> cancels pending future and returns immediately
        CompletableFuture<WaitResult> waiterFuture = new CompletableFuture<>();
        when(waiters.await(eq(OP_ID), eq(pending.version()), eq(Duration.ofSeconds(5)), any())).thenReturn(waiterFuture);
        when(journal.fetch(OP_ID)).thenReturn(() -> Optional.of(pending)).thenReturn(() -> Optional.of(queued));
        Observation raced = service.observe(OP_ID, Duration.ofSeconds(5), new CancelSource()).toCompletableFuture().join();
        assertThat(waiterFuture).isCancelled();
        assertThat(raced.operation()).isSameAs(queued);
        assertThat(raced.waitTimedOut()).isFalse();

        // 4. Wait completes while still unchanged & non-terminal -> timedOut is true
        when(waiters.await(eq(OP_ID), eq(pending.version()), eq(Duration.ofSeconds(5)), any()))
            .thenReturn(CompletableFuture.completedFuture(new WaitResult.TimedOut()));
        when(journal.fetch(OP_ID)).thenReturn(() -> Optional.of(pending));
        Observation timedOut = service.observe(OP_ID, Duration.ofSeconds(5), new CancelSource()).toCompletableFuture().join();
        assertThat(timedOut.waitTimedOut()).isTrue();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4055")
    @Test
    @DisplayName("cancel returns unchanged operation when already terminal and signals running executions when transitioning to TERMINATING")
    void cancelCoversAlreadyTerminalAndTerminatingSignal() {
        NewOperation spec = NewOperation.of(DIGESTER, new RequestKey("ops-cancel-key-12345"), new OwnerId("owner"),
            TARGET_ID, REV, new ProfileAlias("rw"),
            new CommandInput(new CommandText("id"), new Utf8Text(""), new Utf8Text("")), new ConflictKey.None(), new Deadline.None());
        Operation runningOp = Operation.admit(spec, OP_ID, NOW, Admission.of(DecisionReason.NO_MATCHING_RULE, spec.kind(), 0L))
            .enqueue(new StartAuthority.Owner(), NOW).claim(NOW).markRunning(NOW);
        Operation terminating = runningOp.requestCancel(NOW);
        Operation completed = runningOp.settle(ExecutionOutcome.exited(0, List.of()), NOW);

        // Already terminal -> unchanged, no write
        when(journal.fetch(OP_ID)).thenReturn(() -> Optional.of(completed));
        assertThat(service.cancel(OP_ID)).isSameAs(completed);
        verify(writes, never()).store(any(), any(Long.class));

        // Running -> TERMINATING -> running.cancel(id) called, no outcome audit yet
        when(journal.fetch(OP_ID)).thenReturn(() -> Optional.of(runningOp));
        when(writes.store(any(), eq(runningOp.version()))).thenReturn(terminating);
        assertThat(service.cancel(OP_ID).state()).isEqualTo(OperationState.TERMINATING);
        verify(running).cancel(OP_ID);
        verify(outcomes, never()).recordOutcome(any());
    }
}
