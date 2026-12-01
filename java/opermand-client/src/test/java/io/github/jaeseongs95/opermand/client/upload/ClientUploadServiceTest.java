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
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class ClientUploadServiceTest {

    private static final String UUID_TEXT = "12345678-1234-4234-8234-123456789abc";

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
            HttpUploadTransport transport = new HttpUploadTransport(HttpClient.newHttpClient(), mapper);
            ClientUploadService service = new ClientUploadService(transport, digester, 512);

            RequestKey opKey = new RequestKey("upload-test-key-0001");
            ClientUploadService.StagedUploadResult result = service.upload(origin, "Bearer tok-123", opKey, uploadFile);

            assertThat(result.uuid()).isEqualTo(ArtifactUuid.parse(UUID_TEXT));
            assertThat(result.size()).isEqualTo(payload.length);
            assertThat(result.sha256()).isEqualTo(digester.digest(payload));
            assertThat(authSeen.get()).isEqualTo("Bearer tok-123");
            assertThat(chunks.size()).isEqualTo((payload.length + 511) / 512);
        } finally {
            server.stop(0);
        }
    }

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

        HttpUploadTransport transport = new HttpUploadTransport(HttpClient.newHttpClient(), mapper);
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
            responseJson = mapper.writeValueAsString(Map.of("uuid", UUID_TEXT, "chunkCount", chunks.size(), "receivedBytes", received));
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
                "receivedBytes", all.length,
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

    private static final class FixedStatusTransport implements UploadTransport {

        private final ArtifactUuid beginUuid;
        private final ArtifactUuid completeUuid;
        private final String statusState;
        private final long statusReceived;
        private final Digest statusDigest;

        private FixedStatusTransport(ArtifactUuid beginUuid, ArtifactUuid completeUuid, String statusState, long statusReceived, Digest statusDigest) {
            this.beginUuid = beginUuid;
            this.completeUuid = completeUuid;
            this.statusState = statusState;
            this.statusReceived = statusReceived;
            this.statusDigest = statusDigest;
        }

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
}
