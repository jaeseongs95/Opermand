package io.github.jaeseongs95.opermand.app.execution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.core.task.TaskExecutor;
import org.springframework.dao.DuplicateKeyException;

import io.github.jaeseongs95.opermand.app.event.OperationEvents;
import io.github.jaeseongs95.opermand.app.history.ExecutionTimelineStore;
import io.github.jaeseongs95.opermand.app.journal.ClaimResult;
import io.github.jaeseongs95.opermand.app.journal.ClaimStore;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.app.journal.OperationQueueView;
import io.github.jaeseongs95.opermand.app.operation.OperationExpiry;
import io.github.jaeseongs95.opermand.app.operation.OperationWrites;
import io.github.jaeseongs95.opermand.app.operation.OutcomeAudit;
import io.github.jaeseongs95.opermand.app.operation.RunningExecutions;
import io.github.jaeseongs95.opermand.app.remote.ExecutionControl;
import io.github.jaeseongs95.opermand.app.remote.ExecutionReport;
import io.github.jaeseongs95.opermand.app.remote.ExecutionTimeline;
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
import io.github.jaeseongs95.opermand.domain.operation.ExecutionOutcome;
import io.github.jaeseongs95.opermand.domain.operation.NewOperation;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OperationKind;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.operation.StartAuthority;
import io.github.jaeseongs95.opermand.domain.schedule.ConcurrencyLimits;
import io.github.jaeseongs95.opermand.domain.schedule.OperationScheduler;
import io.github.jaeseongs95.opermand.domain.schedule.SaturationReason;
import io.github.jaeseongs95.opermand.domain.schedule.SchedulingDecision;
import io.github.jaeseongs95.opermand.domain.schedule.SchedulingView;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
@ResourceLock("logback")
class ExecutionDispatcherTest {

    private static final Instant NOW = Instant.parse("2026-11-17T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Sha256Digester DIGESTER = new Sha256Digester();
    private static final OperationId OP_1 = new OperationId("1".repeat(48));
    private static final OperationId OP_2 = new OperationId("2".repeat(48));

    private OperationJournal journal;
    private OperationQueueView queueView;
    private ClaimStore claims;
    private OperationScheduler scheduler;
    private OperationExpiry expiry;
    private OperationWrites writes;
    private OutcomeAudit outcomes;
    private OperationEvents events;
    private RunningExecutions running;
    private DispatchChecks checks;
    private ExecutionTimelineStore timelines;

    @BeforeEach
    void setUp() {
        journal = mock(OperationJournal.class);
        queueView = mock(OperationQueueView.class);
        claims = mock(ClaimStore.class);
        scheduler = mock(OperationScheduler.class);
        expiry = mock(OperationExpiry.class);
        writes = mock(OperationWrites.class);
        outcomes = mock(OutcomeAudit.class);
        events = mock(OperationEvents.class);
        running = new RunningExecutions();
        checks = mock(DispatchChecks.class);
        timelines = mock(ExecutionTimelineStore.class);

        when(queueView.schedulingView(any(), any(), anyInt())).thenReturn(mock(SchedulingView.class));
        when(checks.guardFor(any())).thenAnswer(inv -> new StartGuard(checks, inv.getArgument(0)));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3978")
    @Test
    @DisplayName("step handles ExpireQueued, Saturated, DuplicateKeyException, version conflict, and other claim refusals")
    void stepHandlesExpireSaturatedAndClaimExceptions() {
        ExecutionDispatcher dispatcher = createDispatcher(Runnable::run, List.of());

        when(scheduler.select(any())).thenReturn(new SchedulingDecision.ExpireQueued(List.of(OP_1, OP_2)));
        when(expiry.expireIfDue(OP_1)).thenReturn(false);
        when(expiry.expireIfDue(OP_2)).thenReturn(true);
        assertThat(dispatcher.step()).isTrue();

        when(expiry.expireIfDue(OP_2)).thenReturn(false);
        assertThat(dispatcher.step()).isFalse();

        when(scheduler.select(any())).thenReturn(new SchedulingDecision.Saturated(SaturationReason.GLOBAL_CONCURRENCY));
        assertThat(dispatcher.step()).isFalse();

        when(scheduler.select(any())).thenReturn(new SchedulingDecision.Claim(OP_1, 1L));
        when(claims.claimDeferred(eq(OP_1), eq(1L), any(), any())).thenThrow(new DuplicateKeyException("dup"));
        assertThat(dispatcher.step()).isTrue();

        when(claims.claimDeferred(eq(OP_1), eq(1L), any(), any()))
            .thenThrow(new RequestRefusedException(OperationErrorCode.OPERATION_VERSION_CONFLICT));
        assertThat(dispatcher.step()).isTrue();

        when(claims.claimDeferred(eq(OP_1), eq(1L), any(), any()))
            .thenThrow(new RequestRefusedException(RequestErrorCode.OPERATIONS_UNAVAILABLE));
        assertThatThrownBy(dispatcher::step)
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(RequestErrorCode.OPERATIONS_UNAVAILABLE);

        when(claims.claimDeferred(eq(OP_1), eq(1L), any(), any())).thenReturn(() -> new ClaimResult.Saturated(SaturationReason.GLOBAL_CONCURRENCY));
        assertThat(dispatcher.step()).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3979")
    @Test
    @DisplayName("drain catches runtime failures, caps MAX_STEPS per round, and re-schedules when woken during finally")
    void drainHandlesRuntimeErrorsMaxStepsAndConcurrentWake() {
        AtomicInteger calls = new AtomicInteger();
        when(scheduler.select(any())).thenAnswer(_ -> {
            int n = calls.incrementAndGet();
            if (n <= 1005) {
                return new SchedulingDecision.Claim(OP_1, 1L);
            }
            return new SchedulingDecision.Idle();
        });
        when(claims.claimDeferred(eq(OP_1), eq(1L), any(), any())).thenReturn(ClaimResult.NotQueued::new);

        ExecutionDispatcher dispatcher = createDispatcher(Runnable::run, List.of());
        dispatcher.open();
        assertThat(calls.get()).isEqualTo(1000);

        AtomicReference<ExecutionDispatcher> ref = new AtomicReference<>();
        AtomicInteger selectCount = new AtomicInteger();
        when(scheduler.select(any())).thenAnswer(_ -> {
            int n = selectCount.incrementAndGet();
            if (n == 1) {
                ref.get().wake();
                throw new IllegalStateException("transient store outage");
            }
            return new SchedulingDecision.Idle();
        });

        ExecutionDispatcher recovering = createDispatcher(Runnable::run, List.of());
        ref.set(recovering);
        recovering.open();
        assertThat(selectCount.get()).isEqualTo(2);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3980")
    @Test
    @DisplayName("start handles executor rejection by releasing running state and refusing or cancelling the operation")
    void startHandlesExecutorRejectionAndRefuseOrCancelStates() {
        Operation starting = startingOperation();
        Operation terminating = starting.requestCancel(NOW);
        Operation runningOp = starting.markRunning(NOW);

        AtomicInteger execCalls = new AtomicInteger();
        TaskExecutor rejectSecond = task -> {
            if (execCalls.incrementAndGet() == 2) {
                throw new IllegalStateException("executor pool saturated");
            }
            task.run();
        };

        // TERMINATING -> settles as CANCELLED
        when(scheduler.select(any())).thenReturn(new SchedulingDecision.Claim(OP_1, starting.version()), new SchedulingDecision.Idle());
        when(claims.claimDeferred(eq(OP_1), eq(starting.version()), any(), any())).thenReturn(() -> new ClaimResult.Claimed(starting));
        when(journal.find(OP_1)).thenReturn(Optional.of(terminating));
        when(writes.store(any(), eq(terminating.version()))).thenAnswer(inv -> inv.getArgument(0));

        ExecutionDispatcher dispatcher = createDispatcher(rejectSecond, List.of());
        dispatcher.open();
        ArgumentCaptor<Operation> cancelledCaptor = ArgumentCaptor.forClass(Operation.class);
        verify(outcomes).recordOutcome(cancelledCaptor.capture());
        assertThat(cancelledCaptor.getValue().state()).isEqualTo(OperationState.CANCELLED);

        // Missing operation in journal -> no-op
        clearInvocations(writes, outcomes, events);
        execCalls.set(0);
        when(scheduler.select(any())).thenReturn(new SchedulingDecision.Claim(OP_1, starting.version()), new SchedulingDecision.Idle());
        when(journal.find(OP_1)).thenReturn(Optional.empty());
        createDispatcher(rejectSecond, List.of()).open();
        verifyNoInteractions(writes, outcomes);
        verify(events, times(1)).changed(starting);

        // Already RUNNING -> next.isEmpty() -> no-op
        clearInvocations(writes, outcomes, events);
        execCalls.set(0);
        when(scheduler.select(any())).thenReturn(new SchedulingDecision.Claim(OP_1, starting.version()), new SchedulingDecision.Idle());
        when(journal.find(OP_1)).thenReturn(Optional.of(runningOp));
        createDispatcher(rejectSecond, List.of()).open();
        verifyNoInteractions(writes, outcomes);
        verify(events, times(1)).changed(starting);

        // Non-version-conflict RequestRefusedException in refuseOrCancel -> rethrown and caught by drain
        clearInvocations(writes, outcomes, events);
        execCalls.set(0);
        when(scheduler.select(any())).thenReturn(new SchedulingDecision.Claim(OP_1, starting.version()), new SchedulingDecision.Idle());
        when(journal.find(OP_1)).thenReturn(Optional.of(starting));
        when(writes.store(any(), eq(starting.version()))).thenThrow(new RequestRefusedException(RequestErrorCode.OPERATIONS_UNAVAILABLE));
        createDispatcher(rejectSecond, List.of()).open();
        verify(writes).store(any(), eq(starting.version()));
        verifyNoInteractions(outcomes);
        verify(events, times(1)).changed(starting);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3981")
    @Test
    @DisplayName("settle handles missing operation, already-settled state, store persistence error, and timeline persistence failure")
    void settleCoversMissingNonActivePersistenceFailureAndTimelineFailure() {
        Operation starting = startingOperation();
        Operation runningOp = starting.markRunning(NOW);
        Operation completedOp = runningOp.settle(ExecutionOutcome.exited(0, List.of()), NOW);

        OperationRunner runner = new OperationRunner() {
            @Override
            public OperationKind kind() {
                return OperationKind.COMMAND;
            }

            @Override
            public ExecutionReport run(Operation operation, ExecutionControl control) {
                return new ExecutionReport(ExecutionOutcome.exited(0, List.of()), ExecutionTimeline.empty());
            }
        };

        // Missing operation during settle
        clearInvocations(writes, outcomes, events, timelines);
        when(scheduler.select(any())).thenReturn(new SchedulingDecision.Claim(OP_1, starting.version()), new SchedulingDecision.Idle());
        when(claims.claimDeferred(eq(OP_1), eq(starting.version()), any(), any())).thenReturn(() -> new ClaimResult.Claimed(starting));
        when(journal.find(OP_1)).thenReturn(Optional.empty());
        createDispatcher(Runnable::run, List.of(runner)).open();
        verify(writes, never()).store(any(), anyLong());

        // Already completed (not active) during settle
        clearInvocations(writes, outcomes, events, timelines);
        when(scheduler.select(any())).thenReturn(new SchedulingDecision.Claim(OP_1, starting.version()), new SchedulingDecision.Idle());
        when(journal.find(OP_1)).thenReturn(Optional.of(completedOp));
        createDispatcher(Runnable::run, List.of(runner)).open();
        verify(writes, never()).store(any(), anyLong());

        // Store throws during settle -> wrapped as OPERATION_OUTCOME_PERSISTENCE_FAILED and logged by execute()
        Logger dispatcherLogger = (Logger) LoggerFactory.getLogger(ExecutionDispatcher.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        dispatcherLogger.addAppender(appender);
        try {
            clearInvocations(writes, outcomes, events, timelines);
            when(scheduler.select(any())).thenReturn(new SchedulingDecision.Claim(OP_1, starting.version()), new SchedulingDecision.Idle());
            when(journal.find(OP_1)).thenReturn(Optional.of(runningOp));
            when(writes.store(any(), eq(runningOp.version()))).thenThrow(new IllegalStateException("db write failure"));
            createDispatcher(Runnable::run, List.of(runner)).open();
            verify(outcomes, never()).recordOutcome(any());
            assertThat(appender.list)
                .anyMatch(e -> e.getThrowableProxy() != null
                    && e.getThrowableProxy().getMessage() != null
                    && e.getThrowableProxy().getMessage().contains("OPERATION_OUTCOME_PERSISTENCE_FAILED"));
        } finally {
            dispatcherLogger.detachAppender(appender);
            appender.stop();
        }

        // Timeline record throws -> logged, outcome still audited
        clearInvocations(writes, outcomes, events, timelines);
        when(scheduler.select(any())).thenReturn(new SchedulingDecision.Claim(OP_1, starting.version()), new SchedulingDecision.Idle());
        when(journal.find(OP_1)).thenReturn(Optional.of(runningOp));
        when(writes.store(any(), eq(runningOp.version()))).thenReturn(completedOp);
        doThrow(new IllegalStateException("timeline table down")).when(timelines).record(eq(OP_1), any());
        createDispatcher(Runnable::run, List.of(runner)).open();
        verify(outcomes, times(1)).recordOutcome(completedOp);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3982")
    @Test
    @DisplayName("supports ConcurrencyLimitsSource constructor, aborts mid-drain claims on close, and handles closeAndDrain interruption and zero-timeout busy runs")
    void coversLimitsSourceMidDrainCloseAndShutdownDrainInterruptions() throws Exception {
        // 1. ConcurrencyLimitsSource overload + mid-drain close prevents claim from executing
        AtomicReference<ExecutionDispatcher> midDrainRef = new AtomicReference<>();
        when(scheduler.select(any())).thenAnswer(_ -> {
            midDrainRef.get().closeAndDrain(Duration.ZERO);
            return new SchedulingDecision.Claim(OP_1, 1L);
        });
        ExecutionDispatcher dynamicLimitsDispatcher = new ExecutionDispatcher(
            journal, queueView, claims, scheduler, ConcurrencyLimits::defaults,
            expiry, writes, outcomes, events, running, checks, timelines, Runnable::run, CLOCK, List.of()
        );
        midDrainRef.set(dynamicLimitsDispatcher);
        dynamicLimitsDispatcher.open();
        assertThat(dynamicLimitsDispatcher.isOpen()).isFalse();
        verify(claims, never()).claimDeferred(any(), anyLong(), any(), any());

        // 2. closeAndDrain with Duration.ZERO returns false immediately when active operations exist
        running.register(OP_1);
        try {
            assertThat(dynamicLimitsDispatcher.closeAndDrain(Duration.ZERO)).isFalse();
        } finally {
            running.release(OP_1);
        }
        assertThat(dynamicLimitsDispatcher.closeAndDrain(Duration.ZERO)).isTrue();

        // 3. closeAndDrain interrupted while waiting for an active drain round restores interrupt status and returns false
        CountDownLatch enteredDrain = new CountDownLatch(1);
        CountDownLatch releaseDrain = new CountDownLatch(1);
        when(scheduler.select(any())).thenAnswer(_ -> {
            enteredDrain.countDown();
            if (!releaseDrain.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Drain wait timed out");
            }
            return new SchedulingDecision.Idle();
        });
        AtomicReference<Thread> workerThread = new AtomicReference<>();
        ExecutionDispatcher threadedDispatcher = createDispatcher(task -> {
            Thread t = new Thread(task, "dispatcher-drain-interrupt-test");
            workerThread.set(t);
            t.start();
        }, List.of());
        threadedDispatcher.open();
        assertThat(enteredDrain.await(5, TimeUnit.SECONDS)).isTrue();
        java.util.concurrent.atomic.AtomicBoolean restoredInterrupt = new java.util.concurrent.atomic.AtomicBoolean();
        try {
            Thread.currentThread().interrupt();
            assertThat(threadedDispatcher.closeAndDrain(Duration.ofSeconds(5))).isFalse();
        } finally {
            restoredInterrupt.set(Thread.interrupted());
            releaseDrain.countDown();
            if (workerThread.get() != null) {
                workerThread.get().join(5_000);
                assertThat(workerThread.get().isAlive()).isFalse();
            }
        }
        assertThat(restoredInterrupt.get()).isTrue();
        assertThat(threadedDispatcher.closeAndDrain(Duration.ofDays(365_000L))).isTrue();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3983")
    @Test
    @DisplayName("retries optimistic CAS conflicts during refuseOrCancel and settle, stops on terminal reloads, and wraps unrecoverable persistence conflicts")
    void coversRefuseOrCancelAndSettleCasRetryPaths() {
        Operation starting = startingOperation();
        Operation runningOp = starting.markRunning(NOW);
        Operation terminatingFromStarting = starting.requestCancel(NOW);
        Operation terminatingFromRunning = runningOp.requestCancel(NOW);
        Operation completedOp = runningOp.settle(ExecutionOutcome.exited(0, List.of()), NOW);

        // --- refuseOrCancel CAS paths (triggered by missing OperationRunner for COMMAND) ---
        // 1. Version conflict -> reload newer active TERMINATING -> retries and records CANCELLED outcome
        AtomicReference<Operation> storedRefusal = new AtomicReference<>();
        when(scheduler.select(any())).thenReturn(new SchedulingDecision.Claim(OP_1, starting.version()), new SchedulingDecision.Idle());
        when(claims.claimDeferred(eq(OP_1), eq(starting.version()), any(), any())).thenReturn(() -> new ClaimResult.Claimed(starting));
        when(journal.find(OP_1)).thenReturn(Optional.of(starting)).thenReturn(Optional.of(terminatingFromStarting));
        when(writes.store(any(), eq(starting.version()))).thenThrow(new RequestRefusedException(OperationErrorCode.OPERATION_VERSION_CONFLICT));
        when(writes.store(any(), eq(terminatingFromStarting.version()))).thenAnswer(inv -> {
            Operation op = inv.getArgument(0);
            storedRefusal.set(op);
            return op;
        });
        createDispatcher(Runnable::run, List.of()).open();
        verify(writes).store(any(), eq(terminatingFromStarting.version()));
        verify(outcomes, times(1)).recordOutcome(any());
        assertThat(storedRefusal.get()).isNotNull();
        assertThat(storedRefusal.get().state()).isEqualTo(OperationState.CANCELLED);

        // 2. Version conflict -> reload already terminal COMPLETED -> exits cleanly without throwing or auditing again
        clearInvocations(outcomes, writes);
        when(scheduler.select(any())).thenReturn(new SchedulingDecision.Claim(OP_1, starting.version()), new SchedulingDecision.Idle());
        when(journal.find(OP_1)).thenReturn(Optional.of(starting)).thenReturn(Optional.of(completedOp));
        when(writes.store(any(), eq(starting.version()))).thenThrow(new RequestRefusedException(OperationErrorCode.OPERATION_VERSION_CONFLICT));
        createDispatcher(Runnable::run, List.of()).open();
        verify(outcomes, never()).recordOutcome(any());

        Logger dispatcherLogger = (Logger) LoggerFactory.getLogger(ExecutionDispatcher.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        dispatcherLogger.addAppender(appender);
        try {
            // 3. Version conflict -> reload empty -> throws OPERATION_DISPATCH_PERSISTENCE_FAILED (logged)
            clearInvocations(outcomes);
            appender.list.clear();
            when(scheduler.select(any())).thenReturn(new SchedulingDecision.Claim(OP_1, starting.version()), new SchedulingDecision.Idle());
            when(journal.find(OP_1)).thenReturn(Optional.of(starting)).thenReturn(Optional.empty());
            createDispatcher(Runnable::run, List.of()).open();
            verify(outcomes, never()).recordOutcome(any());
            assertThat(appender.list)
                .anyMatch(e -> e.getThrowableProxy() != null
                    && e.getThrowableProxy().getMessage() != null
                    && e.getThrowableProxy().getMessage().contains("OPERATION_DISPATCH_PERSISTENCE_FAILED"));

            // 3b. Version conflict -> reload same version -> throws OPERATION_DISPATCH_PERSISTENCE_FAILED (logged)
            appender.list.clear();
            when(scheduler.select(any())).thenReturn(new SchedulingDecision.Claim(OP_1, starting.version()), new SchedulingDecision.Idle());
            when(journal.find(OP_1)).thenReturn(Optional.of(starting)).thenReturn(Optional.of(starting));
            createDispatcher(Runnable::run, List.of()).open();
            verify(outcomes, never()).recordOutcome(any());
            assertThat(appender.list)
                .anyMatch(e -> e.getThrowableProxy() != null
                    && e.getThrowableProxy().getMessage() != null
                    && e.getThrowableProxy().getMessage().contains("OPERATION_DISPATCH_PERSISTENCE_FAILED"));

            // --- settle CAS paths (triggered with a real COMMAND OperationRunner) ---
            OperationRunner runner = new OperationRunner() {
                @Override
                public OperationKind kind() {
                    return OperationKind.COMMAND;
                }

                @Override
                public ExecutionReport run(Operation operation, ExecutionControl control) {
                    return new ExecutionReport(ExecutionOutcome.exited(0, List.of()), ExecutionTimeline.empty());
                }
            };

            // 4. Version conflict -> reload newer active TERMINATING -> retries, records timeline & outcome
            clearInvocations(timelines, outcomes);
            when(scheduler.select(any())).thenReturn(new SchedulingDecision.Claim(OP_1, starting.version()), new SchedulingDecision.Idle());
            when(journal.find(OP_1)).thenReturn(Optional.of(runningOp)).thenReturn(Optional.of(terminatingFromRunning));
            when(writes.store(any(), eq(runningOp.version()))).thenThrow(new RequestRefusedException(OperationErrorCode.OPERATION_VERSION_CONFLICT));
            when(writes.store(any(), eq(terminatingFromRunning.version()))).thenReturn(completedOp);
            createDispatcher(Runnable::run, List.of(runner)).open();
            verify(timelines, times(1)).record(eq(OP_1), any());
            verify(outcomes, times(1)).recordOutcome(any());

            // 5. Version conflict -> reload already terminal COMPLETED -> exits cleanly without re-recording timeline or outcome
            clearInvocations(timelines, outcomes);
            when(scheduler.select(any())).thenReturn(new SchedulingDecision.Claim(OP_1, starting.version()), new SchedulingDecision.Idle());
            when(journal.find(OP_1)).thenReturn(Optional.of(runningOp)).thenReturn(Optional.of(completedOp));
            when(writes.store(any(), eq(runningOp.version()))).thenThrow(new RequestRefusedException(OperationErrorCode.OPERATION_VERSION_CONFLICT));
            createDispatcher(Runnable::run, List.of(runner)).open();
            verify(timelines, never()).record(eq(OP_1), any());
            verify(outcomes, never()).recordOutcome(any());

            // 6a. Version conflict -> reload missing -> wraps as OPERATION_OUTCOME_PERSISTENCE_FAILED
            appender.list.clear();
            when(scheduler.select(any())).thenReturn(new SchedulingDecision.Claim(OP_1, starting.version()), new SchedulingDecision.Idle());
            when(journal.find(OP_1)).thenReturn(Optional.of(runningOp)).thenReturn(Optional.empty());
            createDispatcher(Runnable::run, List.of(runner)).open();
            verify(outcomes, never()).recordOutcome(any());
            assertThat(appender.list)
                .anyMatch(e -> e.getThrowableProxy() != null
                    && e.getThrowableProxy().getMessage() != null
                    && e.getThrowableProxy().getMessage().contains("OPERATION_OUTCOME_PERSISTENCE_FAILED"));

            // 6b. Version conflict -> reload same version -> wraps as OPERATION_OUTCOME_PERSISTENCE_FAILED
            appender.list.clear();
            when(scheduler.select(any())).thenReturn(new SchedulingDecision.Claim(OP_1, starting.version()), new SchedulingDecision.Idle());
            when(journal.find(OP_1)).thenReturn(Optional.of(runningOp)).thenReturn(Optional.of(runningOp));
            createDispatcher(Runnable::run, List.of(runner)).open();
            verify(outcomes, never()).recordOutcome(any());
            assertThat(appender.list)
                .anyMatch(e -> e.getThrowableProxy() != null
                    && e.getThrowableProxy().getMessage() != null
                    && e.getThrowableProxy().getMessage().contains("OPERATION_OUTCOME_PERSISTENCE_FAILED"));

            // 7. Non-version-conflict RequestRefusedException during settle -> immediately wraps without retrying
            appender.list.clear();
            when(scheduler.select(any())).thenReturn(new SchedulingDecision.Claim(OP_1, starting.version()), new SchedulingDecision.Idle());
            when(journal.find(OP_1)).thenReturn(Optional.of(runningOp));
            when(writes.store(any(), eq(runningOp.version()))).thenThrow(new RequestRefusedException(RequestErrorCode.OPERATIONS_UNAVAILABLE));
            createDispatcher(Runnable::run, List.of(runner)).open();
            verify(timelines, never()).record(eq(OP_1), any());
            verify(outcomes, never()).recordOutcome(any());
            assertThat(appender.list)
                .anyMatch(e -> e.getThrowableProxy() != null
                    && e.getThrowableProxy().getMessage() != null
                    && e.getThrowableProxy().getMessage().contains("OPERATION_OUTCOME_PERSISTENCE_FAILED"));
        } finally {
            dispatcherLogger.detachAppender(appender);
            appender.stop();
        }
    }

    private ExecutionDispatcher createDispatcher(TaskExecutor executor, List<OperationRunner> runners) {
        return new ExecutionDispatcher(journal, queueView, claims, scheduler, ConcurrencyLimits.defaults(),
            expiry, writes, outcomes, events, running, checks, timelines, executor, CLOCK, runners);
    }

    private Operation startingOperation() {
        TargetRevision rev = new TargetRevision(DIGESTER.digestUtf8("rev"));
        NewOperation spec = NewOperation.of(DIGESTER, new RequestKey("disp-key-1234567890"), new OwnerId("owner"),
            new TargetId("linux-1"), rev, new ProfileAlias("rw"),
            new CommandInput(new CommandText("echo ok"), new Utf8Text(""), new Utf8Text("")),
            new ConflictKey.None(), new Deadline.None());
        Operation pending = Operation.admit(spec, OP_1, NOW, Admission.of(DecisionReason.NO_MATCHING_RULE, spec.kind(), 0L));
        Operation queued = pending.enqueue(new StartAuthority.Owner(), NOW);
        return queued.claim(NOW);
    }
}
