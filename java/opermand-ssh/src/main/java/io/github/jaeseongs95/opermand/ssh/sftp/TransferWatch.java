package io.github.jaeseongs95.opermand.ssh.sftp;

import io.github.jaeseongs95.opermand.app.remote.CancelToken;
import io.github.jaeseongs95.opermand.app.remote.TransferFailureCause;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.sshd.client.channel.ClientChannel;
import org.springframework.scheduling.TaskScheduler;

/**
 * Watches one remote request (a file transfer, and the wait of a channel open in {@code ChannelOpening}) for the two things that stop it from outside: the time limit and
 * the owner's cancel. Both are events, not a poll: the deadline is a task of
 * the injected {@link TaskScheduler}, the cancel is a subscription to {@link CancelToken#whenRequested()}. When one fires, the watch records which, and runs the
 * interrupt (it closes the SFTP channel, so a call that blocks on the network fails at once). The first cause wins and stays.
 *
 * <p>The watch can be disarmed. The adapter does that when the replacement of a file begins: a few steps that must run to their end, so that an owner's cancel does not
 * leave a half-replaced file. A cancel is a request, and the result of the transfer says what became of it.
 *
 * <p>One watch serves one transfer and is closed with it. Because {@link CancelToken#whenRequested()} returns a {@code CompletionStage} without an unregister hook,
 * callers must supply a single-request {@link CancelToken} (never a long-lived shared token reused across unrelated transfers) so completed-stage callbacks cannot accumulate.
 * It is thread safe: the scheduler's thread and the cancelling thread call into it while the transfer thread reads it.
 */
public final class TransferWatch implements AutoCloseable {

    private final TaskScheduler scheduler;
    private final Clock clock;
    private final Instant deadlineAt;
    private final CancelToken cancel;
    private final Object stateLock = new Object();
    private final AtomicReference<TransferFailureCause> fired = new AtomicReference<>();
    private final ScheduledFuture<?> deadlineTask;
    private Runnable interrupt = () -> { };
    private boolean armed = true;

    public TransferWatch(TaskScheduler scheduler, Clock clock, Duration deadline, CancelToken cancel) {
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.clock = Objects.requireNonNull(clock, "clock");
        Objects.requireNonNull(deadline, "deadline");
        this.cancel = Objects.requireNonNull(cancel, "cancel");
        this.deadlineAt = clock.instant().plus(deadline);
        this.deadlineTask = scheduler.schedule(() -> fire(TransferFailureCause.DEADLINE), deadlineAt);
        cancel.whenRequested().thenRun(() -> fire(TransferFailureCause.CANCELLED));
    }

    /** Remaining time until the transfer deadline, clamped to zero once reached. */
    Duration remaining() {
        Duration left = Duration.between(clock.instant(), deadlineAt);
        return left.isNegative() ? Duration.ZERO : left;
    }

    /**
     * Schedules a local forced close of {@code channel} after {@code grace} if the server has not completed the graceful close by then (the same grace-then-force rule
     * {@code ChannelOpening} uses for abandoned channels). The scheduled task is canceled as soon as the channel closes.
     */
    void forceCloseAfterGrace(ClientChannel channel, Duration grace) {
        forceCloseAfterGrace(channel, grace, () -> channel.close(true));
    }

    /**
     * Schedules a local forced close action after {@code grace} if the server has not completed the graceful close by then.
     * The scheduled task is canceled as soon as {@code channel} closes.
     */
    void forceCloseAfterGrace(ClientChannel channel, Duration grace, Runnable forceClose) {
        Objects.requireNonNull(channel, "channel");
        Objects.requireNonNull(grace, "grace");
        Objects.requireNonNull(forceClose, "forceClose");
        if (channel.isClosed()) {
            return;
        }
        ScheduledFuture<?> force = scheduler.schedule(forceClose, clock.instant().plus(grace));
        channel.addCloseFutureListener(_ -> force.cancel(false));
        if (channel.isClosed()) {
            force.cancel(false);
        }
    }

    /** What to do when the transfer is stopped from outside; runs at once when it already was. */
    public void interruptWith(Runnable action) {
        Objects.requireNonNull(action, "action");
        synchronized (stateLock) {
            this.interrupt = action;
            if (armed && fired.get() != null) {
                action.run();
            }
        }
    }

    /** Sealed checkpoint state so transfer loops can pattern-match without Optional.isPresent/orElseThrow. */
    public sealed interface StopState permits StopState.Running, StopState.Stopped {
        record Running() implements StopState {
        }

        record Stopped(TransferFailureCause cause) implements StopState {
            public Stopped {
                Objects.requireNonNull(cause, "cause");
            }
        }
    }

    /** Why the transfer was stopped from outside, if it was. */
    public Optional<TransferFailureCause> fired() {
        return Optional.ofNullable(fired.get());
    }

    /** The checkpoint of a loop: the cause when the transfer was stopped, also when the cancel was requested a moment ago and the event has not run yet. */
    public Optional<TransferFailureCause> stopRequested() {
        boolean shouldFire;
        synchronized (stateLock) {
            shouldFire = armed && fired.get() == null;
        }
        if (shouldFire && cancel.requested()) {
            fire(TransferFailureCause.CANCELLED);
        }
        return fired();
    }

    /** Pattern-matchable loop checkpoint returning {@link StopState.Running} or {@link StopState.Stopped}. */
    public StopState stopState() {
        return stopRequested().<StopState>map(StopState.Stopped::new).orElseGet(StopState.Running::new);
    }

    /** From now on nothing stops the transfer from outside; waits for any in-flight interrupt callback to complete. */
    public void disarm() {
        synchronized (stateLock) {
            armed = false;
            deadlineTask.cancel(false);
        }
    }

    /** Atomically disarms and reports any preceding fire or cancellation observed prior to disarming. */
    public Optional<TransferFailureCause> disarmAndCheckFired() {
        synchronized (stateLock) {
            if (armed && fired.get() == null && cancel.requested()) {
                fired.compareAndSet(null, TransferFailureCause.CANCELLED);
            }
            armed = false;
            deadlineTask.cancel(false);
            return Optional.ofNullable(fired.get());
        }
    }

    @Override
    public void close() {
        disarm();
    }

    private void fire(TransferFailureCause cause) {
        synchronized (stateLock) {
            if (armed && fired.compareAndSet(null, cause)) {
                interrupt.run();
            }
        }
    }

    /**
     * Restores the current thread's interrupt status when {@code error} represents thread interruption surfaced as a
     * non-timeout {@link InterruptedIOException} or wrapping an {@link InterruptedException}.
     *
     * @return {@code true} if the interrupt flag was restored
     */
    public static boolean restoreIfInterrupted(Throwable error) {
        int depth = 0;
        for (Throwable cur = error; cur != null && depth < 32; cur = cur.getCause(), depth++) {
            if (cur instanceof InterruptedException
                || (cur instanceof InterruptedIOException && !(cur instanceof SocketTimeoutException))) {
                Thread.currentThread().interrupt();
                return true;
            }
        }
        return false;
    }
}
