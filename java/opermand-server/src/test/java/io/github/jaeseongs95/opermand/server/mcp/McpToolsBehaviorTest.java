package io.github.jaeseongs95.opermand.server.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseBackend;
import io.github.jaeseongs95.opermand.app.file.StagedBegin;
import io.github.jaeseongs95.opermand.app.file.StagedFileService;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.app.operation.CurrentTargets;
import io.github.jaeseongs95.opermand.domain.error.ExecutionErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionFailure;
import io.github.jaeseongs95.opermand.domain.error.ExecutionStage;
import io.github.jaeseongs95.opermand.domain.error.RemoteOutcome;
import io.github.jaeseongs95.opermand.domain.file.FileName;
import io.github.jaeseongs95.opermand.domain.id.ArtifactUuid;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.Admission;
import io.github.jaeseongs95.opermand.domain.operation.CommandInput;
import io.github.jaeseongs95.opermand.domain.operation.ConflictKey;
import io.github.jaeseongs95.opermand.domain.operation.Deadline;
import io.github.jaeseongs95.opermand.domain.operation.DecisionKind;
import io.github.jaeseongs95.opermand.domain.operation.DecisionReason;
import io.github.jaeseongs95.opermand.domain.operation.DecisionRecord;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionOutcome;
import io.github.jaeseongs95.opermand.domain.operation.NewOperation;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.ReviewReason;
import io.github.jaeseongs95.opermand.domain.operation.StartAuthority;
import io.github.jaeseongs95.opermand.domain.schedule.ConcurrencyLimits;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.server.AdminWebConfiguration;
import io.github.jaeseongs95.opermand.server.McpWebConfiguration;
import io.github.jaeseongs95.opermand.server.PortalServerApplication;

/**
 * S4-MC-01..13, S4-CB-03, D-0049, D-0112: end-to-end Streamable HTTP verification of the 24 MCP tools
 * and MCP Apps card resource running inside the real two-port {@link PortalServerApplication}.
 */
class McpToolsBehaviorTest {

    private static final String MCP_TOKEN = "mcp-behavior-test-token-1234567890";
    private static final String ADMIN_TOKEN = "admin-behavior-test-token-1234567890";
    private static final String ADMIN_ORIGIN = "https://admin.opermand.test";
    private static final String PROTOCOL_VERSION = "2025-06-18";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Configuration(proxyBeanMethods = false)
    static class DesktopStubConfig {
        @Bean
        DesktopLeaseBackend desktopBackend() {
            return DesktopLeaseBackend.XVNC;
        }
    }

    @Test
    @DisplayName("S4-MC-01..11, S4-MC-13, D-0049, D-0112: exercises live MCP tools, idempotency, strict schemas, and card resource over HTTP")
    void fullMcpToolLifecycleAndContracts(@TempDir Path root) throws Exception {
        Path dataDir = root.resolve("data");
        Path profiles = Files.writeString(root.resolve("profiles.toml"), """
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

            [[profiles]]
            name = "beta_ro"
            host = "beta.internal"
            port = 22
            user = "ops"
            auth = "password"
            trustedHostKey = "SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"
            readOnly = true

            [[profiles]]
            name = "beta_rw"
            host = "beta.internal"
            port = 22
            user = "ops"
            auth = "password"
            trustedHostKey = "SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"
            readOnly = false
            """, StandardCharsets.UTF_8);

        String targetsJson = """
            [
              { "id": "default", "displayName": "Alpha", "readProfile": "alpha_ro", "writeProfile": "alpha_rw", "os": "linux" },
              { "id": "beta", "displayName": "Beta", "readProfile": "beta_ro", "writeProfile": "beta_rw", "os": "linux" }
            ]
            """;

        Map<String, Object> parentProps = new LinkedHashMap<>();
        parentProps.put("bridge.data.dir", dataDir.toString());
        parentProps.put("bridge.config.path", profiles.toString());
        parentProps.put("bridge.mcp.token", MCP_TOKEN);
        parentProps.put("bridge.admin.token", ADMIN_TOKEN);
        parentProps.put("bridge.admin.origin", ADMIN_ORIGIN);
        parentProps.put("bridge.admin.auth.mode", "token");
        parentProps.put("bridge.source.url", "https://example.org/opermand/tree/v3.0.0");
        parentProps.put("bridge.targets", targetsJson);
        parentProps.put("spring.datasource.url", "jdbc:h2:mem:mcp_behavior_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        parentProps.put("spring.datasource.username", "sa");
        parentProps.put("spring.datasource.password", "");

        PortalServerApplication app = new PortalServerApplication();
        try (PortalServerApplication.RunningPortal portal = app.start(
            new String[0],
            parentProps,
            Map.of(McpWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
            Map.of(AdminWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
            new Class<?>[] {DesktopStubConfig.class},
            new Class<?>[0]
        )) {
            McpSession session = new McpSession("http://127.0.0.1:" + portal.mcpPort(), MCP_TOKEN);
            JsonNode initResult = session.initialize();
            assertThat(initResult.path("serverInfo").path("name").asString()).isEqualTo("Opermand");
            assertThat(initResult.path("instructions").asString())
                .startsWith("Contract 3.0. ")
                .endsWith("Corresponding source (AGPL-3.0-or-later): https://example.org/opermand/tree/v3.0.0");

            // S4-MC-01: all 24 tools listed
            JsonNode tools = session.call("tools/list", Map.of()).path("result").path("tools");
            assertThat(tools).hasSize(24);
            assertThat(findTool(tools, "submit").path("description").asString()).contains("sudo inside command");
            assertThat(findTool(tools, "desktop-open").path("inputSchema").path("required").toString())
                .isEqualTo("[\"target\",\"expectedTargetRevision\",\"operationKey\"]");
            assertThat(findTool(tools, "files").path("inputSchema").path("required").toString())
                .isEqualTo("[\"action\",\"uuid\",\"operationKey\"]");

            // Card resource list & read
            JsonNode resources = session.call("resources/list", Map.of()).path("result").path("resources");
            assertThat(resources).hasSize(1);
            String cardUri = resources.get(0).path("uri").asString();
            assertThat(cardUri).matches("^ui://opermand/card-[a-f0-9]{64}\\.html$");
            JsonNode readCard = session.call("resources/read", Map.of("uri", cardUri)).path("result").path("contents").get(0);
            assertThat(readCard.path("mimeType").asString()).isEqualTo("text/html;profile=mcp-app");
            assertThat(readCard.path("_meta").path("ui").path("prefersBorder").asBoolean()).isTrue();

            // targets returns valid envelope + both targets
            JsonNode targetsEnv = session.toolSuccess("targets", Map.of());
            JsonNode alphaTarget = targetsEnv.path("data").path("targets").get(0);
            JsonNode betaTarget = targetsEnv.path("data").path("targets").get(1);
            String alphaRev = alphaTarget.path("revision").asString();
            String betaRev = betaTarget.path("revision").asString();
            assertThat(alphaTarget.path("isDefault").asBoolean()).isTrue();
            assertThat(alphaTarget.path("gui")).isNotNull();

            // D-0049 & S4-MC-08: command + elevate=true -> OPERATION_INPUT_CONFLICT + 3-field error + matching text
            JsonNode elevateErr = session.toolFailure("submit", Map.of(
                "kind", "command",
                "operationKey", "cmd-elevate-err-0001",
                "target", "default",
                "expectedTargetRevision", alphaRev,
                "command", "id",
                "elevate", true
            ));
            assertThat(elevateErr.path("error").path("code").asString()).isEqualTo("OPERATION_INPUT_CONFLICT");
            assertThat(elevateErr.path("error").path("executionAttempted").asBoolean()).isFalse();
            assertThat(elevateErr.path("error").size()).isEqualTo(3);

            // submit command, observe by id and operationKey, cancel
            JsonNode cmdOk = session.toolSuccess("submit", Map.of(
                "kind", "command",
                "operationKey", "cmd-valid-key-00001",
                "target", "default",
                "expectedTargetRevision", alphaRev,
                "command", "echo hello"
            ));
            String opId = cmdOk.path("data").path("id").asString();
            assertThat(session.toolSuccess("observe", Map.of("id", opId)).path("data").path("id").asString()).isEqualTo(opId);
            assertThat(session.toolSuccess("observe", Map.of("operationKey", "cmd-valid-key-00001")).path("data").path("id").asString())
                .isEqualTo(opId);
            assertThat(session.toolFailure("observe", Map.of("id", opId, "operationKey", "cmd-valid-key-00001"))
                .path("error").path("code").asString()).isEqualTo("OPERATION_LOOKUP_REQUIRED");
            assertThat(session.toolFailure("observe", Map.of("id", opId, "includeOutput", false, "cursor", 10))
                .path("error").path("code").asString()).isEqualTo("OUTPUT_READ_NOT_REQUESTED");
            assertThat(session.toolSuccess("cancel", Map.of("id", opId)).path("data").path("state").asString())
                .isEqualTo("cancelled");

            // D-0112 & S4-MC-05..07, S4-MC-11: desktop-open schema, idempotency, conflict, closed non-reopen
            JsonNode rawReqKey = session.call("tools/call", Map.of("name", "desktop-open", "arguments", Map.of(
                "target", "default", "expectedTargetRevision", alphaRev, "requestKey", "legacy-req-key-00001", "operationKey", "desktop-open-op-0001"
            )));
            assertThat(rawReqKey.has("error") || rawReqKey.path("result").path("isError").asBoolean()).isTrue();

            JsonNode open1 = session.toolSuccess("desktop-open", Map.of(
                "target", "default", "expectedTargetRevision", alphaRev, "operationKey", "desktop-open-op-0001"
            ));
            JsonNode open2 = session.toolSuccess("desktop-open", Map.of(
                "target", "default", "expectedTargetRevision", alphaRev, "operationKey", "desktop-open-op-0001"
            ));
            String sessionId = open1.path("data").path("sessionId").asString();
            long epoch = open1.path("data").path("epoch").asLong();
            assertThat(open2.path("data").path("sessionId").asString()).isEqualTo(sessionId);
            assertThat(open2.path("data").path("epoch").asLong()).isEqualTo(epoch);

            assertThat(session.toolFailure("desktop-open", Map.of(
                "target", "beta", "expectedTargetRevision", betaRev, "operationKey", "desktop-open-op-0001"
            )).path("error").path("code").asString()).isEqualTo("OPERATION_INPUT_CONFLICT");

            assertThat(session.toolSuccess("desktop-status", Map.of("sessionId", sessionId, "epoch", epoch))
                .path("data").path("sessionId").asString()).isEqualTo(sessionId);
            assertThat(session.toolSuccess("desktop-close", Map.of("sessionId", sessionId, "epoch", epoch))
                .path("data").path("closed").asBoolean()).isTrue();
            assertThat(session.toolFailure("desktop-open", Map.of(
                "target", "default", "expectedTargetRevision", alphaRev, "operationKey", "desktop-open-op-0001"
            )).path("error").path("code").asString()).isEqualTo("DESKTOP_STALE_LEASE");

            // D-0112 & S4-MC-02..04, S4-MC-13: files required operationKey, copy/stat/remove idempotency & cross-action conflict
            StagedFileService stagedFiles = portal.parent().getBean(StagedFileService.class);
            Digester digester = portal.parent().getBean(Digester.class);
            byte[] fileBytes = "staged payload".getBytes(StandardCharsets.UTF_8);
            ArtifactUuid stagedUuid = ((StagedBegin.Begun) stagedFiles.begin(
                new OwnerId("owner"), "stage-begin-key-00001", new FileName("hello.txt"), fileBytes.length)).uuid();
            stagedFiles.append(new OwnerId("owner"), stagedUuid, 0, fileBytes, digester.digest(fileBytes));
            stagedFiles.complete(new OwnerId("owner"), stagedUuid);

            JsonNode noKeyFiles = session.call("tools/call", Map.of("name", "files", "arguments", Map.of(
                "action", "stat", "uuid", stagedUuid.text()
            )));
            assertThat(noKeyFiles.has("error") || noKeyFiles.path("result").path("isError").asBoolean()).isTrue();

            assertThat(session.toolFailure("files", Map.of(
                "action", "stat", "uuid", stagedUuid.text(), "operationKey", "files-stat-key-00001", "remotePath", "/tmp/x"
            )).path("error").path("code").asString()).isEqualTo("FILE_ACTION_INPUT_CONFLICT");

            assertThat(session.toolSuccess("files", Map.of(
                "action", "stat", "uuid", stagedUuid.text(), "operationKey", "files-stat-key-00001"
            )).path("data").path("file").path("state").asString()).isEqualTo("ready");

            JsonNode copy1 = session.toolSuccess("files", Map.of(
                "action", "copy", "uuid", stagedUuid.text(), "operationKey", "files-copy-key-00001",
                "target", "default", "expectedTargetRevision", alphaRev, "remotePath", "/tmp/hello.txt"
            ));
            JsonNode copy2 = session.toolSuccess("files", Map.of(
                "action", "copy", "uuid", stagedUuid.text(), "operationKey", "files-copy-key-00001",
                "target", "default", "expectedTargetRevision", alphaRev, "remotePath", "/tmp/hello.txt"
            ));
            assertThat(copy1.path("data").path("request").path("id").asString())
                .isEqualTo(copy2.path("data").path("request").path("id").asString());
            assertThat(session.toolFailure("files", Map.of(
                "action", "copy", "uuid", stagedUuid.text(), "operationKey", "files-copy-key-00001",
                "target", "beta", "expectedTargetRevision", betaRev, "remotePath", "/tmp/hello.txt"
            )).path("error").path("code").asString()).isEqualTo("OPERATION_KEY_CONFLICT");

            assertThat(session.toolFailure("files", Map.of(
                "action", "remove", "uuid", stagedUuid.text(), "operationKey", "files-remove-key-0001"
            )).path("error").path("code").asString()).isEqualTo("ARTIFACT_BUSY");

            String copyOpId = copy1.path("data").path("request").path("id").asString();
            assertThat(session.toolSuccess("cancel", Map.of("id", copyOpId)).path("data").path("state").asString())
                .isEqualTo("cancelled");

            assertThat(session.toolSuccess("files", Map.of(
                "action", "remove", "uuid", stagedUuid.text(), "operationKey", "files-remove-key-0001"
            )).path("data").path("file").path("state").asString()).isEqualTo("removed");
            assertThat(session.toolSuccess("files", Map.of(
                "action", "remove", "uuid", stagedUuid.text(), "operationKey", "files-remove-key-0001"
            )).path("data").path("file").path("state").asString()).isEqualTo("removed");
            assertThat(session.toolFailure("files", Map.of(
                "action", "copy", "uuid", stagedUuid.text(), "operationKey", "files-remove-key-0001",
                "target", "default", "expectedTargetRevision", alphaRev, "remotePath", "/tmp/other.txt"
            )).path("error").path("code").asString()).isEqualTo("OPERATION_INPUT_CONFLICT");

            // artifact-begin / chunk / status / finish
            byte[] directBytes = "direct artifact bytes".getBytes(StandardCharsets.UTF_8);
            String directSha = digester.digest(directBytes).hex();
            JsonNode beg = session.toolSuccess("artifact-begin", Map.of(
                "operationKey", "artifact-beg-key-0001", "target", "default", "expectedTargetRevision", alphaRev,
                "fileName", "dir.txt", "size", directBytes.length, "sha256", directSha, "remotePath", "/tmp/dir.txt"
            ));
            String txId = beg.path("data").path("id").asString();
            assertThat(session.toolSuccess("artifact-chunk", Map.of(
                "id", txId, "sequence", 0, "data", Base64.getEncoder().encodeToString(directBytes)
            )).path("data").path("received").asLong()).isEqualTo(directBytes.length);
            assertThat(session.toolSuccess("artifact-status", Map.of("id", txId)).path("data").path("state").asString())
                .isEqualTo("staging");
            assertThat(session.toolSuccess("artifact-finish", Map.of("id", txId)).path("data").path("kind").asString())
                .isEqualTo("upload");

            // S4-MC-10: unknown budget saturated -> submit refuses with OPERATION_RECONCILIATION_CAPACITY (retryable=true, executionAttempted=false)
            OperationJournal opJournal = portal.parent().getBean(OperationJournal.class);
            ResolvedTarget alphaResolved = portal.parent().getBean(CurrentTargets.class).require(new TargetId("default"));
            ConcurrencyLimits limits = portal.parent().getBean(ConcurrencyLimits.class);
            int unknownBudget = limits.unknownBudgetLimit().value();
            var claimStore = portal.parent().getBean(io.github.jaeseongs95.opermand.app.journal.ClaimStore.class);
            ExecutionFailure unknownFail = new ExecutionFailure.Classified(
                ExecutionStage.SSH_EXECUTION, ExecutionErrorCode.SSH_EXECUTION_FAILED, RemoteOutcome.UNKNOWN);
            Clock clock = portal.parent().getBean(Clock.class);
            for (int i = 0; i < unknownBudget; i++) {
                NewOperation spec = NewOperation.of(
                    digester,
                    new RequestKey("seed-unknown-key-" + i + "-padding"),
                    new OwnerId("owner"),
                    alphaResolved.target().id(),
                    alphaResolved.revision(),
                    alphaResolved.target().writeProfile(),
                    new CommandInput(new CommandText("echo " + i), new Utf8Text(""), new Utf8Text("")),
                    new ConflictKey.None(),
                    new Deadline.None()
                );
                Operation queued = ((io.github.jaeseongs95.opermand.app.journal.JournalInsert.Inserted)
                    opJournal.accept(spec, new Admission.Queue(
                        new StartAuthority.Policy(StartAuthority.PolicyScope.COMMAND),
                        new DecisionRecord.Decided(DecisionKind.EXECUTE, DecisionReason.COMMAND_SET, ReviewReason.NONE, 1L)))).operation();
                Operation starting = ((io.github.jaeseongs95.opermand.app.journal.ClaimResult.Claimed)
                    claimStore.claim(queued.id(), queued.version(), limits, clock.instant())).operation();
                Operation running = opJournal.save(starting.markRunning(clock.instant()), starting.version());
                opJournal.save(running.settle(ExecutionOutcome.transportLost(unknownFail, List.of("lost")), clock.instant()), running.version());
            }

            JsonNode capErr = session.toolFailure("submit", Map.of(
                "kind", "command",
                "operationKey", "cmd-after-budget-full-01",
                "target", "default",
                "expectedTargetRevision", alphaRev,
                "command", "echo full"
            ));
            assertThat(capErr.path("error").path("code").asString()).isEqualTo("OPERATION_RECONCILIATION_CAPACITY");
            assertThat(capErr.path("error").path("retryable").asBoolean()).isTrue();
            assertThat(capErr.path("error").path("executionAttempted").asBoolean()).isFalse();
        }
    }

    private static JsonNode findTool(JsonNode tools, String name) {
        for (JsonNode tool : tools) {
            if (name.equals(tool.path("name").asString())) {
                return tool;
            }
        }
        throw new AssertionError("Missing MCP tool: " + name);
    }

    private static final class McpSession {
        private final RestClient client;
        private final String token;
        private String sessionId;
        private int nextId = 1;

        McpSession(String baseUrl, String token) {
            this.client = RestClient.create(baseUrl);
            this.token = token;
        }

        JsonNode initialize() {
            var response = client.post()
                .uri("/mcp")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
                .body(Map.of(
                    "jsonrpc", "2.0",
                    "id", nextId++,
                    "method", "initialize",
                    "params", Map.of(
                        "protocolVersion", PROTOCOL_VERSION,
                        "capabilities", Map.of(),
                        "clientInfo", Map.of("name", "test-client", "version", "1.0.0")
                    )
                ))
                .retrieve()
                .toEntity(String.class);
            assertThat(response.getStatusCode().value()).isEqualTo(200);
            this.sessionId = response.getHeaders().getFirst("Mcp-Session-Id");
            assertThat(sessionId).isNotBlank();
            JsonNode root = parsePayload(response.getBody());

            client.post()
                .uri("/mcp")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .header("Mcp-Session-Id", sessionId)
                .header("MCP-Protocol-Version", PROTOCOL_VERSION)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
                .body(Map.of("jsonrpc", "2.0", "method", "notifications/initialized"))
                .retrieve()
                .toBodilessEntity();
            return root.path("result");
        }

        JsonNode call(String method, Map<String, Object> params) {
            var response = client.post()
                .uri("/mcp")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .header("Mcp-Session-Id", sessionId)
                .header("MCP-Protocol-Version", PROTOCOL_VERSION)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
                .body(Map.of("jsonrpc", "2.0", "id", nextId++, "method", method, "params", params))
                .retrieve()
                .toEntity(String.class);
            return parsePayload(response.getBody());
        }

        JsonNode toolSuccess(String name, Map<String, Object> args) {
            JsonNode res = call("tools/call", Map.of("name", name, "arguments", args)).path("result");
            assertThat(res.path("isError").asBoolean(false)).as("%s failed: %s", name, res).isFalse();
            JsonNode structured = res.path("structuredContent");
            JsonNode parsedText = parseJson(res.path("content").get(0).path("text").asString());
            assertThat(parsedText).isEqualTo(structured);
            assertThat(structured.path("contractVersion").asString()).isEqualTo("3.0");
            assertThat(structured.path("ok").asBoolean()).isTrue();
            return structured;
        }

        JsonNode toolFailure(String name, Map<String, Object> args) {
            JsonNode res = call("tools/call", Map.of("name", name, "arguments", args)).path("result");
            assertThat(res.path("isError").asBoolean(false)).as("%s succeeded unexpectedly: %s", name, res).isTrue();
            JsonNode structured = res.path("structuredContent");
            JsonNode parsedText = parseJson(res.path("content").get(0).path("text").asString());
            assertThat(parsedText).isEqualTo(structured);
            assertThat(structured.path("contractVersion").asString()).isEqualTo("3.0");
            assertThat(structured.path("ok").asBoolean()).isFalse();
            return structured;
        }

        private static JsonNode parsePayload(String body) {
            if (body != null) {
                var dataLine = body.lines().filter(l -> l.startsWith("data:")).findFirst();
                if (dataLine.isPresent()) {
                    return parseJson(dataLine.get().substring(5).trim());
                }
            }
            return parseJson(body);
        }

        private static JsonNode parseJson(String raw) {
            return JSON.readTree(raw);
        }
    }
}
