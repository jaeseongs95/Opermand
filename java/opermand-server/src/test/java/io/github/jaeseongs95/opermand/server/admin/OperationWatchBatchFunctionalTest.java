package io.github.jaeseongs95.opermand.server.admin;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.capacity.ConfiguredTargets;
import io.github.jaeseongs95.opermand.app.event.ChangeWaiters;
import io.github.jaeseongs95.opermand.app.operation.OperationIntake;
import io.github.jaeseongs95.opermand.app.target.TargetSource;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.operation.CommandInput;
import io.github.jaeseongs95.opermand.domain.operation.ConflictKey;
import io.github.jaeseongs95.opermand.domain.operation.Deadline;
import io.github.jaeseongs95.opermand.domain.operation.NewOperation;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.domain.target.TargetLookup;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.server.AdminWebConfiguration;
import io.github.jaeseongs95.opermand.server.McpWebConfiguration;
import io.github.jaeseongs95.opermand.server.PortalServerApplication;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("INT")
class OperationWatchBatchFunctionalTest {

    private static final String MCP_TOKEN = "mcp-watch-func-token";
    private static final String ADMIN_TOKEN = "admin-watch-func-token";
    private static final String ADMIN_ORIGIN = "https://admin.opermand.test";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static final String PROFILES_TOML = """
        [[profiles]]
        name = "stub_ro"
        host = "stub.internal"
        port = 22
        user = "ops"
        auth = "password"
        trustedHostKey = "SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"
        readOnly = true

        [[profiles]]
        name = "stub_rw"
        host = "stub.internal"
        port = 22
        user = "ops"
        auth = "password"
        trustedHostKey = "SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"
        readOnly = false
        """;

    private static final String TARGETS_JSON = """
        [
          { "id": "default", "displayName": "Stub", "readProfile": "stub_ro", "writeProfile": "stub_rw", "os": "linux" }
        ]
        """;

    private record Reply(int status, HttpHeaders headers, String body) {
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1013")
    @Test
    @DisplayName("POST /api/operations/watch wakes asynchronously on deny, enforces Cache-Control: no-store, and blocks revoked device tokens on wake")
    void batchWatchWakesOnDenyAndEnforcesRevocation(@TempDir Path root) throws Exception {
        Path dataDir = root.resolve("data");
        Path profiles = Files.writeString(root.resolve("profiles.toml"), PROFILES_TOML, StandardCharsets.UTF_8);

        PortalServerApplication app = new PortalServerApplication();
        try (PortalServerApplication.RunningPortal portal = app.start(
            new String[0],
            baseProps(dataDir, profiles),
            Map.of(McpWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
            Map.of(AdminWebConfiguration.PORT_OVERRIDE_PROPERTY, 0)
        )) {
            RestClient http = RestClient.create("http://127.0.0.1:" + portal.adminPort());
            String ownerAuth = "Bearer " + ADMIN_TOKEN;

            OperationIntake intake = portal.parent().getBean(OperationIntake.class);
            Digester digester = portal.parent().getBean(Digester.class);
            ConfiguredTargets configuredTargets = portal.parent().getBean(ConfiguredTargets.class);
            TargetSource targetSource = portal.parent().getBean(TargetSource.class);
            Target target = configuredTargets.entries().getFirst();
            ResolvedTarget resolved = ((TargetLookup.Found) targetSource.lookup(target.id())).target();

            // 1. Issue a device token for capability-scoped batch watching.
            Reply issued = postJson(http, "/api/devices", ownerAuth, "{\"name\":\"watch-daemon\"}");
            assertThat(issued.status()).isEqualTo(201);
            JsonNode issuedJson = MAPPER.readTree(issued.body());
            String deviceId = issuedJson.get("id").asString();
            String deviceAuth = "Bearer " + issuedJson.get("token").asString();

            // 2. Submit a pending operation and start an async batch watch with waitMs=10_000.
            Operation op1 = submitPending(intake, digester, resolved, "watch-batch-op-0001");
            String watchReq1 = """
                {
                  "waitMs": 10000,
                  "items": [
                    { "id": "%s", "afterVersion": %d }
                  ]
                }
                """.formatted(op1.id().value(), op1.version());

            ChangeWaiters waiters;
            Reply watchReply;
            try (ExecutorService watchExec = Executors.newVirtualThreadPerTaskExecutor()) {
                CompletableFuture<Reply> watchFuture = CompletableFuture.supplyAsync(() ->
                    postJson(http, "/api/operations/watch", deviceAuth, watchReq1), watchExec
                );

                // Deterministic wait until DeferredResult registers in ChangeWaiters, then deny op1.
                waiters = portal.parent().getBean(ChangeWaiters.class);
                awaitWaiterCount(waiters, 1);
                Reply deny1 = postJson(http, "/api/" + op1.id().value() + "/deny", ownerAuth, "{\"reason\":\"rejected\"}");
                assertThat(deny1.status()).isEqualTo(200);

                watchReply = watchFuture.get(5, TimeUnit.SECONDS);
            }
            assertThat(watchReply.status()).isEqualTo(200);
            assertThat(watchReply.headers().getFirst(HttpHeaders.CACHE_CONTROL)).contains("no-store");
            JsonNode watchJson = MAPPER.readTree(watchReply.body());
            JsonNode items1 = watchJson.path("data").path("items");
            assertThat(items1).hasSize(1);
            assertThat(items1.get(0).path("status").asString()).isEqualTo("CHANGED");
            assertThat(items1.get(0).path("operation").path("state").asString()).isEqualTo("denied");

            // 3. Revoking the device token while a batch watch is in flight must reject the deferred reply (401/403).
            Operation op2 = submitPending(intake, digester, resolved, "watch-batch-op-0002");
            String watchReq2 = """
                {
                  "waitMs": 10000,
                  "items": [
                    { "operationKey": "watch-batch-op-0002", "afterVersion": %d }
                  ]
                }
                """.formatted(op2.version());

            awaitWaiterCount(waiters, 0);

            Reply revokedReply;
            try (ExecutorService watchExec = Executors.newVirtualThreadPerTaskExecutor()) {
                CompletableFuture<Reply> revokedWatch = CompletableFuture.supplyAsync(() ->
                    postJson(http, "/api/operations/watch", deviceAuth, watchReq2), watchExec
                );
                awaitWaiterCount(waiters, 1);
                Reply revokeReply = postJson(http, "/api/devices/" + deviceId + "/revoke", ownerAuth, "{}");
                assertThat(revokeReply.status()).isEqualTo(200);

                Reply deny2 = postJson(http, "/api/" + op2.id().value() + "/deny", ownerAuth, "{\"reason\":\"post-revoke\"}");
                assertThat(deny2.status()).isEqualTo(200);

                revokedReply = revokedWatch.get(5, TimeUnit.SECONDS);
            }
            assertThat(revokedReply.status()).isIn(401, 403);
            assertThat(revokedReply.body()).doesNotContain("post-revoke");

            // 4. Reject oversized (>64) watch batches with 400.
            StringBuilder oversized = new StringBuilder("{\"waitMs\":0,\"items\":[");
            for (int i = 0; i < 65; i++) {
                if (i > 0) {
                    oversized.append(',');
                }
                oversized.append("{\"operationKey\":\"op_batch_key_0000").append(i).append("\",\"afterVersion\":0}");
            }
            oversized.append("]}");
            Reply tooMany = postJson(http, "/api/operations/watch", ownerAuth, oversized.toString());
            assertThat(tooMany.status()).isEqualTo(400);
        }
    }

    private static Operation submitPending(OperationIntake intake, Digester digester, ResolvedTarget resolved, String key) {
        NewOperation spec = NewOperation.of(
            digester,
            new RequestKey(key),
            new OwnerId("owner"),
            resolved.target().id(),
            resolved.revision(),
            resolved.target().writeProfile(),
            new CommandInput(new CommandText("systemctl restart demo"), new Utf8Text(""), new Utf8Text("")),
            new ConflictKey.None(),
            new Deadline.None()
        );
        return intake.submit(spec);
    }

    private static Reply postJson(RestClient client, String path, String authorization, String body) {
        return client.post().uri(path)
            .contentType(MediaType.APPLICATION_JSON)
            .header(HttpHeaders.AUTHORIZATION, authorization)
            .body(body)
            .exchange((_, res) -> new Reply(
                res.getStatusCode().value(),
                res.getHeaders(),
                new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8)
            ), true);
    }

    private static Map<String, Object> baseProps(Path dataDir, Path profiles) {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("bridge.data.dir", dataDir.toString());
        props.put("bridge.config.path", profiles.toString());
        props.put("bridge.mcp.token", MCP_TOKEN);
        props.put("bridge.admin.token", ADMIN_TOKEN);
        props.put("bridge.admin.origin", ADMIN_ORIGIN);
        props.put("bridge.admin.auth.mode", "token");
        props.put("bridge.targets", TARGETS_JSON);
        props.put("spring.datasource.url", "jdbc:h2:mem:watch_batch_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        props.put("spring.datasource.username", "sa");
        props.put("spring.datasource.password", "");
        return props;
    }

    private static void awaitWaiterCount(ChangeWaiters waiters, int expected) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (waiters.waiting() == expected) {
                return;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(2));
        }
        assertThat(waiters.waiting()).isEqualTo(expected);
    }
}
