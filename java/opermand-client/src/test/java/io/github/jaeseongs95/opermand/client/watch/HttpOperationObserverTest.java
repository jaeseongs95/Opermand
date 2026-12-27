package io.github.jaeseongs95.opermand.client.watch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.client.autostart.CommandRunner;
import io.github.jaeseongs95.opermand.client.watch.OperationObserver.BatchWatchResult;
import io.github.jaeseongs95.opermand.client.watch.OperationObserver.BatchWatchTarget;
import io.github.jaeseongs95.opermand.client.watch.OperationObserver.ObservedOperation;
import io.github.jaeseongs95.opermand.client.watch.OperationObserver.OperationObserveException;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("INT")
class HttpOperationObserverTest {

    private static final String OP_ID = "a".repeat(48);
    private static final String OP_KEY = "obs_boundary_key_0001";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @VeridgerCase("SSH_PORTAL-TC-INT-0498")
    @Test
    @DisplayName("Enforces HTTPS or loopback HTTP origin and validates 48-hex requestId and operationKey format")
    void originAndIdentifierValidation() {
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()) {
            HttpOperationObserver observer = new HttpOperationObserver(client, JSON);

            assertThatThrownBy(() -> observer.observeById(URI.create("http://example.com"), "Bearer tok", OP_ID, 0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Non-loopback origins must use https");
            assertThatThrownBy(() -> observer.observeById(URI.create("ftp://127.0.0.1"), "Bearer tok", OP_ID, 0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("https (or http for loopback)");
            assertThatThrownBy(() -> observer.observeById(URI.create("https://portal.example.test"), "Bearer tok", "A".repeat(48), 0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("48 lowercase hex");
            assertThatThrownBy(() -> observer.observeById(URI.create("https://portal.example.test"), "Bearer tok", null, 0L))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> observer.observeByKey(URI.create("https://portal.example.test"), "Bearer tok", "short", 0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid operationKey format");
            assertThatThrownBy(() -> observer.observeByKey(URI.create("https://portal.example.test"), "Bearer tok", null, 0L))
                .isInstanceOf(IllegalArgumentException.class);

            assertThat(observer.watchBatch(URI.create("http://localhost:8080"), "Bearer tok", List.of(), 100L))
                .isEqualTo(new BatchWatchResult(true, List.of(), false));
            assertThat(observer.watchBatch(URI.create("http://[::1]:8080"), "Bearer tok", List.of(), 100L))
                .isEqualTo(new BatchWatchResult(true, List.of(), false));

            // Control characters in Authorization header are rejected without ever echoing the secret token
            String badAuth = "Bearer SECRET_OBS_TOKEN_42\r\nX-Injected: 1";
            assertThatThrownBy(() -> observer.observeById(URI.create("https://portal.example.test"), badAuth, OP_ID, 0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("SECRET_OBS_TOKEN_42")
                .hasMessageNotContaining("X-Injected");
            assertThatThrownBy(() -> observer.observeByKey(URI.create("https://portal.example.test"), badAuth, OP_KEY, 0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("SECRET_OBS_TOKEN_42");
            assertThatThrownBy(() -> observer.watchBatch(URI.create("https://portal.example.test"), badAuth, List.of(new BatchWatchTarget(OP_ID, null, 0L)), 0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("SECRET_OBS_TOKEN_42");

            // Extra headers provider returning restricted JDK header name or CRLF-injected secret is rejected without echoing values
            HttpOperationObserver restrictedHeaderObserver = new HttpOperationObserver(
                client, JSON, _ -> Map.of("Connection", "close-secret-val")
            );
            assertThatThrownBy(() -> restrictedHeaderObserver.observeById(URI.create("https://portal.example.test"), "Bearer tok", OP_ID, 0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid HTTP header: Connection")
                .hasMessageNotContaining("close-secret-val");

            HttpOperationObserver injectedHeaderObserver = new HttpOperationObserver(
                client, JSON, _ -> Map.of("CF-Access-Client-Secret", "TOP_SECRET_CF_99\r\nX-Injected: 1")
            );
            assertThatThrownBy(() -> injectedHeaderObserver.observeById(URI.create("https://portal.example.test"), "Bearer tok", OP_ID, 0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("CF-Access-Client-Secret")
                .hasMessageNotContaining("TOP_SECRET_CF_99")
                .hasMessageNotContaining("X-Injected");
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0499")
    @Test
    @DisplayName("Parses observeById and observeByKey envelopes, flat payloads, HTTP errors, and malformed responses")
    void observeSingleResponsesAndErrorCodes() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), 0), 0);
        AtomicInteger statusToReturn = new AtomicInteger(200);
        AtomicReference<String> bodyToReturn = new AtomicReference<>("{}");
        AtomicReference<String> lastQuery = new AtomicReference<>("");
        AtomicReference<String> lastHeaderX = new AtomicReference<>("");

        server.createContext("/api/", exchange -> {
            lastQuery.set(exchange.getRequestURI().getRawQuery());
            lastHeaderX.set(exchange.getRequestHeaders().getFirst("X-Custom"));
            reply(exchange, statusToReturn.get(), bodyToReturn.get());
        });
        server.start();
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()) {
            int port = server.getAddress().getPort();
            URI originWithSlash = URI.create("http://127.0.0.1:" + port + "/");
            HttpOperationObserver observer = new HttpOperationObserver(client, JSON, _ -> Map.of("X-Custom", "hdr-1"));

            // 1. Standard {ok:true, data:{...}} envelope with nested execution.exitCode
            bodyToReturn.set("""
                {"ok":true,"data":{"id":"%s","operationKey":"%s","targetId":"srv-1","state":"COMPLETED","failed":false,"execution":{"exitCode":0},"waitTimedOut":false}}
                """.formatted(OP_ID, OP_KEY));
            ObservedOperation okOp = observer.observeById(originWithSlash, "Bearer t1", OP_ID, 999_999L);
            assertThat(okOp.id()).isEqualTo(OP_ID);
            assertThat(okOp.state()).isEqualTo("COMPLETED");
            assertThat(okOp.exitCode()).isZero();
            assertThat(okOp.failed()).isFalse();
            assertThat(lastHeaderX.get()).isEqualTo("hdr-1");
            assertThat(lastQuery.get()).contains("waitMs=60000");

            // 2. Flat response via observeByKey with failureCode and waitTimedOut
            bodyToReturn.set("""
                {"id":"%s","state":"FAILED","failed":true,"failureCode":"SSH_DISCONNECTED","waitTimedOut":true}
                """.formatted(OP_ID));
            ObservedOperation byKey = observer.observeByKey(originWithSlash, "Bearer t1", "op:key_with_colon.1", -50L);
            assertThat(byKey.failureCode()).isEqualTo("SSH_DISCONNECTED");
            assertThat(byKey.waitTimedOut()).isTrue();
            assertThat(byKey.exitCode()).isNull();
            assertThat(lastQuery.get()).contains("operationKey=op%3Akey_with_colon.1&waitMs=0");

            // 3. Envelope ok:false refusal with explicit code & retryable, then without code
            bodyToReturn.set("{\"ok\":false,\"error\":{\"code\":\"OP_BUSY\",\"retryable\":true}}");
            assertThatThrownBy(() -> observer.observeById(originWithSlash, "Bearer t1", OP_ID, 10L))
                .isInstanceOfSatisfying(OperationObserveException.class, ex -> {
                    assertThat(ex.statusCode()).isEqualTo(200);
                    assertThat(ex.errorCode()).isEqualTo("OP_BUSY");
                    assertThat(ex.retryable()).isTrue();
                });

            bodyToReturn.set("{\"ok\":false,\"error\":{}}");
            assertThatThrownBy(() -> observer.observeById(originWithSlash, "Bearer t1", OP_ID, 10L))
                .isInstanceOfSatisfying(OperationObserveException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo("REQUEST_REFUSED");
                    assertThat(ex.retryable()).isFalse();
                });

            // 4. Malformed JSON, JSON array, and missing required id/state
            for (String invalid : List.of("", "not-json", "[1,2]", "{\"id\":\"" + OP_ID + "\"}")) {
                bodyToReturn.set(invalid);
                assertThatThrownBy(() -> observer.observeById(originWithSlash, "Bearer t1", OP_ID, 10L))
                    .isInstanceOfSatisfying(OperationObserveException.class, ex -> {
                        assertThat(ex.errorCode()).isEqualTo("INVALID_RESPONSE");
                        assertThat(ex.retryable()).isTrue();
                    });
            }

            // 5. HTTP non-2xx error extraction variants: nested error.code, direct error string, direct code, fallback HTTP_xxx
            statusToReturn.set(401);
            bodyToReturn.set("{\"error\":\"TOKEN_EXPIRED\"}");
            assertThatThrownBy(() -> observer.observeById(originWithSlash, "Bearer t1", OP_ID, 10L))
                .isInstanceOfSatisfying(OperationObserveException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo("TOKEN_EXPIRED");
                    assertThat(ex.retryable()).isFalse();
                });

            statusToReturn.set(429);
            bodyToReturn.set("{\"code\":\"RATE_LIMITED\"}");
            assertThatThrownBy(() -> observer.observeById(originWithSlash, "Bearer t1", OP_ID, 10L))
                .isInstanceOfSatisfying(OperationObserveException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo("RATE_LIMITED");
                    assertThat(ex.retryable()).isTrue();
                });

            statusToReturn.set(503);
            bodyToReturn.set("{\"error\":{\"code\":\"BACKEND_STARTING\"}}");
            assertThatThrownBy(() -> observer.observeById(originWithSlash, "Bearer t1", OP_ID, 10L))
                .isInstanceOfSatisfying(OperationObserveException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo("BACKEND_STARTING");
                    assertThat(ex.retryable()).isTrue();
                });

            statusToReturn.set(502);
            bodyToReturn.set("<html>Bad Gateway</html>");
            assertThatThrownBy(() -> observer.observeById(originWithSlash, "Bearer t1", OP_ID, 10L))
                .isInstanceOfSatisfying(OperationObserveException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo("HTTP_502");
                    assertThat(ex.retryable()).isTrue();
                });
        } finally {
            server.stop(0);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0500")
    @Test
    @DisplayName("watchBatch handles mixed targets, legacy 404/405 fallback, CHANGED/UNCHANGED items, and batch error contracts")
    void watchBatchContracts() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), 0), 0);
        AtomicInteger statusToReturn = new AtomicInteger(200);
        AtomicReference<String> bodyToReturn = new AtomicReference<>("{}");
        AtomicReference<JsonNode> receivedPayload = new AtomicReference<>();

        server.createContext("/api/operations/watch", exchange -> {
            byte[] reqBytes = exchange.getRequestBody().readAllBytes();
            if (reqBytes.length > 0) {
                receivedPayload.set(JSON.readTree(new String(reqBytes, StandardCharsets.UTF_8)));
            }
            reply(exchange, statusToReturn.get(), bodyToReturn.get());
        });
        server.start();
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()) {
            URI origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            HttpOperationObserver observer = new HttpOperationObserver(client, JSON, _ -> null);

            List<BatchWatchTarget> targets = List.of(
                new BatchWatchTarget(OP_ID, null, -5L),
                new BatchWatchTarget(null, OP_KEY, 4L)
            );

            // Legacy server returning 404 or 405 -> supported=false
            for (int unsupported : List.of(404, 405)) {
                statusToReturn.set(unsupported);
                BatchWatchResult res = observer.watchBatch(origin, "Bearer tok", targets, 50L);
                assertThat(res.batchSupported()).isFalse();
                assertThat(res.items()).isEmpty();
            }

            // Valid 200 response with CHANGED, UNCHANGED, and missing status -> UNKNOWN
            statusToReturn.set(200);
            bodyToReturn.set("""
                {
                  "ok": true,
                  "data": {
                    "timedOut": true,
                    "items": [
                      {"id": "%s", "status": "CHANGED", "version": 7, "operation": {"id": "%s", "state": "COMPLETED", "failed": false, "execution": {"exitCode": 0}}},
                      {"operationKey": "%s", "status": "UNCHANGED", "version": 4},
                      {"id": "%s"}
                    ]
                  }
                }
                """.formatted(OP_ID, OP_ID, OP_KEY, "b".repeat(48)));
            BatchWatchResult ok = observer.watchBatch(origin, "Bearer tok", targets, 250L);
            assertThat(ok.batchSupported()).isTrue();
            assertThat(ok.timedOut()).isTrue();
            assertThat(ok.items()).hasSize(3);
            assertThat(ok.items().getFirst().status()).isEqualTo(BatchWatchItemStatus.CHANGED);
            assertThat(ok.items().getFirst().version()).isEqualTo(7L);
            assertThat(ok.items().getFirst().operation()).isNotNull();
            assertThat(ok.items().get(1).status()).isEqualTo(BatchWatchItemStatus.UNCHANGED);
            assertThat(ok.items().get(1).operation()).isNull();
            assertThat(ok.items().get(2).status()).isEqualTo(BatchWatchItemStatus.UNKNOWN);
            assertThat(receivedPayload.get().path("items").get(0).path("afterVersion").asLong()).isZero();
            assertThat(receivedPayload.get().path("items").get(1).path("operationKey").asString()).isEqualTo(OP_KEY);

            // Refusal and invalid JSON and 500
            bodyToReturn.set("{\"ok\":false,\"error\":{\"code\":\"BATCH_DISABLED\",\"retryable\":false}}");
            assertThatThrownBy(() -> observer.watchBatch(origin, "Bearer tok", targets, 50L))
                .isInstanceOfSatisfying(OperationObserveException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo("BATCH_DISABLED");
                    assertThat(ex.retryable()).isFalse();
                });

            bodyToReturn.set("not-json");
            assertThatThrownBy(() -> observer.watchBatch(origin, "Bearer tok", targets, 50L))
                .isInstanceOfSatisfying(OperationObserveException.class, ex -> assertThat(ex.errorCode()).isEqualTo("INVALID_RESPONSE"));

            statusToReturn.set(500);
            bodyToReturn.set("{\"error\":\"CRASH\"}");
            assertThatThrownBy(() -> observer.watchBatch(origin, "Bearer tok", targets, 50L))
                .isInstanceOfSatisfying(OperationObserveException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo("CRASH");
                    assertThat(ex.retryable()).isTrue();
                });

            // Additional watchBatch edge contracts: empty targets short-circuit, 429 retryable, 401 non-retryable,
            // 302 Cloudflare redirect, ok=false retryable with missing code, non-object JSON, non-array items, flat root data
            BatchWatchResult emptyRes = observer.watchBatch(origin, "Bearer tok", List.of(), 50L);
            assertThat(emptyRes.batchSupported()).isTrue();
            assertThat(emptyRes.items()).isEmpty();

            statusToReturn.set(429);
            bodyToReturn.set("{\"code\":\"RATE_LIMIT\"}");
            assertThatThrownBy(() -> observer.watchBatch(origin, "Bearer tok", targets, 50L))
                .isInstanceOfSatisfying(OperationObserveException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo("RATE_LIMIT");
                    assertThat(ex.retryable()).isTrue();
                });

            statusToReturn.set(401);
            bodyToReturn.set("{\"code\":\"UNAUTHORIZED\"}");
            assertThatThrownBy(() -> observer.watchBatch(origin, "Bearer tok", targets, 50L))
                .isInstanceOfSatisfying(OperationObserveException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo("UNAUTHORIZED");
                    assertThat(ex.retryable()).isFalse();
                });

            statusToReturn.set(302);
            bodyToReturn.set("");
            assertThatThrownBy(() -> observer.watchBatch(origin, "Bearer tok", targets, 50L))
                .isInstanceOfSatisfying(OperationObserveException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo("CLOUDFLARE_ACCESS_AUTH_REQUIRED");
                    assertThat(ex.retryable()).isTrue();
                });

            statusToReturn.set(200);
            bodyToReturn.set("{\"ok\":false,\"error\":{\"retryable\":true}}");
            assertThatThrownBy(() -> observer.watchBatch(origin, "Bearer tok", targets, 50L))
                .isInstanceOfSatisfying(OperationObserveException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo("REQUEST_REFUSED");
                    assertThat(ex.retryable()).isTrue();
                });

            bodyToReturn.set("[1,2,3]");
            assertThatThrownBy(() -> observer.watchBatch(origin, "Bearer tok", targets, 50L))
                .isInstanceOfSatisfying(OperationObserveException.class, ex -> assertThat(ex.errorCode()).isEqualTo("INVALID_RESPONSE"));

            bodyToReturn.set("{\"ok\":\"yes\",\"timedOut\":\"no\",\"items\":\"not-array\"}");
            BatchWatchResult flatEmpty = observer.watchBatch(origin, "Bearer tok", List.of(new BatchWatchTarget(" ", OP_KEY, 0L)), 50L);
            assertThat(flatEmpty.batchSupported()).isTrue();
            assertThat(flatEmpty.timedOut()).isFalse();
            assertThat(flatEmpty.items()).isEmpty();
        } finally {
            server.stop(0);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0501")
    @Test
    @DisplayName("Invalidates Cloudflare Access token once on 302 redirect and preserves interrupt/network error contracts")
    void cloudflareRedirectRefreshAndNetworkInterruptBoundaries(@TempDir Path dir) throws Exception {
        Path fakeCf = dir.resolve("cloudflared.exe");
        Files.writeString(fakeCf, "bin", StandardCharsets.UTF_8);
        AtomicInteger cfTokenCalls = new AtomicInteger();
        CommandRunner cfRunner = new CommandRunner() {
            @Override
            public CommandResult run(List<String> command) {
                return new CommandResult(0, "cf-jwt-" + cfTokenCalls.incrementAndGet(), "");
            }

            @Override
            public long spawnDetached(List<String> command, Path workingDirectory) {
                return 1L;
            }
        };
        Clock clock = Clock.fixed(Instant.parse("2026-12-06T00:00:00Z"), ZoneOffset.UTC);
        CloudflareAccessHeaderProvider cfProvider = new CloudflareAccessHeaderProvider(fakeCf, null, null, cfRunner, clock);

        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), 0), 0);
        AtomicBoolean alwaysRedirect = new AtomicBoolean(false);
        server.createContext("/api/", exchange -> {
            String jwt = exchange.getRequestHeaders().getFirst("cf-access-token");
            if (alwaysRedirect.get() || "cf-jwt-1".equals(jwt)) {
                exchange.getResponseHeaders().add("Location", "https://login.cloudflareaccess.com/");
                reply(exchange, 302, "");
                return;
            }
            reply(exchange, 200, "{\"id\":\"" + OP_ID + "\",\"state\":\"COMPLETED\"}");
        });
        server.start();
        int port = server.getAddress().getPort();
        URI origin = URI.create("http://127.0.0.1:" + port);
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).followRedirects(HttpClient.Redirect.NEVER).build()) {
            HttpOperationObserver observer = new HttpOperationObserver(client, JSON, cfProvider);
            // First call gets 302 on cf-jwt-1, invalidates cache, fetches cf-jwt-2, and succeeds with 200!
            ObservedOperation refreshed = observer.observeById(origin, "Bearer t1", OP_ID, 10L);
            assertThat(refreshed.state()).isEqualTo("COMPLETED");
            assertThat(cfTokenCalls.get()).isEqualTo(2);

            // Repeated 302 surfaces CLOUDFLARE_ACCESS_AUTH_REQUIRED (retryable=true)
            alwaysRedirect.set(true);
            assertThatThrownBy(() -> observer.observeById(origin, "Bearer t1", OP_ID, 10L))
                .isInstanceOfSatisfying(OperationObserveException.class, ex -> {
                    assertThat(ex.statusCode()).isEqualTo(302);
                    assertThat(ex.errorCode()).isEqualTo("CLOUDFLARE_ACCESS_AUTH_REQUIRED");
                    assertThat(ex.retryable()).isTrue();
                });

            // Pre-interrupted caller thread surfaces INTERRUPTED (retryable=false) and preserves interrupt flag
            Thread.currentThread().interrupt();
            try {
                assertThatThrownBy(() -> observer.observeById(origin, "Bearer t1", OP_ID, 10L))
                    .isInstanceOfSatisfying(OperationObserveException.class, ex -> {
                        assertThat(ex.errorCode()).isEqualTo("INTERRUPTED");
                        assertThat(ex.retryable()).isFalse();
                    });
                assertThat(Thread.currentThread().isInterrupted()).isTrue();
            } finally {
                boolean _ = Thread.interrupted();
            }

            // Unreachable port surfaces NETWORK_ERROR (retryable=true)
            int closedPort;
            try (ServerSocket ss = new ServerSocket(0, 1, InetAddress.getByAddress(new byte[]{127, 0, 0, 1}))) {
                closedPort = ss.getLocalPort();
            }
            URI deadOrigin = URI.create("http://127.0.0.1:" + closedPort);
            assertThatThrownBy(() -> observer.observeById(deadOrigin, "Bearer t1", OP_ID, 10L))
                .isInstanceOfSatisfying(OperationObserveException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo("NETWORK_ERROR");
                    assertThat(ex.retryable()).isTrue();
                });
        } finally {
            server.stop(0);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1177")
    @Test
    @DisplayName("All five JSON parsers and ClientCommand 9-arg constructor reject duplicate keys and trailing tokens")
    void allParsersRejectDuplicateKeysAndTrailingTokens(@TempDir Path tempDir) throws Exception {
        AtomicReference<String> responseBody = new AtomicReference<>("{\"ok\":false,\"ok\":true,\"state\":\"COMPLETED\"}");
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
            new java.net.InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", ex -> {
            byte[] body = responseBody.get().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            try (java.io.OutputStream os = ex.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()) {
            URI origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            // 1. HttpOperationObserver (duplicate keys + trailing tokens)
            HttpOperationObserver observer = new HttpOperationObserver(client, new JsonMapper());
            assertThatThrownBy(() -> observer.observeById(origin, "Bearer tok", OP_ID, 0L))
                .isInstanceOf(OperationObserveException.class);
            // 2. HttpUploadTransport (duplicate keys)
            io.github.jaeseongs95.opermand.client.upload.HttpUploadTransport uploader =
                new io.github.jaeseongs95.opermand.client.upload.HttpUploadTransport(client, new JsonMapper());
            assertThatThrownBy(() -> uploader.stat(
                origin, "Bearer tok", io.github.jaeseongs95.opermand.domain.id.ArtifactUuid.parse("11111111-2222-4333-8444-555555555555")))
                .isInstanceOf(RuntimeException.class);
            // 2b. Trailing tokens on HTTP JSON parsers
            responseBody.set("{\"ok\":true,\"state\":\"COMPLETED\"} trailing");
            assertThatThrownBy(() -> observer.observeById(origin, "Bearer tok", OP_ID, 0L))
                .isInstanceOf(OperationObserveException.class);
            assertThatThrownBy(() -> uploader.stat(
                origin, "Bearer tok", io.github.jaeseongs95.opermand.domain.id.ArtifactUuid.parse("11111111-2222-4333-8444-555555555555")))
                .isInstanceOf(RuntimeException.class);
            responseBody.set("{\"ok\":false,\"ok\":true,\"state\":\"COMPLETED\"}");
            // 3. DaemonIpcClient endpoint file duplicate key + trailing token
            Path stateDir = Files.createDirectories(tempDir.resolve("dup-ipc"));
            Files.writeString(stateDir.resolve("daemon.endpoint"),
                "{\"transport\":\"tcp\",\"port\":1,\"port\":2,\"nonce\":\"abc\"}", StandardCharsets.UTF_8);
            io.github.jaeseongs95.opermand.client.daemon.DaemonIpcClient ipc =
                new io.github.jaeseongs95.opermand.client.daemon.DaemonIpcClient(stateDir, new JsonMapper(),
                    new io.github.jaeseongs95.opermand.client.fs.SafeFilesystem());
            assertThat(ipc.send("status", Map.of())).isEmpty();
            Files.writeString(stateDir.resolve("daemon.endpoint"),
                "{\"transport\":\"tcp\",\"port\":1,\"nonce\":\"abc\"} trailing", StandardCharsets.UTF_8);
            assertThat(ipc.send("status", Map.of())).isEmpty();
            // 4. DaemonStateStore snapshot duplicate key + trailing token
            Path snapDir = Files.createDirectories(tempDir.resolve("dup-snap"));
            Files.writeString(snapDir.resolve("state.1.snap"),
                "{\"generation\":1,\"generation\":2,\"nextSeq\":0,\"watches\":[],\"notices\":[]}", StandardCharsets.UTF_8);
            assertThatThrownBy(() -> io.github.jaeseongs95.opermand.client.daemon.DaemonStateStore.tryOpen(
                snapDir, new JsonMapper(), java.time.Clock.systemUTC(), new io.github.jaeseongs95.opermand.client.fs.SafeFilesystem()))
                .isInstanceOf(RuntimeException.class);
            Path trailSnapDir = Files.createDirectories(tempDir.resolve("trail-snap"));
            Files.writeString(trailSnapDir.resolve("state.1.snap"),
                "{\"generation\":1,\"nextSeq\":0,\"watches\":[],\"notices\":[]} trailing", StandardCharsets.UTF_8);
            assertThatThrownBy(() -> io.github.jaeseongs95.opermand.client.daemon.DaemonStateStore.tryOpen(
                trailSnapDir, new JsonMapper(), java.time.Clock.systemUTC(), new io.github.jaeseongs95.opermand.client.fs.SafeFilesystem()))
                .isInstanceOf(RuntimeException.class);
            // 5. CompletionInbox duplicate key + trailing token
            Path inboxFile = tempDir.resolve("dup-inbox.jsonl");
            Files.writeString(inboxFile,
                "{\"receipt\":\"r1\",\"receipt\":\"r2\",\"claim\":\"c\",\"host\":\"codex\",\"sessionId\":\"s\",\"requestId\":\"q\",\"outcome\":\"COMPLETED\",\"exitCode\":0,\"terminal\":true,\"createdAt\":\"2026-12-06T00:00:00Z\"}\n",
                StandardCharsets.UTF_8);
            io.github.jaeseongs95.opermand.client.inbox.CompletionInbox inbox =
                new io.github.jaeseongs95.opermand.client.inbox.CompletionInbox(inboxFile, new JsonMapper(), java.time.Clock.systemUTC());
            assertThatThrownBy(() -> inbox.listPending("codex", "s"))
                .isInstanceOf(RuntimeException.class);
            Path trailInboxFile = tempDir.resolve("trail-inbox.jsonl");
            Files.writeString(trailInboxFile,
                "{\"receipt\":\"r1\",\"claim\":\"c\",\"host\":\"codex\",\"sessionId\":\"s\",\"requestId\":\"q\",\"outcome\":\"COMPLETED\",\"exitCode\":0,\"terminal\":true,\"createdAt\":\"2026-12-06T00:00:00Z\"} trailing\n",
                StandardCharsets.UTF_8);
            io.github.jaeseongs95.opermand.client.inbox.CompletionInbox trailInbox =
                new io.github.jaeseongs95.opermand.client.inbox.CompletionInbox(trailInboxFile, new JsonMapper(), java.time.Clock.systemUTC());
            assertThatThrownBy(() -> trailInbox.listPending("codex", "s"))
                .isInstanceOf(RuntimeException.class);
            // 6. ClientCommand 9-arg ctor uses strictJsonMapper and rejects duplicate-key COMPLETED (never reaches terminal)
            java.io.ByteArrayOutputStream outBuf = new java.io.ByteArrayOutputStream();
            java.io.ByteArrayOutputStream errBuf = new java.io.ByteArrayOutputStream();
            org.springframework.core.env.StandardEnvironment env = new org.springframework.core.env.StandardEnvironment();
            env.getPropertySources().remove(org.springframework.core.env.StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
            env.getPropertySources().remove(org.springframework.core.env.StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
            env.getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("test", Map.of("OPERMAND_DEVICE_TOKEN", "tok-secret-0123456789")));
            try (io.github.jaeseongs95.opermand.client.cli.ClientCommand cmd =
                     new io.github.jaeseongs95.opermand.client.cli.ClientCommand(
                         env, new JsonMapper(),
                         java.time.Clock.systemUTC(),
                         new java.io.PrintStream(outBuf, true, StandardCharsets.UTF_8),
                         new java.io.PrintStream(errBuf, true, StandardCharsets.UTF_8),
                         new java.io.ByteArrayInputStream(new byte[0]),
                         uploader, new io.github.jaeseongs95.opermand.domain.id.Sha256Digester(),
                         new io.github.jaeseongs95.opermand.client.autostart.ProcessCommandRunner())) {
                int rc = cmd.run(new String[]{"watch", "--origin", origin.toString(), "--token-env", "OPERMAND_DEVICE_TOKEN",
                    "--inbox", tempDir.resolve("obs-inbox.jsonl").toString(),
                    "--wait-timeout-ms", "100",
                    "--host", "codex", "--session", "s1", OP_ID});
                String watchOut = outBuf.toString(StandardCharsets.UTF_8);
                String watchErr = errBuf.toString(StandardCharsets.UTF_8);
                assertThat(rc).as("watch rc=%s out=%s err=%s", rc, watchOut, watchErr).isZero();
                assertThat(watchOut)
                    .contains("\"reachedTerminal\":false")
                    .contains("\"stopReason\":\"TIMEOUT\"")
                    .doesNotContain("\"COMPLETED\"");
            }
        } finally {
            server.stop(0);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1178")
    @Test
    @DisplayName("ClientHttpSupport rejects path-bearing origins and out-of-range TCP ports (0, 65536, 99999)")
    void rejectsPathOriginsAndInvalidTcpPorts() {
        io.github.jaeseongs95.opermand.client.ClientHttpSupport support =
            new io.github.jaeseongs95.opermand.client.ClientHttpSupport();
        for (String bad : List.of(
            "https://example.test/api",
            "https://example.test:0",
            "https://example.test:65536",
            "https://example.test:99999"
        )) {
            assertThatThrownBy(() -> support.parseHttpOrigin(bad))
                .as("parseHttpOrigin(%s)", bad)
                .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(support.parseHttpOrigin("https://example.test:443").getPort()).isEqualTo(443);
        assertThat(support.parseHttpOrigin("http://127.0.0.1:1").getPort()).isEqualTo(1);
        assertThat(support.parseHttpOrigin("https://example.test:65535").getPort()).isEqualTo(65535);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0502")
    @Test
    @DisplayName("Enforces strict origin parity, reserved/duplicate extra-header blocking, bounded response reads, and sanitized NETWORK_ERROR messages")
    void enforcesHttpOriginHeadersBoundsAndErrorSanitization() throws Exception {
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()) {
            HttpOperationObserver observer = new HttpOperationObserver(client, JSON);
            io.github.jaeseongs95.opermand.client.upload.HttpUploadTransport uploader =
                new io.github.jaeseongs95.opermand.client.upload.HttpUploadTransport(client, JSON);

            for (URI badOrigin : List.of(
                URI.create("https://user:pass@example.test"),
                URI.create("https://example.test?q=1"),
                URI.create("https://example.test#frag"),
                URI.create("https:///nohost")
            )) {
                assertThatThrownBy(() -> observer.observeById(badOrigin, "Bearer tok", OP_ID, 0L))
                    .as("observer reject %s", badOrigin)
                    .isInstanceOf(IllegalArgumentException.class);
                assertThatThrownBy(() -> uploader.stat(
                    badOrigin, "Bearer tok", io.github.jaeseongs95.opermand.domain.id.ArtifactUuid.parse("11111111-2222-4333-8444-555555555555")
                ))
                    .as("uploader reject %s", badOrigin)
                    .isInstanceOf(IllegalArgumentException.class);
            }

            for (String reserved : List.of("Authorization", "Host")) {
                HttpOperationObserver obsReserved = new HttpOperationObserver(client, JSON, _ -> Map.of(reserved, "override-val"));
                assertThatThrownBy(() -> obsReserved.observeById(URI.create("https://portal.example.test"), "Bearer tok", OP_ID, 0L))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Invalid HTTP header: " + reserved)
                    .hasMessageNotContaining("override-val");

                io.github.jaeseongs95.opermand.client.upload.HttpUploadTransport upReserved =
                    new io.github.jaeseongs95.opermand.client.upload.HttpUploadTransport(client, JSON, _ -> Map.of(reserved, "override-val"));
                assertThatThrownBy(() -> upReserved.stat(
                    URI.create("https://portal.example.test"), "Bearer tok",
                    io.github.jaeseongs95.opermand.domain.id.ArtifactUuid.parse("11111111-2222-4333-8444-555555555555")
                ))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Invalid HTTP header: " + reserved)
                    .hasMessageNotContaining("override-val");
            }

            // Case-insensitive duplicate extra headers rejected
            Map<String, String> dupHeaders = new java.util.LinkedHashMap<>();
            dupHeaders.put("X-Dup", "v1");
            dupHeaders.put("x-dup", "v2");
            HttpOperationObserver dupObs = new HttpOperationObserver(client, JSON, _ -> dupHeaders);
            assertThatThrownBy(() -> dupObs.observeById(URI.create("https://portal.example.test"), "Bearer tok", OP_ID, 0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Duplicate HTTP header");

            // Oversized HTTP response (> 1 MiB) is rejected by bounded BodySubscriber without OOM
            HttpServer bigServer = HttpServer.create(new InetSocketAddress(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), 0), 0);
            bigServer.createContext("/api/", exchange -> {
                byte[] oversized = new byte[1_048_576 + 1024];
                java.util.Arrays.fill(oversized, (byte) 'a');
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, oversized.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(oversized);
                } catch (IOException ignored) {
                    // Client cancels subscription immediately upon crossing the byte ceiling.
                } finally {
                    exchange.close();
                }
            });
            bigServer.start();
            try {
                URI bigOrigin = URI.create("http://127.0.0.1:" + bigServer.getAddress().getPort());
                assertThatThrownBy(() -> observer.observeById(bigOrigin, "Bearer tok", OP_ID, 100L))
                    .isInstanceOfSatisfying(OperationObserveException.class, ex -> {
                        assertThat(ex.errorCode()).isEqualTo("NETWORK_ERROR");
                        assertThat(ex.retryable()).isTrue();
                    });
            } finally {
                bigServer.stop(0);
            }
        }

        // NETWORK_ERROR message sanitizes Bearer secrets from IOException
        HttpOperationObserver sanitizingObs = createBearerSanitizingObserver();
        assertThatThrownBy(() -> sanitizingObs.observeById(URI.create("https://portal.example.test"), "Bearer tok", OP_ID, 0L))
            .isInstanceOfSatisfying(OperationObserveException.class, ex -> {
                assertThat(ex.errorCode()).isEqualTo("NETWORK_ERROR");
                assertThat(ex.retryable()).isTrue();
                assertThat(ex.getMessage()).doesNotContain("SECRET_NET_99");
            });
    }

    private static HttpOperationObserver createBearerSanitizingObserver() {
        HttpClient failingIoClient = new HttpClient() {
            @Override
            public <T> java.net.http.HttpResponse<T> send(
                java.net.http.HttpRequest request,
                java.net.http.HttpResponse.BodyHandler<T> responseBodyHandler
            ) throws IOException {
                throw new IOException("connect failed Authorization: Bearer SECRET_NET_99");
            }

            @Override
            public <T> java.util.concurrent.CompletableFuture<java.net.http.HttpResponse<T>> sendAsync(
                java.net.http.HttpRequest request,
                java.net.http.HttpResponse.BodyHandler<T> responseBodyHandler
            ) {
                throw new UnsupportedOperationException();
            }

            @Override
            public <T> java.util.concurrent.CompletableFuture<java.net.http.HttpResponse<T>> sendAsync(
                java.net.http.HttpRequest request,
                java.net.http.HttpResponse.BodyHandler<T> responseBodyHandler,
                java.net.http.HttpResponse.PushPromiseHandler<T> pushPromiseHandler
            ) {
                throw new UnsupportedOperationException();
            }

            @Override public java.util.Optional<java.net.CookieHandler> cookieHandler() { return java.util.Optional.empty(); }
            @Override public java.util.Optional<Duration> connectTimeout() { return java.util.Optional.empty(); }
            @Override public Redirect followRedirects() { return Redirect.NEVER; }
            @Override public java.util.Optional<java.net.ProxySelector> proxy() { return java.util.Optional.empty(); }
            @Override public javax.net.ssl.SSLContext sslContext() { return null; }
            @Override public javax.net.ssl.SSLParameters sslParameters() { return new javax.net.ssl.SSLParameters(); }
            @Override public java.util.Optional<java.net.Authenticator> authenticator() { return java.util.Optional.empty(); }
            @Override public Version version() { return Version.HTTP_1_1; }
            @Override public java.util.Optional<java.util.concurrent.Executor> executor() { return java.util.Optional.empty(); }
        };
        return new HttpOperationObserver(failingIoClient, JSON);
    }

    private static void reply(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        }
        exchange.close();
    }
}
