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

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import io.github.jaeseongs95.opermand.web.admin.ReleaseCheckPort;

/**
 * {@code S4-RL-02}: tests {@link PortalReleaseChecker} over embedded {@link HttpServer} with injected {@link Clock}
 * for semver comparison, TTL caching, {@code refresh=1} bypass, and honest {@code unavailable} failure reporting.
 */
class PortalReleaseCheckerTest {

    @Test
    @DisplayName("S4-RL-02: checks GitHub Releases API, caches within TTL, bypasses cache on refresh=1, and reports unavailable honestly")
    void checksReleasesWithCachingRefreshAndFailureHandling() throws Exception {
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
            assertThat(first.status()).isEqualTo("update_available");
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
            assertThat(refreshed.status()).isEqualTo("up_to_date");
            assertThat(refreshed.updateAvailable()).isFalse();
            assertThat(refreshed.latestVersion()).isEqualTo("3.0.0");
            assertThat(refreshed.releaseUrl()).isEqualTo(ReleaseCheckPort.DEFAULT_RELEASE_URL);
            assertThat(requests.get()).isEqualTo(2);

            // Advance past TTL and verify upstream 503 returns honest unavailable
            clock.advance(Duration.ofMinutes(20));
            status.set(503);
            ReleaseCheckPort.ReleaseStatusView failed = checker.check(false);
            assertThat(failed.status()).isEqualTo("unavailable");
            assertThat(failed.updateAvailable()).isFalse();
            assertThat(failed.latestVersion()).isNull();
            assertThat(requests.get()).isEqualTo(3);

            // Draft/prerelease/malformed payloads return unavailable
            status.set(200);
            body.set("{\"tag_name\":\"v4.0.0\",\"draft\":true,\"prerelease\":false}");
            assertThat(checker.check(true).status()).isEqualTo("unavailable");

            body.set("{\"tag_name\":\"v4.0.0-rc1\",\"draft\":false,\"prerelease\":false}");
            assertThat(checker.check(true).status()).isEqualTo("unavailable");

            body.set("{broken-json");
            assertThat(checker.check(true).status()).isEqualTo("unavailable");

            body.set("[]");
            assertThat(checker.check(true).status()).isEqualTo("unavailable");

            // Empty body, prerelease=true, non-string fields, blank tag_name, uppercase V and prefixless tag, oversized body, invalid currentVersion
            body.set("");
            assertThat(checker.check(true).status()).isEqualTo("unavailable");

            body.set("{\"tag_name\":\"v4.0.0\",\"draft\":false,\"prerelease\":true}");
            assertThat(checker.check(true).status()).isEqualTo("unavailable");

            body.set("{\"tag_name\":123,\"html_url\":456,\"published_at\":789}");
            assertThat(checker.check(true).status()).isEqualTo("unavailable");

            body.set("{\"tag_name\":\"   \",\"html_url\":null,\"published_at\":null}");
            assertThat(checker.check(true).status()).isEqualTo("unavailable");

            body.set("{\"tag_name\":\"V3.2.0\",\"html_url\":null,\"published_at\":null,\"draft\":false,\"prerelease\":false}");
            ReleaseCheckPort.ReleaseStatusView upperV = checker.check(true);
            assertThat(upperV.status()).isEqualTo("update_available");
            assertThat(upperV.latestVersion()).isEqualTo("3.2.0");
            assertThat(upperV.releaseUrl()).isEqualTo(ReleaseCheckPort.DEFAULT_RELEASE_URL);

            body.set("{\"tag_name\":\"3.0.1\",\"draft\":false,\"prerelease\":false}");
            ReleaseCheckPort.ReleaseStatusView noPrefix = checker.check(true);
            assertThat(noPrefix.status()).isEqualTo("update_available");
            assertThat(noPrefix.latestVersion()).isEqualTo("3.0.1");

            body.set("{\"tag_name\":\"v3.2.0\",\"pad\":\"" + "x".repeat(520 * 1024) + "\"}");
            assertThat(checker.check(true).status()).isEqualTo("unavailable");

            PortalReleaseChecker badCurrent = new PortalReleaseChecker(RestClient.create(), clock, url, "not-semver", Duration.ofMinutes(1));
            body.set("{\"tag_name\":\"v3.2.0\",\"draft\":false,\"prerelease\":false}");
            assertThat(badCurrent.check(true).status()).isEqualTo("unavailable");
        } finally {
            server.stop(0);
        }

        // Unreachable host -> honest unavailable
        PortalReleaseChecker dead = new PortalReleaseChecker(RestClient.create(), clock, "http://127.0.0.1:1/latest", "3.0.0", Duration.ofMinutes(1));
        assertThat(dead.check(true).status()).isEqualTo("unavailable");

        // Negative TTL rejected
        assertThatThrownBy(() -> new PortalReleaseChecker(RestClient.create(), clock, "https://example.invalid", "3.0.0", Duration.ofSeconds(-1)))
            .isInstanceOf(IllegalArgumentException.class);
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
