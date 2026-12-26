package io.github.jaeseongs95.opermand.app.execution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContext;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.core.task.TaskExecutor;

import io.github.jaeseongs95.opermand.app.event.OperationEvents;
import io.github.jaeseongs95.opermand.app.history.ExecutionTimelineStore;
import io.github.jaeseongs95.opermand.app.journal.ClaimStore;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.app.journal.OperationQueueView;
import io.github.jaeseongs95.opermand.app.operation.OperationExpiry;
import io.github.jaeseongs95.opermand.app.operation.OperationWrites;
import io.github.jaeseongs95.opermand.app.operation.OutcomeAudit;
import io.github.jaeseongs95.opermand.app.operation.RunningExecutions;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.schedule.ConcurrencyLimits;
import io.github.jaeseongs95.opermand.domain.schedule.OperationScheduler;
import io.github.jaeseongs95.opermand.domain.schedule.SchedulingDecision;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class GracefulShutdownDrainTest {

    private static final OperationId OP_1 = new OperationId("a".repeat(48));
    private static final OperationId OP_2 = new OperationId("b".repeat(48));

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3984")
    @Test
    @DisplayName("RunningExecutions.awaitEmpty returns immediately when empty and wakes promptly when last active execution releases")
    void awaitEmptyWaitsForActiveReleaseAndHandlesTimeout() throws Exception {
        RunningExecutions running = new RunningExecutions();
        assertThat(running.awaitEmpty(Duration.ofMillis(50))).isTrue();
        assertThat(running.awaitEmpty(Duration.ZERO)).isTrue();

        running.register(OP_1);
        running.register(OP_2);
        assertThat(running.awaitEmpty(Duration.ZERO)).isFalse();
        // Releasing one execution while another remains must not empty the registry or wake prematurely.
        running.release(OP_1);
        assertThat(running.count()).isEqualTo(1);
        assertThat(running.awaitEmpty(Duration.ofMillis(20))).isFalse();

        Thread callerThread = Thread.currentThread();
        CountDownLatch released = new CountDownLatch(1);
        Thread releaser = new Thread(() -> {
            try {
                awaitWaiting(callerThread);
                running.release(OP_2);
            } finally {
                released.countDown();
            }
        });
        releaser.start();

        assertThat(running.awaitEmpty(Duration.ofSeconds(2))).isTrue();
        assertThat(released.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(running.count()).isZero();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3985")
    @Test
    @DisplayName("ExecutionDispatcher stops claiming new work on shutdown and drains active executions before transport teardown")
    void dispatcherClosesAdmissionAndDrainsActiveExecutions() throws InterruptedException {
        RunningExecutions running = new RunningExecutions();
        OperationScheduler scheduler = mock(OperationScheduler.class);
        when(scheduler.select(any())).thenReturn(new SchedulingDecision.Idle());
        TaskExecutor executor = mock(TaskExecutor.class);
        doAnswer(invocation -> {
            invocation.<Runnable>getArgument(0).run();
            return null;
        }).when(executor).execute(any());
        ExecutionDispatcher dispatcher = new ExecutionDispatcher(
            mock(OperationJournal.class),
            mock(OperationQueueView.class),
            mock(ClaimStore.class),
            scheduler,
            ConcurrencyLimits.defaults(),
            mock(OperationExpiry.class),
            mock(OperationWrites.class),
            mock(OutcomeAudit.class),
            mock(OperationEvents.class),
            running,
            mock(DispatchChecks.class),
            mock(ExecutionTimelineStore.class),
            executor,
            Clock.fixed(Instant.parse("2026-12-01T12:00:00Z"), ZoneOffset.UTC),
            List.of()
        );

        assertThat(dispatcher.isOpen()).isFalse();

        dispatcher.open();
        assertThat(dispatcher.isOpen()).isTrue();
        verify(executor).execute(any());
        clearInvocations(executor);

        // Child context closure must not close the shared dispatcher owned by the root context.
        ApplicationContext rootCtx = mock(ApplicationContext.class);
        ApplicationContext childCtx = mock(ApplicationContext.class);
        when(childCtx.getParent()).thenReturn(rootCtx);
        dispatcher.onApplicationEvent(new ContextClosedEvent(childCtx));
        assertThat(dispatcher.isOpen()).isTrue();

        running.register(OP_1);
        assertThat(dispatcher.closeAndDrain(Duration.ofMillis(20))).isFalse();
        assertThat(dispatcher.isOpen()).isFalse();
        running.release(OP_1);

        // Re-open, register active work again, and verify root ContextClosedEvent drains cleanly.
        dispatcher.open();
        assertThat(dispatcher.isOpen()).isTrue();
        clearInvocations(executor);

        Thread testThread = Thread.currentThread();
        running.register(OP_1);
        Thread drainReleaser = new Thread(() -> {
            awaitWaiting(testThread);
            running.release(OP_1);
        });
        drainReleaser.start();

        dispatcher.onApplicationEvent(new ContextClosedEvent(rootCtx));
        drainReleaser.join(2000);
        assertThat(drainReleaser.isAlive()).isFalse();
        assertThat(dispatcher.isOpen()).isFalse();
        assertThat(running.count()).isZero();

        // Draining when zero executions are active returns immediately.
        assertThat(dispatcher.closeAndDrain(Duration.ofSeconds(1))).isTrue();
        assertThat(dispatcher.isOpen()).isFalse();

        // Interrupt while active executions remain returns false and preserves the thread interrupt flag.
        running.register(OP_1);
        Thread.currentThread().interrupt();
        try {
            assertThat(dispatcher.closeAndDrain(Duration.ofSeconds(2))).isFalse();
            assertThat(Thread.interrupted()).isTrue();
        } finally {
            running.release(OP_1);
        }

        // New wakes after shutdown must not submit drain tasks to the executor.
        dispatcher.wake();
        verify(executor, never()).execute(any());
    }

    private static void awaitWaiting(Thread target) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            Thread.State state = target.getState();
            if (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING) {
                return;
            }
            Thread.onSpinWait();
        }
        throw new IllegalStateException("Target thread did not enter waiting state cleanly");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3986")
    @Test
    @DisplayName("ExecutionDispatcher exits an active drain round promptly and does not reschedule once closeAndDrain closes admission")
    void drainStopsClaimingAndDoesNotRescheduleWhenClosedMidRound() {
        RunningExecutions running = new RunningExecutions();
        OperationScheduler scheduler = mock(OperationScheduler.class);
        OperationExpiry expiry = mock(OperationExpiry.class);
        when(expiry.expireIfDue(any())).thenReturn(true);

        TaskExecutor syncExecutor = mock(TaskExecutor.class);
        doAnswer(invocation -> {
            invocation.<Runnable>getArgument(0).run();
            return null;
        }).when(syncExecutor).execute(any());

        ExecutionDispatcher dispatcher = new ExecutionDispatcher(
            mock(OperationJournal.class),
            mock(OperationQueueView.class),
            mock(ClaimStore.class),
            scheduler,
            ConcurrencyLimits.defaults(),
            expiry,
            mock(OperationWrites.class),
            mock(OutcomeAudit.class),
            mock(OperationEvents.class),
            running,
            mock(DispatchChecks.class),
            mock(ExecutionTimelineStore.class),
            syncExecutor,
            Clock.fixed(Instant.parse("2026-12-01T12:00:00Z"), ZoneOffset.UTC),
            List.of()
        );

        when(scheduler.select(any())).thenAnswer(_ -> {
            dispatcher.closeAndDrain(Duration.ofMillis(50));
            dispatcher.wake();
            return new SchedulingDecision.ExpireQueued(List.of(OP_1));
        });

        dispatcher.open();

        assertThat(dispatcher.isOpen()).isFalse();
        verify(scheduler, times(1)).select(any());
        verify(syncExecutor, times(1)).execute(any());

        // Deferred drain runnable arriving after closeAndDrain exits immediately without calling scheduler.select.
        OperationScheduler deferredScheduler = mock(OperationScheduler.class);
        List<Runnable> pending = new ArrayList<>();
        TaskExecutor capturingExecutor = pending::add;
        ExecutionDispatcher deferredDispatcher = new ExecutionDispatcher(
            mock(OperationJournal.class),
            mock(OperationQueueView.class),
            mock(ClaimStore.class),
            deferredScheduler,
            ConcurrencyLimits.defaults(),
            mock(OperationExpiry.class),
            mock(OperationWrites.class),
            mock(OutcomeAudit.class),
            mock(OperationEvents.class),
            running,
            mock(DispatchChecks.class),
            mock(ExecutionTimelineStore.class),
            capturingExecutor,
            Clock.fixed(Instant.parse("2026-12-01T12:00:00Z"), ZoneOffset.UTC),
            List.of()
        );

        deferredDispatcher.open();
        assertThat(pending).hasSize(1);
        assertThat(deferredDispatcher.closeAndDrain(Duration.ofMillis(50))).isTrue();
        pending.getFirst().run();
        verify(deferredScheduler, never()).select(any());
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3987")
    @Test
    @DisplayName("ExecutionDispatcher.closeAndDrain waits for an in-flight drain round finishing claim() and start() before returning")
    void closeAndDrainWaitsForConcurrentClaimAndStartSettlement() throws Exception {
        RunningExecutions running = new RunningExecutions();
        OperationJournal journal = mock(OperationJournal.class);
        when(journal.find(any())).thenReturn(java.util.Optional.empty());
        OperationScheduler scheduler = mock(OperationScheduler.class);
        when(scheduler.select(any()))
            .thenReturn(new SchedulingDecision.Claim(OP_1, 0L))
            .thenReturn(new SchedulingDecision.Idle());

        CountDownLatch claimEntered = new CountDownLatch(1);
        CountDownLatch allowClaimProceed = new CountDownLatch(1);
        CountDownLatch runnerStarted = new CountDownLatch(1);
        CountDownLatch allowExecFinish = new CountDownLatch(1);
        io.github.jaeseongs95.opermand.domain.operation.Operation claimedOp = mock(io.github.jaeseongs95.opermand.domain.operation.Operation.class);
        when(claimedOp.id()).thenReturn(OP_1);
        when(claimedOp.kind()).thenReturn(io.github.jaeseongs95.opermand.domain.operation.OperationKind.COMMAND);

        OperationRunner blockingRunner = new OperationRunner() {
            @Override
            public io.github.jaeseongs95.opermand.domain.operation.OperationKind kind() {
                return io.github.jaeseongs95.opermand.domain.operation.OperationKind.COMMAND;
            }

            @Override
            public io.github.jaeseongs95.opermand.app.remote.ExecutionReport run(
                io.github.jaeseongs95.opermand.domain.operation.Operation operation,
                io.github.jaeseongs95.opermand.app.remote.ExecutionControl control
            ) {
                runnerStarted.countDown();
                try {
                    if (!allowExecFinish.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("allowExecFinish timed out");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return new io.github.jaeseongs95.opermand.app.remote.ExecutionReport(
                    io.github.jaeseongs95.opermand.domain.operation.ExecutionOutcome.exited(0, List.of()),
                    io.github.jaeseongs95.opermand.app.remote.ExecutionTimeline.empty()
                );
            }
        };

        ClaimStore blockingClaims = mock(ClaimStore.class);
        when(blockingClaims.claimDeferred(any(), any(Long.class), any(), any())).thenAnswer(_ -> {
            claimEntered.countDown();
            if (!allowClaimProceed.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("allowClaimProceed latch timed out");
            }
            return (java.util.function.Supplier<io.github.jaeseongs95.opermand.app.journal.ClaimResult>) () ->
                new io.github.jaeseongs95.opermand.app.journal.ClaimResult.Claimed(claimedOp);
        });

        TaskExecutor asyncExecutor = task -> {
            Thread t = new Thread(task);
            t.setDaemon(true);
            t.start();
        };
        DispatchChecks checks = mock(DispatchChecks.class);
        when(checks.guardFor(any())).thenReturn(mock(StartGuard.class));
        ExecutionDispatcher dispatcher = new ExecutionDispatcher(
            journal,
            mock(OperationQueueView.class),
            blockingClaims,
            scheduler,
            ConcurrencyLimits.defaults(),
            mock(OperationExpiry.class),
            mock(OperationWrites.class),
            mock(OutcomeAudit.class),
            mock(OperationEvents.class),
            running,
            checks,
            mock(ExecutionTimelineStore.class),
            asyncExecutor,
            Clock.fixed(Instant.parse("2026-12-01T12:00:00Z"), ZoneOffset.UTC),
            List.of(blockingRunner)
        );

        dispatcher.open();
        assertThat(claimEntered.await(5, TimeUnit.SECONDS)).isTrue();
        // running.count() is still 0 because drain() is inside claims.claim(...).
        assertThat(running.count()).isZero();

        CountDownLatch closeReturned = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean closeResult = new java.util.concurrent.atomic.AtomicBoolean(false);
        Thread closer = new Thread(() -> {
            closeResult.set(dispatcher.closeAndDrain(Duration.ofSeconds(5)));
            closeReturned.countDown();
        });
        closer.start();

        // Shutdown must NOT return early while drain() is mid-claim.
        assertThat(closeReturned.await(120, TimeUnit.MILLISECONDS)).isFalse();

        // Let claim finish and enter start() + execute(); shutdown must STILL wait for runner completion.
        allowClaimProceed.countDown();
        assertThat(runnerStarted.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(closeReturned.await(120, TimeUnit.MILLISECONDS)).isFalse();

        allowExecFinish.countDown();
        assertThat(closeReturned.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(closeResult.get()).isTrue();
        assertThat(running.count()).isZero();

        // Also verify timeout while drain() stays blocked in claim() returns false cleanly.
        CountDownLatch stuckClaimEntered = new CountDownLatch(1);
        CountDownLatch releaseStuckClaim = new CountDownLatch(1);
        ClaimStore stuckClaims = mock(ClaimStore.class);
        when(stuckClaims.claimDeferred(any(), any(Long.class), any(), any())).thenAnswer(_ -> {
            stuckClaimEntered.countDown();
            if (!releaseStuckClaim.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Stuck claim wait timed out");
            }
            return (java.util.function.Supplier<io.github.jaeseongs95.opermand.app.journal.ClaimResult>) io.github.jaeseongs95.opermand.app.journal.ClaimResult.Contended::new;
        });
        OperationScheduler oneClaimScheduler = mock(OperationScheduler.class);
        when(oneClaimScheduler.select(any()))
            .thenReturn(new SchedulingDecision.Claim(OP_2, 0L))
            .thenReturn(new SchedulingDecision.Idle());
        ExecutionDispatcher stuckDispatcher = new ExecutionDispatcher(
            journal, mock(OperationQueueView.class), stuckClaims, oneClaimScheduler, ConcurrencyLimits.defaults(),
            mock(OperationExpiry.class), mock(OperationWrites.class), mock(OutcomeAudit.class),
            mock(OperationEvents.class), running, checks, mock(ExecutionTimelineStore.class),
            asyncExecutor, Clock.fixed(Instant.parse("2026-12-01T12:00:00Z"), ZoneOffset.UTC), List.of(blockingRunner)
        );
        stuckDispatcher.open();
        assertThat(stuckClaimEntered.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(stuckDispatcher.closeAndDrain(Duration.ofMillis(80))).isFalse();
        releaseStuckClaim.countDown();
    }
}
