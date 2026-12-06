package io.github.jaeseongs95.opermand.client.daemon;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import tools.jackson.databind.JsonNode;

import io.github.jaeseongs95.opermand.client.watch.CompletionWaker;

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
    private static final long DEFAULT_LEASE_MS = 30_000L;
    private static final long DEFAULT_POLL_INTERVAL_MS = 1_000L;

    private final DaemonIpcClient ipcClient;
    private final CompletionWaker waker;
    private final String explicitExecutable;

    public AntigravitySidecarRelay(DaemonIpcClient ipcClient, CompletionWaker waker, String explicitExecutable) {
        this.ipcClient = Objects.requireNonNull(ipcClient, "ipcClient");
        this.waker = Objects.requireNonNull(waker, "waker");
        this.explicitExecutable = explicitExecutable;
    }

    /** Executes one claim-and-dispatch cycle; returns true if a leased notice was processed. */
    public boolean pollOnce() {
        Optional<JsonNode> replyOpt = ipcClient.send("claim_wake", Map.of("host", "antigravity", "leaseMs", DEFAULT_LEASE_MS));
        if (replyOpt.isEmpty()) {
            return false;
        }
        JsonNode reply = replyOpt.orElseThrow();
        if (!reply.path("ok").asBoolean(false) || !reply.path("hasNotice").asBoolean(false)) {
            return false;
        }
        String sessionId = reply.path("sessionId").asString("");
        String receipt = reply.path("receipt").asString("");
        if (!UUID_PATTERN.matcher(sessionId).matches() || !UUID_PATTERN.matcher(receipt).matches()) {
            ipcClient.send("report_wake", Map.of("receipt", receipt, "wakeState", "FAILED", "reason", "INVALID_WAKE_UUID"));
            return true;
        }
        CompletionWaker.WakeResult result = waker.wake("antigravity", sessionId, receipt, explicitExecutable);
        String mapped = switch (result.state()) {
            case "requested" -> "REQUESTED";
            case "deferred" -> "DEFERRED";
            case "unavailable" -> "UNAVAILABLE";
            default -> "FAILED";
        };
        Map<String, Object> report = new java.util.LinkedHashMap<>();
        report.put("receipt", receipt);
        report.put("wakeState", mapped);
        if (result.reasonCode() != null) {
            report.put("reason", result.reasonCode());
        }
        ipcClient.send("report_wake", report);
        return true;
    }

    /** Runs the relay loop until {@code stopLatch} is counted down or the thread is interrupted. */
    public void runUntilStopped(CountDownLatch stopLatch, long pollIntervalMs) {
        long interval = Math.max(100L, pollIntervalMs <= 0L ? DEFAULT_POLL_INTERVAL_MS : pollIntervalMs);
        while (stopLatch.getCount() > 0L) {
            boolean processed = pollOnce();
            if (!processed) {
                try {
                    if (stopLatch.await(interval, TimeUnit.MILLISECONDS)) {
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
