package io.github.jaeseongs95.opermand.client.upload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.jaeseongs95.opermand.domain.file.FileName;
import io.github.jaeseongs95.opermand.domain.id.ArtifactUuid;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("INT")
class ClientUploadServiceTest {

    private static final String UUID_TEXT = "12345678-1234-4234-8234-123456789abc";

    @VeridgerCase("SSH_PORTAL-TC-INT-0492")
    @Test
    @DisplayName("B-2a client upload streams chunks over HttpUploadTransport, verifies X-Chunk-SHA256, and confirms READY stat")
    void endToEndHttpUploadOverEmbeddedServer(@TempDir Path tempDir) throws Exception {
        Sha256Digester digester = new Sha256Digester();
        JsonMapper mapper = JsonMapper.builder().build();

        byte[] payload = "Opermand-client-staged-upload-bytes-1234567890".repeat(40).getBytes(StandardCharsets.UTF_8);
        Path uploadFile = tempDir.resolve("bundle.bin");
        Files.write(uploadFile, payload);

        AtomicReference<String> authSeen = new AtomicReference<>();
        AtomicReference<String> declaredSha = new AtomicReference<>();
        Map<Integer, byte[]> chunks = new ConcurrentHashMap<>();
        AtomicReference<String> state = new AtomicReference<>("STAGING");

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/api/artifacts", exchange -> handleArtifactExchange(
                exchange, mapper, digester, authSeen, declaredSha, chunks, state));
            server.start();

            URI origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            try (HttpClient httpClient = HttpClient.newHttpClient()) {
                HttpUploadTransport transport = new HttpUploadTransport(httpClient, mapper);
                ClientUploadService service = new ClientUploadService(transport, digester, 512);

                RequestKey opKey = new RequestKey("upload-test-key-0001");
                ClientUploadService.StagedUploadResult result = service.upload(origin, "Bearer tok-123", opKey, uploadFile);

                assertThat(result.uuid()).isEqualTo(ArtifactUuid.parse(UUID_TEXT));
                assertThat(result.size()).isEqualTo(payload.length);
                assertThat(result.sha256()).isEqualTo(digester.digest(payload));
                assertThat(authSeen.get()).isEqualTo("Bearer tok-123");
                assertThat(chunks.size()).isEqualTo((payload.length + 511) / 512);
            }
        } finally {
            server.stop(0);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0493")
    @Test
    @DisplayName("ClientUploadService and HttpUploadTransport reject non-regular files, bad chunk sizes, mismatched stats, and non-2xx responses")
    void validationAndErrorPaths(@TempDir Path tempDir) throws Exception {
        Sha256Digester digester = new Sha256Digester();
        JsonMapper mapper = JsonMapper.builder().build();
        ArtifactUuid uuid = ArtifactUuid.parse(UUID_TEXT);
        Path regular = tempDir.resolve("small.txt");
        Files.writeString(regular, "hello", StandardCharsets.UTF_8);

        UploadTransport mismatchUuid = new FixedStatusTransport(uuid, ArtifactUuid.parse("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"), "READY", 5, digester.digestUtf8("hello"));
        assertThatThrownBy(() -> new ClientUploadService(mismatchUuid, digester).upload(URI.create("https://approve.example.test"), "Bearer t", new RequestKey("upload-test-key-0002"), regular))
            .isInstanceOf(IllegalStateException.class);

        UploadTransport notReady = new FixedStatusTransport(uuid, uuid, "STAGING", 5, digester.digestUtf8("hello"));
        assertThatThrownBy(() -> new ClientUploadService(notReady, digester).upload(URI.create("https://approve.example.test"), "Bearer t", new RequestKey("upload-test-key-0003"), regular))
            .isInstanceOf(IllegalStateException.class);

        UploadTransport badBytes = new FixedStatusTransport(uuid, uuid, "READY", 4, digester.digestUtf8("hello"));
        assertThatThrownBy(() -> new ClientUploadService(badBytes, digester).upload(URI.create("https://approve.example.test"), "Bearer t", new RequestKey("upload-test-key-0004"), regular))
            .isInstanceOf(IllegalStateException.class);

        assertThatThrownBy(() -> new ClientUploadService(notReady, digester, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClientUploadService(notReady, digester).upload(URI.create("https://approve.example.test"), "Bearer t", new RequestKey("upload-test-key-0005"), tempDir))
            .isInstanceOf(IllegalArgumentException.class);

        try (HttpClient httpClient = HttpClient.newHttpClient()) {
            HttpUploadTransport transport = new HttpUploadTransport(httpClient, mapper);
            assertThatThrownBy(() -> transport.complete(URI.create("ftp://invalid"), "Bearer t", uuid))
                .isInstanceOf(IllegalArgumentException.class);

            HttpServer errorServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            try {
                errorServer.createContext("/api/artifacts", exchange -> {
                    byte[] resp = "{\"error\":\"denied\"}".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(403, resp.length);
                    exchange.getResponseBody().write(resp);
                    exchange.close();
                });
                errorServer.start();
                URI origin = URI.create("http://127.0.0.1:" + errorServer.getAddress().getPort());
                assertThatThrownBy(() -> transport.begin(origin, "Bearer t", new RequestKey("upload-test-key-0006"), new FileName("a.txt"), 5, digester.digestUtf8("hello")))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("403");
            } finally {
                errorServer.stop(0);
            }

            HttpServer badJsonServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            try {
                badJsonServer.createContext("/api/artifacts", exchange -> {
                    byte[] resp = "{\"chunkCount\":\"wrong\"}".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, resp.length);
                    exchange.getResponseBody().write(resp);
                    exchange.close();
                });
                badJsonServer.start();
                URI origin = URI.create("http://127.0.0.1:" + badJsonServer.getAddress().getPort());
                assertThatThrownBy(() -> transport.stat(origin, "Bearer t", uuid)).isInstanceOf(IllegalStateException.class);
                assertThatThrownBy(() -> transport.putChunk(origin, "Bearer t", uuid, 0, new byte[] {1, 2}, digester.digest(new byte[] {1, 2})))
                    .isInstanceOf(IllegalStateException.class);
            } finally {
                badJsonServer.stop(0);
            }
        }
        // Upload rejects POSIX symlinks, NTFS junctions, and mixed-slash UNC paths, and times out on stalled servers
        Path targetDir = Files.createDirectories(tempDir.resolve("real-upload-dir"));
        Path realFile = targetDir.resolve("payload.bin");
        Files.writeString(realFile, "payload", StandardCharsets.UTF_8);
        Path linkOrJunction = io.github.jaeseongs95.opermand.client.TestClientFsLinks.createDirectoryLink(
            tempDir.resolve("upload-link"), targetDir
        );
        try {
            assertThatThrownBy(() -> new ClientUploadService(notReady, digester)
                .upload(URI.create("https://approve.example.test"), "Bearer t", new RequestKey("upload-test-key-0007"), linkOrJunction.resolve("payload.bin")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Symbolic link or reparse point");
        } finally {
            Files.deleteIfExists(linkOrJunction);
        }
        assertThatThrownBy(() -> new ClientUploadService(notReady, digester)
            .upload(URI.create("https://approve.example.test"), "Bearer t", new RequestKey("upload-test-key-0008"), Path.of("\\/server/share/file.bin")))
            .isInstanceOf(IllegalArgumentException.class);

        try (java.net.ServerSocket stalled = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress());
             HttpClient shortClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()) {
            HttpUploadTransport shortTimeoutTransport = new HttpUploadTransport(
                shortClient,
                mapper,
                _ -> Map.of(),
                Duration.ofMillis(150)
            );
            URI stalledOrigin = URI.create("http://127.0.0.1:" + stalled.getLocalPort());
            assertThatThrownBy(() -> shortTimeoutTransport.stat(stalledOrigin, "Bearer t", uuid))
                .isInstanceOf(UncheckedIOException.class);
        }
    }

    private static void handleArtifactExchange(
        HttpExchange exchange,
        JsonMapper mapper,
        Sha256Digester digester,
        AtomicReference<String> authSeen,
        AtomicReference<String> declaredSha,
        Map<Integer, byte[]> chunks,
        AtomicReference<String> state
    ) throws IOException {
        authSeen.set(exchange.getRequestHeaders().getFirst("Authorization"));
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        byte[] reqBytes = exchange.getRequestBody().readAllBytes();

        String responseJson;
        if ("POST".equals(method) && "/api/artifacts".equals(path)) {
            JsonNode node = mapper.readTree(new String(reqBytes, StandardCharsets.UTF_8));
            declaredSha.set(node.get("sha256").asString());
            responseJson = mapper.writeValueAsString(Map.of("uuid", UUID_TEXT));
        } else if ("PUT".equals(method) && path.startsWith("/api/artifacts/" + UUID_TEXT + "/chunks/")) {
            int seq = Integer.parseInt(path.substring(("/api/artifacts/" + UUID_TEXT + "/chunks/").length()));
            String hdrSha = exchange.getRequestHeaders().getFirst("X-Chunk-SHA256");
            assertThat(digester.digest(reqBytes).hex()).isEqualTo(hdrSha);
            chunks.put(seq, reqBytes);
            long received = chunks.values().stream().mapToLong(b -> b.length).sum();
            responseJson = mapper.writeValueAsString(Map.of("uuid", UUID_TEXT, "sequence", chunks.size(), "received", received));
        } else if ("POST".equals(method) && ("/api/artifacts/" + UUID_TEXT + "/complete").equals(path)) {
            state.set("READY");
            responseJson = mapper.writeValueAsString(Map.of("uuid", UUID_TEXT));
        } else if ("GET".equals(method) && ("/api/artifacts/" + UUID_TEXT).equals(path)) {
            ByteArrayOutputStream assembled = new ByteArrayOutputStream();
            for (int i = 0; i < chunks.size(); i++) {
                assembled.write(chunks.get(i));
            }
            byte[] all = assembled.toByteArray();
            responseJson = mapper.writeValueAsString(Map.of(
                "uuid", UUID_TEXT,
                "state", state.get(),
                "size", all.length,
                "received", all.length,
                "sequence", chunks.size(),
                "sha256", digester.digest(all).hex()
            ));
        } else {
            exchange.sendResponseHeaders(404, 0);
            exchange.close();
            return;
        }

        byte[] resp = responseJson.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, resp.length);
        exchange.getResponseBody().write(resp);
        exchange.close();
    }

    private record FixedStatusTransport(
        ArtifactUuid beginUuid,
        ArtifactUuid completeUuid,
        String statusState,
        long statusReceived,
        Digest statusDigest
    ) implements UploadTransport {

        @Override
        public ArtifactUuid begin(URI adminOrigin, String authorizationHeader, RequestKey operationKey, FileName fileName, long size, Digest sha256) {
            return beginUuid;
        }

        @Override
        public ChunkAck putChunk(URI adminOrigin, String authorizationHeader, ArtifactUuid uuid, int sequence, byte[] bytes, Digest chunkSha256) {
            return new ChunkAck(uuid, sequence + 1, bytes.length);
        }

        @Override
        public ArtifactUuid complete(URI adminOrigin, String authorizationHeader, ArtifactUuid uuid) {
            return completeUuid;
        }

        @Override
        public StagedStatus stat(URI adminOrigin, String authorizationHeader, ArtifactUuid uuid) {
            return new StagedStatus(beginUuid, statusState, 5, statusReceived, statusDigest);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0494")
    @Test
    @DisplayName("ClientUploadService rejects oversized chunk sizes, status UUID or digest mismatch, and vanished source file")
    void clientUploadAdditionalBoundaries(@TempDir Path tempDir) throws Exception {
        Sha256Digester digester = new Sha256Digester();
        ArtifactUuid uuid = ArtifactUuid.parse(UUID_TEXT);
        ArtifactUuid otherUuid = ArtifactUuid.parse("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb");
        Path regular = tempDir.resolve("small.txt");
        Files.writeString(regular, "hello", StandardCharsets.UTF_8);

        UploadTransport statusUuidMismatch = new UploadTransport() {
            @Override
            public ArtifactUuid begin(URI adminOrigin, String authorizationHeader, RequestKey operationKey, FileName fileName, long size, Digest sha256) {
                return uuid;
            }

            @Override
            public ChunkAck putChunk(URI adminOrigin, String authorizationHeader, ArtifactUuid u, int seq, byte[] bytes, Digest chunkSha256) {
                return new ChunkAck(u, seq + 1, bytes.length);
            }

            @Override
            public ArtifactUuid complete(URI adminOrigin, String authorizationHeader, ArtifactUuid u) {
                return uuid;
            }

            @Override
            public StagedStatus stat(URI adminOrigin, String authorizationHeader, ArtifactUuid u) {
                return new StagedStatus(otherUuid, "READY", 5, 5, digester.digestUtf8("hello"));
            }
        };

        assertThatThrownBy(() -> new ClientUploadService(statusUuidMismatch, digester, ClientUploadService.DEFAULT_CHUNK_BYTES + 1))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("chunkSize");

        assertThatThrownBy(() -> new ClientUploadService(statusUuidMismatch, digester)
            .upload(URI.create("https://approve.example.test"), "Bearer t", new RequestKey("upload-test-key-0007"), regular))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("UUID mismatch");

        UploadTransport digestMismatch = new FixedStatusTransport(uuid, uuid, "READY", 5, digester.digestUtf8("world"));
        assertThatThrownBy(() -> new ClientUploadService(digestMismatch, digester)
            .upload(URI.create("https://approve.example.test"), "Bearer t", new RequestKey("upload-test-key-0008"), regular))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("digest");

        Path vanishing = tempDir.resolve("vanish.txt");
        Files.writeString(vanishing, "ephemeral", StandardCharsets.UTF_8);
        UploadTransport deletesBeforeChunks = new UploadTransport() {
            @Override
            public ArtifactUuid begin(URI adminOrigin, String authorizationHeader, RequestKey operationKey, FileName fileName, long size, Digest sha256) {
                try {
                    Files.delete(vanishing);
                } catch (IOException ex) {
                    throw new UncheckedIOException(ex);
                }
                return uuid;
            }

            @Override
            public ChunkAck putChunk(URI adminOrigin, String authorizationHeader, ArtifactUuid u, int seq, byte[] bytes, Digest chunkSha256) {
                return new ChunkAck(u, seq + 1, bytes.length);
            }

            @Override
            public ArtifactUuid complete(URI adminOrigin, String authorizationHeader, ArtifactUuid u) {
                return uuid;
            }

            @Override
            public StagedStatus stat(URI adminOrigin, String authorizationHeader, ArtifactUuid u) {
                return new StagedStatus(uuid, "READY", 9, 9, digester.digestUtf8("ephemeral"));
            }
        };
        assertThatThrownBy(() -> new ClientUploadService(deletesBeforeChunks, digester)
            .upload(URI.create("https://approve.example.test"), "Bearer t", new RequestKey("upload-test-key-0009"), vanishing))
            .isInstanceOf(UncheckedIOException.class)
            .hasMessageContaining("chunk upload");

        UploadTransport badAckUuid = new UploadTransport() {
            @Override
            public ArtifactUuid begin(URI adminOrigin, String authorizationHeader, RequestKey operationKey, FileName fileName, long size, Digest sha256) {
                return uuid;
            }

            @Override
            public ChunkAck putChunk(URI adminOrigin, String authorizationHeader, ArtifactUuid u, int seq, byte[] bytes, Digest chunkSha256) {
                return new ChunkAck(otherUuid, seq + 1, bytes.length);
            }

            @Override
            public ArtifactUuid complete(URI adminOrigin, String authorizationHeader, ArtifactUuid u) {
                return uuid;
            }

            @Override
            public StagedStatus stat(URI adminOrigin, String authorizationHeader, ArtifactUuid u) {
                return new StagedStatus(uuid, "READY", 5, 5, digester.digestUtf8("hello"));
            }
        };
        assertThatThrownBy(() -> new ClientUploadService(badAckUuid, digester)
            .upload(URI.create("https://approve.example.test"), "Bearer t", new RequestKey("upload-test-key-0010"), regular))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("acknowledgment UUID mismatch");

        UploadTransport badAckBytes = new UploadTransport() {
            @Override
            public ArtifactUuid begin(URI adminOrigin, String authorizationHeader, RequestKey operationKey, FileName fileName, long size, Digest sha256) {
                return uuid;
            }

            @Override
            public ChunkAck putChunk(URI adminOrigin, String authorizationHeader, ArtifactUuid u, int seq, byte[] bytes, Digest chunkSha256) {
                return new ChunkAck(u, seq + 1, bytes.length - 1);
            }

            @Override
            public ArtifactUuid complete(URI adminOrigin, String authorizationHeader, ArtifactUuid u) {
                return uuid;
            }

            @Override
            public StagedStatus stat(URI adminOrigin, String authorizationHeader, ArtifactUuid u) {
                return new StagedStatus(uuid, "READY", 5, 5, digester.digestUtf8("hello"));
            }
        };
        assertThatThrownBy(() -> new ClientUploadService(badAckBytes, digester)
            .upload(URI.create("https://approve.example.test"), "Bearer t", new RequestKey("upload-test-key-0011"), regular))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("acknowledgment count or byte total mismatch");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0495")
    @Test
    @DisplayName("HttpUploadTransport handles https origin, IO and interrupt failures, 1xx status, invalid JSON, and typed field errors")
    void httpUploadTransportErrorAndFieldValidation() {
        Sha256Digester digester = new Sha256Digester();
        JsonMapper mapper = JsonMapper.builder().build();
        ArtifactUuid uuid = ArtifactUuid.parse(UUID_TEXT);
        URI httpsOrigin = URI.create("https://portal.example.test");
        byte[] chunk = new byte[] {1, 2, 3};
        Digest chunkDigest = digester.digest(chunk);

        HttpUploadTransport okHttps = new HttpUploadTransport(new StubHttpClient((req) -> stubResponse(req, 200, "{\"uuid\":\"" + UUID_TEXT + "\"}")), mapper);
        assertThat(okHttps.complete(httpsOrigin, "Bearer tok", uuid)).isEqualTo(uuid);

        // Control characters in Authorization header are rejected without echoing the token value
        String badAuth = "Bearer SECRET_UPLOAD_TOKEN_42\r\nX-Evil: 1";
        assertThatThrownBy(() -> okHttps.complete(httpsOrigin, badAuth, uuid))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageNotContaining("SECRET_UPLOAD_TOKEN_42")
            .hasMessageNotContaining("X-Evil");
        assertThatThrownBy(() -> okHttps.stat(httpsOrigin, badAuth, uuid))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageNotContaining("SECRET_UPLOAD_TOKEN_42");
        assertThatThrownBy(() -> okHttps.putChunk(httpsOrigin, badAuth, uuid, 0, chunk, chunkDigest))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageNotContaining("SECRET_UPLOAD_TOKEN_42");

        HttpUploadTransport ioFail = new HttpUploadTransport(new StubHttpClient((_) -> {
            throw new IOException("connection reset");
        }), mapper);
        assertThatThrownBy(() -> ioFail.complete(httpsOrigin, "Bearer tok", uuid))
            .isInstanceOf(UncheckedIOException.class)
            .hasMessageContaining("Upload HTTP request failed");

        HttpUploadTransport interrupted = new HttpUploadTransport(new StubHttpClient((_) -> {
            throw new InterruptedException("cancelled");
        }), mapper);
        try {
            assertThatThrownBy(() -> interrupted.complete(httpsOrigin, "Bearer tok", uuid))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("interrupted");
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            boolean _ = Thread.interrupted();
        }

        HttpUploadTransport status199 = new HttpUploadTransport(new StubHttpClient((req) -> stubResponse(req, 199, "{}")), mapper);
        assertThatThrownBy(() -> status199.complete(httpsOrigin, "Bearer tok", uuid))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("199");

        HttpUploadTransport invalidJson = new HttpUploadTransport(new StubHttpClient((req) -> stubResponse(req, 200, "{not-valid-json")), mapper);
        assertThatThrownBy(() -> invalidJson.complete(httpsOrigin, "Bearer tok", uuid))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Invalid JSON");

        HttpUploadTransport nonStringUuid = new HttpUploadTransport(new StubHttpClient((req) -> stubResponse(req, 200, "{\"uuid\":123}")), mapper);
        assertThatThrownBy(() -> nonStringUuid.complete(httpsOrigin, "Bearer tok", uuid))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Missing string field 'uuid'");

        HttpUploadTransport missingSequence = new HttpUploadTransport(new StubHttpClient((req) -> stubResponse(req, 200, "{\"uuid\":\"" + UUID_TEXT + "\"}")), mapper);
        assertThatThrownBy(() -> missingSequence.putChunk(httpsOrigin, "Bearer tok", uuid, 0, chunk, chunkDigest))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Missing integer field 'sequence'");

        HttpUploadTransport nonIntSequence = new HttpUploadTransport(new StubHttpClient((req) -> stubResponse(req, 200, "{\"uuid\":\"" + UUID_TEXT + "\",\"sequence\":\"bad\"}")), mapper);
        assertThatThrownBy(() -> nonIntSequence.putChunk(httpsOrigin, "Bearer tok", uuid, 0, chunk, chunkDigest))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Missing integer field 'sequence'");

        HttpUploadTransport missingReceived = new HttpUploadTransport(new StubHttpClient((req) -> stubResponse(req, 200, "{\"uuid\":\"" + UUID_TEXT + "\",\"sequence\":1}")), mapper);
        assertThatThrownBy(() -> missingReceived.putChunk(httpsOrigin, "Bearer tok", uuid, 0, chunk, chunkDigest))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Missing integer field 'received'");

        HttpUploadTransport nonLongReceived = new HttpUploadTransport(new StubHttpClient((req) -> stubResponse(req, 200, "{\"uuid\":\"" + UUID_TEXT + "\",\"sequence\":1,\"received\":\"bad\"}")), mapper);
        assertThatThrownBy(() -> nonLongReceived.putChunk(httpsOrigin, "Bearer tok", uuid, 0, chunk, chunkDigest))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Missing integer field 'received'");
    }

    @FunctionalInterface
    private interface SendHandler {
        HttpResponse<String> handle(HttpRequest request) throws IOException, InterruptedException;
    }

    private static <T> HttpResponse<T> stubResponse(HttpRequest request, int status, T body) {
        return new HttpResponse<>() {
            @Override
            public int statusCode() {
                return status;
            }

            @Override
            public HttpRequest request() {
                return request;
            }

            @Override
            public Optional<HttpResponse<T>> previousResponse() {
                return Optional.empty();
            }

            @Override
            public HttpHeaders headers() {
                return HttpHeaders.of(Map.of(), (_, _) -> true);
            }

            @Override
            public T body() {
                return body;
            }

            @Override
            public Optional<SSLSession> sslSession() {
                return Optional.empty();
            }

            @Override
            public URI uri() {
                return request.uri();
            }

            @Override
            public HttpClient.Version version() {
                return HttpClient.Version.HTTP_1_1;
            }
        };
    }

    private static final class StubHttpClient extends HttpClient {
        private final SendHandler handler;

        private StubHttpClient(SendHandler handler) {
            this.handler = handler;
        }

        @Override
        public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> responseBodyHandler)
            throws IOException, InterruptedException {
            HttpResponse<String> raw = handler.handle(request);
            HttpResponse.ResponseInfo info = new HttpResponse.ResponseInfo() {
                @Override
                public int statusCode() {
                    return raw.statusCode();
                }

                @Override
                public HttpHeaders headers() {
                    return raw.headers();
                }

                @Override
                public Version version() {
                    return raw.version();
                }
            };
            HttpResponse.BodySubscriber<T> subscriber = responseBodyHandler.apply(info);
            subscriber.onSubscribe(new Flow.Subscription() {
                @Override
                public void request(long n) {
                    // Immediate synchronous delivery in test stub.
                }

                @Override
                public void cancel() {
                    // No-op in test stub.
                }
            });
            subscriber.onNext(List.of(ByteBuffer.wrap(raw.body().getBytes(StandardCharsets.UTF_8))));
            subscriber.onComplete();
            return stubResponse(request, raw.statusCode(), subscriber.getBody().toCompletableFuture().join());
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> responseBodyHandler) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(
            HttpRequest request,
            HttpResponse.BodyHandler<T> responseBodyHandler,
            HttpResponse.PushPromiseHandler<T> pushPromiseHandler
        ) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<CookieHandler> cookieHandler() {
            return Optional.empty();
        }

        @Override
        public Optional<Duration> connectTimeout() {
            return Optional.empty();
        }

        @Override
        public Redirect followRedirects() {
            return Redirect.NEVER;
        }

        @Override
        public Optional<ProxySelector> proxy() {
            return Optional.empty();
        }

        @Override
        public SSLContext sslContext() {
            return null;
        }

        @Override
        public SSLParameters sslParameters() {
            return new SSLParameters();
        }

        @Override
        public Optional<Authenticator> authenticator() {
            return Optional.empty();
        }

        @Override
        public Version version() {
            return Version.HTTP_1_1;
        }

        @Override
        public Optional<Executor> executor() {
            return Optional.empty();
        }
    }
}
