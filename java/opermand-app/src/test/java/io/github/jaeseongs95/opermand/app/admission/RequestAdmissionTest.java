package io.github.jaeseongs95.opermand.app.admission;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.domain.capacity.Capacity;
import io.github.jaeseongs95.opermand.domain.error.CapacityErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.schedule.AdmissionLimits;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/** The entrance of the requests (stage 3 design 8.2 group G6): cases B-372 to B-378. */
@VeridgerKind("UNIT")
class RequestAdmissionTest {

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

    private RequestAdmission entrance(int maxActive, int maxQueued, Duration maxWait, int maxDetached) {
        return new RequestAdmission(new AdmissionLimits(new Capacity(maxActive), maxQueued, maxWait, maxDetached), scheduler, Clock.systemUTC());
    }

    private static AdmissionTicket granted(CompletionStage<AdmissionTicket> stage) {
        assertThat(stage.toCompletableFuture()).isDone();
        return stage.toCompletableFuture().join();
    }

    private static ErrorCode refusedWith(CompletionStage<?> stage) {
        CompletableFuture<?> future = stage.toCompletableFuture();
        future.handle((value, error) -> null).join();
        assertThat(future).isCompletedExceptionally();
        Throwable failure = future.exceptionNow();
        assertThat(failure).isInstanceOf(RequestRefusedException.class);
        return ((RequestRefusedException) failure).code();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3933")
    @Test
    @DisplayName("the default limits are 8 active, 32 queued, 5 seconds of waiting and 64 detached; an invalid limit is refused when it is built")
    void defaultsAndInvalidLimits() {
        AdmissionLimits defaults = AdmissionLimits.defaults();
        assertThat(defaults.maxActive().value()).isEqualTo(8);
        assertThat(defaults.maxQueued()).isEqualTo(32);
        assertThat(defaults.maxWait()).isEqualTo(Duration.ofMillis(5000));
        assertThat(defaults.maxDetached()).isEqualTo(64);
        assertThat(new RequestAdmission(defaults, scheduler, Clock.systemUTC()).snapshot()).isEqualTo(new AdmissionSnapshot(0, 0, 0, false));
        assertThatThrownBy(() -> new Capacity(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdmissionLimits(new Capacity(1), -1, Duration.ofSeconds(1), 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdmissionLimits(new Capacity(1), 0, Duration.ZERO, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdmissionLimits(new Capacity(1), 0, Duration.ofMillis(Integer.MAX_VALUE + 1L), 0)).isInstanceOf(IllegalArgumentException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3934")
    @Test
    @DisplayName("the waiters are served in the order they came, a newcomer does not pass them, a full line refuses, and release is idempotent")
    void firstComeFirstServed() {
        RequestAdmission entrance = entrance(1, 2, Duration.ofSeconds(30), 1);
        AdmissionTicket first = granted(entrance.acquire(new CancelSource()));
        CompletionStage<AdmissionTicket> second = entrance.acquire(new CancelSource());
        CompletionStage<AdmissionTicket> third = entrance.acquire(new CancelSource());
        CompletionStage<AdmissionTicket> fourth = entrance.acquire(new CancelSource());
        assertThat(refusedWith(fourth)).isEqualTo(CapacityErrorCode.REQUEST_QUEUE_FULL);
        assertThat(entrance.snapshot()).isEqualTo(new AdmissionSnapshot(1, 2, 0, false));
        first.release();
        first.release();
        assertThat(second.toCompletableFuture()).isDone();
        assertThat(third.toCompletableFuture()).isNotDone();
        assertThat(entrance.snapshot()).isEqualTo(new AdmissionSnapshot(1, 1, 0, false));
        second.toCompletableFuture().join().release();
        assertThat(third.toCompletableFuture()).isDone();
        third.toCompletableFuture().join().release();
        assertThat(entrance.snapshot()).isEqualTo(new AdmissionSnapshot(0, 0, 0, false));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3935")
    @Test
    @DisplayName("a waiter that is cancelled leaves the line with REQUEST_ABORTED, an already cancelled request is refused, and a granted request keeps its place when it is cancelled")
    void cancelOfWaitersAndOwners() {
        RequestAdmission entrance = entrance(1, 2, Duration.ofSeconds(30), 1);
        CancelSource ownerCancel = new CancelSource();
        AdmissionTicket owner = granted(entrance.acquire(ownerCancel));
        CancelSource waiterCancel = new CancelSource();
        CompletionStage<AdmissionTicket> waiter = entrance.acquire(waiterCancel);
        waiterCancel.cancel();
        assertThat(refusedWith(waiter)).isEqualTo(CapacityErrorCode.REQUEST_ABORTED);
        CancelSource already = new CancelSource();
        already.cancel();
        assertThat(refusedWith(entrance.acquire(already))).isEqualTo(CapacityErrorCode.REQUEST_ABORTED);
        ownerCancel.cancel();
        assertThat(entrance.snapshot()).isEqualTo(new AdmissionSnapshot(1, 0, 0, false));
        CancelSource late = new CancelSource();
        CompletionStage<AdmissionTicket> promoted = entrance.acquire(late);
        owner.release();
        assertThat(promoted.toCompletableFuture()).isDone();
        late.cancel();
        assertThat(entrance.snapshot()).isEqualTo(new AdmissionSnapshot(1, 0, 0, false));
        promoted.toCompletableFuture().join().release();
        promoted.toCompletableFuture().join().release();
        assertThat(entrance.snapshot()).isEqualTo(new AdmissionSnapshot(0, 0, 0, false));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3936")
    @Test
    @DisplayName("a waiter whose time is up is refused with REQUEST_QUEUE_TIMEOUT, leaves the line, and the holder keeps its place")
    void waitingTimesOut() {
        RequestAdmission entrance = entrance(1, 2, Duration.ofMillis(50), 1);
        AdmissionTicket holder = granted(entrance.acquire(new CancelSource()));
        assertThat(refusedWith(entrance.acquire(new CancelSource()))).isEqualTo(CapacityErrorCode.REQUEST_QUEUE_TIMEOUT);
        assertThat(entrance.snapshot()).isEqualTo(new AdmissionSnapshot(1, 0, 0, false));
        holder.release();
        assertThat(granted(entrance.acquire(new CancelSource()))).isNotNull();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3937")
    @Test
    @DisplayName("a detached request frees its place for the next waiter, detach is idempotent, the detached limit is REQUEST_WAIT_LIMIT, and release gives the count back")
    void detach() {
        RequestAdmission entrance = entrance(1, 1, Duration.ofSeconds(30), 1);
        AdmissionTicket first = granted(entrance.acquire(new CancelSource()));
        CompletionStage<AdmissionTicket> second = entrance.acquire(new CancelSource());
        first.detach();
        first.detach();
        assertThat(entrance.snapshot()).isEqualTo(new AdmissionSnapshot(1, 0, 1, false));
        AdmissionTicket promoted = second.toCompletableFuture().join();
        assertThatThrownBy(promoted::detach).isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(CapacityErrorCode.REQUEST_WAIT_LIMIT));
        assertThat(entrance.snapshot()).isEqualTo(new AdmissionSnapshot(1, 0, 1, false));
        first.release();
        first.release();
        assertThat(entrance.snapshot()).isEqualTo(new AdmissionSnapshot(1, 0, 0, false));
        promoted.detach();
        assertThat(entrance.snapshot()).isEqualTo(new AdmissionSnapshot(0, 0, 1, false));
        promoted.release();
        assertThat(entrance.snapshot()).isEqualTo(new AdmissionSnapshot(0, 0, 0, false));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3938")
    @Test
    @DisplayName("a closed entrance refuses the waiters and every later request with REQUEST_QUEUE_CLOSED, and the owners keep their places until they release")
    void close() {
        RequestAdmission entrance = entrance(1, 2, Duration.ofSeconds(30), 1);
        AdmissionTicket owner = granted(entrance.acquire(new CancelSource()));
        CompletionStage<AdmissionTicket> waiter = entrance.acquire(new CancelSource());
        entrance.close();
        entrance.close();
        assertThat(refusedWith(waiter)).isEqualTo(CapacityErrorCode.REQUEST_QUEUE_CLOSED);
        assertThat(refusedWith(entrance.acquire(new CancelSource()))).isEqualTo(CapacityErrorCode.REQUEST_QUEUE_CLOSED);
        assertThatThrownBy(owner::detach).isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(CapacityErrorCode.REQUEST_QUEUE_CLOSED));
        assertThat(entrance.snapshot()).isEqualTo(new AdmissionSnapshot(1, 0, 0, true));
        owner.release();
        assertThat(entrance.snapshot()).isEqualTo(new AdmissionSnapshot(0, 0, 0, true));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3939")
    @Test
    @DisplayName("with no queue and no detach room a full entrance refuses at once with REQUEST_QUEUE_FULL and detach with REQUEST_WAIT_LIMIT")
    void zeroQueueAndZeroDetach() {
        RequestAdmission entrance = entrance(2, 0, Duration.ofSeconds(30), 0);
        AdmissionTicket first = granted(entrance.acquire(new CancelSource()));
        AdmissionTicket second = granted(entrance.acquire(new CancelSource()));
        assertThat(refusedWith(entrance.acquire(new CancelSource()))).isEqualTo(CapacityErrorCode.REQUEST_QUEUE_FULL);
        assertThatThrownBy(first::detach).isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(CapacityErrorCode.REQUEST_WAIT_LIMIT));
        assertThat(entrance.snapshot()).isEqualTo(new AdmissionSnapshot(2, 0, 0, false));
        first.release();
        assertThat(entrance.snapshot().active()).isEqualTo(1);
        second.release();
        assertThat(entrance.snapshot().active()).isZero();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3940")
    @Test
    @DisplayName("promote rejects an already-expired waiter with REQUEST_QUEUE_TIMEOUT even before its timer fires and tolerates null timer handles")
    void promoteRejectsExpiredWaiterAndHandlesNullTimer() {
        java.time.Instant base = java.time.Instant.parse("2026-11-17T00:00:00Z");
        java.util.concurrent.atomic.AtomicReference<java.time.Instant> now = new java.util.concurrent.atomic.AtomicReference<>(base);
        Clock mutableClock = new Clock() {
            @Override
            public java.time.ZoneId getZone() {
                return java.time.ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public java.time.Instant instant() {
                return now.get();
            }
        };
        org.springframework.scheduling.TaskScheduler nullTimerScheduler = org.mockito.Mockito.mock(org.springframework.scheduling.TaskScheduler.class);
        RequestAdmission entrance = new RequestAdmission(new AdmissionLimits(new Capacity(1), 2, Duration.ofSeconds(10), 1), nullTimerScheduler, mutableClock);

        AdmissionTicket holder = granted(entrance.acquire(new CancelSource()));
        CompletionStage<AdmissionTicket> expiredWaiter = entrance.acquire(new CancelSource());

        now.set(base.plusSeconds(15));
        holder.release();
        assertThat(refusedWith(expiredWaiter)).isEqualTo(CapacityErrorCode.REQUEST_QUEUE_TIMEOUT);
        assertThat(entrance.snapshot()).isEqualTo(new AdmissionSnapshot(0, 0, 0, false));

        // Detach after release is a no-op
        holder.detach();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3941")
    @Test
    @DisplayName("rolls back queued waiter on TaskRejectedException and cancels late timer if already promoted")
    void rollsBackOnSchedulerRejectAndCancelsTimerIfAlreadyPromoted() {
        org.springframework.scheduling.TaskScheduler rejectingScheduler = org.mockito.Mockito.mock(org.springframework.scheduling.TaskScheduler.class);
        org.mockito.Mockito.when(rejectingScheduler.schedule(org.mockito.ArgumentMatchers.any(Runnable.class), org.mockito.ArgumentMatchers.any(java.time.Instant.class)))
            .thenThrow(new org.springframework.core.task.TaskRejectedException("full"));
        RequestAdmission rejecting = new RequestAdmission(new AdmissionLimits(new Capacity(1), 2, Duration.ofSeconds(10), 0),
            rejectingScheduler, Clock.fixed(java.time.Instant.parse("2026-11-17T00:00:00Z"), java.time.ZoneOffset.UTC));
        AdmissionTicket held = granted(rejecting.acquire(new CancelSource()));
        assertThatThrownBy(() -> rejecting.acquire(new CancelSource()))
            .isInstanceOf(org.springframework.core.task.TaskRejectedException.class);
        assertThat(rejecting.snapshot().queued()).isZero();
        held.release();

        java.util.concurrent.atomic.AtomicBoolean timerCancelled = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicReference<AdmissionTicket> holderRef = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.ScheduledFuture<Object> mockFuture = org.mockito.Mockito.mock();
        org.mockito.Mockito.when(mockFuture.cancel(false)).thenAnswer(inv -> {
            timerCancelled.set(true);
            return true;
        });
        org.springframework.scheduling.TaskScheduler promoteDuringSchedule = org.mockito.Mockito.mock(org.springframework.scheduling.TaskScheduler.class);
        org.mockito.Mockito.when(promoteDuringSchedule.schedule(org.mockito.ArgumentMatchers.any(Runnable.class), org.mockito.ArgumentMatchers.any(java.time.Instant.class)))
            .thenAnswer(inv -> {
                holderRef.get().release();
                return mockFuture;
            });
        RequestAdmission race = new RequestAdmission(new AdmissionLimits(new Capacity(1), 2, Duration.ofSeconds(10), 0),
            promoteDuringSchedule, Clock.fixed(java.time.Instant.parse("2026-11-17T00:00:00Z"), java.time.ZoneOffset.UTC));
        holderRef.set(granted(race.acquire(new CancelSource())));
        AdmissionTicket second = granted(race.acquire(new CancelSource()));
        assertThat(timerCancelled.get()).isTrue();
        second.release();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3942")
    @Test
    @DisplayName("releases active slot when scheduler throws after concurrent promotion and promotes waiting requests")
    void releasesActiveSlotWhenSchedulerThrowsAfterConcurrentPromotion() {
        java.util.concurrent.atomic.AtomicReference<AdmissionTicket> holderRef = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicBoolean shouldThrow = new java.util.concurrent.atomic.AtomicBoolean(true);
        java.util.concurrent.ScheduledFuture<Object> okFuture = org.mockito.Mockito.mock();
        org.springframework.scheduling.TaskScheduler promoteThenThrow = org.mockito.Mockito.mock(org.springframework.scheduling.TaskScheduler.class);
        org.mockito.Mockito.when(promoteThenThrow.schedule(org.mockito.ArgumentMatchers.any(Runnable.class), org.mockito.ArgumentMatchers.any(java.time.Instant.class)))
            .thenAnswer(inv -> {
                if (shouldThrow.getAndSet(false)) {
                    holderRef.get().release();
                    throw new org.springframework.core.task.TaskRejectedException("scheduler rejected after promote");
                }
                return okFuture;
            });

        RequestAdmission admission = new RequestAdmission(
            new AdmissionLimits(new Capacity(1), 2, Duration.ofSeconds(10), 0),
            promoteThenThrow,
            Clock.fixed(java.time.Instant.parse("2026-11-17T00:00:00Z"), java.time.ZoneOffset.UTC)
        );
        holderRef.set(granted(admission.acquire(new CancelSource())));
        assertThat(admission.snapshot()).isEqualTo(new AdmissionSnapshot(1, 0, 0, false));

        assertThatThrownBy(() -> admission.acquire(new CancelSource()))
            .isInstanceOf(org.springframework.core.task.TaskRejectedException.class);
        assertThat(admission.snapshot()).isEqualTo(new AdmissionSnapshot(0, 0, 0, false));

        // Verify the slot is genuinely reusable after the rolled-back promotion
        AdmissionTicket subsequent = granted(admission.acquire(new CancelSource()));
        assertThat(admission.snapshot()).isEqualTo(new AdmissionSnapshot(1, 0, 0, false));
        subsequent.release();
        assertThat(admission.snapshot()).isEqualTo(new AdmissionSnapshot(0, 0, 0, false));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3943")
    @Test
    @DisplayName("reusing a CancelSource across 5,000 settled queued requests retains zero listeners and zero CompletableFuture dependents")
    void reusedCancelSourceRetainsNoNodesAfterManyWaits() throws Exception {
        RequestAdmission admission = entrance(1, 2, Duration.ofSeconds(30), 0);
        CancelSource sharedCancel = new CancelSource();
        for (int i = 0; i < 5_000; i++) {
            AdmissionTicket holder = granted(admission.acquire(new CancelSource()));
            CompletionStage<AdmissionTicket> queued = admission.acquire(sharedCancel);
            holder.release();
            queued.toCompletableFuture().join().release();
        }
        assertThat(admission.snapshot()).isEqualTo(new AdmissionSnapshot(0, 0, 0, false));
        java.lang.reflect.Field listenersField = CancelSource.class.getDeclaredField("listeners");
        listenersField.setAccessible(true);
        assertThat((java.util.Collection<?>) listenersField.get(sharedCancel)).isEmpty();
        java.lang.reflect.Field requestedField = CancelSource.class.getDeclaredField("requested");
        requestedField.setAccessible(true);
        CompletableFuture<?> requested = (CompletableFuture<?>) requestedField.get(sharedCancel);
        assertThat(requested.getNumberOfDependents()).isZero();
    }
}
