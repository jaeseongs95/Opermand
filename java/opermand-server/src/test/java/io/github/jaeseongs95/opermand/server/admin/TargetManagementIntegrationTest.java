package io.github.jaeseongs95.opermand.server.admin;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.remote.CredentialLookup;
import io.github.jaeseongs95.opermand.app.remote.ProfileLookup;
import io.github.jaeseongs95.opermand.app.remote.ProfileSource;
import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.app.remote.SshCredential;
import io.github.jaeseongs95.opermand.app.remote.SshCredentialSource;
import io.github.jaeseongs95.opermand.app.target.TargetSource;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.TargetLookup;
import io.github.jaeseongs95.opermand.server.AdminWebConfiguration;
import io.github.jaeseongs95.opermand.server.McpWebConfiguration;
import io.github.jaeseongs95.opermand.server.PortalServerApplication;
import io.github.jaeseongs95.opermand.ssh.hostkey.HostKeyFingerprint;
import io.github.jaeseongs95.opermand.ssh.testkit.EmbeddedSshServer;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Full two-port server integration test for dynamic target management:
 * RBAC enforcement (viewer/operator 403, owner 200/201), live hot-reload without restart,
 * write-only encrypted secret resolution, real SSH connection probing, persistence across restart,
 * and clean detachment + secret file cleanup.
 */
@VeridgerKind("INT")
class TargetManagementIntegrationTest {

    private static final String MCP_TOKEN = "mcp-target-manage-it-token";
    private static final String ADMIN_TOKEN = "adm-target-manage-it-token";
    private static final String VIEWER_TOKEN = "view-target-manage-it-token";
    private static final String OPERATOR_TOKEN = "op-target-manage-it-token";
    private static final String ADMIN_ORIGIN = "https://admin.opermand.test";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static final String BOOTSTRAP_PROFILES_TOML = """
        [[profiles]]
        name = "seed_ro"
        host = "seed.internal"
        port = 22
        user = "ops"
        auth = "password"
        trustedHostKey = "SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"
        readOnly = true

        [[profiles]]
        name = "seed_rw"
        host = "seed.internal"
        port = 22
        user = "ops"
        auth = "password"
        trustedHostKey = "SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"
        readOnly = false
        """;

    private record Reply(int status, String body) {
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1014")
    @Test
    @DisplayName("attaches, tests real SSH connection, toggles, persists across restart, and detaches cleanly without restart")
    void endToEndDynamicTargetLifecycleAndRestartPersistence(@TempDir Path root) throws Exception {
        Path dataDir = root.resolve("data");
        Path profiles = Files.writeString(root.resolve("profiles.toml"), BOOTSTRAP_PROFILES_TOML, StandardCharsets.UTF_8);
        String dbUrl = "jdbc:h2:mem:target_manage_it_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";

        try (EmbeddedSshServer ssh = EmbeddedSshServer.builder().password("deploy", "ui-pass-123").start()) {
            String pin = HostKeyFingerprint.of(ssh.hostPublicKey()).text();

            try (PortalServerApplication.RunningPortal portal = new PortalServerApplication().start(
                new String[0],
                baseProps(dataDir, profiles, dbUrl, "[{\"id\":\"seed\",\"readProfile\":\"seed_ro\",\"writeProfile\":\"seed_rw\"}]"),
                Map.of(McpWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
                Map.of(AdminWebConfiguration.PORT_OVERRIDE_PROPERTY, 0)
            )) {
                RestClient admin = RestClient.builder().baseUrl("http://127.0.0.1:" + portal.adminPort()).build();

                // Viewer and Operator are blocked (403); Owner is allowed (200)
                assertThat(send(admin, "GET", "/api/targets/manage", "Bearer " + VIEWER_TOKEN, null).status()).isEqualTo(403);
                assertThat(send(admin, "GET", "/api/targets/manage", "Bearer " + OPERATOR_TOKEN, null).status()).isEqualTo(403);

                Reply initial = send(admin, "GET", "/api/targets/manage", "Bearer " + ADMIN_TOKEN, null);
                assertThat(initial.status()).isEqualTo(200);
                JsonNode initialJson = MAPPER.readTree(initial.body());
                assertThat(initialJson.path("version").asLong()).isEqualTo(1L);
                assertThat(initialJson.path("targets").size()).isEqualTo(1);

                // Attach new direct server with write-only password pointing to real EmbeddedSshServer
                String attachPayload = """
                    {
                      "expectedVersion": 1,
                      "targetId": "live-node",
                      "displayName": "Live SSH Node",
                      "os": "linux",
                      "enabled": true,
                      "profileMode": "direct",
                      "host": "127.0.0.1",
                      "port": %d,
                      "user": "deploy",
                      "trustedHostKey": "%s",
                      "auth": "password",
                      "password": "ui-pass-123",
                      "allowedRoot": "/srv"
                    }
                    """.formatted(ssh.port(), pin);
                Reply attachReply = send(admin, "POST", "/api/targets/manage", "Bearer " + ADMIN_TOKEN, attachPayload);
                assertThat(attachReply.status()).isEqualTo(201);
                assertThat(attachReply.body()).doesNotContain("ui-pass-123");
                JsonNode attachJson = MAPPER.readTree(attachReply.body());
                assertThat(attachJson.path("version").asLong()).isEqualTo(2L);
                assertThat(attachJson.path("target").path("hasStoredPassword").asBoolean()).isTrue();

                // Immediate live hot-reload check across HTTP /api/targets, TargetSource, ProfileSource, SshCredentialSource
                Reply targetsReply = send(admin, "GET", "/api/targets", "Bearer " + ADMIN_TOKEN, null);
                assertThat(targetsReply.status()).isEqualTo(200);
                assertThat(targetsReply.body()).contains("live-node").doesNotContain("ui-pass-123");

                TargetSource targetSource = portal.parent().getBean(TargetSource.class);
                ProfileSource profileSource = portal.parent().getBean(ProfileSource.class);
                SshCredentialSource credSource = portal.parent().getBean(SshCredentialSource.class);
                assertThat(targetSource.lookup(new TargetId("live-node"))).isInstanceOf(TargetLookup.Found.class);
                ProfileLookup rwProfile = profileSource.lookup(new ProfileAlias("live-node_rw"));
                assertThat(rwProfile).isInstanceOf(ProfileLookup.Found.class);
                CredentialLookup cred = credSource.resolve(new ProfileAlias("live-node_rw"), ((ProfileLookup.Found) rwProfile).profile());
                assertThat(cred).isEqualTo(new CredentialLookup.Resolved(new SshCredential.Password(SecretValue.of("ui-pass-123"))));

                // Real SSH handshake probe via POST /api/targets/manage/live-node/test
                Reply testReply = send(admin, "POST", "/api/targets/manage/live-node/test", "Bearer " + ADMIN_TOKEN, "{}");
                assertThat(testReply.status()).isEqualTo(200);
                JsonNode testJson = MAPPER.readTree(testReply.body());
                assertThat(testJson.path("reachable").asBoolean()).isTrue();
                assertThat(testJson.path("statusCode").asString()).isEqualTo("REACHABLE");

                // Disable live-node via PUT
                String togglePayload = """
                    {
                      "expectedVersion": 2,
                      "displayName": "Live SSH Node",
                      "os": "linux",
                      "enabled": false,
                      "profileMode": "direct",
                      "host": "127.0.0.1",
                      "port": %d,
                      "user": "deploy",
                      "trustedHostKey": "%s",
                      "auth": "password",
                      "passwordAction": "keep",
                      "allowedRoot": "/srv"
                    }
                    """.formatted(ssh.port(), pin);
                Reply disableReply = send(admin, "PUT", "/api/targets/manage/live-node", "Bearer " + ADMIN_TOKEN, togglePayload);
                assertThat(disableReply.status()).isEqualTo(200);
                assertThat(targetSource.lookup(new TargetId("live-node"))).isInstanceOf(TargetLookup.Disabled.class);
            }

            // Simulate full server restart with EMPTY BRIDGE_TARGETS: live-node must persist from DB!
            try (PortalServerApplication.RunningPortal restarted = new PortalServerApplication().start(
                new String[0],
                baseProps(dataDir, profiles, dbUrl, "[]"),
                Map.of(McpWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
                Map.of(AdminWebConfiguration.PORT_OVERRIDE_PROPERTY, 0)
            )) {
                RestClient admin = RestClient.builder().baseUrl("http://127.0.0.1:" + restarted.adminPort()).build();
                TargetSource targetSource = restarted.parent().getBean(TargetSource.class);
                assertThat(targetSource.lookup(new TargetId("live-node"))).isInstanceOf(TargetLookup.Disabled.class);

                // Verify encrypted secret files exist under data/target-secrets
                Path secretFolder = dataDir.resolve("target-secrets");
                try (Stream<Path> files = Files.list(secretFolder)) {
                    assertThat(files.filter(p -> p.getFileName().toString().endsWith(".enc")).count()).isEqualTo(2L);
                }

                // Detach live-node -> gone from live registry AND encrypted secrets deleted
                Reply detachReply = send(admin, "DELETE", "/api/targets/manage/live-node?expectedVersion=3", "Bearer " + ADMIN_TOKEN, null);
                assertThat(detachReply.status()).isEqualTo(200);
                assertThat(targetSource.lookup(new TargetId("live-node"))).isInstanceOf(TargetLookup.NotRegistered.class);
                try (Stream<Path> files = Files.list(secretFolder)) {
                    assertThat(files.filter(p -> p.getFileName().toString().endsWith(".enc")).count()).isZero();
                }
            }
        }
    }

    private static Reply send(RestClient client, String method, String path, String auth, String jsonBody) {
        if ("GET".equals(method)) {
            return client.get().uri(path).header(HttpHeaders.AUTHORIZATION, auth)
                .exchange((_, res) -> new Reply(res.getStatusCode().value(), new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8)), true);
        }
        if ("DELETE".equals(method)) {
            return client.delete().uri(path).header(HttpHeaders.AUTHORIZATION, auth)
                .exchange((_, res) -> new Reply(res.getStatusCode().value(), new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8)), true);
        }
        if ("PUT".equals(method)) {
            return client.put().uri(path).header(HttpHeaders.AUTHORIZATION, auth)
                .contentType(MediaType.APPLICATION_JSON).body(jsonBody)
                .exchange((_, res) -> new Reply(res.getStatusCode().value(), new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8)), true);
        }
        return client.post().uri(path).header(HttpHeaders.AUTHORIZATION, auth)
            .contentType(MediaType.APPLICATION_JSON).body(jsonBody != null ? jsonBody : "{}")
            .exchange((_, res) -> new Reply(res.getStatusCode().value(), new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8)), true);
    }

    private static Map<String, Object> baseProps(Path dataDir, Path profiles, String dbUrl, String targetsJson) {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("bridge.data.dir", dataDir.toString());
        props.put("bridge.config.path", profiles.toString());
        props.put("bridge.targets", targetsJson);
        props.put("bridge.mcp.token", MCP_TOKEN);
        props.put("bridge.admin.token", ADMIN_TOKEN);
        props.put("bridge.viewer.token", VIEWER_TOKEN);
        props.put("bridge.operator.token", OPERATOR_TOKEN);
        props.put("bridge.admin.origin", ADMIN_ORIGIN);
        props.put("bridge.admin.auth.mode", "token");
        props.put("spring.datasource.url", dbUrl);
        props.put("spring.datasource.username", "sa");
        props.put("spring.datasource.password", "");
        return props;
    }
}
