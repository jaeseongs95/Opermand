package io.github.jaeseongs95.opermand.app.event;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.scheduling.TaskScheduler;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import io.github.jaeseongs95.opermand.app.capacity.ConcurrencyLimitsSource;
import io.github.jaeseongs95.opermand.app.remote.CancelToken;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.schedule.ConcurrencyLimits;

/**
 * Who waits for one or more operations to change. A waiter is woken by {@link OperationChanged} and by its
 * own deadline, both from the infrastructure, so no thread sleeps or polls. An abort of the waiter ends the wait
 * and nothing else: the operation is never canceled by a caller that stops waiting. The number of active waits
 * is bounded by the observer capacity ({@code OPERATION_OBSERVER_CAPACITY}), and a multi-operation batch wait
 * ({@link #awaitAny(Map, Duration, CancelToken)}) consumes a single observer slot.
 */
public class ChangeWaiters {

    private final TaskScheduler scheduler;
    private final ConcurrencyLimitsSource limitsSource;
    private final Clock clock;
    private final Object lock = new Object();
    private final Map<OperationId, Set<Waiter>> byOperation = new HashMap<>();
    private int waiting;

    public ChangeWaiters(TaskScheduler scheduler, ConcurrencyLimitsSource limitsSource, Clock clock) {
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.limitsSource = Objects.requireNonNull(limitsSource, "limitsSource");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public ChangeWaiters(TaskScheduler scheduler, ConcurrencyLimits limits, Clock clock) {
        this(scheduler, () -> Objects.requireNonNull(limits, "limits"), clock);
    }

    /**
     * Waits until the operation has a version above {@code afterVersion}, or until {@code timeout} has passed.
     */
    public CompletableFuture<WaitResult> await(OperationId id, long afterVersion, Duration timeout, CancelToken cancel) {
        Objects.requireNonNull(id, "id");
        return awaitAny(Map.of(id, afterVersion), timeout, cancel);
    }

    /**
     * Waits until any operation in {@code afterVersions} reaches a version strictly greater than its recorded
     * {@code afterVersion}, or until {@code timeout} has passed. Consumes exactly one observer capacity slot
     * regardless of batch size and releases all registrations atomically upon completion, timeout, or cancel.
     */
    public CompletableFuture<WaitResult> awaitAny(Map<OperationId, Long> afterVersions, Duration timeout, CancelToken cancel) {
        Objects.requireNonNull(afterVersions, "afterVersions");
        Objects.requireNonNull(timeout, "timeout");
        Objects.requireNonNull(cancel, "cancel");
        if (afterVersions.isEmpty()) {
            return CompletableFuture.completedFuture(new WaitResult.TimedOut());
        }
        Map<OperationId, Long> targets = new LinkedHashMap<>();
        for (Map.Entry<OperationId, Long> entry : afterVersions.entrySet()) {
            targets.put(
                Objects.requireNonNull(entry.getKey(), "operationId"),
                Objects.requireNonNull(entry.getValue(), "afterVersion")
            );
        }
        CompletableFuture<WaitResult> result = new CompletableFuture<>();
        Waiter waiter = new Waiter(Map.copyOf(targets), result);
        synchronized (lock) {
            if (waiting >= limitsSource.currentLimits().observerCapacity().value()) {
                throw new RequestRefusedException(OperationErrorCode.OPERATION_OBSERVER_CAPACITY);
            }
            for (OperationId id : waiter.afterVersions.keySet()) {
                byOperation.computeIfAbsent(id, ignored -> new LinkedHashSet<>()).add(waiter);
            }
            waiting++;
        }
        // Register a removable cancel subscription so a reused CancelToken retains zero nodes once settled.
        AtomicReference<CancelToken.Registration> registrationRef = new AtomicReference<>();
        result.whenComplete((_, _) -> {
            CancelToken.Registration reg = registrationRef.getAndSet(null);
            if (reg != null) {
                reg.close();
            }
            forget(waiter);
        });
        ScheduledFuture<?> scheduled;
        try {
            scheduled = scheduler.schedule(() -> {
                forget(waiter);
                result.complete(new WaitResult.TimedOut());
            }, clock.instant().plus(timeout));
        } catch (RuntimeException ex) {
            forget(waiter);
            throw ex;
        }
        boolean cancelNow;
        synchronized (lock) {
            waiter.timer = scheduled;
            cancelNow = !waiter.active;
        }
        if (cancelNow) {
            scheduled.cancel(false);
        }
        CancelToken.Registration registration = cancel.onCancel(() -> {
            forget(waiter);
            result.completeExceptionally(new RequestRefusedException(OperationErrorCode.OPERATION_OBSERVER_ABORTED));
        });
        registrationRef.set(registration);
        if (result.isDone()) {
            CancelToken.Registration reg = registrationRef.getAndSet(null);
            if (reg != null) {
                reg.close();
            }
        }
        return result;
    }

    /** The number of active waits now. */
    public int waiting() {
        synchronized (lock) {
            return waiting;
        }
    }

    /** Wakes the waiters of the operation that saw an older version. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void changed(OperationChanged event) {
        List<Waiter> due = new ArrayList<>();
        synchronized (lock) {
            for (Waiter waiter : byOperation.getOrDefault(event.id(), Set.of())) {
                Long after = waiter.afterVersions.get(event.id());
                if (after != null && after < event.version()) {
                    due.add(waiter);
                }
            }
        }
        for (Waiter waiter : due) {
            forget(waiter);
            waiter.result.complete(new WaitResult.Changed(event.version()));
        }
    }

    private void forget(Waiter waiter) {
        ScheduledFuture<?> timer;
        synchronized (lock) {
            if (!waiter.active) {
                return;
            }
            waiter.active = false;
            for (OperationId id : waiter.afterVersions.keySet()) {
                Set<Waiter> waitersForOp = byOperation.get(id);
                if (waitersForOp != null) {
                    waitersForOp.remove(waiter);
                    if (waitersForOp.isEmpty()) {
                        byOperation.remove(id);
                    }
                }
            }
            waiting--;
            timer = waiter.timer;
        }
        if (timer != null) {
            timer.cancel(false);
        }
    }

    private static final class Waiter {

        private final Map<OperationId, Long> afterVersions;
        private final CompletableFuture<WaitResult> result;
        private volatile ScheduledFuture<?> timer;
        private boolean active = true;

        private Waiter(Map<OperationId, Long> afterVersions, CompletableFuture<WaitResult> result) {
            this.afterVersions = afterVersions;
            this.result = result;
        }
    }
}
