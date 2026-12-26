package io.github.jaeseongs95.opermand.client.daemon;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

import tools.jackson.databind.JsonNode;

import io.github.jaeseongs95.opermand.client.HostKind;
import io.github.jaeseongs95.opermand.client.watch.CompletionWaker;
import io.github.jaeseongs95.opermand.client.watch.WakeOutcome;

/**
 * Pattern S1 privilege-separated Antigravity App Sidecar wake relay ({@code opermand-client relay --host antigravity}).
 *
 * <p>Holds zero Opermand device tokens, zero Cloudflare Access credentials, and opens zero outbound
 * network sockets. It polls the local OS resident daemon over authenticated IPC for leased
 * {@code host="antigravity"} notices, validates UUID grammar strictly, synthesizes the opaque wake
 * marker itself inside {@link CompletionWaker}, invokes documented {@code agentapi send-message}, and
 * reports the dispatch result back to the daemon.
 */
public final class AntigravitySidecarRelay {

    private static final Pattern UUID_PATTERN = Pattern.compile(
        "^[a-fA-F0-9]{8}-[a-fA-F0-9]{4}-[1-8][a-fA-F0-9]{3}-[89abAB][a-fA-F0-9]{3}-[a-fA-F0-9]{12}$"
    );
    private static final long DEFAULT_LEASE_MS = 8_000L;
    private static final long DEFAULT_WAIT_MS = 15_000L;
    private static final long DISCONNECTED_RETRY_MS = 500L;
    private static final long TRANSIENT_WAKE_RETRY_DELAY_MS = 1_500L;
    private static final int MAX_TRANSIENT_WAKE_ATTEMPTS = 4;

    private final DaemonIpcClient ipcClient;
    private final CompletionWaker waker;
    private final String explicitExecutable;
    private final long retryBackoffMs;
    private final long linkageErrorRetryMs;
    private final long transientWakeRetryMs;
    private final LongSupplier nanoClock;

    public AntigravitySidecarRelay(DaemonIpcClient ipcClient, CompletionWaker waker, String explicitExecutable) {
        this(ipcClient, waker, explicitExecutable, DISCONNECTED_RETRY_MS, 500L, TRANSIENT_WAKE_RETRY_DELAY_MS, System::nanoTime);
    }

    AntigravitySidecarRelay(
        DaemonIpcClient ipcClient,
        CompletionWaker waker,
        String explicitExecutable,
        long retryBackoffMs
    ) {
        this(ipcClient, waker, explicitExecutable, retryBackoffMs, 500L, TRANSIENT_WAKE_RETRY_DELAY_MS, System::nanoTime);
    }

    AntigravitySidecarRelay(
        DaemonIpcClient ipcClient,
        CompletionWaker waker,
        String explicitExecutable,
        long retryBackoffMs,
        long linkageErrorRetryMs,
        long transientWakeRetryMs,
        LongSupplier nanoClock
    ) {
        this.ipcClient = Objects.requireNonNull(ipcClient, "ipcClient");
        this.waker = Objects.requireNonNull(waker, "waker");
        this.explicitExecutable = explicitExecutable;
        this.retryBackoffMs = Math.clamp(retryBackoffMs, 10L, 10_000L);
        this.linkageErrorRetryMs = Math.max(0L, linkageErrorRetryMs);
        this.transientWakeRetryMs = Math.max(0L, transientWakeRetryMs);
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
        // Eagerly resolve wake result types at startup before claiming any wake lease
        Objects.requireNonNull(CompletionWaker.WakeResult.deferred("WARMUP"));
    }

    /** Executes one immediate non-blocking claim-and-dispatch cycle; returns true if a leased notice was processed. */
    public boolean pollOnce() {
        return pollOnce(0L).processed();
    }

    private record PollOutcome(boolean shouldBackoff, boolean processed) {
    }

    private PollOutcome pollOnce(long waitMs) {
        long clampedWait = Math.clamp(waitMs, 0L, 25_000L);
        long startNanos = nanoClock.getAsLong();
        Optional<JsonNode> replyOpt = ipcClient.send(
            DaemonIpcCommand.CLAIM_WAKE,
            Map.of("host", HostKind.ANTIGRAVITY.wireValue(), "leaseMs", DEFAULT_LEASE_MS, "waitMs", clampedWait)
        );
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(Math.max(0L, nanoClock.getAsLong() - startNanos));
        if (replyOpt.isEmpty()) {
            return new PollOutcome(true, false);
        }
        JsonNode reply = replyOpt.orElseThrow();
        if (!reply.path("ok").asBoolean(false)) {
            return new PollOutcome(true, false);
        }
        if (!reply.path("hasNotice").asBoolean(false)) {
            // If long-poll returned empty abnormally quickly (e.g. daemon shutting down), back off instead of spinning.
            boolean abnormalFastEmpty = clampedWait >= 100L && elapsedMs < 50L;
            return new PollOutcome(abnormalFastEmpty, false);
        }
        String sessionId = reply.path("sessionId").asString("");
        String receipt = reply.path("receipt").asString("");
        int wakeAttempts = reply.path("wakeAttempts").asInt(1);
        if (!UUID_PATTERN.matcher(sessionId).matches() || !UUID_PATTERN.matcher(receipt).matches()) {
            ipcClient.send(
                DaemonIpcCommand.REPORT_WAKE,
                Map.of("receipt", receipt, "wakeState", WakeState.FAILED.wireValue(), "reason", "INVALID_WAKE_UUID")
            );
            return new PollOutcome(false, true);
        }
        CompletionWaker.WakeResult result;
        try {
            result = waker.wake(HostKind.ANTIGRAVITY, sessionId, receipt, explicitExecutable);
        } catch (Throwable err) {
            try {
                ipcClient.send(
                    DaemonIpcCommand.RELEASE_WAKE,
                    Map.of("receipt", receipt, "retryAfterMs", linkageErrorRetryMs, "reason", err.getClass().getSimpleName())
                );
            } catch (Throwable releaseErr) {
                err.addSuppressed(releaseErr);
            }
            throw err;
        }
        if (result.state() == WakeOutcome.UNKNOWN && wakeAttempts < MAX_TRANSIENT_WAKE_ATTEMPTS) {
            Map<String, Object> releaseReq = new java.util.LinkedHashMap<>();
            releaseReq.put("receipt", receipt);
            releaseReq.put("retryAfterMs", transientWakeRetryMs);
            if (result.reasonCode() != null) {
                releaseReq.put("reason", result.reasonCode());
            }
            ipcClient.send(DaemonIpcCommand.RELEASE_WAKE, releaseReq);
            return new PollOutcome(false, true);
        }
        WakeState mapped = WakeState.fromDispatchOutcome(result.state());
        Map<String, Object> report = new java.util.LinkedHashMap<>();
        report.put("receipt", receipt);
        report.put("wakeState", mapped.wireValue());
        if (result.reasonCode() != null) {
            report.put("reason", result.reasonCode());
        }
        ipcClient.send(DaemonIpcCommand.REPORT_WAKE, report);
        return new PollOutcome(false, true);
    }

    /** Runs the long-polling relay loop until {@code stopLatch} is counted down or the thread is interrupted. */
    public void runUntilStopped(CountDownLatch stopLatch, long pollIntervalMs) {
        long waitMs = pollIntervalMs > 0L ? Math.clamp(pollIntervalMs, 100L, 25_000L) : DEFAULT_WAIT_MS;
        while (stopLatch.getCount() > 0L) {
            PollOutcome outcome = pollOnce(waitMs);
            if (outcome.shouldBackoff()) {
                try {
                    if (stopLatch.await(retryBackoffMs, TimeUnit.MILLISECONDS)) {
                        return;
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }
}
