package io.github.jaeseongs95.opermand.client.watch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.client.autostart.CommandRunner;
import io.github.jaeseongs95.opermand.client.upload.HttpUploadTransport;
import io.github.jaeseongs95.opermand.domain.file.FileName;
import io.github.jaeseongs95.opermand.domain.id.ArtifactUuid;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("INT")
class CloudflareAccessHeaderProviderTest {

    private static final JsonMapper JSON = new JsonMapper();

    @VeridgerCase("SSH_PORTAL-TC-INT-0496")
    @Test
    @DisplayName("Caches cloudflared JWT per origin, refreshes on HTTP 302, supports service tokens, and rejects control chars or oversized output")
    void resolvesCachesRefreshesAndSanitizesHeaders(@TempDir Path tempDir) throws Exception {
        Path fakeCf = tempDir.resolve("cloudflared.exe");
        Files.writeString(fakeCf, "bin", StandardCharsets.UTF_8);

        AtomicInteger calls = new AtomicInteger();
        AtomicReference<String> nextStdout = new AtomicReference<>("jwt-token-v1\n");
        AtomicInteger nextExit = new AtomicInteger(0);
        CommandRunner runner = new CommandRunner() {
            @Override
            public CommandResult run(List<String> command) {
                calls.incrementAndGet();
                assertThat(command).containsExactly(fakeCf.toString(), "access", "token", "-app", "https://approve.example.test");
                return new CommandResult(nextExit.get(), nextStdout.get(), "");
            }

            @Override
            public long spawnDetached(List<String> command, Path workingDirectory) {
                throw new UnsupportedOperationException();
            }
        };

        Clock clock = Clock.fixed(Instant.parse("2026-12-03T12:00:00Z"), ZoneOffset.UTC);
        CloudflareAccessHeaderProvider provider = new CloudflareAccessHeaderProvider(
            fakeCf, "svc-id-1", "svc-secret-1", runner, clock
        );
        assertThat(provider.isConfigured()).isTrue();
        assertThat(provider.cloudflaredPath()).isEqualTo(fakeCf);

        URI origin = URI.create("https://approve.example.test");
        Map<String, String> first = provider.apply(origin);
        assertThat(first).containsEntry("cf-access-token", "jwt-token-v1")
            .containsEntry("CF-Access-Client-Id", "svc-id-1")
            .containsEntry("CF-Access-Client-Secret", "svc-secret-1");

        // Cached within TTL
        Map<String, String> second = provider.apply(origin);
        assertThat(second).containsEntry("cf-access-token", "jwt-token-v1");
        assertThat(calls.get()).isEqualTo(1);

        // Invalidate refreshes
        nextStdout.set("jwt-token-v2");
        provider.invalidate(origin);
        assertThat(provider.apply(origin)).containsEntry("cf-access-token", "jwt-token-v2");
        assertThat(calls.get()).isEqualTo(2);

        // Rejects non-zero exit, null/blank stdout, control chars, or oversized stdout safely
        provider.invalidate(origin);
        provider.invalidate(null);
        nextExit.set(1);
        assertThat(provider.apply(origin)).doesNotContainKey("cf-access-token");

        nextExit.set(0);
        nextStdout.set(null);
        assertThat(provider.apply(origin)).doesNotContainKey("cf-access-token");

        nextStdout.set("   ");
        assertThat(provider.apply(origin)).doesNotContainKey("cf-access-token");

        nextStdout.set("bad\r\nheader-injection");
        assertThat(provider.apply(origin)).doesNotContainKey("cf-access-token");

        nextStdout.set("a".repeat(CloudflareAccessHeaderProvider.MAX_TOKEN_BYTES + 1));
        assertThat(provider.apply(origin)).doesNotContainKey("cf-access-token");

        // Exact MAX_TOKEN_BYTES (16,384) passes; C1 NEL (\u0085) and non-ASCII are rejected
        assertThat(CloudflareAccessHeaderProvider.MAX_TOKEN_BYTES).isEqualTo(16_384);
        nextStdout.set("a".repeat(CloudflareAccessHeaderProvider.MAX_TOKEN_BYTES));
        assertThat(provider.apply(origin)).containsEntry("cf-access-token", "a".repeat(16_384));

        for (String badCharTok : List.of("bad\u0085nel", "bad\u0080c1", "badénonascii", "bad\u200Bzwsp")) {
            provider.invalidate(origin);
            nextStdout.set(badCharTok);
            assertThat(provider.apply(origin)).as("reject %s", badCharTok).doesNotContainKey("cf-access-token");
        }

        // Cache stays bounded at 256 entries and evicts expired entries before inserting new ones
        java.util.concurrent.atomic.AtomicReference<Instant> nowRef =
            new java.util.concurrent.atomic.AtomicReference<>(Instant.parse("2026-12-03T12:00:00Z"));
        CloudflareAccessHeaderProvider bounded = createBoundedCacheProvider(fakeCf, nowRef);
        for (int i = 0; i < 300; i++) {
            bounded.apply(URI.create("https://host-" + i + ".example.test"));
        }
        assertThat(bounded.cacheSize()).isLessThanOrEqualTo(256);
        nowRef.set(nowRef.get().plusSeconds(600L));
        bounded.apply(URI.create("https://fresh-after-expiry.example.test"));
        assertThat(bounded.cacheSize()).isEqualTo(1);

        // Service-token-only provider without cloudflared binary
        CloudflareAccessHeaderProvider svcOnly = new CloudflareAccessHeaderProvider(null, "only-id", "only-sec", runner, clock);
        assertThat(svcOnly.isConfigured()).isTrue();
        assertThat(svcOnly.apply(origin))
            .containsEntry("CF-Access-Client-Id", "only-id")
            .containsEntry("CF-Access-Client-Secret", "only-sec")
            .doesNotContainKey("cf-access-token");

        // Unconfigured provider (including half-configured or blank service token) returns empty map
        CloudflareAccessHeaderProvider empty = new CloudflareAccessHeaderProvider(null, "  ", null, runner, clock);
        assertThat(empty.isConfigured()).isFalse();
        assertThat(empty.apply(origin)).isEmpty();
        assertThat(provider.apply(null)).isEmpty();

        // Missing binary and Windows script wrapper extensions rejected
        assertThatThrownBy(() -> CloudflareAccessHeaderProvider.validateCloudflaredBinary(tempDir.resolve("missing.exe")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("not found");
        Path badScriptCf = tempDir.resolve("cloudflared.cmd");
        Files.writeString(badScriptCf, "@echo off", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> CloudflareAccessHeaderProvider.validateCloudflaredBinary(badScriptCf))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Script wrapper");
    }

    private static CloudflareAccessHeaderProvider createBoundedCacheProvider(
        Path fakeCf,
        java.util.concurrent.atomic.AtomicReference<Instant> nowRef
    ) {
        Clock mutableClock = new Clock() {
            @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return nowRef.get(); }
        };
        CommandRunner anyOriginRunner = new CommandRunner() {
            @Override
            public CommandResult run(List<String> command) {
                return new CommandResult(0, "jwt-ok", "");
            }

            @Override
            public long spawnDetached(List<String> command, Path workingDirectory) {
                throw new UnsupportedOperationException();
            }
        };
        return new CloudflareAccessHeaderProvider(fakeCf, null, null, anyOriginRunner, mutableClock);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0497")
    @Test
    @DisplayName("HttpOperationObserver retries once with refreshed cf-access-token on HTTP 302 and HttpUploadTransport attaches access headers")
    void observerRefreshesOn302AndUploadAttachesHeaders(@TempDir Path tempDir) throws Exception {
        Path fakeCf = tempDir.resolve("cloudflared");
        Files.writeString(fakeCf, "bin", StandardCharsets.UTF_8);

        AtomicInteger cfInvocations = new AtomicInteger();
        CommandRunner runner = new CommandRunner() {
            @Override
            public CommandResult run(List<String> command) {
                int n = cfInvocations.incrementAndGet();
                return new CommandResult(0, n == 1 ? "stale-jwt" : "fresh-jwt", "");
            }

            @Override
            public long spawnDetached(List<String> command, Path workingDirectory) {
                throw new UnsupportedOperationException();
            }
        };

        String opId = "f".repeat(48);
        String artifactUuid = "11111111-2222-4333-8444-555555555555";
        AtomicReference<String> uploadSeenCfHeader = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/" + opId, exchange -> {
            String cfToken = exchange.getRequestHeaders().getFirst("cf-access-token");
            if (!"fresh-jwt".equals(cfToken)) {
                exchange.getResponseHeaders().add("Location", "https://auth.example.test/login");
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
                return;
            }
            byte[] body = ("{\"ok\":true,\"data\":{\"id\":\"" + opId + "\",\"state\":\"completed\",\"execution\":{\"exitCode\":0}}}")
                .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.createContext("/api/artifacts", exchange -> {
            uploadSeenCfHeader.set(exchange.getRequestHeaders().getFirst("cf-access-token"));
            byte[] body = ("{\"uuid\":\"" + artifactUuid + "\"}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();
        try {
            URI origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            Clock clock = Clock.fixed(Instant.parse("2026-12-03T12:00:00Z"), ZoneOffset.UTC);
            CloudflareAccessHeaderProvider provider = new CloudflareAccessHeaderProvider(fakeCf, null, null, runner, clock);

            try (HttpClient httpClient = HttpClient.newHttpClient()) {
                HttpOperationObserver observer = new HttpOperationObserver(httpClient, JSON, provider);
                OperationObserver.ObservedOperation obs = observer.observeById(origin, "Bearer dev-token", opId, 1000L);
                assertThat(obs.state()).isEqualTo("completed");
                assertThat(obs.exitCode()).isEqualTo(0);
                assertThat(cfInvocations.get()).isEqualTo(2);

                HttpUploadTransport uploadTransport = new HttpUploadTransport(httpClient, JSON, provider);
                ArtifactUuid uuid = uploadTransport.begin(
                    origin,
                    "Bearer dev-token",
                    new RequestKey("op-key-1234567890"),
                    new FileName("sample.bin"),
                    4L,
                    new Digest("a".repeat(64))
                );
                assertThat(uuid.text()).isEqualTo(artifactUuid);
                assertThat(uploadSeenCfHeader.get()).isEqualTo("fresh-jwt");
            }
        } finally {
            server.stop(0);
        }
    }
}
