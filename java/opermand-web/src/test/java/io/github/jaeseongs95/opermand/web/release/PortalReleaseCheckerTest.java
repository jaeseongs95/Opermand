package io.github.jaeseongs95.opermand.web.release;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.web.client.RestClient;

import io.github.jaeseongs95.opermand.web.admin.ReleaseCheckPort;
import io.github.jaeseongs95.opermand.web.admin.ReleaseCheckStatus;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Tests {@link PortalReleaseChecker} over embedded {@link HttpServer} with injected {@link Clock}
 * for semver comparison, TTL caching, {@code refresh=1} bypass, and honest {@code unavailable} failure reporting.
 */
@VeridgerKind("INT")
@org.junit.jupiter.api.parallel.ResourceLock("logback")
class PortalReleaseCheckerTest {

    @VeridgerCase("SSH_PORTAL-TC-INT-0426")
    @Test
    @DisplayName("checks GitHub Releases API, caches within TTL, bypasses cache on refresh=1, and reports unavailable honestly")
    void checksReleasesWithCachingRefreshAndFailureHandling()
        throws java.io.IOException, InterruptedException, java.util.concurrent.ExecutionException, java.util.concurrent.TimeoutException {
        MutableClock clock = new MutableClock(Instant.parse("2026-11-30T10:00:00Z"));
        AtomicInteger requests = new AtomicInteger();
        AtomicInteger status = new AtomicInteger(200);
        AtomicReference<String> body = new AtomicReference<>(
            "{\"tag_name\":\"v3.1.0\",\"html_url\":\"https://github.com/jaeseongs95/Opermand/releases/tag/v3.1.0\",\"published_at\":\"2026-11-30T09:00:00Z\",\"draft\":false,\"prerelease\":false,\"assets\":[]}"
        );

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/releases/latest", exchange -> {
                requests.incrementAndGet();
                int code = status.get();
                if (code != 200) {
                    exchange.sendResponseHeaders(code, -1);
                    exchange.close();
                    return;
                }
                byte[] bytes = body.get().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
                exchange.close();
            });
            server.start();

            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/releases/latest";
            PortalReleaseChecker checker = new PortalReleaseChecker(
                RestClient.create(),
                clock,
                url,
                "3.0.0",
                Duration.ofMinutes(15)
            );

            // First call fetches live
            ReleaseCheckPort.ReleaseStatusView first = checker.check(false);
            assertThat(first.status()).isEqualTo(ReleaseCheckStatus.UPDATE_AVAILABLE);
            assertThat(first.updateAvailable()).isTrue();
            assertThat(first.currentVersion()).isEqualTo("3.0.0");
            assertThat(first.latestVersion()).isEqualTo("3.1.0");
            assertThat(first.releaseUrl()).isEqualTo("https://github.com/jaeseongs95/Opermand/releases/tag/v3.1.0");
            assertThat(first.publishedAt()).isEqualTo("2026-11-30T09:00:00Z");
            assertThat(requests.get()).isEqualTo(1);

            // Second call within TTL hits cache
            clock.advance(Duration.ofMinutes(5));
            ReleaseCheckPort.ReleaseStatusView cached = checker.check(false);
            assertThat(cached).isEqualTo(first);
            assertThat(requests.get()).isEqualTo(1);

            // refresh=true bypasses cache
            body.set("{\"tag_name\":\"v3.0.0\",\"html_url\":\"http://insecure.example/releases\",\"draft\":false,\"prerelease\":false}");
            ReleaseCheckPort.ReleaseStatusView refreshed = checker.check(true);
            assertThat(refreshed.status()).isEqualTo(ReleaseCheckStatus.UP_TO_DATE);
            assertThat(refreshed.updateAvailable()).isFalse();
            assertThat(refreshed.latestVersion()).isEqualTo("3.0.0");
            assertThat(refreshed.releaseUrl()).isEqualTo(ReleaseCheckPort.DEFAULT_RELEASE_URL);
            assertThat(requests.get()).isEqualTo(2);

            // Advance past TTL and verify upstream 503 returns honest unavailable
            clock.advance(Duration.ofMinutes(20));
            status.set(503);
            ReleaseCheckPort.ReleaseStatusView failed = checker.check(false);
            assertThat(failed.status()).isEqualTo(ReleaseCheckStatus.UNAVAILABLE);
            assertThat(failed.updateAvailable()).isFalse();
            assertThat(failed.latestVersion()).isNull();
            assertThat(requests.get()).isEqualTo(3);

            // Draft/prerelease/malformed payloads return unavailable
            status.set(200);
            body.set("{\"tag_name\":\"v4.0.0\",\"draft\":true,\"prerelease\":false}");
            assertThat(checker.check(true).status()).isEqualTo(ReleaseCheckStatus.UNAVAILABLE);

            body.set("{\"tag_name\":\"v4.0.0-rc1\",\"draft\":false,\"prerelease\":false}");
            assertThat(checker.check(true).status()).isEqualTo(ReleaseCheckStatus.UNAVAILABLE);

            body.set("{broken-json");
            assertThat(checker.check(true).status()).isEqualTo(ReleaseCheckStatus.UNAVAILABLE);

            body.set("[]");
            assertThat(checker.check(true).status()).isEqualTo(ReleaseCheckStatus.UNAVAILABLE);

            // Empty body, prerelease=true, non-string fields, blank tag_name, uppercase V and prefixless tag, oversized body, invalid currentVersion
            body.set("");
            assertThat(checker.check(true).status()).isEqualTo(ReleaseCheckStatus.UNAVAILABLE);

            body.set("{\"tag_name\":\"v4.0.0\",\"draft\":false,\"prerelease\":true}");
            assertThat(checker.check(true).status()).isEqualTo(ReleaseCheckStatus.UNAVAILABLE);

            body.set("{\"tag_name\":\"v3.0.0\",\"tag_name\":\"v9.9.9\",\"draft\":false,\"prerelease\":false}");
            assertThat(checker.check(true).status()).isEqualTo(ReleaseCheckStatus.UNAVAILABLE);

            body.set("{\"tag_name\":\"v9.9.9\",\"draft\":false,\"prerelease\":false} {}");
            assertThat(checker.check(true).status()).isEqualTo(ReleaseCheckStatus.UNAVAILABLE);

            body.set("{\"tag_name\":123,\"html_url\":456,\"published_at\":789}");
            assertThat(checker.check(true).status()).isEqualTo(ReleaseCheckStatus.UNAVAILABLE);

            body.set("{\"tag_name\":\"   \",\"html_url\":null,\"published_at\":null}");
            assertThat(checker.check(true).status()).isEqualTo(ReleaseCheckStatus.UNAVAILABLE);

            body.set("{\"tag_name\":\"V3.2.0\",\"html_url\":null,\"published_at\":null,\"draft\":false,\"prerelease\":false}");
            ReleaseCheckPort.ReleaseStatusView upperV = checker.check(true);
            assertThat(upperV.status()).isEqualTo(ReleaseCheckStatus.UPDATE_AVAILABLE);
            assertThat(upperV.latestVersion()).isEqualTo("3.2.0");
            assertThat(upperV.releaseUrl()).isEqualTo(ReleaseCheckPort.DEFAULT_RELEASE_URL);

            body.set("{\"tag_name\":\"3.0.1\",\"draft\":false,\"prerelease\":false}");
            ReleaseCheckPort.ReleaseStatusView noPrefix = checker.check(true);
            assertThat(noPrefix.status()).isEqualTo(ReleaseCheckStatus.UPDATE_AVAILABLE);
            assertThat(noPrefix.latestVersion()).isEqualTo("3.0.1");

            // Non-repository HTTPS `html_url` values and traversal paths fall back to DEFAULT_RELEASE_URL
            for (String untrustedUrl : java.util.List.of(
                "https://evil.example/releases/tag/v3.2.0",
                "https://github.com/attacker/Opermand/releases/tag/v3.2.0",
                "https://github.com/jaeseongs95/Opermand/releases/../../attacker/repo",
                "https://github.com/jaeseongs95/Opermand/releases/%2e%2e/%2e%2e/attacker/evil",
                "https://github.com/jaeseongs95/Opermand/releases/%2E%2E/%2E%2E/attacker/evil",
                "https://github.com/jaeseongs95/Opermand/releases/tag/v3.2.0%2f..%2f..%2fattacker",
                "https://github.com/jaeseongs95/Opermand/releases/tag/v3.2.0%5c..",
                "https://github.com/jaeseongs95/Opermand/releases/tag/..",
                "https://github.com/jaeseongs95/Opermand/releases/tag/.",
                "https://github.com/jaeseongs95/Opermand/releases/tag/v3.2.0?redirect=https://evil.example",
                "https://github.com/jaeseongs95/Opermand/releases/tag/v3.2.0#frag",
                "https://github.com/jaeseongs95/Opermand/releases/other/path",
                "https://user@github.com/jaeseongs95/Opermand/releases/tag/v3.2.0",
                "https://github.com:8443/jaeseongs95/Opermand/releases/tag/v3.2.0"
            )) {
                body.set("{\"tag_name\":\"v3.2.0\",\"html_url\":\"" + untrustedUrl + "\",\"draft\":false,\"prerelease\":false}");
                assertThat(checker.check(true).releaseUrl())
                    .as("untrusted release url %s", untrustedUrl)
                    .isEqualTo(ReleaseCheckPort.DEFAULT_RELEASE_URL);
            }
            assertThat(PortalReleaseChecker.sanitizeReleaseUrl(ReleaseCheckPort.DEFAULT_RELEASE_URL))
                .isEqualTo(ReleaseCheckPort.DEFAULT_RELEASE_URL);
            assertThat(PortalReleaseChecker.sanitizeReleaseUrl("https://github.com/jaeseongs95/Opermand/releases/tag/v4.5.4"))
                .isEqualTo("https://github.com/jaeseongs95/Opermand/releases/tag/v4.5.4");

            // Default constructor owns an HttpClient closed cleanly via AutoCloseable / DisposableBean
            try (PortalReleaseChecker owned = new PortalReleaseChecker(RestClient.builder(), clock)) {
                owned.destroy();
            }
            // External RestClient constructor does not own an HttpClient; close() / destroy() must be a safe no-op
            checker.destroy();
            checker.close();

            body.set("{\"tag_name\":\"v3.2.0\",\"pad\":\"" + "x".repeat(520 * 1024) + "\"}");
            assertThat(checker.check(true).status()).isEqualTo(ReleaseCheckStatus.UNAVAILABLE);

            PortalReleaseChecker badCurrent = new PortalReleaseChecker(RestClient.create(), clock, url, "not-semver", Duration.ofMinutes(1));
            body.set("{\"tag_name\":\"v3.2.0\",\"draft\":false,\"prerelease\":false}");
            assertThat(badCurrent.check(true).status()).isEqualTo(ReleaseCheckStatus.UNAVAILABLE);
        } finally {
            server.stop(0);
        }

        // Unreachable host -> honest unavailable
        try (PortalReleaseChecker dead = new PortalReleaseChecker(RestClient.create(), clock, "http://127.0.0.1:1/latest", "3.0.0", Duration.ofMinutes(1))) {
            assertThat(dead.check(true).status()).isEqualTo(ReleaseCheckStatus.UNAVAILABLE);
        }

        // Negative TTL rejected
        assertThatThrownBy(() -> {
            try (PortalReleaseChecker ignored = new PortalReleaseChecker(
                RestClient.create(), clock, "https://example.invalid", "3.0.0", Duration.ofSeconds(-1)
            )) {
                assertThat(ignored).isNotNull();
            }
        }).isInstanceOf(IllegalArgumentException.class);

        // Single-flight concurrency without holding monitor across network I/O + bounded timeout
        HttpServer slowServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger concurrentHits = new AtomicInteger();
        java.util.concurrent.CountDownLatch arrived = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean releaseCompleted = new java.util.concurrent.atomic.AtomicBoolean();
        try {
            slowServer.createContext("/releases/latest", exchange -> {
                concurrentHits.incrementAndGet();
                arrived.countDown();
                try {
                    releaseCompleted.set(release.await(5, java.util.concurrent.TimeUnit.SECONDS));
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                byte[] bytes = "{\"tag_name\":\"v3.9.0\",\"draft\":false,\"prerelease\":false}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
                exchange.close();
            });
            slowServer.start();
            String slowUrl = "http://127.0.0.1:" + slowServer.getAddress().getPort() + "/releases/latest";
            RestClient timedClient = RestClient.builder().requestFactory(PortalReleaseChecker.defaultRequestFactory()).build();
            try (PortalReleaseChecker singleFlightChecker = new PortalReleaseChecker(timedClient, clock, slowUrl, "3.0.0", Duration.ofMinutes(15));
                 java.util.concurrent.ExecutorService sfExec = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                java.util.concurrent.CompletableFuture<ReleaseCheckPort.ReleaseStatusView> f1 =
                    java.util.concurrent.CompletableFuture.supplyAsync(() -> singleFlightChecker.check(false), sfExec);
                assertThat(arrived.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                java.util.concurrent.atomic.AtomicReference<Thread> followerThread = new java.util.concurrent.atomic.AtomicReference<>();
                java.util.concurrent.CountDownLatch followerStarted = new java.util.concurrent.CountDownLatch(1);
                java.util.concurrent.CompletableFuture<ReleaseCheckPort.ReleaseStatusView> f2 =
                    java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                        followerThread.set(Thread.currentThread());
                        followerStarted.countDown();
                        return singleFlightChecker.check(false);
                    }, sfExec);
                assertThat(followerStarted.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                long waitDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                while (System.nanoTime() < waitDeadline) {
                    Thread ft = followerThread.get();
                    if (ft != null && (ft.getState() == Thread.State.WAITING || ft.getState() == Thread.State.TIMED_WAITING)) {
                        break;
                    }
                    Thread.onSpinWait();
                }
                assertThat(followerThread.get().getState())
                    .as("follower must wait on the leader's in-flight future before release")
                    .isIn(Thread.State.WAITING, Thread.State.TIMED_WAITING);
                release.countDown();
                assertThat(f1.get(5, java.util.concurrent.TimeUnit.SECONDS).latestVersion()).isEqualTo("3.9.0");
                assertThat(f2.get(5, java.util.concurrent.TimeUnit.SECONDS).latestVersion()).isEqualTo("3.9.0");
                assertThat(releaseCompleted.get()).isTrue();
                assertThat(concurrentHits.get()).isEqualTo(1);
            }
        } finally {
            release.countDown();
            slowServer.stop(0);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0427")
    @Test
    @DisplayName("unblocks waiting followers with unavailable on leader runtime failure and handles interrupted follower cleanly")
    void handlesInFlightRuntimeFailureAndInterruptedFollowerWithoutHanging() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-01T12:00:00Z"));

        // 1. Leader throws unexpected RuntimeException: follower receives unavailable fallback and leader rethrows
        java.util.concurrent.CountDownLatch leaderEntered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch allowLeaderFail = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean leaderReleased = new java.util.concurrent.atomic.AtomicBoolean();
        RestClient throwingClient = RestClient.builder()
            .requestFactory((_, _) -> {
                leaderEntered.countDown();
                try {
                    leaderReleased.set(allowLeaderFail.await(5, java.util.concurrent.TimeUnit.SECONDS));
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                throw new IllegalStateException("unexpected client failure");
            })
            .build();
        try (PortalReleaseChecker failingChecker = new PortalReleaseChecker(
            throwingClient, clock, "http://127.0.0.1:1/releases/latest", "3.0.0", Duration.ofMinutes(5)
        );
             java.util.concurrent.ExecutorService leaderExec = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            java.util.concurrent.CompletableFuture<ReleaseCheckPort.ReleaseStatusView> leaderFuture =
                java.util.concurrent.CompletableFuture.supplyAsync(() -> failingChecker.check(false), leaderExec);
            assertThat(leaderEntered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            AtomicReference<ReleaseCheckPort.ReleaseStatusView> followerResult = new AtomicReference<>();
            Thread followerThread = new Thread(() -> followerResult.set(failingChecker.check(false)), "release-checker-follower");
            followerThread.start();
            long attachDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (followerThread.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < attachDeadline) {
                Thread.onSpinWait();
            }
            assertThat(followerThread.getState()).isEqualTo(Thread.State.TIMED_WAITING);
            allowLeaderFail.countDown();

            assertThatThrownBy(() -> leaderFuture.get(5, java.util.concurrent.TimeUnit.SECONDS))
                .hasCauseInstanceOf(IllegalStateException.class);
            assertThat(leaderReleased.get()).isTrue();
            followerThread.join(5_000L);
            assertThat(followerThread.isAlive()).isFalse();
            assertThat(followerResult.get()).isNotNull();
            assertThat(followerResult.get().status()).isEqualTo(ReleaseCheckStatus.UNAVAILABLE);
            assertThat(followerResult.get().latestVersion()).isNull();
        }

        // 2. Follower interrupted while another request is in-flight preserves interrupt flag and returns unavailable
        java.util.concurrent.CountDownLatch secondLeaderEntered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch releaseSecondLeader = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean secondLeaderReleased = new java.util.concurrent.atomic.AtomicBoolean();
        RestClient blockingClient = RestClient.builder()
            .requestFactory((_, _) -> {
                secondLeaderEntered.countDown();
                try {
                    secondLeaderReleased.set(releaseSecondLeader.await(5, java.util.concurrent.TimeUnit.SECONDS));
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                throw new IllegalStateException("released");
            })
            .build();
        try (PortalReleaseChecker interruptChecker = new PortalReleaseChecker(
            blockingClient, clock, "http://127.0.0.1:1/releases/latest", "3.0.0", Duration.ofMinutes(5)
        );
             java.util.concurrent.ExecutorService holderExec = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            java.util.concurrent.CompletableFuture<ReleaseCheckPort.ReleaseStatusView> holderFuture =
                java.util.concurrent.CompletableFuture.supplyAsync(() -> interruptChecker.check(false), holderExec);
            try {
                assertThat(secondLeaderEntered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                Thread.currentThread().interrupt();
                try {
                    ReleaseCheckPort.ReleaseStatusView interruptedView = interruptChecker.check(false);
                    assertThat(interruptedView.status()).isEqualTo(ReleaseCheckStatus.UNAVAILABLE);
                    assertThat(Thread.currentThread().isInterrupted()).isTrue();
                } finally {
                    Thread.interrupted();
                }
            } finally {
                releaseSecondLeader.countDown();
                holderFuture.handle((_, _) -> null).get(5, java.util.concurrent.TimeUnit.SECONDS);
            }
            assertThat(secondLeaderReleased.get()).isTrue();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0428")
    @Test
    @DisplayName("ReleaseCheckStatus round-trips wire values, rejects unknown values, and serializes as expected JSON strings")
    void releaseCheckStatusWireValuesAndJsonSerialization() {
        JsonMapper mapper = JsonMapper.builder().build();
        for (ReleaseCheckStatus status : ReleaseCheckStatus.values()) {
            assertThat(ReleaseCheckStatus.fromWireValue(status.wireValue())).contains(status);
            ReleaseCheckPort.ReleaseStatusView view = new ReleaseCheckPort.ReleaseStatusView(
                "4.3.5", "4.4.0", status == ReleaseCheckStatus.UPDATE_AVAILABLE, status, ReleaseCheckPort.DEFAULT_RELEASE_URL, null, 1L
            );
            JsonNode tree = mapper.readTree(mapper.writeValueAsString(view));
            assertThat(tree.path("status").asString()).isEqualTo(status.wireValue());
        }
        assertThat(ReleaseCheckStatus.UNAVAILABLE.wireValue()).isEqualTo("unavailable");
        assertThat(ReleaseCheckStatus.UP_TO_DATE.wireValue()).isEqualTo("up_to_date");
        assertThat(ReleaseCheckStatus.UPDATE_AVAILABLE.wireValue()).isEqualTo("update_available");
        assertThat(ReleaseCheckStatus.fromWireValue(null)).isEmpty();
        assertThat(ReleaseCheckStatus.fromWireValue("")).isEmpty();
        assertThat(ReleaseCheckStatus.fromWireValue("UNAVAILABLE")).isEmpty();
        assertThat(ReleaseCheckStatus.fromWireValue("unknown")).isEmpty();
        assertThatThrownBy(() -> new ReleaseCheckPort.ReleaseStatusView("4.3.5", null, false, null, ReleaseCheckPort.DEFAULT_RELEASE_URL, null, 1L))
            .isInstanceOf(NullPointerException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0429")
    @Test
    @DisplayName("sanitizeReleaseUrl enforces blank, exact-root, normalized-path, traversal, and malformed-URI boundaries")
    void sanitizeReleaseUrlHandlesBlankRootNormalizedAndMalformedUriBoundaries() {
        assertThat(PortalReleaseChecker.sanitizeReleaseUrl(null)).isEqualTo(ReleaseCheckPort.DEFAULT_RELEASE_URL);
        assertThat(PortalReleaseChecker.sanitizeReleaseUrl("")).isEqualTo(ReleaseCheckPort.DEFAULT_RELEASE_URL);
        assertThat(PortalReleaseChecker.sanitizeReleaseUrl("   \t\n ")).isEqualTo(ReleaseCheckPort.DEFAULT_RELEASE_URL);

        // Exact repository releases root URL is accepted, while dot-dot segments fall back to DEFAULT_RELEASE_URL.
        assertThat(PortalReleaseChecker.sanitizeReleaseUrl(ReleaseCheckPort.DEFAULT_RELEASE_URL))
            .isEqualTo(ReleaseCheckPort.DEFAULT_RELEASE_URL);
        String normalizesToRoot = ReleaseCheckPort.DEFAULT_RELEASE_URL + "/tag/..";
        assertThat(PortalReleaseChecker.sanitizeReleaseUrl(normalizesToRoot))
            .isEqualTo(ReleaseCheckPort.DEFAULT_RELEASE_URL);

        // Valid tag release URL under the repository prefix is preserved verbatim.
        String validTagUrl = ReleaseCheckPort.DEFAULT_RELEASE_URL + "/tag/v4.5.3";
        assertThat(PortalReleaseChecker.sanitizeReleaseUrl(validTagUrl)).isEqualTo(validTagUrl);

        // Path traversal escaping above /releases and illegal URI syntax under the allowed prefix fall back to DEFAULT_RELEASE_URL.
        assertThat(PortalReleaseChecker.sanitizeReleaseUrl(ReleaseCheckPort.DEFAULT_RELEASE_URL + "/../issues"))
            .isEqualTo(ReleaseCheckPort.DEFAULT_RELEASE_URL);
        assertThat(PortalReleaseChecker.sanitizeReleaseUrl(ReleaseCheckPort.DEFAULT_RELEASE_URL + "/tag/v4.5.3 [bad]"))
            .isEqualTo(ReleaseCheckPort.DEFAULT_RELEASE_URL);
        assertThat(PortalReleaseChecker.sanitizeReleaseUrl(ReleaseCheckPort.DEFAULT_RELEASE_URL + "/tag/v4.5.3 with space"))
            .isEqualTo(ReleaseCheckPort.DEFAULT_RELEASE_URL);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0430")
    @Test
    @DisplayName("logs full Throwable stack trace on both fetchLatest and in-flight release check failures")
    void logsThrowableStackOnFetchAndInFlightFailures() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(PortalReleaseChecker.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            MutableClock clock = new MutableClock(Instant.parse("2026-12-14T10:00:00Z"));

            // 1. fetchLatest failure logs WARN with non-null ThrowableProxy (stack preserved)
            RestClient failingFetchClient = RestClient.builder()
                .requestFactory((_, _) -> {
                    throw new java.io.IOException("simulated fetch network error");
                })
                .build();
            try (PortalReleaseChecker fetchChecker = new PortalReleaseChecker(
                failingFetchClient, clock, "http://127.0.0.1:1/releases/latest", "4.5.3", Duration.ofMinutes(5)
            )) {
                ReleaseCheckPort.ReleaseStatusView fetchView = fetchChecker.check(true);
                assertThat(fetchView.status()).isEqualTo(ReleaseCheckStatus.UNAVAILABLE);
                assertThat(appender.list)
                    .anySatisfy(event -> {
                        assertThat(event.getLevel()).isEqualTo(Level.WARN);
                        assertThat(event.getFormattedMessage()).contains("Release check against");
                        assertThat(event.getThrowableProxy()).isNotNull();
                    });

                appender.list.clear();

                // 2. Follower encountering ExecutionException on a real failing leader future logs WARN with non-null ThrowableProxy
                java.util.concurrent.CountDownLatch leaderEntered = new java.util.concurrent.CountDownLatch(1);
                java.util.concurrent.CountDownLatch allowLeaderFail = new java.util.concurrent.CountDownLatch(1);
                RestClient failingLeaderClient = RestClient.builder()
                    .requestFactory((_, _) -> {
                        leaderEntered.countDown();
                        try {
                            boolean released = allowLeaderFail.await(5, java.util.concurrent.TimeUnit.SECONDS);
                            if (!released) {
                                throw new AssertionError("allowLeaderFail latch timed out");
                            }
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                        throw new IllegalStateException("in-flight leader failed");
                    })
                    .build();
                try (PortalReleaseChecker raceChecker = new PortalReleaseChecker(
                    failingLeaderClient, clock, "http://127.0.0.1:1/releases/latest", "3.0.0", Duration.ofMinutes(5)
                );
                     java.util.concurrent.ExecutorService raceExec = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                    java.util.concurrent.CompletableFuture<ReleaseCheckPort.ReleaseStatusView> leaderFuture =
                        java.util.concurrent.CompletableFuture.supplyAsync(() -> raceChecker.check(true), raceExec);
                    assertThat(leaderEntered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                    AtomicReference<ReleaseCheckPort.ReleaseStatusView> followerRef = new AtomicReference<>();
                    Thread followerThread = new Thread(() -> followerRef.set(raceChecker.check(true)), "release-log-follower");
                    followerThread.start();
                    long attachDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                    while (followerThread.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < attachDeadline) {
                        Thread.onSpinWait();
                    }
                    assertThat(followerThread.getState()).isEqualTo(Thread.State.TIMED_WAITING);
                    allowLeaderFail.countDown();
                    assertThatThrownBy(() -> leaderFuture.get(5, java.util.concurrent.TimeUnit.SECONDS))
                        .hasCauseInstanceOf(IllegalStateException.class);
                    followerThread.join(5_000L);
                    assertThat(followerRef.get().status()).isEqualTo(ReleaseCheckStatus.UNAVAILABLE);
                    assertThat(appender.list)
                        .anySatisfy(event -> {
                            assertThat(event.getLevel()).isEqualTo(Level.WARN);
                            assertThat(event.getFormattedMessage()).contains("Waiting for in-flight release check");
                            assertThat(event.getThrowableProxy()).isNotNull();
                        });
                }
            }
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        private MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration delta) {
            this.now = this.now.plus(delta);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
