package io.github.jaeseongs95.opermand.app.admission;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.function.LongSupplier;


import io.github.jaeseongs95.opermand.domain.error.CapacityErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionAttempt;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;

/**
 * Bounded sliding-window admission rate guard protecting operation intake from burst flooding.
 * Uses an injected {@link Clock} and throws {@link RequestRefusedException} with {@link CapacityErrorCode#REQUEST_CAPACITY_EXCEEDED}
 * (and {@link ExecutionAttempt#NOT_ATTEMPTED}) when the submission rate exceeds the configured bound.
 */
public class IntakeRateLimiter {

    public static final int DEFAULT_MAX_PER_WINDOW = 1000;
    public static final Duration DEFAULT_WINDOW = Duration.ofSeconds(1);

    private final LongSupplier nanoClock;
    private final int maxSubmissionsPerWindow;
    private final Duration window;
    private final long windowNanos;
    private final boolean overflowWindow;
    private final Deque<Long> recentNanos = new ArrayDeque<>();

    public IntakeRateLimiter(Clock clock) {
        this(clock, DEFAULT_MAX_PER_WINDOW, DEFAULT_WINDOW);
    }

    public IntakeRateLimiter(Clock clock, int maxSubmissionsPerWindow, Duration window) {
        this(clock, System::nanoTime, maxSubmissionsPerWindow, window);
    }

    public IntakeRateLimiter(Clock clock, LongSupplier nanoClock, int maxSubmissionsPerWindow, Duration window) {
        Objects.requireNonNull(clock, "clock");
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
        if (maxSubmissionsPerWindow < 0) {
            throw new IllegalArgumentException("maxSubmissionsPerWindow must be >= 0");
        }
        Objects.requireNonNull(window, "window");
        if (window.isNegative()) {
            throw new IllegalArgumentException("window must not be negative");
        }
        this.maxSubmissionsPerWindow = maxSubmissionsPerWindow;
        this.window = window;
        long nanos;
        boolean overflow = false;
        try {
            nanos = window.toNanos();
        } catch (ArithmeticException e) {
            nanos = Long.MAX_VALUE;
            overflow = true;
        }
        this.windowNanos = nanos;
        this.overflowWindow = overflow;
    }

    /** Returns an unbounded limiter used when constructing {@code OperationIntake} without explicit rate limits. */
    public static IntakeRateLimiter unlimited(Clock clock) {
        return new IntakeRateLimiter(clock, 0, Duration.ZERO);
    }

    /** Records an admission attempt or fails fast with {@link CapacityErrorCode#REQUEST_CAPACITY_EXCEEDED} when saturated. */
    public synchronized void acquire() {
        if (maxSubmissionsPerWindow == 0 || window.isZero()) {
            return;
        }
        long now = nanoClock.getAsLong();
        if (!overflowWindow) {
            while (!recentNanos.isEmpty() && now - recentNanos.peekFirst() >= windowNanos) {
                recentNanos.removeFirst();
            }
        }
        if (recentNanos.size() >= maxSubmissionsPerWindow) {
            throw new RequestRefusedException(CapacityErrorCode.REQUEST_CAPACITY_EXCEEDED, true, ExecutionAttempt.NOT_ATTEMPTED);
        }
        recentNanos.addLast(now);
    }
}
