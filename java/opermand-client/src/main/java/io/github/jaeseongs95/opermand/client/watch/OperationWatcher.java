package io.github.jaeseongs95.opermand.client.watch;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import io.github.jaeseongs95.opermand.client.TerminalOperationStates;
import io.github.jaeseongs95.opermand.client.inbox.CompletionInbox;
import io.github.jaeseongs95.opermand.client.inbox.CompletionNotice;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;

/**
 * Long-polls the Opermand server until an operation reaches a terminal state (after owner approval and execution,
 * or upon denial/cancellation/expiry/unknown) and records a durable {@link CompletionNotice} into {@link CompletionInbox}.
 */
public final class OperationWatcher {

    public static final long DEFAULT_POLL_WAIT_MS = 25_000L;
    private static final long MIN_POLL_INTERVAL_MS = 250L;
    private static final long INITIAL_BACKOFF_MS = 1_000L;
    private static final long MAX_BACKOFF_MS = 30_000L;

    @FunctionalInterface
    public interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    private final OperationObserver observer;
    private final TerminalOperationStates terminalStates;
    private final Clock clock;
    private final Sleeper sleeper;
    private final LongSupplier millisClock;

    public OperationWatcher(OperationObserver observer, Clock clock) {
        this(observer, clock, Thread::sleep, System::nanoTime);
    }

    public OperationWatcher(OperationObserver observer, Clock clock, Sleeper sleeper) {
        this.observer = Objects.requireNonNull(observer, "observer");
        this.terminalStates = new TerminalOperationStates();
        this.clock = Objects.requireNonNull(clock, "clock");
        this.sleeper = Objects.requireNonNull(sleeper, "sleeper");
        this.millisClock = clock::millis;
    }

    public OperationWatcher(OperationObserver observer, Clock clock, Sleeper sleeper, LongSupplier nanoClock) {
        this.observer = Objects.requireNonNull(observer, "observer");
        this.terminalStates = new TerminalOperationStates();
        this.clock = Objects.requireNonNull(clock, "clock");
        this.sleeper = Objects.requireNonNull(sleeper, "sleeper");
        Objects.requireNonNull(nanoClock, "nanoClock");
        this.millisClock = () -> TimeUnit.NANOSECONDS.toMillis(nanoClock.getAsLong());
    }

    public WatchOutcome watchUntilTerminal(WatchRequest request, CompletionInbox inbox) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(inbox, "inbox");

        long deadlineMs = saturatingAdd(millisClock.getAsLong(), Math.max(0L, request.maxWaitMs()));
        long backoffMs = INITIAL_BACKOFF_MS;
        String currentId = request.requestId();
        String lastState = null;
        boolean finalProbeDone = false;

        while (true) {
            long remainingMs = saturatingSub(deadlineMs, millisClock.getAsLong());
            if (remainingMs < 0L) {
                if (finalProbeDone) {
                    return new WatchOutcome(false, null, WatchStopReason.TIMEOUT.wire(), lastState);
                }
                // Always perform one immediate post-sleep / post-deadline probe (waitMs=0) so completions
                // that occurred during PC sleep are never silently dropped.
                finalProbeDone = true;
                remainingMs = 0L;
            }
            long pollWaitMs = Math.min(Math.min(request.pollWaitMs(), HttpOperationObserver.MAX_SERVER_WAIT_MS), remainingMs);
            long cycleStartedMs = millisClock.getAsLong();
            try {
                OperationObserver.ObservedOperation obs = currentId != null && !currentId.isBlank()
                    ? observer.observeById(request.origin(), request.authorizationHeader(), currentId, pollWaitMs)
                    : observer.observeByKey(request.origin(), request.authorizationHeader(), request.operationKey(), pollWaitMs);
                backoffMs = INITIAL_BACKOFF_MS;
                if (obs.id() != null && !obs.id().isBlank()) {
                    currentId = obs.id();
                }
                lastState = obs.state();
                OperationState observedState = terminalStates.parseWire(obs.state());
                if (terminalStates.isTerminal(observedState)) {
                    CompletionNotice notice = buildTerminalNotice(request, obs, observedState);
                    inbox.record(notice);
                    return new WatchOutcome(true, notice, WatchStopReason.TERMINAL.wire(), obs.state());
                }
                long afterMs = millisClock.getAsLong();
                if (afterMs >= deadlineMs) {
                    return new WatchOutcome(false, null, WatchStopReason.TIMEOUT.wire(), lastState);
                }
                long elapsedMs = Math.max(0L, saturatingSub(afterMs, cycleStartedMs));
                if (elapsedMs < MIN_POLL_INTERVAL_MS) {
                    long pauseMs = Math.min(MIN_POLL_INTERVAL_MS - elapsedMs, saturatingSub(deadlineMs, afterMs));
                    if (pauseMs > 0L) {
                        sleeper.sleep(pauseMs);
                    }
                }
            } catch (OperationObserver.OperationObserveException ex) {
                if (!ex.retryable()) {
                    return new WatchOutcome(false, null, ex.errorCode(), lastState);
                }
                long nowMs = millisClock.getAsLong();
                if (nowMs >= deadlineMs) {
                    return new WatchOutcome(false, null, WatchStopReason.TIMEOUT.wire(), lastState);
                }
                long sleepMs = Math.min(backoffMs, saturatingSub(deadlineMs, nowMs));
                backoffMs = Math.min(backoffMs * 2L, MAX_BACKOFF_MS);
                try {
                    if (sleepMs > 0L) {
                        sleeper.sleep(sleepMs);
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return new WatchOutcome(false, null, WatchStopReason.INTERRUPTED.wire(), lastState);
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return new WatchOutcome(false, null, WatchStopReason.INTERRUPTED.wire(), lastState);
            }
        }
    }

    private CompletionNotice buildTerminalNotice(
        WatchRequest request,
        OperationObserver.ObservedOperation obs,
        OperationState observedState
    ) {
        String outcome = observedState.name();
        int exitCode = obs.exitCode() != null
            ? obs.exitCode()
            : (observedState == OperationState.COMPLETED && !Boolean.TRUE.equals(obs.failed()) ? 0 : -1);
        String receipt = request.receipt() != null && !request.receipt().isBlank()
            ? request.receipt()
            : UUID.randomUUID().toString();
        String claim = request.claim() != null && !request.claim().isBlank()
            ? request.claim()
            : UUID.randomUUID().toString();
        String operationKey = obs.operationKey() != null && !obs.operationKey().isBlank()
            ? obs.operationKey()
            : request.operationKey();
        String target = obs.targetId() != null && !obs.targetId().isBlank()
            ? obs.targetId()
            : request.target();
        return new CompletionNotice(
            receipt,
            claim,
            request.host(),
            request.sessionId(),
            obs.id(),
            operationKey,
            target,
            outcome,
            exitCode,
            true,
            Instant.now(clock).toString(),
            null
        );
    }

    private static long saturatingAdd(long a, long b) {
        long sum = a + b;
        if (((a ^ sum) & (b ^ sum)) < 0L) {
            return a >= 0L ? Long.MAX_VALUE : Long.MIN_VALUE;
        }
        return sum;
    }

    private static long saturatingSub(long a, long b) {
        long diff = a - b;
        if (((a ^ b) & (a ^ diff)) < 0L) {
            return a >= 0L ? Long.MAX_VALUE : Long.MIN_VALUE;
        }
        return diff;
    }

    public record WatchRequest(
        URI origin,
        String authorizationHeader,
        String host,
        String sessionId,
        String requestId,
        String operationKey,
        String target,
        String receipt,
        String claim,
        long pollWaitMs,
        long maxWaitMs
    ) {
        public WatchRequest {
            Objects.requireNonNull(origin, "origin");
            Objects.requireNonNull(authorizationHeader, "authorizationHeader");
            Objects.requireNonNull(host, "host");
            Objects.requireNonNull(sessionId, "sessionId");
            if ((requestId == null || requestId.isBlank()) && (operationKey == null || operationKey.isBlank())) {
                throw new IllegalArgumentException("Either requestId or operationKey is required for server watch");
            }
            if (pollWaitMs <= 0L) {
                pollWaitMs = DEFAULT_POLL_WAIT_MS;
            }
            if (maxWaitMs < 0L) {
                maxWaitMs = 0L;
            }
        }
    }

    public record WatchOutcome(
        boolean reachedTerminal,
        CompletionNotice notice,
        String stopReason,
        String lastState
    ) {
    }
}
