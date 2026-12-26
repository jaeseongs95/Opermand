package io.github.jaeseongs95.opermand.app.operation;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;


import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.domain.id.OperationId;

/**
 * The cancel of every execution that runs in this process. The dispatcher registers one when it claims an operation and releases it when the operation is settled; the
 * cancel of a request finds it here and asks the adapter to stop. The state is this bean's alone and is not written anywhere: after a restart nothing runs, and
 * recovery settles what was in flight.
 */
public class RunningExecutions {

    private final Map<OperationId, CancelSource> running = new ConcurrentHashMap<>();
    private final Object drainMonitor = new Object();

    /** The cancel for the execution of the operation; the same one while the execution is registered. */
    public CancelSource register(OperationId id) {
        return running.computeIfAbsent(id, _ -> new CancelSource());
    }

    /** Asks the execution to stop; true when one was registered. */
    public boolean cancel(OperationId id) {
        CancelSource source = running.get(id);
        if (source == null) {
            return false;
        }
        source.cancel();
        return true;
    }

    public void release(OperationId id) {
        running.remove(id);
        if (running.isEmpty()) {
            synchronized (drainMonitor) {
                drainMonitor.notifyAll();
            }
        }
    }

    /** The number of executions that run now. */
    public int count() {
        return running.size();
    }

    /**
     * Waits up to {@code timeout} until all registered in-flight executions finish and release their slots.
     *
     * @return {@code true} if no executions remain running; {@code false} if the wait timed out cleanly
     */
    public boolean awaitEmpty(Duration timeout) throws InterruptedException {
        Objects.requireNonNull(timeout, "timeout");
        if (running.isEmpty()) {
            return true;
        }
        long remainingNanos;
        if (timeout.isNegative() || timeout.isZero()) {
            return running.isEmpty();
        }
        try {
            remainingNanos = timeout.toNanos();
        } catch (ArithmeticException overflow) {
            remainingNanos = Long.MAX_VALUE;
        }
        if (remainingNanos <= 0L) {
            return running.isEmpty();
        }
        long deadline = System.nanoTime() + remainingNanos;
        synchronized (drainMonitor) {
            while (!running.isEmpty()) {
                long nanosLeft = deadline - System.nanoTime();
                if (nanosLeft <= 0L) {
                    return running.isEmpty();
                }
                long millis = nanosLeft / 1_000_000L;
                int nanos = (int) (nanosLeft % 1_000_000L);
                drainMonitor.wait(millis, nanos);
            }
        }
        return true;
    }
}
