package io.github.jaeseongs95.opermand.app.event;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Delayed;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.Trigger;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.domain.capacity.Capacity;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.schedule.ConcurrencyLimits;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/** Waiting for a change of an operation without polling (stage 3 design 8.2 group G2, cases A-142, A-146, A-148, A-154, B-193). */
@VeridgerKind("UNIT")
class ChangeWaitersTest {

    private static final OperationId ID = new OperationId("a".repeat(48));
    private static final OperationId OTHER = new OperationId("b".repeat(48));

    private ThreadPoolTaskScheduler scheduler;

    @BeforeEach
    void startScheduler() {
        scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.initialize();
    }

    @AfterEach
    void stopScheduler() {
        scheduler.shutdown();
    }

    private ChangeWaiters waiters(int observerCapacity) {
        ConcurrencyLimits limits = new ConcurrencyLimits(new Capacity(2), new Capacity(1), Map.of(), new Capacity(32), new Capacity(32), Map.of(),
            new ConcurrencyLimits.UnknownBudget.FollowsGlobal(), new Capacity(observerCapacity));
        return new ChangeWaiters(scheduler, limits, Clock.systemUTC());
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3965")
    @Test
    @DisplayName("a waiter is woken by the event of its operation with a newer version, and by no other event")
    void onlyANewerVersionOfTheSameOperationWakes() {
        ChangeWaiters waiters = waiters(4);
        CompletableFuture<WaitResult> waiting = waiters.await(ID, 2, Duration.ofSeconds(30), new CancelSource());
        waiters.changed(new OperationChanged(OTHER, OperationState.RUNNING, 9));
        waiters.changed(new OperationChanged(ID, OperationState.QUEUED, 2));
        assertThat(waiting).isNotDone();
        waiters.changed(new OperationChanged(ID, OperationState.RUNNING, 3));
        assertThat(waiting).isCompletedWithValue(new WaitResult.Changed(3));
        assertThat(waiters.waiting()).isZero();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3966")
    @Test
    @DisplayName("when the time runs out first the wait ends as timed out, once, and the waiter is gone; a later event wakes nobody")
    void timeoutEndsTheWait() {
        ChangeWaiters waiters = waiters(4);
        CompletableFuture<WaitResult> waiting = waiters.await(ID, 2, Duration.ofMillis(30), new CancelSource());
        assertThat(waiting.join()).isEqualTo(new WaitResult.TimedOut());
        assertThat(waiters.waiting()).isZero();
        waiters.changed(new OperationChanged(ID, OperationState.COMPLETED, 5));
        assertThat(waiting.join()).isEqualTo(new WaitResult.TimedOut());
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3967")
    @Test
    @DisplayName("an abort ends only the wait with OPERATION_OBSERVER_ABORTED; the waiter is gone, and a change after the abort wakes nobody")
    void abortEndsOnlyTheWait() {
        ChangeWaiters waiters = waiters(4);
        CancelSource abort = new CancelSource();
        CompletableFuture<WaitResult> waiting = waiters.await(ID, 2, Duration.ofSeconds(30), abort);
        abort.cancel();
        Throwable failure = waiting.handle((value, error) -> error).join();
        assertThat(failure).isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(OperationErrorCode.OPERATION_OBSERVER_ABORTED));
        assertThat(waiters.waiting()).isZero();
        waiters.changed(new OperationChanged(ID, OperationState.RUNNING, 3));
        assertThat(waiting).isCompletedExceptionally();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3968")
    @Test
    @DisplayName("as many waiters as the observer capacity may wait; the next is refused with OPERATION_OBSERVER_CAPACITY until one leaves")
    void waitersAreBounded() {
        ChangeWaiters waiters = waiters(2);
        CancelSource first = new CancelSource();
        waiters.await(ID, 1, Duration.ofSeconds(30), first);
        waiters.await(OTHER, 1, Duration.ofSeconds(30), new CancelSource());
        assertThatThrownBy(() -> waiters.await(ID, 1, Duration.ofSeconds(30), new CancelSource())).isInstanceOfSatisfying(RequestRefusedException.class,
            e -> assertThat(e.code()).isEqualTo(OperationErrorCode.OPERATION_OBSERVER_CAPACITY));
        first.cancel();
        assertThat(waiters.waiting()).isEqualTo(1);
        assertThat(waiters.await(ID, 1, Duration.ofSeconds(30), new CancelSource())).isNotDone();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3969")
    @Test
    @DisplayName("one event wakes every waiter of the operation that saw an older version, each exactly once")
    void oneEventWakesAllWaitersOnce() {
        ChangeWaiters waiters = waiters(4);
        CompletableFuture<WaitResult> early = waiters.await(ID, 1, Duration.ofSeconds(30), new CancelSource());
        CompletableFuture<WaitResult> current = waiters.await(ID, 3, Duration.ofSeconds(30), new CancelSource());
        waiters.changed(new OperationChanged(ID, OperationState.RUNNING, 3));
        assertThat(early).isCompletedWithValue(new WaitResult.Changed(3));
        assertThat(current).isNotDone();
        waiters.changed(new OperationChanged(ID, OperationState.COMPLETED, 4));
        assertThat(current).isCompletedWithValue(new WaitResult.Changed(4));
        assertThat(early).isCompletedWithValue(new WaitResult.Changed(3));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3970")
    @Test
    @DisplayName("rolls back observer slot and cancels late timer if scheduler rejects or operation completes before schedule returns")
    void rollsBackOnSchedulerRejectAndCancelsOnEarlyCompletion() {
        TaskScheduler rejectingScheduler = new TaskScheduler() {
            @Override public ScheduledFuture<?> schedule(@NonNull Runnable task, @NonNull Trigger trigger) {
                throw new TaskRejectedException("full");
            }
            @Override public @NonNull ScheduledFuture<?> schedule(@NonNull Runnable task, @NonNull Instant startTime) {
                throw new TaskRejectedException("full");
            }
            @Override public @NonNull ScheduledFuture<?> scheduleAtFixedRate(@NonNull Runnable task, @NonNull Instant startTime, @NonNull Duration period) { throw new UnsupportedOperationException(); }
            @Override public @NonNull ScheduledFuture<?> scheduleAtFixedRate(@NonNull Runnable task, @NonNull Duration period) { throw new UnsupportedOperationException(); }
            @Override public @NonNull ScheduledFuture<?> scheduleWithFixedDelay(@NonNull Runnable task, @NonNull Instant startTime, @NonNull Duration delay) { throw new UnsupportedOperationException(); }
            @Override public @NonNull ScheduledFuture<?> scheduleWithFixedDelay(@NonNull Runnable task, @NonNull Duration delay) { throw new UnsupportedOperationException(); }
        };
        ConcurrencyLimits limits = new ConcurrencyLimits(new Capacity(2), new Capacity(1), Map.of(), new Capacity(32), new Capacity(32), Map.of(),
            new ConcurrencyLimits.UnknownBudget.FollowsGlobal(), new Capacity(2));
        ChangeWaiters rejectingWaiters = new ChangeWaiters(rejectingScheduler, limits, Clock.systemUTC());
        assertThatThrownBy(() -> rejectingWaiters.await(ID, 1, Duration.ofSeconds(10), new CancelSource()))
            .isInstanceOf(TaskRejectedException.class);
        assertThat(rejectingWaiters.waiting()).isZero();

        AtomicBoolean cancelled = new AtomicBoolean();
        ChangeWaiters earlyWaiters = earlyWaiters(cancelled, limits);
        CompletableFuture<WaitResult> done = earlyWaiters.await(ID, 1, Duration.ofSeconds(10), new CancelSource());
        assertThat(done).isCompletedWithValue(new WaitResult.Changed(2));
        assertThat(cancelled.get()).isTrue();
        assertThat(earlyWaiters.waiting()).isZero();
    }

    private static ChangeWaiters earlyWaiters(AtomicBoolean cancelled, ConcurrencyLimits limits) {
        AtomicReference<ChangeWaiters> ref = new AtomicReference<>();
        TaskScheduler completingScheduler = new TaskScheduler() {
            @Override public ScheduledFuture<?> schedule(@NonNull Runnable task, @NonNull Trigger trigger) { throw new UnsupportedOperationException(); }
            @Override public @NonNull ScheduledFuture<?> schedule(@NonNull Runnable task, @NonNull Instant startTime) {
                ref.get().changed(new OperationChanged(ID, OperationState.RUNNING, 2));
                return new ScheduledFuture<>() {
                    @Override public long getDelay(@NonNull TimeUnit unit) { return 0; }
                    @Override public int compareTo(@NonNull Delayed o) { return 0; }
                    @Override public boolean cancel(boolean mayInterruptIfRunning) { cancelled.set(true); return true; }
                    @Override public boolean isCancelled() { return cancelled.get(); }
                    @Override public boolean isDone() { return cancelled.get(); }
                    @Override public Object get() { return null; }
                    @Override public Object get(long timeout, @NonNull TimeUnit unit) { return null; }
                };
            }
            @Override public @NonNull ScheduledFuture<?> scheduleAtFixedRate(@NonNull Runnable task, @NonNull Instant startTime, @NonNull Duration period) { throw new UnsupportedOperationException(); }
            @Override public @NonNull ScheduledFuture<?> scheduleAtFixedRate(@NonNull Runnable task, @NonNull Duration period) { throw new UnsupportedOperationException(); }
            @Override public @NonNull ScheduledFuture<?> scheduleWithFixedDelay(@NonNull Runnable task, @NonNull Instant startTime, @NonNull Duration delay) { throw new UnsupportedOperationException(); }
            @Override public @NonNull ScheduledFuture<?> scheduleWithFixedDelay(@NonNull Runnable task, @NonNull Duration delay) { throw new UnsupportedOperationException(); }
        };
        ChangeWaiters earlyWaiters = new ChangeWaiters(completingScheduler, limits, Clock.systemUTC());
        ref.set(earlyWaiters);
        return earlyWaiters;
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3971")
    @Test
    @DisplayName("reusing a CancelSource across 5,000 completed waits retains zero listeners and zero CompletableFuture dependents")
    void reusedCancelSourceRetainsNoNodesAfterManyWaits() throws Exception {
        ChangeWaiters waiters = waiters(4);
        CancelSource sharedCancel = new CancelSource();
        for (int i = 0; i < 5_000; i++) {
            CompletableFuture<WaitResult> waiting = waiters.await(ID, i, Duration.ofSeconds(30), sharedCancel);
            waiters.changed(new OperationChanged(ID, OperationState.RUNNING, i + 1L));
            assertThat(waiting.join()).isEqualTo(new WaitResult.Changed(i + 1L));
        }
        assertThat(waiters.waiting()).isZero();
        java.lang.reflect.Field listenersField = CancelSource.class.getDeclaredField("listeners");
        listenersField.setAccessible(true);
        assertThat((java.util.Collection<?>) listenersField.get(sharedCancel)).isEmpty();
        java.lang.reflect.Field requestedField = CancelSource.class.getDeclaredField("requested");
        requestedField.setAccessible(true);
        CompletableFuture<?> requested = (CompletableFuture<?>) requestedField.get(sharedCancel);
        assertThat(requested.getNumberOfDependents()).isZero();
    }
}
