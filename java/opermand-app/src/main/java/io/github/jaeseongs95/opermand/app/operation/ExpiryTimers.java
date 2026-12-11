package io.github.jaeseongs95.opermand.app.operation;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;

import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;

import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.operation.Deadline;
import io.github.jaeseongs95.opermand.domain.operation.Operation;

/**
 * Arms the timer that expires a waiting operation at its deadline, so a waiter is woken without a reaper that polls (2.x approval-queue, cases A-146, A-147). The timer
 * tracks one scheduled future per {@link OperationId} and cancels superseded or terminal timers cleanly.
 */
@Component
public class ExpiryTimers {

    private static final Duration TIMER_MARGIN = Duration.ofMillis(10);

    private final TaskScheduler scheduler;
    private final OperationExpiry expiry;
    private final Map<OperationId, ScheduledFuture<?>> timers = new ConcurrentHashMap<>();

    public ExpiryTimers(TaskScheduler scheduler, OperationExpiry expiry) {
        this.scheduler = scheduler;
        this.expiry = expiry;
    }

    /** Arms or replaces the expiry timer of an operation that still waits and has a deadline; cancels any timer once no longer pre-dispatch. */
    public void arm(Operation operation) {
        Objects.requireNonNull(operation, "operation");
        OperationId id = operation.id();
        if (operation.state().isPreDispatch() && operation.expiry() instanceof Deadline.At at) {
            // The margin keeps the timer from firing before the deadline by the difference of the scheduler's clock and the application's: an operation that is not yet late is
            // left alone by OperationExpiry, and nothing would arm the timer again.
            timers.compute(id, (key, existing) -> {
                if (existing != null) {
                    existing.cancel(false);
                }
                return scheduler.schedule(() -> onDeadline(key), at.instant().plus(TIMER_MARGIN));
            });
        } else {
            cancel(id);
        }
    }

    /** Cancels and forgets any scheduled deadline timer for {@code id}. */
    public void cancel(OperationId id) {
        Objects.requireNonNull(id, "id");
        ScheduledFuture<?> existing = timers.remove(id);
        if (existing != null) {
            existing.cancel(false);
        }
    }

    private void onDeadline(OperationId id) {
        timers.remove(id);
        expiry.expireIfDue(id);
    }
}
