package io.github.jaeseongs95.opermand.app.admission;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import io.github.jaeseongs95.opermand.domain.error.CapacityErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionAttempt;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;

/**
 * Bounded sliding-window admission rate guard protecting operation intake from burst flooding (SSH_PORTAL-D-0081).
 * Uses an injected {@link Clock} and throws {@link RequestRefusedException} with {@link CapacityErrorCode#REQUEST_CAPACITY_EXCEEDED}
 * (and {@link ExecutionAttempt#NOT_ATTEMPTED}) when the submission rate exceeds the configured bound.
 */
@Component
public class IntakeRateLimiter {

    public static final int DEFAULT_MAX_PER_WINDOW = 1000;
    public static final Duration DEFAULT_WINDOW = Duration.ofSeconds(1);

    private final Clock clock;
    private final int maxSubmissionsPerWindow;
    private final Duration window;
    private final Deque<Instant> recentTimestamps = new ArrayDeque<>();

    @Autowired
    public IntakeRateLimiter(Clock clock) {
        this(clock, DEFAULT_MAX_PER_WINDOW, DEFAULT_WINDOW);
    }

    public IntakeRateLimiter(Clock clock, int maxSubmissionsPerWindow, Duration window) {
        this.clock = Objects.requireNonNull(clock, "clock");
        if (maxSubmissionsPerWindow < 0) {
            throw new IllegalArgumentException("maxSubmissionsPerWindow must be >= 0");
        }
        Objects.requireNonNull(window, "window");
        if (window.isNegative()) {
            throw new IllegalArgumentException("window must not be negative");
        }
        this.maxSubmissionsPerWindow = maxSubmissionsPerWindow;
        this.window = window;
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
        Instant now = clock.instant();
        Instant cutoff = now.minus(window);
        while (!recentTimestamps.isEmpty() && !recentTimestamps.peekFirst().isAfter(cutoff)) {
            recentTimestamps.removeFirst();
        }
        if (recentTimestamps.size() >= maxSubmissionsPerWindow) {
            throw new RequestRefusedException(CapacityErrorCode.REQUEST_CAPACITY_EXCEEDED, true, ExecutionAttempt.NOT_ATTEMPTED);
        }
        recentTimestamps.addLast(now);
    }
}
