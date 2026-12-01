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

class GracefulShutdownDrainTest {

    private static final OperationId OP_1 = new OperationId("a".repeat(48));
    private static final OperationId OP_2 = new OperationId("b".repeat(48));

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

        CountDownLatch released = new CountDownLatch(1);
        Thread releaser = new Thread(() -> {
            try {
                Thread.sleep(40);
                running.release(OP_2);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } finally {
                released.countDown();
            }
        });
        releaser.start();

        assertThat(running.awaitEmpty(Duration.ofSeconds(2))).isTrue();
        assertThat(released.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(running.count()).isZero();
    }

    @Test
    @DisplayName("ExecutionDispatcher stops claiming new work on shutdown and drains active executions before transport teardown")
    void dispatcherClosesAdmissionAndDrainsActiveExecutions() {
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

        running.register(OP_1);
        new Thread(() -> {
            try {
                Thread.sleep(40);
                running.release(OP_1);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }).start();

        dispatcher.onApplicationEvent(new ContextClosedEvent(rootCtx));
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

        when(scheduler.select(any())).thenAnswer(invocation -> {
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
}
