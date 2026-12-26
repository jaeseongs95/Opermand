package io.github.jaeseongs95.opermand.client.watch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.client.inbox.CompletionInbox;
import io.github.jaeseongs95.opermand.client.inbox.CompletionNotice;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("INT")
class OperationWatcherTest {

    private static final JsonMapper JSON = new JsonMapper();
    private static final String OP_ID = "a".repeat(48);
    private static final String OP_KEY = "op-watch-test-0001";

    @VeridgerCase("SSH_PORTAL-TC-INT-0503")
    @Test
    @DisplayName("HttpOperationObserver parses Contract 3.0 observeById and observeByKey responses and classifies HTTP errors")
    void httpObserverParsesResponsesAndErrors() throws Exception {
        AtomicReference<String> lastPath = new AtomicReference<>();
        AtomicReference<String> lastAuth = new AtomicReference<>();
        AtomicInteger responseStatus = new AtomicInteger(200);
        AtomicReference<String> responseBody = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/", exchange -> {
            lastPath.set(exchange.getRequestURI().toString());
            lastAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] bytes = responseBody.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(responseStatus.get(), bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            URI origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            HttpOperationObserver observer = new HttpOperationObserver(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
                JSON
            );

            responseStatus.set(200);
            responseBody.set("""
                {"contractVersion":"3.0","ok":true,"data":{"id":"%s","operationKey":"%s","targetId":"default","state":"completed","failed":false,"failureCode":null,"execution":{"exitCode":0},"waitTimedOut":false},"error":null}
                """.formatted(OP_ID, OP_KEY));
            OperationObserver.ObservedOperation byId = observer.observeById(origin, "Bearer dev-token", OP_ID, 25_000L);
            assertThat(lastPath.get()).isEqualTo("/api/" + OP_ID + "?observe=1&waitMs=25000");
            assertThat(lastAuth.get()).isEqualTo("Bearer dev-token");
            assertThat(byId.state()).isEqualTo("completed");
            assertThat(byId.exitCode()).isZero();
            assertThat(byId.targetId()).isEqualTo("default");

            responseBody.set("""
                {"contractVersion":"3.0","ok":true,"data":{"id":"%s","operationKey":"%s","targetId":"prod","state":"failed","failed":true,"failureCode":"NON_ZERO_EXIT","execution":{"exitCode":17},"waitTimedOut":false},"error":null}
                """.formatted(OP_ID, OP_KEY));
            OperationObserver.ObservedOperation byKey = observer.observeByKey(origin, "Bearer dev-token", OP_KEY, 90_000L);
            assertThat(lastPath.get()).isEqualTo("/api/operations/by-key?operationKey=" + OP_KEY + "&waitMs=60000");
            assertThat(byKey.state()).isEqualTo("failed");
            assertThat(byKey.exitCode()).isEqualTo(17);
            assertThat(byKey.failureCode()).isEqualTo("NON_ZERO_EXIT");

            // 401 -> non-retryable
            responseStatus.set(401);
            responseBody.set("{\"error\":\"UNAUTHENTICATED\"}");
            assertThatThrownBy(() -> observer.observeById(origin, "Bearer bad", OP_ID, 0L))
                .isInstanceOf(OperationObserver.OperationObserveException.class)
                .satisfies(ex -> {
                    var obsEx = (OperationObserver.OperationObserveException) ex;
                    assertThat(obsEx.statusCode()).isEqualTo(401);
                    assertThat(obsEx.errorCode()).isEqualTo("UNAUTHENTICATED");
                    assertThat(obsEx.retryable()).isFalse();
                });

            // 503 -> retryable
            responseStatus.set(503);
            responseBody.set("{\"code\":\"SERVICE_UNAVAILABLE\"}");
            assertThatThrownBy(() -> observer.observeById(origin, "Bearer dev", OP_ID, 0L))
                .isInstanceOf(OperationObserver.OperationObserveException.class)
                .satisfies(ex -> {
                    var obsEx = (OperationObserver.OperationObserveException) ex;
                    assertThat(obsEx.statusCode()).isEqualTo(503);
                    assertThat(obsEx.retryable()).isTrue();
                });

            // ok:false envelope -> propagates error code and retryable
            responseStatus.set(200);
            responseBody.set("{\"contractVersion\":\"3.0\",\"ok\":false,\"data\":null,\"error\":{\"code\":\"OPERATION_NOT_FOUND\",\"retryable\":false,\"executionAttempted\":false}}");
            assertThatThrownBy(() -> observer.observeById(origin, "Bearer dev", OP_ID, 0L))
                .isInstanceOf(OperationObserver.OperationObserveException.class)
                .satisfies(ex -> {
                    var obsEx = (OperationObserver.OperationObserveException) ex;
                    assertThat(obsEx.errorCode()).isEqualTo("OPERATION_NOT_FOUND");
                    assertThat(obsEx.retryable()).isFalse();
                });

            // Invalid response body
            responseStatus.set(200);
            responseBody.set("not-json");
            assertThatThrownBy(() -> observer.observeById(origin, "Bearer dev", OP_ID, 0L))
                .isInstanceOf(OperationObserver.OperationObserveException.class)
                .satisfies(ex -> assertThat(((OperationObserver.OperationObserveException) ex).retryable()).isTrue());

            // Missing id/state
            responseBody.set("{\"contractVersion\":\"3.0\",\"ok\":true,\"data\":{},\"error\":null}");
            assertThatThrownBy(() -> observer.observeById(origin, "Bearer dev", OP_ID, 0L))
                .isInstanceOf(OperationObserver.OperationObserveException.class)
                .satisfies(ex -> assertThat(((OperationObserver.OperationObserveException) ex).errorCode()).isEqualTo("INVALID_RESPONSE"));

            // Validation errors: non-loopback http, bad id, bad key
            assertThatThrownBy(() -> observer.observeById(URI.create("http://remote.example.test"), "Bearer t", OP_ID, 0L))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> observer.observeById(URI.create("ftp://127.0.0.1"), "Bearer t", OP_ID, 0L))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> observer.observeById(origin, "Bearer t", "short-id", 0L))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> observer.observeByKey(origin, "Bearer t", "bad", 0L))
                .isInstanceOf(IllegalArgumentException.class);
        } finally {
            server.stop(0);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0504")
    @Test
    @DisplayName("OperationWatcher polls pending -> running -> completed, retries transient errors with backoff, and records CompletionNotice")
    void watcherTracksLifecycleAndRetries(@TempDir Path tempDir) {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-03T10:00:00Z"));
        List<Long> sleeps = new ArrayList<>();
        Deque<Object> script = new ArrayDeque<>();
        script.add(new OperationObserver.ObservedOperation(OP_ID, OP_KEY, "default", "pending", null, null, null, true));
        script.add(new OperationObserver.OperationObserveException(503, "HTTP_503", true, "temporary"));
        script.add(new OperationObserver.ObservedOperation(OP_ID, OP_KEY, "default", "running", null, null, null, false));
        script.add(new OperationObserver.ObservedOperation(OP_ID, OP_KEY, "default", "completed", false, null, 0, false));

        OperationObserver stub = new OperationObserver() {
            @Override
            public ObservedOperation observeById(URI origin, String auth, String id, long waitMs) {
                Object next = script.removeFirst();
                if (next instanceof RuntimeException re) {
                    throw re;
                }
                return (ObservedOperation) next;
            }

            @Override
            public ObservedOperation observeByKey(URI origin, String auth, String key, long waitMs) {
                return observeById(origin, auth, OP_ID, waitMs);
            }
        };

        CompletionInbox inbox = new CompletionInbox(tempDir.resolve("inbox.jsonl"), JSON, clock);
        OperationWatcher watcher = new OperationWatcher(stub, clock, ms -> {
            sleeps.add(ms);
            clock.advanceMillis(ms);
        }, () -> TimeUnit.MILLISECONDS.toNanos(clock.millis()));

        OperationWatcher.WatchOutcome outcome = watcher.watchUntilTerminal(
            new OperationWatcher.WatchRequest(
                URI.create("https://approve.example.test"),
                "Bearer tok",
                "claude-code",
                "sess-1",
                OP_ID,
                OP_KEY,
                "default",
                "rcpt-1",
                "claim-1",
                25_000L,
                60_000L
            ),
            inbox
        );

        assertThat(outcome.reachedTerminal()).isTrue();
        assertThat(outcome.stopReason()).isEqualTo("TERMINAL");
        assertThat(outcome.notice()).isNotNull();
        assertThat(outcome.notice().outcome()).isEqualTo("COMPLETED");
        assertThat(outcome.notice().exitCode()).isZero();
        assertThat(sleeps).containsExactly(250L, 1_000L, 250L);

        List<CompletionNotice> pending = inbox.listPending("claude-code", "sess-1");
        assertThat(pending).hasSize(1);
        assertThat(pending.getFirst().receipt()).isEqualTo("rcpt-1");
        assertThat(pending.getFirst().outcome()).isEqualTo("COMPLETED");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0505")
    @Test
    @DisplayName("OperationWatcher records failed/denied operations, stops on permanent errors, and stops cleanly on timeout")
    void watcherHandlesFailurePermanentErrorAndTimeout(@TempDir Path tempDir) {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-03T10:00:00Z"));
        CompletionInbox inbox = new CompletionInbox(tempDir.resolve("inbox.jsonl"), JSON, clock);

        // 1. Denied operation -> records DENIED with exitCode -1
        OperationObserver deniedObserver = new OperationObserver() {
            @Override
            public ObservedOperation observeById(URI origin, String auth, String id, long waitMs) {
                return new ObservedOperation(OP_ID, OP_KEY, "prod", "denied", true, "OWNER_DENIED", null, false);
            }

            @Override
            public ObservedOperation observeByKey(URI origin, String auth, String key, long waitMs) {
                return observeById(origin, auth, OP_ID, waitMs);
            }
        };
        OperationWatcher.WatchOutcome denied = new OperationWatcher(deniedObserver, clock, clock::advanceMillis, () -> TimeUnit.MILLISECONDS.toNanos(clock.millis()))
            .watchUntilTerminal(
                new OperationWatcher.WatchRequest(
                    URI.create("https://approve.example.test"), "Bearer tok", "codex", "s-deny",
                    null, OP_KEY, null, null, null, 0L, 5_000L
                ),
                inbox
            );
        assertThat(denied.reachedTerminal()).isTrue();
        assertThat(denied.notice().outcome()).isEqualTo("DENIED");
        assertThat(denied.notice().exitCode()).isEqualTo(-1);

        // 2. Permanent 401 -> stops immediately without recording
        OperationObserver unauthObserver = new OperationObserver() {
            @Override
            public ObservedOperation observeById(URI origin, String auth, String id, long waitMs) {
                throw new OperationObserveException(401, "UNAUTHENTICATED", false, "bad token");
            }

            @Override
            public ObservedOperation observeByKey(URI origin, String auth, String key, long waitMs) {
                throw new OperationObserveException(401, "UNAUTHENTICATED", false, "bad token");
            }
        };
        OperationWatcher.WatchOutcome unauth = new OperationWatcher(unauthObserver, clock, clock::advanceMillis, () -> TimeUnit.MILLISECONDS.toNanos(clock.millis()))
            .watchUntilTerminal(
                new OperationWatcher.WatchRequest(
                    URI.create("https://approve.example.test"), "Bearer tok", "codex", "s-unauth",
                    OP_ID, null, null, null, null, 5_000L, 10_000L
                ),
                inbox
            );
        assertThat(unauth.reachedTerminal()).isFalse();
        assertThat(unauth.stopReason()).isEqualTo("UNAUTHENTICATED");
        assertThat(inbox.listPending("codex", "s-unauth")).isEmpty();

        // 3. Timeout while still pending -> returns TIMEOUT cleanly
        OperationObserver alwaysPending = new OperationObserver() {
            @Override
            public ObservedOperation observeById(URI origin, String auth, String id, long waitMs) {
                clock.advanceMillis(300L);
                return new ObservedOperation(OP_ID, OP_KEY, "default", "pending", null, null, null, true);
            }

            @Override
            public ObservedOperation observeByKey(URI origin, String auth, String key, long waitMs) {
                return observeById(origin, auth, OP_ID, waitMs);
            }
        };
        OperationWatcher.WatchOutcome timedOut = new OperationWatcher(alwaysPending, clock, clock::advanceMillis, () -> TimeUnit.MILLISECONDS.toNanos(clock.millis()))
            .watchUntilTerminal(
                new OperationWatcher.WatchRequest(
                    URI.create("https://approve.example.test"), "Bearer tok", "antigravity", "s-timeout",
                    OP_ID, null, null, null, null, 200L, 500L
                ),
                inbox
            );
        assertThat(timedOut.reachedTerminal()).isFalse();
        assertThat(timedOut.stopReason()).isEqualTo("TIMEOUT");
        assertThat(timedOut.lastState()).isEqualTo("pending");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0506")
    @Test
    @DisplayName("OperationWatcher validates WatchRequest bounds, runs post-deadline final probe, preserves interrupt flag, and computes notice fallbacks")
    void watcherHandlesPostDeadlineProbeInterruptsAndFallbacks(@TempDir Path tempDir) {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-03T10:00:00Z"));
        CompletionInbox inbox = new CompletionInbox(tempDir.resolve("edge-inbox.jsonl"), JSON, clock);
        URI origin = URI.create("https://approve.example.test");

        // 1. WatchRequest rejects missing id & key, and clamps negative maxWaitMs to 0
        assertThatThrownBy(() -> new OperationWatcher.WatchRequest(
            origin, "Bearer tok", "codex", "s1", "  ", null, null, null, null, 0L, 1_000L
        )).isInstanceOf(IllegalArgumentException.class);
        OperationWatcher.WatchRequest clamped = new OperationWatcher.WatchRequest(
            origin, "Bearer tok", "codex", "s1", OP_ID, null, "fallback-tgt", "rcpt-x", "claim-x", 0L, -50L
        );
        assertThat(clamped.pollWaitMs()).isEqualTo(OperationWatcher.DEFAULT_POLL_WAIT_MS);
        assertThat(clamped.maxWaitMs()).isZero();

        // 2. Default 2-arg constructor + post-deadline single probe when clock jumped past deadline before probe
        OperationObserver completedWithNullFields = new OperationObserver() {
            @Override
            public ObservedOperation observeById(URI o, String a, String id, long waitMs) {
                return new ObservedOperation(id, "", "", "completed", true, null, null, false);
            }
            @Override
            public ObservedOperation observeByKey(URI o, String a, String k, long waitMs) {
                return new ObservedOperation("", null, null, "completed", false, null, null, false);
            }
        };
        OperationWatcher.WatchOutcome failedCompleted = new OperationWatcher(completedWithNullFields, clock)
            .watchUntilTerminal(
                new OperationWatcher.WatchRequest(
                    origin, "Bearer tok", "codex", "s-fb", OP_ID, OP_KEY, "fallback-tgt", " ", " ", 100L, 0L
                ),
                inbox
            );
        assertThat(failedCompleted.reachedTerminal()).isTrue();
        assertThat(failedCompleted.notice().exitCode()).isEqualTo(-1);
        assertThat(failedCompleted.notice().operationKey()).isEqualTo(OP_KEY);
        assertThat(failedCompleted.notice().target()).isEqualTo("fallback-tgt");

        // 3a. Clock advancing past deadline inside a "running" probe returns TIMEOUT immediately (1 probe)
        AtomicInteger probeCalls = new AtomicInteger();
        OperationObserver postDeadlineStillPending = createPostDeadlineStillPendingObserver(clock, probeCalls);
        OperationWatcher.WatchOutcome afterJump = new OperationWatcher(postDeadlineStillPending, clock, clock::advanceMillis, () -> TimeUnit.MILLISECONDS.toNanos(clock.millis()))
            .watchUntilTerminal(
                new OperationWatcher.WatchRequest(origin, "Bearer tok", "codex", "s-jump", OP_ID, null, null, null, null, 200L, 500L),
                inbox
            );
        assertThat(afterJump.reachedTerminal()).isFalse();
        assertThat(afterJump.stopReason()).isEqualTo("TIMEOUT");
        assertThat(probeCalls.get()).isEqualTo(1);

        // 3b. Clock jumping past deadline during sleep (simulating PC sleep) performs one final post-deadline probe (2 probes)
        AtomicInteger sleepProbeCalls = new AtomicInteger();
        OperationObserver stillRunningObserver = new OperationObserver() {
            @Override
            public ObservedOperation observeById(URI o, String a, String id, long waitMs) {
                sleepProbeCalls.incrementAndGet();
                return new ObservedOperation(id, null, null, "running", null, null, null, true);
            }
            @Override public ObservedOperation observeByKey(URI o, String a, String k, long w) { return observeById(o, a, OP_ID, w); }
        };
        OperationWatcher.WatchOutcome afterSleepJump = new OperationWatcher(
            stillRunningObserver,
            clock,
            _ -> clock.advanceMillis(2_000L),
            () -> TimeUnit.MILLISECONDS.toNanos(clock.millis())
        ).watchUntilTerminal(
            new OperationWatcher.WatchRequest(origin, "Bearer tok", "codex", "s-sleep-jump", OP_ID, null, null, null, null, 200L, 500L),
            inbox
        );
        assertThat(afterSleepJump.reachedTerminal()).isFalse();
        assertThat(afterSleepJump.stopReason()).isEqualTo("TIMEOUT");
        assertThat(sleepProbeCalls.get()).isEqualTo(2);

        // 4. Retryable error at/past deadline returns TIMEOUT without sleeping
        OperationObserver retryAtDeadline = new OperationObserver() {
            @Override
            public ObservedOperation observeById(URI o, String a, String id, long waitMs) {
                clock.advanceMillis(500L);
                throw new OperationObserveException(503, "HTTP_503", true, "busy");
            }
            @Override public ObservedOperation observeByKey(URI o, String a, String k, long w) { return observeById(o, a, OP_ID, w); }
        };
        OperationWatcher.WatchOutcome retryTimeout = new OperationWatcher(retryAtDeadline, clock, _ -> {
            throw new AssertionError("Should not sleep once deadline reached");
        }, () -> TimeUnit.MILLISECONDS.toNanos(clock.millis())).watchUntilTerminal(
            new OperationWatcher.WatchRequest(origin, "Bearer tok", "codex", "s-rto", OP_ID, null, null, null, null, 200L, 200L),
            inbox
        );
        assertThat(retryTimeout.stopReason()).isEqualTo("TIMEOUT");

        // 5. InterruptedException during retry backoff sleep and during poll interval sleep both restore interrupt flag & return INTERRUPTED
        OperationWatcher.Sleeper interruptingSleeper = _ -> { throw new InterruptedException("stop"); };
        OperationObserver transientErr = new OperationObserver() {
            @Override public ObservedOperation observeById(URI o, String a, String id, long w) {
                throw new OperationObserveException(503, "HTTP_503", true, "busy");
            }
            @Override public ObservedOperation observeByKey(URI o, String a, String k, long w) { return observeById(o, a, OP_ID, w); }
        };
        OperationWatcher.WatchOutcome intOnBackoff = new OperationWatcher(transientErr, clock, interruptingSleeper, () -> TimeUnit.MILLISECONDS.toNanos(clock.millis()))
            .watchUntilTerminal(
                new OperationWatcher.WatchRequest(origin, "Bearer tok", "codex", "s-ib", OP_ID, null, null, null, null, 200L, 5_000L),
                inbox
            );
        assertThat(intOnBackoff.stopReason()).isEqualTo("INTERRUPTED");
        assertThat(Thread.interrupted()).isTrue();

        OperationObserver fastPending = new OperationObserver() {
            @Override public ObservedOperation observeById(URI o, String a, String id, long w) {
                return new ObservedOperation(id, OP_KEY, "default", "pending", null, null, null, false);
            }
            @Override public ObservedOperation observeByKey(URI o, String a, String k, long w) { return observeById(o, a, OP_ID, w); }
        };
        OperationWatcher.WatchOutcome intOnPause = new OperationWatcher(fastPending, clock, interruptingSleeper, () -> TimeUnit.MILLISECONDS.toNanos(clock.millis()))
            .watchUntilTerminal(
                new OperationWatcher.WatchRequest(origin, "Bearer tok", "codex", "s-ip", OP_ID, null, null, null, null, 200L, 5_000L),
                inbox
            );
        assertThat(intOnPause.stopReason()).isEqualTo("INTERRUPTED");
        assertThat(Thread.interrupted()).isTrue();

        // 6. Clock jumps backwards past deadline via retry loop -> post-deadline final probe triggers and then exits TIMEOUT
        AtomicInteger preDeadlineProbes = new AtomicInteger();
        OperationObserver twoProbes = new OperationObserver() {
            @Override public ObservedOperation observeById(URI o, String a, String id, long w) {
                preDeadlineProbes.incrementAndGet();
                return new ObservedOperation(id, OP_KEY, "default", "pending", null, null, null, true);
            }
            @Override public ObservedOperation observeByKey(URI o, String a, String k, long w) { return observeById(o, a, OP_ID, w); }
        };
        OperationWatcher.WatchOutcome postProbeDone = new OperationWatcher(twoProbes, clock, _ -> clock.advanceMillis(10_000L), () -> TimeUnit.MILLISECONDS.toNanos(clock.millis()))
            .watchUntilTerminal(
                new OperationWatcher.WatchRequest(origin, "Bearer tok", "codex", "s-pp", OP_ID, null, null, null, null, 100L, 1_000L),
                inbox
            );
        assertThat(postProbeDone.stopReason()).isEqualTo("TIMEOUT");
        assertThat(preDeadlineProbes.get()).isEqualTo(2);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0507")
    @Test
    @DisplayName("OperationWatcher clamps maxWaitMs addition and subtraction without overflowing into immediate TIMEOUT")
    void watcherClampsMaxWaitOverflowSafely(@TempDir Path tempDir) {
        for (Instant start : List.of(Instant.parse("2026-12-03T10:00:00Z"), Instant.ofEpochMilli(-1_000L))) {
            MutableClock clock = new MutableClock(start);
            CompletionInbox inbox = new CompletionInbox(tempDir.resolve("ovf-" + Math.abs(start.toEpochMilli()) + ".jsonl"), JSON, clock);
            AtomicInteger calls = new AtomicInteger();
            OperationWatcher watcher = createTwoStepWatcher(clock, calls);
            long[] maxWaits = start.toEpochMilli() >= 0L
                ? new long[]{Long.MAX_VALUE, Long.MAX_VALUE - start.toEpochMilli(), Long.MAX_VALUE - start.toEpochMilli() + 1L}
                : new long[]{Long.MAX_VALUE};
            for (int i = 0; i < maxWaits.length; i++) {
                calls.set(0);
                OperationWatcher.WatchOutcome outcome = watcher.watchUntilTerminal(
                    new OperationWatcher.WatchRequest(
                        URI.create("https://approve.example.test"), "Bearer tok", "codex", "s-ovf-" + i,
                        OP_ID, null, null, null, null, 1_000L, maxWaits[i]
                    ),
                    inbox
                );
                assertThat(outcome.reachedTerminal()).as("start=%s maxWait=%d", start, maxWaits[i]).isTrue();
                assertThat(outcome.stopReason()).isEqualTo("TERMINAL");
                assertThat(calls.get()).isEqualTo(2);
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0508")
    @Test
    @DisplayName("OperationWatcher monotonic nanoClock deadline resists backward wall-clock jumps")
    void watcherMonotonicNanoClockResistsWallClockJumpBackwards(@TempDir Path tempDir) {
        MutableClock wallClock = new MutableClock(Instant.parse("2026-12-03T10:00:00Z"));
        java.util.concurrent.atomic.AtomicLong monoNanos = new java.util.concurrent.atomic.AtomicLong(1_000_000_000L);
        CompletionInbox inbox = new CompletionInbox(tempDir.resolve("mono-watch.jsonl"), JSON, wallClock);
        AtomicInteger calls = new AtomicInteger();
        OperationWatcher watcher = createJumpBackWatcher(wallClock, monoNanos, calls);
        OperationWatcher.WatchOutcome outcome = watcher.watchUntilTerminal(
            new OperationWatcher.WatchRequest(
                URI.create("https://approve.example.test"), "Bearer tok", "codex", "s-mono",
                OP_ID, null, null, null, null, 200L, 500L
            ),
            inbox
        );
        assertThat(outcome.reachedTerminal()).isFalse();
        assertThat(outcome.stopReason()).isEqualTo("TIMEOUT");
        assertThat(calls.get()).isEqualTo(2);

        // 3-arg constructor must also use monotonic System.nanoTime() rather than wallClock::millis
        // (both backward and forward wall-clock jumps must not affect the monotonic deadline).
        MutableClock threeArgWallClock = new MutableClock(Instant.parse("2026-12-03T10:00:00Z"));
        AtomicInteger threeArgCalls = new AtomicInteger();
        OperationObserver threeArgObserver = new OperationObserver() {
            @Override
            public ObservedOperation observeById(URI o, String a, String id, long w) {
                threeArgWallClock.advanceMillis(3_600_000L);
                if (threeArgCalls.incrementAndGet() >= 2) {
                    return new ObservedOperation(id, OP_KEY, "default", "completed", false, null, 0, false);
                }
                return new ObservedOperation(id, OP_KEY, "default", "pending", null, null, null, false);
            }

            @Override
            public ObservedOperation observeByKey(URI o, String a, String k, long w) {
                return observeById(o, a, OP_ID, w);
            }
        };
        OperationWatcher.WatchOutcome threeArgOutcome = new OperationWatcher(threeArgObserver, threeArgWallClock, _ -> {})
            .watchUntilTerminal(
                new OperationWatcher.WatchRequest(
                    URI.create("https://approve.example.test"), "Bearer tok", "codex", "s-mono-3arg",
                    OP_ID, null, null, null, null, 200L, 1_000L
                ),
                inbox
            );
        assertThat(threeArgOutcome.reachedTerminal()).isTrue();
        assertThat(threeArgOutcome.stopReason()).isEqualTo("TERMINAL");
        assertThat(threeArgCalls.get()).isEqualTo(2);
    }

    private static OperationObserver createPostDeadlineStillPendingObserver(MutableClock clock, AtomicInteger probeCalls) {
        return new OperationObserver() {
            @Override
            public ObservedOperation observeById(URI o, String a, String id, long waitMs) {
                int c = probeCalls.incrementAndGet();
                if (c == 1) {
                    clock.advanceMillis(2_000L);
                    return new ObservedOperation("", null, null, "running", null, null, null, true);
                }
                return new ObservedOperation(id, null, null, "running", null, null, null, true);
            }

            @Override
            public ObservedOperation observeByKey(URI o, String a, String k, long w) {
                return observeById(o, a, OP_ID, w);
            }
        };
    }

    private static OperationWatcher createTwoStepWatcher(MutableClock clock, AtomicInteger calls) {
        OperationObserver twoStep = new OperationObserver() {
            @Override
            public ObservedOperation observeById(URI o, String a, String id, long waitMs) {
                int n = calls.incrementAndGet();
                if (n == 1) {
                    return new ObservedOperation(id, OP_KEY, "default", "running", null, null, null, true);
                }
                return new ObservedOperation(id, OP_KEY, "default", "completed", false, null, 0, false);
            }

            @Override
            public ObservedOperation observeByKey(URI o, String a, String k, long w) {
                return observeById(o, a, OP_ID, w);
            }
        };
        return new OperationWatcher(twoStep, clock, clock::advanceMillis, () -> TimeUnit.MILLISECONDS.toNanos(clock.millis()));
    }

    private static OperationWatcher createJumpBackWatcher(
        MutableClock wallClock,
        java.util.concurrent.atomic.AtomicLong monoNanos,
        AtomicInteger calls
    ) {
        OperationObserver jumpBackObserver = new OperationObserver() {
            @Override
            public ObservedOperation observeById(URI o, String a, String id, long w) {
                calls.incrementAndGet();
                wallClock.advanceMillis(-3_600_000L);
                monoNanos.addAndGet(300_000_000L);
                return new ObservedOperation(id, OP_KEY, "default", "pending", null, null, null, true);
            }

            @Override
            public ObservedOperation observeByKey(URI o, String a, String k, long w) {
                return observeById(o, a, OP_ID, w);
            }
        };
        return new OperationWatcher(
            jumpBackObserver,
            wallClock,
            ms -> monoNanos.addAndGet(java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(ms)),
            monoNanos::get
        );
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        MutableClock(Instant initial) {
            this.current = initial;
        }

        void advanceMillis(long millis) {
            current = current.plusMillis(millis);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}
