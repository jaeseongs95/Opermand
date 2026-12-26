package io.github.jaeseongs95.opermand.app.event;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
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

@VeridgerKind("UNIT")
class ChangeWaitersBatchTest {

    private final ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();

    ChangeWaitersBatchTest() {
        scheduler.setPoolSize(2);
        scheduler.initialize();
    }

    @AfterEach
    void tearDown() {
        scheduler.shutdown();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3962")
    @Test
    @DisplayName("awaitAny consumes a single observer slot across multiple operations and wakes when any advances")
    void awaitAnyConsumesOneSlotAndWakesOnAnyChange() throws Exception {
        Clock clock = Clock.systemUTC();
        ConcurrencyLimits limits = limitsWithObserverCap(1);
        ChangeWaiters waiters = new ChangeWaiters(scheduler, limits, clock);

        OperationId op1 = new OperationId("1".repeat(48));
        OperationId op2 = new OperationId("2".repeat(48));
        OperationId op3 = new OperationId("3".repeat(48));

        CompletableFuture<WaitResult> batch = waiters.awaitAny(
            Map.of(op1, 1L, op2, 2L, op3, 3L),
            Duration.ofSeconds(30),
            new CancelSource()
        );
        assertThat(waiters.waiting()).isEqualTo(1);
        assertThatThrownBy(() -> waiters.await(op1, 1L, Duration.ofSeconds(5), new CancelSource()))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(OperationErrorCode.OPERATION_OBSERVER_CAPACITY);

        // Stale or equal version must not wake the batch waiter.
        waiters.changed(new OperationChanged(op2, OperationState.RUNNING, 2L));
        assertThat(batch.isDone()).isFalse();

        // Version > afterVersion wakes the batch and releases the single slot atomically across all 3 operations.
        waiters.changed(new OperationChanged(op2, OperationState.COMPLETED, 3L));
        WaitResult result = batch.get(3, TimeUnit.SECONDS);
        assertThat(result).isInstanceOf(WaitResult.Changed.class);
        assertThat(((WaitResult.Changed) result).version()).isEqualTo(3L);
        assertThat(waiters.waiting()).isZero();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3963")
    @Test
    @DisplayName("awaitAny immediately frees observer slot when CancelSource is cancelled")
    void awaitAnyReleasesSlotOnCancel() {
        Clock clock = Clock.systemUTC();
        ConcurrencyLimits limits = limitsWithObserverCap(2);
        ChangeWaiters waiters = new ChangeWaiters(scheduler, limits, clock);

        OperationId op1 = new OperationId("a".repeat(48));
        OperationId op2 = new OperationId("b".repeat(48));
        CancelSource cancel = new CancelSource();

        CompletableFuture<WaitResult> pending = waiters.awaitAny(Map.of(op1, 1L, op2, 1L), Duration.ofSeconds(30), cancel);
        assertThat(waiters.waiting()).isEqualTo(1);
        cancel.cancel();

        assertThatThrownBy(() -> pending.get(3, TimeUnit.SECONDS))
            .isInstanceOf(ExecutionException.class)
            .hasCauseInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e.getCause()).code())
            .isEqualTo(OperationErrorCode.OPERATION_OBSERVER_ABORTED);
        assertThat(waiters.waiting()).isZero();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3964")
    @Test
    @DisplayName("awaitAny with empty map completes immediately without consuming an observer slot")
    void awaitAnyEmptyCompletesImmediately() throws Exception {
        Clock clock = Clock.systemUTC();
        ChangeWaiters waiters = new ChangeWaiters(scheduler, limitsWithObserverCap(4), clock);
        WaitResult res = waiters.awaitAny(Map.of(), Duration.ofSeconds(5), new CancelSource()).get(1, TimeUnit.SECONDS);
        assertThat(res).isInstanceOf(WaitResult.TimedOut.class);
        assertThat(waiters.waiting()).isZero();
    }

    private static ConcurrencyLimits limitsWithObserverCap(int observerCap) {
        return new ConcurrencyLimits(
            new Capacity(2),
            new Capacity(1),
            Map.of(),
            new Capacity(32),
            new Capacity(32),
            Map.of(),
            new ConcurrencyLimits.UnknownBudget.FollowsGlobal(),
            new Capacity(observerCap)
        );
    }
}
