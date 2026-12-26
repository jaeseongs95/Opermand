package io.github.jaeseongs95.opermand.server.usecase;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.device.DeviceTokenService;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.server.AdminWebConfiguration;
import io.github.jaeseongs95.opermand.server.McpWebConfiguration;
import io.github.jaeseongs95.opermand.server.PortalServerApplication;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * End-to-end HTTP integration test verifying the staged artifact chunked upload wire contract
 * against a live {@link PortalServerApplication} {@code /api/artifacts} endpoint using a real device token.
 */
@VeridgerKind("E2E")
class ClientStagedUploadIntegrationTest {

    private static final String PROFILES_TOML = """
        [[profiles]]
        name = "alpha_ro"
        host = "alpha.internal"
        port = 22
        user = "ops"
        auth = "password"
        trustedHostKey = "SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"
        readOnly = true

        [[profiles]]
        name = "alpha_rw"
        host = "alpha.internal"
        port = 22
        user = "ops"
        auth = "password"
        trustedHostKey = "SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"
        readOnly = false
        """;

    @VeridgerCase("SSH_PORTAL-TC-E2E-0007")
    @Test
    @DisplayName("Staged upload HTTP contract round-trips multi-chunk upload, complete, and stat against live StagedFileAdminController")
    void clientUploadRoundTripsAgainstRealServer(@TempDir Path root) throws Exception {
        Path dataDir = root.resolve("data");
        Path profiles = Files.writeString(root.resolve("profiles.toml"), PROFILES_TOML, StandardCharsets.UTF_8);

        Map<String, Object> props = new LinkedHashMap<>();
        props.put("bridge.data.dir", dataDir.toString());
        props.put("bridge.config.path", profiles.toString());
        props.put("bridge.mcp.token", "mcp-integration-secret-01");
        props.put("bridge.admin.token", "adm-integration-secret-01");
        props.put("bridge.admin.auth.mode", "token");
        props.put("bridge.targets", "[{\"id\":\"alpha\",\"readProfile\":\"alpha_ro\",\"writeProfile\":\"alpha_rw\"}]");
        props.put("spring.datasource.url", "jdbc:h2:mem:client_upload_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        props.put("spring.datasource.username", "sa");
        props.put("spring.datasource.password", "");

        try (PortalServerApplication.RunningPortal portal = new PortalServerApplication().start(
            new String[0],
            props,
            Map.of(McpWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
            Map.of(AdminWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
            new Class<?>[0],
            new Class<?>[0]
        )) {
            DeviceTokenService deviceTokenService = portal.parent().getBean(DeviceTokenService.class);
            String rawDeviceToken = deviceTokenService.issue("integration-workstation", "owner-token").token();

            byte[] payload = "Opermand-real-http-staged-artifact-payload-0123456789".repeat(25).getBytes(StandardCharsets.UTF_8);
            Sha256Digester digester = new Sha256Digester();
            String totalSha256 = digester.digest(payload).hex();
            JsonMapper json = JsonMapper.builder().build();
            String auth = "Bearer " + rawDeviceToken;
            URI origin = URI.create("http://127.0.0.1:" + portal.adminPort());

            try (HttpClient http = HttpClient.newHttpClient()) {
                // 1. POST /api/artifacts (begin)
                String beginBody = json.writeValueAsString(Map.of(
                    "operationKey", "client-it-upload-key-01",
                    "fileName", "artifact.tar",
                    "size", payload.length,
                    "sha256", totalSha256
                ));
                var beginRes = http.send(
                    java.net.http.HttpRequest.newBuilder(origin.resolve("/api/artifacts"))
                        .header("Authorization", auth)
                        .header("Content-Type", "application/json")
                        .POST(java.net.http.HttpRequest.BodyPublishers.ofString(beginBody, StandardCharsets.UTF_8))
                        .build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)
                );
                assertThat(beginRes.statusCode()).isBetween(200, 299);
                JsonNode beginJson = json.readTree(beginRes.body());
                String uuid = beginJson.path("uuid").asString();
                assertThat(uuid).isNotBlank();

                // 2. PUT /api/artifacts/{uuid}/chunks/{sequence} (multi-chunk using exact X-Chunk-SHA256 & response keys)
                int chunkSize = 256;
                long totalReceived = 0L;
                int seq = 0;
                for (int offset = 0; offset < payload.length; offset += chunkSize) {
                    int end = Math.min(payload.length, offset + chunkSize);
                    byte[] chunk = Arrays.copyOfRange(payload, offset, end);
                    String chunkHash = digester.digest(chunk).hex();
                    var chunkRes = http.send(
                        java.net.http.HttpRequest.newBuilder(origin.resolve("/api/artifacts/" + uuid + "/chunks/" + seq))
                            .header("Authorization", auth)
                            .header("Content-Type", "application/octet-stream")
                            .header("X-Chunk-SHA256", chunkHash)
                            .PUT(java.net.http.HttpRequest.BodyPublishers.ofByteArray(chunk))
                            .build(),
                        java.net.http.HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)
                    );
                    assertThat(chunkRes.statusCode()).isBetween(200, 299);
                    JsonNode chunkJson = json.readTree(chunkRes.body());
                    totalReceived += chunk.length;
                    assertThat(chunkJson.path("uuid").asString()).isEqualTo(uuid);
                    assertThat(chunkJson.path("sequence").asInt()).isEqualTo(seq + 1);
                    assertThat(chunkJson.path("received").asLong()).isEqualTo(totalReceived);
                    seq++;
                }

                // 3. POST /api/artifacts/{uuid}/complete
                var completeRes = http.send(
                    java.net.http.HttpRequest.newBuilder(origin.resolve("/api/artifacts/" + uuid + "/complete"))
                        .header("Authorization", auth)
                        .header("Content-Type", "application/json")
                        .POST(java.net.http.HttpRequest.BodyPublishers.ofString("{}", StandardCharsets.UTF_8))
                        .build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)
                );
                assertThat(completeRes.statusCode()).isBetween(200, 299);
                assertThat(json.readTree(completeRes.body()).path("uuid").asString()).isEqualTo(uuid);

                // 4. GET /api/artifacts/{uuid} (stat)
                var statRes = http.send(
                    java.net.http.HttpRequest.newBuilder(origin.resolve("/api/artifacts/" + uuid))
                        .header("Authorization", auth)
                        .GET()
                        .build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)
                );
                assertThat(statRes.statusCode()).isEqualTo(200);
                JsonNode statJson = json.readTree(statRes.body());
                assertThat(statJson.path("uuid").asString()).isEqualTo(uuid);
                assertThat(statJson.path("state").asString()).isEqualTo("ready");
                assertThat(statJson.path("size").asLong()).isEqualTo(payload.length);
                assertThat(statJson.path("received").asLong()).isEqualTo(payload.length);
                assertThat(statJson.path("sha256").asString()).isEqualTo(totalSha256);
            }
        }
    }
}
