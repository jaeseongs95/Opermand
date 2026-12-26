package io.github.jaeseongs95.opermand.server.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactDestination;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactDirection;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactOrigin;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactPayloadStore;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRegistry;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactReservation;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRetention;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactSpec;
import io.github.jaeseongs95.opermand.app.artifact.BindingKind;
import io.github.jaeseongs95.opermand.app.artifact.ChunkDigest;
import io.github.jaeseongs95.opermand.app.artifact.StagingTimes;
import io.github.jaeseongs95.opermand.app.capacity.ConfiguredTargets;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseBackend;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseRecord;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseService;
import io.github.jaeseongs95.opermand.app.file.DirectTransferService;
import io.github.jaeseongs95.opermand.app.journal.ClaimResult;
import io.github.jaeseongs95.opermand.app.journal.ClaimStore;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.app.maintenance.MaintenanceStore;
import io.github.jaeseongs95.opermand.app.operation.OperationIntake;
import io.github.jaeseongs95.opermand.app.output.OutputBinding;
import io.github.jaeseongs95.opermand.app.output.OutputFormats;
import io.github.jaeseongs95.opermand.app.output.OutputManifestStore;
import io.github.jaeseongs95.opermand.app.output.OutputPayloadStore;
import io.github.jaeseongs95.opermand.app.output.OutputReservation;
import io.github.jaeseongs95.opermand.app.output.OutputTarget;
import io.github.jaeseongs95.opermand.app.storage.DiskCheck;
import io.github.jaeseongs95.opermand.app.target.TargetSource;
import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.DispatchFailure;
import io.github.jaeseongs95.opermand.domain.error.DispatchReason;
import io.github.jaeseongs95.opermand.domain.error.DispatchStage;
import io.github.jaeseongs95.opermand.domain.error.ExecutionFailure;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.file.FileBinding;
import io.github.jaeseongs95.opermand.domain.file.FileName;
import io.github.jaeseongs95.opermand.domain.file.FileTargetBinding;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.operation.CaptureState;
import io.github.jaeseongs95.opermand.domain.operation.CleanupState;
import io.github.jaeseongs95.opermand.domain.operation.CommandInput;
import io.github.jaeseongs95.opermand.domain.operation.CompletionEvidence;
import io.github.jaeseongs95.opermand.domain.operation.ConflictKey;
import io.github.jaeseongs95.opermand.domain.operation.Deadline;
import io.github.jaeseongs95.opermand.domain.operation.DownloadInput;
import io.github.jaeseongs95.opermand.domain.operation.Elevation;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionOutcome;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionReason;
import io.github.jaeseongs95.opermand.domain.operation.ExitStatus;
import io.github.jaeseongs95.opermand.domain.operation.NewOperation;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OutputState;
import io.github.jaeseongs95.opermand.domain.operation.OverwriteMode;
import io.github.jaeseongs95.opermand.domain.operation.Reconciliation;
import io.github.jaeseongs95.opermand.domain.operation.RemoteState;
import io.github.jaeseongs95.opermand.domain.operation.ResultFlag;
import io.github.jaeseongs95.opermand.domain.operation.SignalDelivery;
import io.github.jaeseongs95.opermand.domain.operation.StartAuthority;
import io.github.jaeseongs95.opermand.domain.operation.StreamCapture;
import io.github.jaeseongs95.opermand.domain.operation.TimeoutMs;
import io.github.jaeseongs95.opermand.domain.operation.Truncation;
import io.github.jaeseongs95.opermand.domain.operation.UploadProtocol;
import io.github.jaeseongs95.opermand.domain.path.RemotePath;
import io.github.jaeseongs95.opermand.domain.schedule.ConcurrencyLimits;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.domain.target.TargetLookup;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.server.AdminWebConfiguration;
import io.github.jaeseongs95.opermand.server.McpWebConfiguration;
import io.github.jaeseongs95.opermand.server.PortalServerApplication;
import io.github.jaeseongs95.opermand.web.mcp.PublicToolDefinitions;
import io.github.jaeseongs95.opermand.web.mcp.UiToolDefinitions;
import io.github.jaeseongs95.opermand.web.presentation.OperationViewPresenter;
import io.github.jaeseongs95.opermand.web.security.AdminPrincipal;
import io.github.jaeseongs95.opermand.web.security.BearerTokenAuthenticationProvider;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Comprehensive integration test covering all 9 MCP Apps {@code show-*} / {@code ui-*} tools,
 * {@code submit(source|download)}, {@code observe(includeOutput=true)}, {@code artifact-read},
 * {@code desktop-status/observe/input/close}, Admin outputs/source/history/capacity/policy edge cases,
 * {@link DirectTransferService} conflict/replay paths, and {@link OperationViewPresenter} outcome variants.
 */
@VeridgerKind("INT")
class McpAndAdminEdgeIntegrationTest {

    private static final String MCP_TOKEN = "mcp-cov-token-1234567890";
    private static final String ADMIN_TOKEN = "admin-cov-token-1234567890";
    private static final String ADMIN_ORIGIN = "https://admin.opermand.test";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Configuration(proxyBeanMethods = false)
    static class DesktopStubConfig {
        @Bean
        DesktopLeaseBackend desktopBackend() {
            return DesktopLeaseBackend.XVNC;
        }
    }

    private record Reply(int status, String body) {
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1011")
    @Test
    @DisplayName("Exercises all 9 MCP UI tools, source/download/output/desktop MCP tools, Admin edge routes, DirectTransferService, and OperationViewPresenter")
    void exercisesFullMcpAndAdminEdgeSurface(@TempDir Path root) throws java.io.IOException {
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
            """, StandardCharsets.UTF_8);

        String targetsJson = """
            [
              {
                "id": "default",
                "displayName": "Alpha",
                "readProfile": "alpha_ro",
                "writeProfile": "alpha_rw",
                "os": "linux",
                "desktop": { "enabled": true, "backend": "xvnc" }
              }
            ]
            """;

        Map<String, Object> props = new LinkedHashMap<>();
        props.put("bridge.data.dir", dataDir.toString());
        props.put("bridge.config.path", profiles.toString());
        props.put("bridge.mcp.token", MCP_TOKEN);
        props.put("bridge.admin.token", ADMIN_TOKEN);
        props.put("bridge.admin.origin", ADMIN_ORIGIN);
        props.put("bridge.admin.auth.mode", "token");
        props.put("bridge.ui.enabled", "true");
        props.put("bridge.targets", targetsJson);
        props.put("spring.datasource.url", "jdbc:h2:mem:edge_cov_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        props.put("spring.datasource.username", "sa");
        props.put("spring.datasource.password", "");

        PortalServerApplication app = new PortalServerApplication();
        try (PortalServerApplication.RunningPortal portal = app.start(
            new String[0],
            props,
            Map.of(McpWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
            Map.of(AdminWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
            new Class<?>[]{DesktopStubConfig.class},
            new Class<?>[0]
        )) {
            RestClient mcpHttp = RestClient.create("http://127.0.0.1:" + portal.mcpPort());
            RestClient adminHttp = RestClient.create("http://127.0.0.1:" + portal.adminPort());
            String ownerAuth = "Bearer " + ADMIN_TOKEN;

            OperationIntake intake = portal.parent().getBean(OperationIntake.class);
            OperationJournal journal = portal.parent().getBean(OperationJournal.class);
            ClaimStore claimStore = portal.parent().getBean(ClaimStore.class);
            ConcurrencyLimits limits = portal.parent().getBean(ConcurrencyLimits.class);
            Digester digester = portal.parent().getBean(Digester.class);
            ConfiguredTargets configuredTargets = portal.parent().getBean(ConfiguredTargets.class);
            TargetSource targetSource = portal.parent().getBean(TargetSource.class);
            ArtifactRegistry artifactRegistry = portal.parent().getBean(ArtifactRegistry.class);
            ArtifactPayloadStore artifactPayloads = portal.parent().getBean(ArtifactPayloadStore.class);
            OutputManifestStore outputManifests = portal.parent().getBean(OutputManifestStore.class);
            OutputPayloadStore outputPayloads = portal.parent().getBean(OutputPayloadStore.class);
            DirectTransferService directTransfer = portal.parent().getBean(DirectTransferService.class);
            Clock clock = portal.parent().getBean(Clock.class);
            TransactionTemplate writeTx = new TransactionTemplate(portal.parent().getBean(PlatformTransactionManager.class));
            OperationViewPresenter presenter = portal.admin().getBean(OperationViewPresenter.class);

            Target target = configuredTargets.entries().getFirst();
            ResolvedTarget resolved = ((TargetLookup.Found) targetSource.lookup(target.id())).target();
            String revHex = resolved.revision().hex();

            String mcpSessionId = initMcp(mcpHttp);

            // Reject duplicate JSON-RPC keys on POST /mcp (strict duplicate detection on mcpServerJsonMapper).
            Reply dupKeyReply = mcpHttp.post().uri("/mcp")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + MCP_TOKEN)
                .header("Mcp-Session-Id", mcpSessionId)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
                .body("{\"jsonrpc\":\"2.0\",\"id\":1,\"id\":2,\"method\":\"tools/list\",\"params\":{}}")
                .exchange((_, res) -> new Reply(res.getStatusCode().value(), new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8)), true);
            assertThat(dupKeyReply.status() >= 400 || dupKeyReply.body().contains("\"error\""))
                .as("duplicate JSON-RPC key must be rejected, got status=%d body=%s", dupKeyReply.status(), dupKeyReply.body())
                .isTrue();
            assertThat(dupKeyReply.body()).doesNotContain("\"tools\"");

            // ---- 1. MCP submit(source) + Admin GET /api/{id}/source ----
            JsonNode srcSub = mcpCall(mcpHttp, mcpSessionId, "submit", Map.of(
                "kind", "source",
                "operationKey", "src-submit-key-00001",
                "target", "default",
                "expectedTargetRevision", revHex,
                "source", "print('hello from python')",
                "argv", List.of("--flag", "1"),
                "cwd", "/tmp",
                "context", "run script"
            ));
            assertThat(srcSub.path("ok").asBoolean()).isTrue();
            String srcOpId = srcSub.path("data").path("id").asString();

            Reply srcInspect = adminGet(adminHttp, "/api/" + srcOpId + "/source", ownerAuth);
            assertThat(srcInspect.status()).isEqualTo(200);
            JsonNode srcJson = JSON.readTree(srcInspect.body());
            assertThat(srcJson.path("sourceAvailable").asBoolean()).isTrue();
            assertThat(srcJson.path("source").asString()).isEqualTo("print('hello from python')");

            // ---- 2. MCP submit(download) + Admin POST /api/files/downloads ----
            JsonNode dlSub = mcpCall(mcpHttp, mcpSessionId, "submit", Map.of(
                "kind", "download",
                "operationKey", "dl-submit-key-000001",
                "target", "default",
                "expectedTargetRevision", revHex,
                "remotePath", "/tmp/data.bin"
            ));
            assertThat(dlSub.path("ok").asBoolean()).isTrue();
            String dlSubmitId = dlSub.path("data").path("id").asString();
            assertThat(adminGet(adminHttp, "/api/" + dlSubmitId + "/source", ownerAuth).status()).isEqualTo(400);

            Reply adminDlReq = adminPost(adminHttp, "/api/files/downloads", ownerAuth,
                "{\"remotePath\":\"/tmp/admin-dl.txt\",\"target\":\"default\",\"expectedTargetRevision\":\"" + revHex + "\"}");
            assertThat(adminDlReq.status()).isEqualTo(200);
            String adminDlId = JSON.readTree(adminDlReq.body()).path("id").asString();
            assertThat(adminGet(adminHttp, "/api/" + adminDlId, ownerAuth).status()).isEqualTo(200);
            assertThat(adminGet(adminHttp, "/api/" + adminDlId + "?observe=1", ownerAuth).status()).isEqualTo(200);
            assertThat(adminGet(adminHttp, "/api/" + adminDlId + "?observe=2", ownerAuth).status()).isEqualTo(400);

            // ---- 3. Seed completed command + READY OutputManifest -> MCP observe(includeOutput=true) + ui-read-command-output + Admin GET /api/outputs/{id} ----
            Operation cmdWithOut = seedCompletedCommandWithOutput(
                intake, journal, claimStore, limits, outputManifests, outputPayloads, digester, clock, writeTx, resolved
            );
            JsonNode obsOut = mcpCall(mcpHttp, mcpSessionId, "observe", Map.of(
                "id", cmdWithOut.id().value(),
                "includeOutput", true,
                "cursor", 0,
                "maxBytes", 1024
            ));
            assertThat(obsOut.path("ok").asBoolean()).isTrue();
            assertThat(obsOut.path("data").path("outputPage").path("text").asString()).contains("hello output line 1");

            Reply adminOut = adminGet(adminHttp, "/api/outputs/" + cmdWithOut.id().value() + "?offset=0&limit=10&format=text", ownerAuth);
            assertThat(adminOut.status()).isEqualTo(200);
            assertThat(JSON.readTree(adminOut.body()).path("text").asString()).isEqualTo("hello outp");
            assertThat(adminGet(adminHttp, "/api/outputs/" + cmdWithOut.id().value() + "?offset=-1", ownerAuth).status()).isEqualTo(400);
            assertThat(adminGet(adminHttp, "/api/outputs/" + cmdWithOut.id().value() + "?format=xml", ownerAuth).status()).isEqualTo(400);
            assertThat(adminGet(adminHttp, "/api/outputs/" + "f".repeat(48), ownerAuth).status()).isEqualTo(404);

            // ---- 4. Seed completed download -> MCP artifact-read + ui-download-link ----
            byte[] dlBytes = "mcp-artifact-read-payload".getBytes(StandardCharsets.UTF_8);
            Digest dlSha = digester.digest(dlBytes);
            RemotePath reportPath = directTransfer.parseRemotePath(resolved, "/tmp/mcp-dl.txt");
            Operation completedDl = seedCompletedDownload(
                intake, journal, claimStore, limits, artifactRegistry, artifactPayloads, digester, clock, writeTx, resolved, reportPath, dlBytes, dlSha
            );
            JsonNode artPage = mcpCall(mcpHttp, mcpSessionId, "artifact-read", Map.of(
                "id", completedDl.id().value(),
                "offsetBytes", 0,
                "maxBytes", 1024
            ));
            assertThat(artPage.path("ok").asBoolean()).isTrue();
            assertThat(artPage.path("data").path("data").asString()).isEqualTo(Base64.getEncoder().encodeToString(dlBytes));

            // ---- 5. MCP Apps UI tools over mcpHttp (ROLE_MCP): zero tickets and interactive ui-* refusal even with bridge.ui.enabled=true ----
            JsonNode probeRes = mcpCallRpc(mcpHttp, mcpSessionId, "show-ui-probe", Map.of());
            assertThat(probeRes.path("structuredContent").path("probe").asString()).isEqualTo("SSH_UI_PUBLIC_PROBE");
            assertThat(probeRes.path("structuredContent").path("uiEnabled").asBoolean()).isFalse();
            assertThat(probeRes.path("_meta").path("sshApproval").path("privateMarker").asString()).isEqualTo("SSH_UI_PRIVATE_PROBE_NOT_FOR_MODEL");
            assertThat(probeRes.path("_meta").path("sshApproval").path("uiEnabled").asBoolean()).isFalse();

            for (String opId : List.of(srcOpId, cmdWithOut.id().value(), completedDl.id().value())) {
                JsonNode showApp = mcpCallRpc(mcpHttp, mcpSessionId, "show-approval", Map.of("id", opId));
                assertThat(showApp.path("isError").asBoolean()).isFalse();
                assertThat(showApp.path("structuredContent").path("id").asString()).isEqualTo(opId);
                JsonNode metaApproval = showApp.path("_meta").path("sshApproval");
                assertThat(metaApproval.path("uiEnabled").asBoolean()).isFalse();
                assertThat(metaApproval.has("ticket")).isFalse();
                assertThat(metaApproval.has("decisionTicket")).isFalse();
                assertThat(metaApproval.has("downloadTicket")).isFalse();
                assertThat(metaApproval.has("outputTicket")).isFalse();
            }

            // show-approval over mcpHttp refuses operations belonging to a device owner (device:...)
            Operation deviceOp = intake.submit(NewOperation.of(
                digester, new RequestKey("device-show-approval-01"), new OwnerId("device:workstation-a"),
                resolved.target().id(), resolved.revision(), resolved.target().writeProfile(),
                new CommandInput(new CommandText("id"), new Utf8Text(""), new Utf8Text("")),
                new ConflictKey.None(), new Deadline.None()
            ));
            JsonNode deviceShowRpc = mcpCallRpc(mcpHttp, mcpSessionId, "show-approval", Map.of("id", deviceOp.id().value()));
            assertThat(deviceShowRpc.path("isError").asBoolean()).isTrue();
            JsonNode deviceShowBody = JSON.readTree(deviceShowRpc.path("content").get(0).path("text").asString());
            assertThat(deviceShowBody.path("ok").asBoolean()).isFalse();
            assertThat(deviceShowBody.path("code").asString()).isEqualTo("OPERATION_NOT_FOUND");

            JsonNode showFt = mcpCallRpc(mcpHttp, mcpSessionId, "show-file-transfer", Map.of(
                "direction", "upload", "remotePath", "/tmp/ui-up.txt", "target", "default", "elevate", false, "overwrite", false
            ));
            assertThat(showFt.path("isError").asBoolean()).isFalse();
            assertThat(showFt.path("structuredContent").path("uiEnabled").asBoolean()).isFalse();
            assertThat(showFt.path("_meta").path("sshApproval").path("uiEnabled").asBoolean()).isFalse();
            assertThat(showFt.path("_meta").path("sshApproval").has("ticket")).isFalse();
            assertThat(showFt.path("_meta").path("sshApproval").has("bootstrapTicket")).isFalse();

            String cmdOutputId = outputManifests.findByOperation(cmdWithOut.id()).orElseThrow().id().value();
            byte[] uiUpBytes = "ui-upload-bytes".getBytes(StandardCharsets.UTF_8);
            String uiUpSha = digester.digest(uiUpBytes).hex();
            assertRefusedUi(mcpHttp, mcpSessionId, "ui-decide-request", Map.of("id", srcOpId, "action", "deny", "ticket", "any"));
            assertRefusedUi(mcpHttp, mcpSessionId, "ui-read-command-output", Map.of(
                "outputId", cmdOutputId, "id", cmdWithOut.id().value(), "ticket", "any", "offsetBytes", 0, "maxBytes", 1024
            ));
            assertRefusedUi(mcpHttp, mcpSessionId, "ui-download-link", Map.of("id", completedDl.id().value(), "ticket", "any"));
            assertRefusedUi(mcpHttp, mcpSessionId, "ui-upload-begin", Map.of(
                "transfer", Map.of("target", "default", "direction", "upload", "remotePath", "/tmp/ui-up.txt", "elevate", false, "overwrite", false),
                "ticket", "any", "fileName", "ui-up.txt", "size", uiUpBytes.length, "sha256", uiUpSha
            ));
            assertRefusedUi(mcpHttp, mcpSessionId, "ui-upload-chunk", Map.of(
                "id", "b".repeat(48), "ticket", "any", "sequence", 0, "data", Base64.getEncoder().encodeToString(uiUpBytes)
            ));
            assertRefusedUi(mcpHttp, mcpSessionId, "ui-upload-finish", Map.of("id", "b".repeat(48), "ticket", "any"));

            // ---- 6. MCP Desktop status / observe / input / close ----
            JsonNode dOpen = mcpCall(mcpHttp, mcpSessionId, "desktop-open", Map.of(
                "operationKey", "desk-cov-key-0000001", "target", "default", "expectedTargetRevision", revHex
            ));
            assertThat(dOpen.path("ok").asBoolean()).isTrue();
            String sessId = dOpen.path("data").path("sessionId").asString();
            long epoch = dOpen.path("data").path("epoch").asLong();

            assertThat(mcpCall(mcpHttp, mcpSessionId, "desktop-status", Map.of("sessionId", sessId, "epoch", epoch)).path("ok").asBoolean()).isTrue();
            assertThat(mcpCall(mcpHttp, mcpSessionId, "desktop-observe", Map.of("sessionId", sessId, "epoch", epoch)).path("ok").asBoolean()).isFalse();
            assertThat(mcpCall(mcpHttp, mcpSessionId, "desktop-input", Map.of(
                "sessionId", sessId,
                "epoch", epoch,
                "frameId", "frame-1",
                "geometryRevision", 1,
                "sequence", 1,
                "requestKey", "desk-inp-1",
                "actions", List.of(Map.of("type", "text", "text", "a"))
            )).path("ok").asBoolean()).isFalse();
            assertThat(mcpCall(mcpHttp, mcpSessionId, "desktop-close", Map.of("sessionId", sessId, "epoch", epoch)).path("ok").asBoolean()).isTrue();

            // ---- 7. Admin edge routes: requests, metrics, history filters, removed agent-cli routes, capacity overrides, policy refusals ----
            assertThat(adminGet(adminHttp, "/api/requests?target=default", ownerAuth).status()).isEqualTo(200);
            assertThat(adminGet(adminHttp, "/api/automation-metrics?target=default", ownerAuth).status()).isEqualTo(200);
            assertThat(adminGet(adminHttp, "/api/history?from=0&to=9999999999999&target=default&q=hello", ownerAuth).status()).isEqualTo(200);
            assertThat(adminGet(adminHttp, "/api/history?from=200&to=100", ownerAuth).status()).isEqualTo(400);
            assertThat(adminGet(adminHttp, "/api/history?cursor=bad", ownerAuth).status()).isEqualTo(400);
            assertThat(adminGet(adminHttp, "/api/history?state=nonexistent", ownerAuth).status()).isEqualTo(400);

            assertThat(adminGet(adminHttp, "/api/agent-cli", ownerAuth).status()).isEqualTo(404);
            assertThat(adminPost(adminHttp, "/api/agent-cli/preview", ownerAuth, "{\"targetId\":\"default\"}").status()).isEqualTo(404);

            Reply capGet = adminGet(adminHttp, "/api/capacity", ownerAuth);
            long capVer = JSON.readTree(capGet.body()).get("version").asLong();
            assertThat(adminPost(adminHttp, "/api/capacity", ownerAuth,
                "{\"version\":" + capVer + ",\"queueCapacity\":30,\"maxConcurrency\":3,\"targets\":[{\"targetId\":\"default\",\"queueCapacity\":10,\"maxConcurrency\":2}]}")
                .status()).isEqualTo(200);
            assertThat(adminPost(adminHttp, "/api/capacity", ownerAuth,
                "{\"version\":0,\"queueCapacity\":30,\"maxConcurrency\":3}").status()).isEqualTo(400);

            Reply polGet = adminGet(adminHttp, "/api/command-policy", ownerAuth);
            long polRev = JSON.readTree(polGet.body()).get("revision").asLong();
            assertThat(adminPost(adminHttp, "/api/command-policy", ownerAuth,
                "{\"expectedRevision\":" + polRev + ",\"reviewToken\":\"wrong\",\"acknowledged\":false,\"policy\":{\"targets\":[]}}").status()).isEqualTo(400);
            assertThat(adminPost(adminHttp, "/api/command-policy", ownerAuth,
                "{\"expectedRevision\":" + polRev + ",\"reviewToken\":\"wrong\",\"acknowledged\":true,\"policy\":{\"targets\":[]}}").status()).isEqualTo(409);

            // ---- 8. DirectTransferService idempotency & conflict paths ----
            byte[] dBytes = "direct-idempotent".getBytes(StandardCharsets.UTF_8);
            Digest dSha = digester.digest(dBytes);
            RemotePath dPath = directTransfer.parseRemotePath(resolved, "/tmp/direct-idem.txt");
            RequestKey dKey = new RequestKey("direct-idem-key-0001");
            DirectTransferService.DirectBegin b1 = directTransfer.beginUpload(dKey, resolved.target().id(), resolved.revision(), dPath, new FileName("direct-idem.txt"),
                dBytes.length, dSha, OverwriteMode.FAIL_IF_EXISTS, Elevation.NONE, UploadProtocol.MCP_JSON_V1);
            DirectTransferService.DirectBegin b2 = directTransfer.beginUpload(dKey, resolved.target().id(), resolved.revision(), dPath, new FileName("direct-idem.txt"),
                dBytes.length, dSha, OverwriteMode.FAIL_IF_EXISTS, Elevation.NONE, UploadProtocol.MCP_JSON_V1);
            var art1 = ((DirectTransferService.DirectBegin.Begun) b1).artifact();
            assertThat(((DirectTransferService.DirectBegin.Begun) b2).artifact().id()).isEqualTo(art1.id());
            assertThatThrownBy(() -> directTransfer.beginUpload(dKey, resolved.target().id(), resolved.revision(), dPath, new FileName("other.txt"),
                dBytes.length, dSha, OverwriteMode.FAIL_IF_EXISTS, Elevation.NONE, UploadProtocol.MCP_JSON_V1))
                .isInstanceOf(RequestRefusedException.class)
                .extracting(e -> ((RequestRefusedException) e).code()).isEqualTo(RequestErrorCode.OPERATION_KEY_CONFLICT);
            assertThatThrownBy(() -> directTransfer.finishUpload(art1.id(), new OwnerId("owner")))
                .isInstanceOf(RequestRefusedException.class)
                .extracting(e -> ((RequestRefusedException) e).code()).isEqualTo(ArtifactErrorCode.ARTIFACT_INCOMPLETE);
            var firstChunk = directTransfer.appendChunk(art1.id(), 0, dBytes, dSha, UploadProtocol.MCP_JSON_V1);
            var secondChunk = directTransfer.appendChunk(art1.id(), 0, dBytes, dSha, UploadProtocol.MCP_JSON_V1);
            assertThat(firstChunk.id()).isEqualTo(art1.id());
            assertThat(secondChunk.id()).isEqualTo(art1.id());
            assertThatThrownBy(() -> directTransfer.appendChunk(art1.id(), 0, "different-bytes!!".getBytes(StandardCharsets.UTF_8), null, UploadProtocol.MCP_JSON_V1))
                .isInstanceOf(RequestRefusedException.class)
                .extracting(e -> ((RequestRefusedException) e).code()).isEqualTo(ArtifactErrorCode.ARTIFACT_CHUNK_CONFLICT);
            Operation finished1 = directTransfer.finishUpload(art1.id(), new OwnerId("owner"));
            Operation finished2 = directTransfer.finishUpload(art1.id(), new OwnerId("owner"));
            assertThat(finished2.id()).isEqualTo(finished1.id());

            // ---- 9. OperationViewPresenter outcome variants ----
            Instant now = clock.instant();
            Operation baseCmd = intake.submit(NewOperation.of(
                digester, new RequestKey("presenter-var-key-01"), new OwnerId("owner"),
                resolved.target().id(), resolved.revision(), resolved.target().writeProfile(),
                new CommandInput(new CommandText("ls"), new Utf8Text(""), new Utf8Text("")),
                new ConflictKey.None(), new Deadline.At(now.plusSeconds(60))
            ));
            Instant at = baseCmd.createdAt();
            Operation running = baseCmd.enqueue(new StartAuthority.Owner(), at).claim(at).markRunning(at);
            ExecutionOutcome richOutcome = new ExecutionOutcome(
                ExecutionReason.DEADLINE,
                RemoteState.EXITED,
                new ExitStatus.Signaled("TERM"),
                SignalDelivery.REQUESTED,
                CleanupState.COMPLETE,
                Reconciliation.NOT_REQUIRED,
                OutputState.PARTIAL,
                CaptureState.FAILED,
                new TimeoutMs.After(5000L),
                new StreamCapture.Captured(100L, 80L, 80L, Truncation.TRUNCATED),
                new StreamCapture.Captured(10L, 10L, 10L, Truncation.COMPLETE),
                new ExecutionFailure.Unclassified(),
                ResultFlag.FAILED,
                List.of("timed out"),
                new CompletionEvidence.NoEvidence()
            );
            Operation settledRich = running.settle(richOutcome, at);
            assertThat(presenter.presentAdminOperationView(settledRich, false, null).execution()).isNotNull();
            assertThat(presenter.presentAdminOperationView(settledRich, false, null).execution().signal()).isEqualTo("TERM");

            Operation refusedOp = baseCmd.refuseBeforeDispatch(DispatchFailure.refused(DispatchReason.POLICY_DENIED, DispatchStage.POLICY_GUARD), at);
            assertThat(presenter.presentOperation(refusedOp, false, null).diagnostic().policyReason()).isEqualTo("POLICY_DENIED");

            // ---- 10. Extended PublicToolDefinitions, UiToolDefinitions, AdminSystemController, FileTransferAdminController, HistoryAdminController edge coverage ----
            McpJsonMapper mcpJson = new JacksonMcpJsonMapper(JSON);
            Map<String, SyncToolSpecification> pubSpecs = indexSpecs(portal.mcp().getBean(PublicToolDefinitions.class).specifications(mcpJson));
            Map<String, SyncToolSpecification> uiSpecs = indexSpecs(portal.mcp().getBean(UiToolDefinitions.class).specifications(mcpJson));
            verifyPublicToolValidationAndEdgePaths(pubSpecs, revHex, sessId, epoch, digester, completedDl.id().value());
            verifyUiToolEdgePaths(uiSpecs, cmdWithOut, completedDl, outputManifests, digester);
            verifyAdminSystemAndHistoryEdgePaths(adminHttp, ownerAuth, revHex, cmdWithOut, completedDl);
            verifyFileTransferAdminEdgePaths(adminHttp, ownerAuth, revHex, digester, completedDl);
            verifyDirectTransferEdgePaths(directTransfer, resolved, digester, cmdWithOut, completedDl);
        }
    }

    private static void verifyDirectTransferEdgePaths(
        DirectTransferService directTransfer,
        ResolvedTarget resolved,
        Digester digester,
        Operation cmdWithOut,
        Operation completedDl
    ) throws java.io.IOException {
        OwnerId ownerA = new OwnerId("owner");
        OwnerId ownerB = new OwnerId("other-owner");
        byte[] payload = "direct-edge-payload-1234".getBytes(StandardCharsets.UTF_8);
        Digest sha = digester.digest(payload);
        RemotePath rpath = directTransfer.parseRemotePath(resolved, "/tmp/direct-edge.bin");
        RemotePath rpath2 = directTransfer.parseRemotePath(resolved, "/tmp/direct-edge-2.bin");

        // Oversized beginUpload returns DirectBegin.Refused (FILE_TOO_LARGE)
        DirectTransferService.DirectBegin tooBig = directTransfer.beginUpload(
            ownerA, new RequestKey("dt-too-big-key-0001"), resolved.target().id(), resolved.revision(), rpath,
            new FileName("huge.bin"), 1024L * 1024L * 1024L, sha, OverwriteMode.FAIL_IF_EXISTS, Elevation.NONE, UploadProtocol.MCP_JSON_V1);
        assertThat(tooBig).isInstanceOf(DirectTransferService.DirectBegin.Refused.class);

        RequestKey key = new RequestKey("dt-edge-key-000001");
        var art = ((DirectTransferService.DirectBegin.Begun) directTransfer.beginUpload(
            ownerA, key, resolved.target().id(), resolved.revision(), rpath,
            new FileName("edge.bin"), payload.length, sha, OverwriteMode.FAIL_IF_EXISTS, Elevation.NONE, UploadProtocol.MCP_JSON_V1)).artifact();

        // Idempotent keys are isolated per owner, while same-owner parameter mismatches conflict
        var otherOwnerArt = ((DirectTransferService.DirectBegin.Begun) directTransfer.beginUpload(
            ownerB, key, resolved.target().id(), resolved.revision(), rpath,
            new FileName("edge.bin"), payload.length, sha, OverwriteMode.FAIL_IF_EXISTS, Elevation.NONE, UploadProtocol.MCP_JSON_V1)).artifact();
        assertThat(otherOwnerArt.id()).isNotEqualTo(art.id());
        assertThatThrownBy(() -> directTransfer.beginUpload(
            ownerA, key, resolved.target().id(), resolved.revision(), rpath,
            new FileName("edge.bin"), payload.length + 1, sha, OverwriteMode.FAIL_IF_EXISTS, Elevation.NONE, UploadProtocol.MCP_JSON_V1))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(RequestErrorCode.OPERATION_KEY_CONFLICT));
        assertThatThrownBy(() -> directTransfer.beginUpload(
            ownerA, key, resolved.target().id(), resolved.revision(), rpath,
            new FileName("edge.bin"), payload.length, digester.digest("x".getBytes(StandardCharsets.UTF_8)), OverwriteMode.FAIL_IF_EXISTS, Elevation.NONE, UploadProtocol.MCP_JSON_V1))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(RequestErrorCode.OPERATION_KEY_CONFLICT));
        assertThatThrownBy(() -> directTransfer.beginUpload(
            ownerA, key, resolved.target().id(), resolved.revision(), rpath,
            new FileName("edge.bin"), payload.length, sha, OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(RequestErrorCode.OPERATION_KEY_CONFLICT));
        assertThatThrownBy(() -> directTransfer.beginUpload(
            ownerA, key, resolved.target().id(), resolved.revision(), rpath,
            new FileName("edge.bin"), payload.length, sha, OverwriteMode.FAIL_IF_EXISTS, Elevation.SUDO, UploadProtocol.MCP_JSON_V1))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(RequestErrorCode.OPERATION_KEY_CONFLICT));
        assertThatThrownBy(() -> directTransfer.beginUpload(
            ownerA, key, resolved.target().id(), resolved.revision(), rpath,
            new FileName("edge.bin"), payload.length, sha, OverwriteMode.FAIL_IF_EXISTS, Elevation.NONE, UploadProtocol.UNSPECIFIED))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(RequestErrorCode.OPERATION_KEY_CONFLICT));
        assertThatThrownBy(() -> directTransfer.beginUpload(
            ownerA, key, resolved.target().id(), resolved.revision(), rpath2,
            new FileName("edge.bin"), payload.length, sha, OverwriteMode.FAIL_IF_EXISTS, Elevation.NONE, UploadProtocol.MCP_JSON_V1))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(RequestErrorCode.OPERATION_KEY_CONFLICT));

        // appendChunk edge refusals: empty, wrong claimed sha, wrong owner, wrong protocol, sequence gap, oversize
        assertThatThrownBy(() -> directTransfer.appendChunk(art.id(), 0, new byte[0], null, UploadProtocol.MCP_JSON_V1, ownerA))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(ArtifactErrorCode.INVALID_ARTIFACT_CHUNK));
        assertThatThrownBy(() -> directTransfer.appendChunk(art.id(), 0, payload, digester.digest("wrong".getBytes(StandardCharsets.UTF_8)), UploadProtocol.MCP_JSON_V1, ownerA))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(ArtifactErrorCode.CHUNK_HASH_MISMATCH));
        assertThatThrownBy(() -> directTransfer.appendChunk(art.id(), 0, payload, sha, UploadProtocol.MCP_JSON_V1, ownerB))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(ArtifactErrorCode.ARTIFACT_NOT_FOUND));
        assertThatThrownBy(() -> directTransfer.appendChunk(art.id(), 0, payload, sha, UploadProtocol.UNSPECIFIED, ownerA))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(ArtifactErrorCode.ARTIFACT_WRONG_PROTOCOL));
        assertThatThrownBy(() -> directTransfer.appendChunk(art.id(), 2, payload, sha, UploadProtocol.MCP_JSON_V1, ownerA))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(ArtifactErrorCode.ARTIFACT_CHUNK_CONFLICT));
        byte[] tooLong = "x".repeat(payload.length + 5).getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> directTransfer.appendChunk(art.id(), 0, tooLong, null, UploadProtocol.MCP_JSON_V1, ownerA))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(ArtifactErrorCode.ARTIFACT_SEQUENCE_OR_SIZE));

        // status / finishUpload ownership enforcement + append after READY
        assertThatThrownBy(() -> directTransfer.status(art.id(), ownerB))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(ArtifactErrorCode.ARTIFACT_NOT_FOUND));
        assertThat(directTransfer.status(art.id()).artifact().id()).isEqualTo(art.id());
        assertThatThrownBy(() -> directTransfer.finishUpload(art.id(), ownerB, true))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(ArtifactErrorCode.ARTIFACT_NOT_FOUND));

        directTransfer.appendChunk(art.id(), 0, payload, sha, UploadProtocol.MCP_JSON_V1, ownerA);
        Operation submitted = directTransfer.finishUpload(art.id(), ownerA, true);
        assertThat(submitted.id()).isNotNull();
        assertThatThrownBy(() -> directTransfer.finishUpload(art.id(), ownerB, true))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(ArtifactErrorCode.ARTIFACT_NOT_FOUND));
        assertThatThrownBy(() -> directTransfer.appendChunk(art.id(), 1, new byte[] {1}, null, UploadProtocol.MCP_JSON_V1, ownerA))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(ArtifactErrorCode.ARTIFACT_NOT_WRITABLE));
        assertThat(directTransfer.beginUpload(
            ownerA, key, resolved.target().id(), resolved.revision(), rpath,
            new FileName("edge.bin"), payload.length, sha, OverwriteMode.FAIL_IF_EXISTS, Elevation.NONE, UploadProtocol.MCP_JSON_V1))
            .isInstanceOf(DirectTransferService.DirectBegin.Begun.class);

        // readDownloadPage & requireVerifiedDownload edge paths
        assertThatThrownBy(() -> directTransfer.readDownloadPage(completedDl.id(), -1, 10))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(ArtifactErrorCode.ARTIFACT_INVALID_RANGE));
        assertThatThrownBy(() -> directTransfer.readDownloadPage(completedDl.id(), 0, 0))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(ArtifactErrorCode.ARTIFACT_INVALID_RANGE));
        assertThatThrownBy(() -> directTransfer.readDownloadPage(completedDl.id(), 999_999, 10))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(ArtifactErrorCode.ARTIFACT_INVALID_RANGE));
        assertThatThrownBy(() -> directTransfer.readDownloadPage(new OperationId("c".repeat(48)), 0, 10))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(RequestErrorCode.OPERATION_NOT_FOUND));
        assertThatThrownBy(() -> directTransfer.readDownloadPage(completedDl.id(), 0, 10, ownerB))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(RequestErrorCode.OPERATION_NOT_FOUND));
        assertThatThrownBy(() -> directTransfer.readDownloadPage(cmdWithOut.id(), 0, 10))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(ArtifactErrorCode.ARTIFACT_NOT_READY));

        var partialPage = directTransfer.readDownloadPage(completedDl.id(), 0, 4);
        assertThat(partialPage.eof()).isFalse();
        assertThat(partialPage.bytes()).isEqualTo(4);
        var tailPage = directTransfer.readDownloadPage(completedDl.id(), partialPage.nextOffset(), 1024);
        assertThat(tailPage.eof()).isTrue();

        assertThatThrownBy(() -> {
            try (DirectTransferService.VerifiedDownload unexpected = directTransfer.requireVerifiedDownload(completedDl.id(), ownerB)) {
                assertThat(unexpected).isNull();
            }
        }).isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(RequestErrorCode.OPERATION_NOT_FOUND));
        assertThatThrownBy(() -> {
            try (DirectTransferService.VerifiedDownload unexpected = directTransfer.requireVerifiedDownload(cmdWithOut.id(), ownerA)) {
                assertThat(unexpected).isNull();
            }
        }).isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(ArtifactErrorCode.ARTIFACT_NOT_READY));
        try (DirectTransferService.VerifiedDownload verified = directTransfer.requireVerifiedDownload(completedDl.id(), ownerA)) {
            assertThat(verified.artifact().spec().fileName().value()).isEqualTo("mcp-dl.txt");
        }
    }

    private static Map<String, SyncToolSpecification> indexSpecs(List<SyncToolSpecification> specs) {
        Map<String, SyncToolSpecification> map = new LinkedHashMap<>();
        for (SyncToolSpecification spec : specs) {
            map.put(spec.tool().name(), spec);
        }
        return map;
    }

    private static JsonNode invokeTool(Map<String, SyncToolSpecification> specs, String name, Map<String, Object> args) {
        CallToolResult res = specs.get(name).callHandler().apply(null, CallToolRequest.builder(name).arguments(args).build());
        String text = ((TextContent) res.content().getFirst()).text();
        return JSON.readTree(text);
    }

    private static void verifyPublicToolValidationAndEdgePaths(
        Map<String, SyncToolSpecification> pubSpecs,
        String revHex,
        String closedSessionId,
        long closedEpoch,
        Digester digester,
        String existingTransferId
    ) {
        TestingAuthenticationToken mcpAuth = new TestingAuthenticationToken(
            new io.github.jaeseongs95.opermand.domain.id.OwnerId("owner"), null, io.github.jaeseongs95.opermand.web.security.McpSecurityConfiguration.ROLE_MCP
        );
        mcpAuth.setAuthenticated(true);
        SecurityContext mcpCtx = SecurityContextHolder.createEmptyContext();
        mcpCtx.setAuthentication(mcpAuth);
        SecurityContext prevCtx = SecurityContextHolder.getContext();
        SecurityContextHolder.setContext(mcpCtx);
        try {
            // submit validation & idempotent replay / conflict / default-target resolution
        assertThat(invokeTool(pubSpecs, "submit", Map.of(
            "kind", "bogus", "operationKey", "pub-err-kind-00001", "expectedTargetRevision", revHex
        )).path("error").path("code").asString()).isEqualTo("INVALID_OPERATION_INPUT");
        assertThat(invokeTool(pubSpecs, "submit", Map.of(
            "kind", "command", "operationKey", "pub-err-nocmd-0001", "expectedTargetRevision", revHex
        )).path("error").path("code").asString()).isEqualTo("OPERATION_INPUT_REQUIRED");
        assertThat(invokeTool(pubSpecs, "submit", Map.of(
            "kind", "source", "operationKey", "pub-err-nosrc-0001", "expectedTargetRevision", revHex
        )).path("error").path("code").asString()).isEqualTo("OPERATION_INPUT_REQUIRED");
        assertThat(invokeTool(pubSpecs, "submit", Map.of(
            "kind", "download", "operationKey", "pub-err-nodl-00001", "expectedTargetRevision", revHex
        )).path("error").path("code").asString()).isEqualTo("OPERATION_INPUT_REQUIRED");
        assertThat(invokeTool(pubSpecs, "submit", Map.of(
            "kind", "command", "operationKey", "bad key!", "expectedTargetRevision", revHex, "command", "id"
        )).path("error").path("code").asString()).isEqualTo("INVALID_OPERATION_REQUEST_KEY");
        assertThat(invokeTool(pubSpecs, "submit", Map.of(
            "kind", "command", "operationKey", "pub-bad-rev-000001", "expectedTargetRevision", "not-a-rev", "command", "id"
        )).path("error").path("code").asString()).isEqualTo("INVALID_OPERATION_INPUT");
        assertThat(invokeTool(pubSpecs, "submit", Map.of(
            "kind", "command", "operationKey", "pub-bad-tgt-000001", "target", "bad target!", "expectedTargetRevision", revHex, "command", "id"
        )).path("error").path("code").asString()).isEqualTo("INVALID_OPERATION_INPUT");
        assertThat(invokeTool(pubSpecs, "submit", Map.of(
            "kind", "command", "operationKey", "pub-bad-ctx-000001", "expectedTargetRevision", revHex, "command", "id", "context", 123
        )).path("error").path("code").asString()).isEqualTo("INVALID_OPERATION_INPUT");
        assertThat(invokeTool(pubSpecs, "submit", Map.of(
            "kind", "source", "operationKey", "pub-bad-argv-00001", "expectedTargetRevision", revHex, "source", "print(1)", "cwd", "/tmp", "argv", "not-a-list"
        )).path("error").path("code").asString()).isEqualTo("INVALID_OPERATION_INPUT");
        assertThat(invokeTool(pubSpecs, "submit", Map.of(
            "kind", "source", "operationKey", "pub-bad-argv2-0001", "expectedTargetRevision", revHex, "source", "print(1)", "cwd", "/tmp", "argv", List.of(42)
        )).path("error").path("code").asString()).isEqualTo("INVALID_OPERATION_INPUT");
        assertThat(invokeTool(pubSpecs, "submit", Map.of(
            "kind", "source", "operationKey", "pub-bad-elev-00001", "expectedTargetRevision", revHex, "source", "print(1)", "cwd", "/tmp", "elevate", "yes"
        )).path("error").path("code").asString()).isEqualTo("INVALID_OPERATION_INPUT");
        assertThat(invokeTool(pubSpecs, "submit", Map.of(
            "kind", "source", "operationKey", "pub-bad-cwd-000001", "expectedTargetRevision", revHex, "source", "print(1)", "cwd", "relative/dir"
        )).path("error").path("code").asString()).isEqualTo("INVALID_OPERATION_INPUT");
        assertThat(invokeTool(pubSpecs, "submit", Map.of(
            "kind", "download", "operationKey", "pub-bad-rpath-0001", "expectedTargetRevision", revHex, "remotePath", "relative/file"
        )).path("error").path("code").asString()).isEqualTo("INVALID_REMOTE_PATH");

        // Omitted target resolves single configured target + idempotent replay + conflict
        JsonNode defaultCmd1 = invokeTool(pubSpecs, "submit", Map.of(
            "kind", "command", "operationKey", "pub-idem-cmd-00001", "expectedTargetRevision", revHex, "command", "uname -a"
        ));
        JsonNode defaultCmd2 = invokeTool(pubSpecs, "submit", Map.of(
            "kind", "command", "operationKey", "pub-idem-cmd-00001", "expectedTargetRevision", revHex, "command", "uname -a"
        ));
        assertThat(defaultCmd1.path("ok").asBoolean()).isTrue();
        assertThat(defaultCmd2.path("data").path("id").asString()).isEqualTo(defaultCmd1.path("data").path("id").asString());
        assertThat(invokeTool(pubSpecs, "submit", Map.of(
            "kind", "command", "operationKey", "pub-idem-cmd-00001", "expectedTargetRevision", revHex, "command", "id"
        )).path("error").path("code").asString()).isEqualTo("OPERATION_KEY_CONFLICT");

        // source + elevate=true and download + elevate=true
        assertThat(invokeTool(pubSpecs, "submit", Map.of(
            "kind", "source", "operationKey", "pub-src-elev-00001", "expectedTargetRevision", revHex, "source", "print(1)", "cwd", "/tmp", "elevate", true
        )).path("ok").asBoolean()).isTrue();
        assertThat(invokeTool(pubSpecs, "submit", Map.of(
            "kind", "download", "operationKey", "pub-dl-elev-000001", "expectedTargetRevision", revHex, "remotePath", "/tmp/elev.bin", "elevate", true
        )).path("ok").asBoolean()).isTrue();

        // observe edge errors & numeric coercion (Byte, Short, Long, BigInteger, BigDecimal, Float, Double, NaN, overflow)
        String cmdId = defaultCmd1.path("data").path("id").asString();
        assertThat(invokeTool(pubSpecs, "observe", Map.of()).path("error").path("code").asString()).isEqualTo("OPERATION_LOOKUP_REQUIRED");
        assertThat(invokeTool(pubSpecs, "observe", Map.of("id", "a".repeat(48))).path("error").path("code").asString()).isEqualTo("OPERATION_NOT_FOUND");
        assertThat(invokeTool(pubSpecs, "observe", Map.of("operationKey", "missing-obs-key-0001")).path("error").path("code").asString()).isEqualTo("OPERATION_NOT_FOUND");
        assertThat(invokeTool(pubSpecs, "observe", Map.of("id", "bad-id")).path("error").path("code").asString()).isEqualTo("INVALID_OPERATION_INPUT");
        assertThat(invokeTool(pubSpecs, "observe", Map.of("id", cmdId, "includeOutput", true, "maxBytes", 0)).path("error").path("code").asString()).isEqualTo("INVALID_OPERATION_INPUT");
        assertThat(invokeTool(pubSpecs, "observe", Map.of("id", cmdId, "includeOutput", true, "cursor", 1.5)).path("error").path("code").asString()).isEqualTo("INVALID_OPERATION_INPUT");
        assertThat(invokeTool(pubSpecs, "observe", Map.of("id", cmdId, "waitMs", Double.NaN)).path("error").path("code").asString()).isEqualTo("INVALID_OPERATION_INPUT");
        assertThat(invokeTool(pubSpecs, "observe", Map.of("id", cmdId, "waitMs", BigInteger.ONE.shiftLeft(80))).path("error").path("code").asString()).isEqualTo("INVALID_OPERATION_INPUT");
        assertThat(invokeTool(pubSpecs, "observe", Map.of("id", cmdId, "waitMs", new BigDecimal("1.5"))).path("error").path("code").asString()).isEqualTo("INVALID_OPERATION_INPUT");
        assertThat(invokeTool(pubSpecs, "observe", Map.of("id", cmdId, "waitMs", "bad")).path("error").path("code").asString()).isEqualTo("INVALID_OPERATION_INPUT");
        assertThat(invokeTool(pubSpecs, "observe", Map.of("id", cmdId, "waitMs", (byte) 0)).path("ok").asBoolean()).isTrue();
        assertThat(invokeTool(pubSpecs, "observe", Map.of("id", cmdId, "waitMs", (short) 0)).path("ok").asBoolean()).isTrue();
        assertThat(invokeTool(pubSpecs, "observe", Map.of("id", cmdId, "waitMs", 0L)).path("ok").asBoolean()).isTrue();
        assertThat(invokeTool(pubSpecs, "observe", Map.of("id", cmdId, "waitMs", BigInteger.ZERO)).path("ok").asBoolean()).isTrue();
        assertThat(invokeTool(pubSpecs, "observe", Map.of("id", cmdId, "waitMs", BigDecimal.ZERO)).path("ok").asBoolean()).isTrue();
        assertThat(invokeTool(pubSpecs, "observe", Map.of("id", cmdId, "waitMs", 0.0f)).path("ok").asBoolean()).isTrue();
        assertThat(invokeTool(pubSpecs, "observe", Map.of("id", cmdId, "waitMs", 0.0d)).path("ok").asBoolean()).isTrue();

        // files edge errors (invalid uuid, invalid action, move missing required fields, move conflicting field)
        String fakeUuid = "00000000-0000-4000-8000-000000000001";
        assertThat(invokeTool(pubSpecs, "files", Map.of(
            "action", "stat", "uuid", "not-a-uuid", "operationKey", "files-bad-uuid-0001"
        )).path("error").path("code").asString()).isEqualTo("INVALID_OPERATION_KEY");
        assertThat(invokeTool(pubSpecs, "files", Map.of(
            "action", "rename", "uuid", fakeUuid, "operationKey", "files-bad-act-00001"
        )).path("error").path("code").asString()).isEqualTo("INVALID_OPERATION_INPUT");
        assertThat(invokeTool(pubSpecs, "files", Map.of(
            "action", "move", "uuid", fakeUuid, "operationKey", "files-move-req-0001"
        )).path("error").path("code").asString()).isEqualTo("FILE_ACTION_INPUT_REQUIRED");
        assertThat(invokeTool(pubSpecs, "files", Map.of(
            "action", "move", "uuid", fakeUuid, "operationKey", "files-move-conf-001", "extraField", true
        )).path("error").path("code").asString()).isEqualTo("FILE_ACTION_INPUT_CONFLICT");

        // artifact-begin / chunk / status / finish / read edge errors
        byte[] artBytes = "mcp-art-edge".getBytes(StandardCharsets.UTF_8);
        String artSha = digester.digest(artBytes).hex();
        assertThat(invokeTool(pubSpecs, "artifact-begin", Map.of(
            "operationKey", "art-neg-size-00001", "target", "default", "expectedTargetRevision", revHex,
            "fileName", "a.txt", "size", -1, "sha256", artSha, "remotePath", "/tmp/a.txt"
        )).path("error").path("code").asString()).isEqualTo("INVALID_FILE_SIZE");
        assertThat(invokeTool(pubSpecs, "artifact-begin", Map.of(
            "operationKey", "art-bad-name-00001", "target", "default", "expectedTargetRevision", revHex,
            "fileName", "../bad", "size", artBytes.length, "sha256", artSha, "remotePath", "/tmp/a.txt"
        )).path("error").path("code").asString()).isEqualTo("ARTIFACT_INVALID_FILENAME");
        assertThat(invokeTool(pubSpecs, "artifact-begin", Map.of(
            "operationKey", "art-bad-hash-00001", "target", "default", "expectedTargetRevision", revHex,
            "fileName", "a.txt", "size", artBytes.length, "sha256", "not-a-hash", "remotePath", "/tmp/a.txt"
        )).path("error").path("code").asString()).isEqualTo("ARTIFACT_INVALID_HASH");
        JsonNode artBegun = invokeTool(pubSpecs, "artifact-begin", Map.of(
            "operationKey", "art-ok-edge-000001", "target", "default", "expectedTargetRevision", revHex,
            "fileName", "edge.txt", "size", artBytes.length, "sha256", artSha, "remotePath", "/tmp/edge.txt",
            "overwrite", true, "elevate", true
        ));
        assertThat(artBegun.path("ok").asBoolean()).isTrue();
        String artId = artBegun.path("data").path("id").asString();
        assertThat(invokeTool(pubSpecs, "artifact-status", Map.of("id", artId)).path("ok").asBoolean()).isTrue();
        assertThat(invokeTool(pubSpecs, "artifact-status", Map.of("id", "bad-art-id")).path("error").path("code").asString()).isEqualTo("ARTIFACT_NOT_FOUND");
        assertThat(invokeTool(pubSpecs, "artifact-chunk", Map.of(
            "id", artId, "sequence", -1, "data", Base64.getEncoder().encodeToString(artBytes)
        )).path("error").path("code").asString()).isEqualTo("ARTIFACT_SEQUENCE_OR_SIZE");
        assertThat(invokeTool(pubSpecs, "artifact-chunk", Map.of(
            "id", artId, "sequence", 0, "data", Base64.getEncoder().encodeToString(artBytes)
        )).path("ok").asBoolean()).isTrue();
        assertThat(invokeTool(pubSpecs, "artifact-finish", Map.of("id", artId)).path("ok").asBoolean()).isTrue();
        assertThat(invokeTool(pubSpecs, "artifact-read", Map.of(
            "id", existingTransferId, "offsetBytes", 0, "maxBytes", 0
        )).path("error").path("code").asString()).isEqualTo("ARTIFACT_INVALID_RANGE");

        // desktop-open legacy requestKey + desktop-status / observe / input stale epoch, closed session, unknown session
        assertThat(invokeTool(pubSpecs, "desktop-open", Map.of(
            "target", "default", "expectedTargetRevision", revHex, "requestKey", "old", "operationKey", "desk-reqkey-000001"
        )).path("error").path("code").asString()).isEqualTo("INVALID_OPERATION_INPUT");
        assertThat(invokeTool(pubSpecs, "desktop-status", Map.of("sessionId", "missing-session", "epoch", 1))
            .path("error").path("code").asString()).isEqualTo("DESKTOP_NOT_FOUND");
        assertThat(invokeTool(pubSpecs, "desktop-status", Map.of("sessionId", closedSessionId, "epoch", closedEpoch + 9))
            .path("error").path("code").asString()).isEqualTo("DESKTOP_STALE_LEASE");
        assertThat(invokeTool(pubSpecs, "desktop-status", Map.of("sessionId", closedSessionId, "epoch", closedEpoch))
            .path("error").path("code").asString()).isEqualTo("DESKTOP_STALE_LEASE");
        assertThat(invokeTool(pubSpecs, "desktop-observe", Map.of("sessionId", closedSessionId, "epoch", closedEpoch))
            .path("error").path("code").asString()).isEqualTo("DESKTOP_STALE_LEASE");
        assertThat(invokeTool(pubSpecs, "desktop-input", Map.of(
            "sessionId", closedSessionId, "epoch", closedEpoch, "requestKey", "desk-stale-req-1",
            "frameId", "f1", "geometryRevision", 1, "sequence", 1, "actions", List.of(Map.of("type", "text", "text", "a"))
        )).path("error").path("code").asString()).isEqualTo("DESKTOP_STALE_LEASE");
        } finally {
            SecurityContextHolder.setContext(prevCtx);
        }
    }

    private static void verifyUiToolEdgePaths(
        Map<String, SyncToolSpecification> uiSpecs,
        Operation cmdWithOut,
        Operation completedDl,
        OutputManifestStore outputManifests,
        Digester digester
    ) {
        TestingAuthenticationToken ownerAuthToken = new TestingAuthenticationToken(
            new AdminPrincipal.OwnerToken(), null, BearerTokenAuthenticationProvider.ROLE_OWNER
        );
        ownerAuthToken.setAuthenticated(true);
        SecurityContext ownerCtx = SecurityContextHolder.createEmptyContext();
        ownerCtx.setAuthentication(ownerAuthToken);
        SecurityContextHolder.setContext(ownerCtx);
        try {
            // show-approval unknown operation -> error
            assertThat(invokeTool(uiSpecs, "show-approval", Map.of("id", "b".repeat(48))).path("ok").asBoolean()).isFalse();

            // show-file-transfer without target (default target resolution) + elevate=true + overwrite=true
            CallToolResult showFtDefault = uiSpecs.get("show-file-transfer").callHandler().apply(
                null,
                CallToolRequest.builder("show-file-transfer").arguments(Map.of(
                    "direction", "upload", "remotePath", "/tmp/ui-default.txt", "elevate", true, "overwrite", true
                )).build()
            );
            assertThat(showFtDefault.isError()).isFalse();
            Map<?, ?> ftMeta = sshApprovalMeta(showFtDefault);
            assertThat(ftMeta.get("uiEnabled")).isEqualTo(true);
            String defaultFtTicket = String.valueOf(ftMeta.get("bootstrapTicket"));

            // ui-upload-begin with invalid transfer object & bad ticket & valid default target + elevate/overwrite
            assertThat(invokeTool(uiSpecs, "ui-upload-begin", Map.of(
                "transfer", "not-a-map", "ticket", defaultFtTicket, "fileName", "x.txt", "size", 3, "sha256", digester.digest("abc".getBytes(StandardCharsets.UTF_8)).hex()
            )).path("ok").asBoolean()).isFalse();
            assertThat(invokeTool(uiSpecs, "ui-upload-begin", Map.of(
                "transfer", Map.of("direction", "upload", "remotePath", "/tmp/ui-default.txt", "elevate", true, "overwrite", true),
                "ticket", "wrong-ticket", "fileName", "x.txt", "size", 3, "sha256", digester.digest("abc".getBytes(StandardCharsets.UTF_8)).hex()
            )).path("ok").asBoolean()).isFalse();

            byte[] defBytes = "def".getBytes(StandardCharsets.UTF_8);
            CallToolResult defBegin = uiSpecs.get("ui-upload-begin").callHandler().apply(
                null,
                CallToolRequest.builder("ui-upload-begin").arguments(Map.of(
                    "transfer", Map.of("direction", "upload", "remotePath", "/tmp/ui-default.txt", "elevate", true, "overwrite", true),
                    "ticket", defaultFtTicket, "fileName", "x.txt", "size", defBytes.length, "sha256", digester.digest(defBytes).hex()
                )).build()
            );
            JsonNode defBeginJson = JSON.readTree(((TextContent) defBegin.content().getFirst()).text());
            String defTransferId = defBeginJson.path("transferId").asString();
            String defUploadTicket = String.valueOf(sshApprovalMeta(defBegin).get("uploadTicket"));

            // ui-upload-chunk & finish with wrong ticket -> error, then valid finish & show-approval on upload op + ui-decide-request invalid action & approve
            assertThat(invokeTool(uiSpecs, "ui-upload-chunk", Map.of(
                "id", defTransferId, "ticket", "wrong", "sequence", 0, "data", Base64.getEncoder().encodeToString(defBytes)
            )).path("ok").asBoolean()).isFalse();
            assertThat(invokeTool(uiSpecs, "ui-upload-finish", Map.of(
                "id", defTransferId, "ticket", "wrong"
            )).path("ok").asBoolean()).isFalse();
            assertThat(uiSpecs.get("ui-upload-chunk").callHandler().apply(
                null,
                CallToolRequest.builder("ui-upload-chunk").arguments(Map.of(
                    "id", defTransferId, "ticket", defUploadTicket, "sequence", 0, "data", Base64.getEncoder().encodeToString(defBytes)
                )).build()
            ).isError()).isFalse();
            CallToolResult defFinish = uiSpecs.get("ui-upload-finish").callHandler().apply(
                null,
                CallToolRequest.builder("ui-upload-finish").arguments(Map.of("id", defTransferId, "ticket", defUploadTicket)).build()
            );
            String uploadOpId = JSON.readTree(((TextContent) defFinish.content().getFirst()).text()).path("id").asString();
            String uploadDecideTicket = String.valueOf(sshApprovalMeta(defFinish).get("decisionTicket"));
            assertThat(invokeTool(uiSpecs, "ui-decide-request", Map.of(
                "id", uploadOpId, "action", "unknown", "ticket", uploadDecideTicket
            )).path("ok").asBoolean()).isFalse();
            JsonNode approvedUp = invokeTool(uiSpecs, "ui-decide-request", Map.of(
                "id", uploadOpId, "action", "approve", "ticket", uploadDecideTicket
            ));
            assertThat(approvedUp.path("state").asString()).isIn("queued", "running", "completed", "failed");
            assertThat(invokeTool(uiSpecs, "ui-decide-request", Map.of(
                "id", uploadOpId, "action", "deny", "ticket", uploadDecideTicket
            )).path("ok").asBoolean()).isFalse();

            // show-approval on upload op & ui-read-command-output with omitted optional offsetBytes/maxBytes
            assertThat(invokeTool(uiSpecs, "show-approval", Map.of("id", uploadOpId)).path("kind").asString()).isEqualTo("upload");
            CallToolResult showCmd = uiSpecs.get("show-approval").callHandler().apply(
                null,
                CallToolRequest.builder("show-approval").arguments(Map.of("id", cmdWithOut.id().value())).build()
            );
            String outTicket = String.valueOf(sshApprovalMeta(showCmd).get("outputTicket"));
            String realOutputId = outputManifests.findByOperation(cmdWithOut.id()).orElseThrow().id().value();
            CallToolResult readDefault = uiSpecs.get("ui-read-command-output").callHandler().apply(null, CallToolRequest.builder("ui-read-command-output")
                .arguments(Map.of("id", cmdWithOut.id().value(), "outputId", realOutputId, "ticket", outTicket))
                .build());
            assertThat(readDefault.isError()).isFalse();
            assertThat(String.valueOf(readDefault.meta().get("sshOutput"))).contains("hello output");
            assertThat(completedDl.id().value()).hasSize(48);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private static void verifyAdminSystemAndHistoryEdgePaths(
        RestClient adminHttp,
        String ownerAuth,
        String revHex,
        Operation cmdWithOut,
        Operation completedDl
    ) {
        // Capacity edge validation (expectedVersion, out-of-range, non-array targets, bad item, bad targetId, inherited null override)
        Reply capGet = adminGet(adminHttp, "/api/capacity", ownerAuth);
        long capVer = JSON.readTree(capGet.body()).get("version").asLong();
        assertThat(adminPost(adminHttp, "/api/capacity", ownerAuth,
            "{\"expectedVersion\":" + capVer + ",\"queueCapacity\":25,\"maxConcurrency\":2,\"targets\":[{\"targetId\":\"default\",\"queueCapacity\":null,\"maxConcurrency\":null}]}")
            .status()).isEqualTo(200);
        assertThat(adminPost(adminHttp, "/api/capacity", ownerAuth,
            "{\"expectedVersion\":1,\"queueCapacity\":0,\"maxConcurrency\":2}").status()).isEqualTo(400);
        assertThat(adminPost(adminHttp, "/api/capacity", ownerAuth,
            "{\"expectedVersion\":1,\"queueCapacity\":\"bad\",\"maxConcurrency\":2}").status()).isEqualTo(400);
        assertThat(adminPost(adminHttp, "/api/capacity", ownerAuth,
            "{\"expectedVersion\":1,\"queueCapacity\":10,\"maxConcurrency\":2,\"targets\":\"not-array\"}").status()).isEqualTo(400);
        assertThat(adminPost(adminHttp, "/api/capacity", ownerAuth,
            "{\"expectedVersion\":1,\"queueCapacity\":10,\"maxConcurrency\":2,\"targets\":[{}]}").status()).isEqualTo(400);
        assertThat(adminPost(adminHttp, "/api/capacity", ownerAuth,
            "{\"expectedVersion\":1,\"queueCapacity\":10,\"maxConcurrency\":2,\"targets\":[{\"targetId\":\"bad id!\"}]}").status()).isEqualTo(400);

        // Command-policy validation & explicit targetConnection/profile/os/commands/toggles/sourceExecutionContract branches
        assertThat(adminPost(adminHttp, "/api/command-policy", ownerAuth,
            "{\"expectedRevision\":-1,\"reviewToken\":\"t\",\"acknowledged\":true,\"policy\":{\"targets\":[]}}").status()).isEqualTo(400);
        assertThat(adminPost(adminHttp, "/api/command-policy", ownerAuth,
            "{\"expectedRevision\":0,\"reviewToken\":123,\"acknowledged\":true,\"policy\":{\"targets\":[]}}").status()).isEqualTo(400);
        assertThat(adminPost(adminHttp, "/api/command-policy", ownerAuth,
            "{\"expectedRevision\":0,\"reviewToken\":\"t\",\"acknowledged\":\"yes\",\"policy\":{\"targets\":[]}}").status()).isEqualTo(400);
        assertThat(adminPost(adminHttp, "/api/command-policy/review", ownerAuth,
            "{\"expectedRevision\":0,\"policy\":\"not-obj\"}").status()).isEqualTo(400);
        assertThat(adminPost(adminHttp, "/api/command-policy/review", ownerAuth,
            "{\"expectedRevision\":0,\"policy\":{\"targets\":null}}").status()).isEqualTo(200);
        assertThat(adminPost(adminHttp, "/api/command-policy/review", ownerAuth,
            "{\"expectedRevision\":0,\"policy\":{\"targets\":\"bad\"}}").status()).isEqualTo(400);
        assertThat(adminPost(adminHttp, "/api/command-policy/review", ownerAuth,
            "{\"expectedRevision\":0,\"policy\":{\"targets\":[{}]}}").status()).isEqualTo(400);
        assertThat(adminPost(adminHttp, "/api/command-policy/review", ownerAuth,
            "{\"expectedRevision\":0,\"policy\":{\"targets\":[{\"targetId\":\"bad id!\"}]}}").status()).isEqualTo(400);
        assertThat(adminPost(adminHttp, "/api/command-policy/review", ownerAuth,
            "{\"expectedRevision\":0,\"policy\":{\"targets\":[{\"targetId\":\"default\",\"targetConnection\":\"ssh://ops@alpha.internal:22\",\"profile\":\"alpha_rw\",\"os\":\"solaris\"}]}}")
            .status()).isEqualTo(400);
        assertThat(adminPost(adminHttp, "/api/command-policy/review", ownerAuth,
            "{\"expectedRevision\":0,\"policy\":{\"targets\":[{\"targetId\":\"default\",\"commands\":\"bad\"}]}}").status()).isEqualTo(400);
        assertThat(adminPost(adminHttp, "/api/command-policy/review", ownerAuth,
            "{\"expectedRevision\":0,\"policy\":{\"targets\":[{\"targetId\":\"default\",\"commands\":[123]}]}}").status()).isEqualTo(400);
        assertThat(adminPost(adminHttp, "/api/command-policy/review", ownerAuth,
            "{\"expectedRevision\":0,\"policy\":{\"targets\":[{\"targetId\":\"default\",\"commands\":[\"bad cmd!\"]}]}}").status()).isEqualTo(400);
        assertThat(adminPost(adminHttp, "/api/command-policy/review", ownerAuth,
            "{\"expectedRevision\":0,\"policy\":{\"targets\":[{\"targetId\":\"default\",\"automaticUploads\":\"bad\"}]}}").status()).isEqualTo(400);
        assertThat(adminPost(adminHttp, "/api/command-policy/review", ownerAuth,
            "{\"expectedRevision\":0,\"policy\":{\"targets\":[{\"targetId\":\"default\",\"sourceExecutionContract\":123}]}}").status()).isEqualTo(400);
        assertThat(adminPost(adminHttp, "/api/command-policy/review", ownerAuth,
            "{\"expectedRevision\":0,\"policy\":{\"targets\":[{\"targetId\":\"default\",\"sourceExecutionContract\":\"unknown\"}]}}").status()).isEqualTo(400);
        String connHex = "a".repeat(64);
        assertThat(adminPost(adminHttp, "/api/command-policy/review", ownerAuth,
            "{\"expectedRevision\":0,\"policy\":{\"targets\":[{\"targetId\":\"default\",\"targetConnection\":\"not-hex\",\"profile\":\"alpha_rw\",\"os\":\"linux\"}]}}")
            .status()).isEqualTo(400);
        assertThat(adminPost(adminHttp, "/api/command-policy/review", ownerAuth,
            "{\"expectedRevision\":0,\"policy\":{\"targets\":[{\"targetId\":\"default\",\"targetConnection\":\"" + connHex + "\",\"profile\":\"alpha_rw\",\"os\":\"linux\",\"commands\":[\"ls\"],\"deniedCommands\":[\"rm\"],\"automaticUploads\":true,\"automaticDownloads\":false,\"automaticSudo\":false,\"testServer\":false,\"sourceExecutionContract\":\"python-source-v1\"}]}}")
            .status()).isEqualTo(200);
        Reply bareWindowsCmd = adminPost(adminHttp, "/api/command-policy/review", ownerAuth,
            "{\"expectedRevision\":0,\"policy\":{\"targets\":[{\"targetId\":\"default\",\"targetConnection\":\"" + connHex + "\",\"profile\":\"alpha_rw\",\"os\":\"windows\",\"commands\":[\"dir\"],\"sourceExecutionContract\":\"none\"}]}}");
        assertThat(bareWindowsCmd.status()).isEqualTo(400);
        assertThat(bareWindowsCmd.body()).contains("INVALID_OPERATION_INPUT");
        Reply validWindowsCmd = adminPost(adminHttp, "/api/command-policy/review", ownerAuth,
            "{\"expectedRevision\":0,\"policy\":{\"targets\":[{\"targetId\":\"default\",\"targetConnection\":\"" + connHex + "\",\"profile\":\"alpha_rw\",\"os\":\"windows\",\"commands\":[\"cmd.exe\"],\"sourceExecutionContract\":\"none\"}]}}");
        assertThat(validWindowsCmd.status()).isEqualTo(200);
        assertThat(validWindowsCmd.body()).contains("\"reviewToken\"", "\"cmd.exe\"", "\"os\":\"windows\"");

        // Maintenance release invalid X-Maintenance-Compare-Required header -> 400
        Reply badCompare = adminHttp.post().uri("/api/maintenance/release")
            .header(HttpHeaders.AUTHORIZATION, ownerAuth)
            .header("X-Maintenance-Compare-Required", "2")
            .exchange((_, res) -> new Reply(res.getStatusCode().value(), new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8)), true);
        assertThat(badCompare.status()).isEqualTo(400);

        // History edge filters: invalid target, overlong q, negative/non-numeric from, future from, past to, valid cursor, state, q match variants
        assertThat(adminGet(adminHttp, "/api/history?target=bad!target", ownerAuth).status()).isEqualTo(400);
        assertThat(adminGet(adminHttp, "/api/history?q=" + "x".repeat(257), ownerAuth).status()).isEqualTo(413);
        assertThat(adminGet(adminHttp, "/api/history?from=-1", ownerAuth).status()).isEqualTo(400);
        assertThat(adminGet(adminHttp, "/api/history?from=notanumber", ownerAuth).status()).isEqualTo(400);
        assertThat(adminGet(adminHttp, "/api/history?from=9999999999999", ownerAuth).status()).isEqualTo(200);
        assertThat(adminGet(adminHttp, "/api/history?to=1", ownerAuth).status()).isEqualTo(200);
        assertThat(adminGet(adminHttp, "/api/history?cursor=1700000000000:" + "a".repeat(48), ownerAuth).status()).isEqualTo(200);
        assertThat(adminGet(adminHttp, "/api/history?state=completed&q=" + cmdWithOut.id().value(), ownerAuth).status()).isEqualTo(200);
        assertThat(adminGet(adminHttp, "/api/history?state=COMPLETED&q=mcp-dl.txt", ownerAuth).status()).isEqualTo(200);
        assertThat(adminGet(adminHttp, "/api/history?q=ui-default.txt", ownerAuth).status()).isEqualTo(200);
        assertThat(adminGet(adminHttp, "/api/history?q=nonexistent-needle-xyz", ownerAuth).status()).isEqualTo(200);
        assertThat(revHex).isNotBlank();
        assertThat(completedDl.id().value()).isNotBlank();
    }

    private static void verifyFileTransferAdminEdgePaths(
        RestClient adminHttp,
        String ownerAuth,
        String revHex,
        Digester digester,
        Operation completedDl
    ) {
        byte[] upBytes = "admin-transfer-edge".getBytes(StandardCharsets.UTF_8);
        String upSha = digester.digest(upBytes).hex();
        String upB64 = Base64.getEncoder().encodeToString(upBytes);

        // Validation errors on POST /api/files/uploads
        assertThat(adminPost(adminHttp, "/api/files/uploads", ownerAuth,
            "{\"fileName\":\"../bad\",\"size\":1,\"sha256\":\"" + upSha + "\",\"remotePath\":\"/tmp/x\",\"target\":\"default\",\"expectedTargetRevision\":\"" + revHex + "\"}")
            .status()).isEqualTo(400);
        assertThat(adminPost(adminHttp, "/api/files/uploads", ownerAuth,
            "{\"fileName\":\"ok.txt\",\"size\":1,\"sha256\":\"bad\",\"remotePath\":\"/tmp/x\",\"target\":\"default\",\"expectedTargetRevision\":\"" + revHex + "\"}")
            .status()).isEqualTo(400);
        assertThat(adminPost(adminHttp, "/api/files/uploads", ownerAuth,
            "{\"fileName\":\"ok.txt\",\"size\":-1,\"sha256\":\"" + upSha + "\",\"remotePath\":\"/tmp/x\",\"target\":\"default\",\"expectedTargetRevision\":\"" + revHex + "\"}")
            .status()).isEqualTo(400);
        assertThat(adminPost(adminHttp, "/api/files/uploads", ownerAuth,
            "{\"fileName\":\"ok.txt\",\"size\":1,\"sha256\":\"" + upSha + "\",\"remotePath\":\"/tmp/x\",\"overwrite\":\"yes\"}")
            .status()).isEqualTo(400);
        assertThat(adminPost(adminHttp, "/api/files/uploads", ownerAuth,
            "{\"fileName\":\"ok.txt\",\"size\":1,\"sha256\":\"" + upSha + "\",\"remotePath\":\"/tmp/x\",\"target\":123}")
            .status()).isEqualTo(400);

        // Valid upload begin with overwrite=true, elevate=true, target=null -> GET open upload status -> bad chunks -> valid chunk -> finish
        Reply begun = adminPost(adminHttp, "/api/files/uploads", ownerAuth,
            "{\"fileName\":\"ok.txt\",\"size\":" + upBytes.length + ",\"sha256\":\"" + upSha + "\",\"remotePath\":\"/tmp/admin-ok.txt\",\"overwrite\":true,\"elevate\":true,\"target\":null}");
        assertThat(begun.status()).isEqualTo(200);
        String transferId = JSON.readTree(begun.body()).path("transferId").asString();

        Reply openStatus = adminGet(adminHttp, "/api/files/uploads/" + transferId, ownerAuth);
        assertThat(openStatus.status()).isEqualTo(200);
        assertThat(JSON.readTree(openStatus.body()).path("transfer").path("overwrite").asBoolean()).isTrue();
        assertThat(JSON.readTree(openStatus.body()).path("transfer").path("elevate").asBoolean()).isTrue();

        assertThat(adminPost(adminHttp, "/api/files/uploads/" + transferId + "/chunks", ownerAuth,
            "{\"sequence\":\"bad\",\"data\":\"" + upB64 + "\"}").status()).isEqualTo(400);
        assertThat(adminPost(adminHttp, "/api/files/uploads/" + transferId + "/chunks", ownerAuth,
            "{\"sequence\":-1,\"data\":\"" + upB64 + "\"}").status()).isEqualTo(400);
        assertThat(adminPost(adminHttp, "/api/files/uploads/" + transferId + "/chunks", ownerAuth,
            "{\"sequence\":0,\"data\":\"\"}").status()).isEqualTo(400);
        assertThat(adminPost(adminHttp, "/api/files/uploads/" + transferId + "/chunks", ownerAuth,
            "{\"sequence\":0,\"data\":\"!!!=\"}").status()).isEqualTo(400);
        assertThat(adminPost(adminHttp, "/api/files/uploads/" + transferId + "/chunks", ownerAuth,
            "{\"sequence\":0,\"data\":\"AB==\"}").status()).isEqualTo(400);
        assertThat(adminPost(adminHttp, "/api/files/uploads/" + transferId + "/chunks", ownerAuth,
            "{\"sequence\":0,\"data\":\"" + upB64 + "\"}").status()).isEqualTo(200);
        assertThat(adminPost(adminHttp, "/api/files/uploads/" + transferId + "/finish", ownerAuth, "{}").status()).isEqualTo(200);

        // Download request with elevate=true + download link creation for completed download
        assertThat(adminPost(adminHttp, "/api/files/downloads", ownerAuth,
            "{\"remotePath\":\"/tmp/admin-elev-dl.txt\",\"elevate\":true,\"target\":\"default\",\"expectedTargetRevision\":\"" + revHex + "\"}").status()).isEqualTo(200);
        Reply dlLink = adminPost(adminHttp, "/api/" + completedDl.id().value() + "/download", ownerAuth, "{}");
        assertThat(dlLink.status()).isEqualTo(200);
        assertThat(JSON.readTree(dlLink.body()).path("downloadUrl").asString()).contains("/downloads/" + completedDl.id().value() + "/");
    }

    private static Operation seedCompletedCommandWithOutput(
        OperationIntake intake,
        OperationJournal journal,
        ClaimStore claimStore,
        ConcurrencyLimits limits,
        OutputManifestStore manifests,
        OutputPayloadStore payloads,
        Digester digester,
        Clock clock,
        TransactionTemplate writeTx,
        ResolvedTarget resolved
    ) {
        String outputText = "hello output line 1\nline 2\n";
        Operation op = intake.submit(NewOperation.of(
            digester, new RequestKey("cmd-with-output-0001"), new OwnerId("owner"),
            resolved.target().id(), resolved.revision(), resolved.target().writeProfile(),
            new CommandInput(new CommandText("echo out"), new Utf8Text(""), new Utf8Text("")),
            new ConflictKey.None(), new Deadline.None()
        ));
        Instant now = clock.instant();
        Operation settled = writeTx.execute(_ -> {
            Operation s1 = journal.save(op.enqueue(new StartAuthority.Owner(), now), op.version());
            Operation s2 = ((ClaimResult.Claimed) claimStore.claim(s1.id(), s1.version(), limits, now)).operation();
            Operation s3 = journal.save(s2.markRunning(now), s2.version());
            return journal.save(s3.settle(ExecutionOutcome.exited(0, List.of("ok")), now), s3.version());
        });
        byte[] textBytes = outputText.getBytes(StandardCharsets.UTF_8);
        byte[] jsonBytes = ("{\"text\":\"" + outputText.replace("\n", "\\n") + "\"}").getBytes(StandardCharsets.UTF_8);
        OutputBinding binding = new OutputBinding(settled.id(), new OutputTarget.Bound(resolved.target().id(), resolved.revision()));
        OutputReservation.Reserved res = (OutputReservation.Reserved) writeTx.execute(_ ->
            manifests.reserve(binding, textBytes.length + jsonBytes.length, now, payloads.usable())
        );
        OutputFormats formats = payloads.finish(res.id(), jsonBytes, textBytes);
        writeTx.executeWithoutResult(_ -> manifests.markReady(res.id(), formats, textBytes.length + jsonBytes.length));
        return settled;
    }

    private static Operation seedCompletedDownload(
        OperationIntake intake,
        OperationJournal journal,
        ClaimStore claimStore,
        ConcurrencyLimits limits,
        ArtifactRegistry registry,
        ArtifactPayloadStore payloadStore,
        Digester digester,
        Clock clock,
        TransactionTemplate writeTx,
        ResolvedTarget resolved,
        RemotePath reportPath,
        byte[] bytes,
        Digest sha256
    ) {
        DownloadInput input = new DownloadInput(
            reportPath, Elevation.NONE,
            new FileBinding.Bound(new FileTargetBinding(resolved.target().id(), resolved.revision())),
            new Utf8Text(""), new Utf8Text("")
        );
        Operation op = intake.submit(NewOperation.of(
            digester, new RequestKey("dl-cov-completed-001"), new OwnerId("owner"),
            resolved.target().id(), resolved.revision(), resolved.target().writeProfile(),
            input, new ConflictKey.None(), new Deadline.None()
        ));
        Instant now = clock.instant();
        ArtifactSpec artSpec = new ArtifactSpec(
            ArtifactDirection.DOWNLOAD, new FileName("mcp-dl.txt"), bytes.length,
            new ArtifactOrigin.Transfer(),
            new ArtifactDestination.Assigned(reportPath, resolved.target().id(), resolved.revision(), BindingKind.BOUND),
            OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.UNSPECIFIED,
            ArtifactRetention.RELEASABLE, StagingTimes.defaults().download()
        );
        record Seeded(Operation operation, ArtifactReservation.Reserved reserved) {
        }
        Seeded seeded = writeTx.execute(_ -> {
            Operation s1 = journal.save(op.enqueue(new StartAuthority.Owner(), now), op.version());
            Operation s2 = ((ClaimResult.Claimed) claimStore.claim(s1.id(), s1.version(), limits, now)).operation();
            Operation s3 = journal.save(s2.markRunning(now), s2.version());
            Operation settled = journal.save(s3.settle(ExecutionOutcome.exited(0, List.of()), now), s3.version());
            ArtifactReservation.Reserved res = (ArtifactReservation.Reserved) registry.reserve(artSpec, now, DiskCheck.measure(payloadStore::usable));
            return new Seeded(settled, res);
        });
        payloadStore.append(seeded.reserved().id(), 0L, bytes);
        writeTx.executeWithoutResult(_ -> {
            registry.append(seeded.reserved().id(), 0, new ChunkDigest(bytes.length, sha256));
            registry.completeDownload(seeded.reserved().id(), sha256);
            registry.attachDownload(seeded.reserved().id(), seeded.operation().id());
        });
        return seeded.operation();
    }

    private static String initMcp(RestClient mcpHttp) {
        Map<String, Object> body = Map.of(
            "jsonrpc", "2.0", "id", 1, "method", "initialize",
            "params", Map.of("protocolVersion", "2025-06-18", "capabilities", Map.of(), "clientInfo", Map.of("name", "cov", "version", "1"))
        );
        String sessionId = Objects.requireNonNull(
            mcpHttp.post().uri("/mcp")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + MCP_TOKEN)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
                .body(JSON.writeValueAsString(body))
                .exchange((_, res) -> res.getHeaders().getFirst("Mcp-Session-Id"), true),
            "Mcp-Session-Id"
        );
        mcpHttp.post().uri("/mcp")
            .header(HttpHeaders.AUTHORIZATION, "Bearer " + MCP_TOKEN)
            .header("Mcp-Session-Id", sessionId)
            .contentType(MediaType.APPLICATION_JSON)
            .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
            .body("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}")
            .exchange((_, res) -> res.getStatusCode().value(), true);
        return sessionId;
    }

    private static JsonNode mcpCall(RestClient mcpHttp, String sessionId, String name, Map<String, Object> args) {
        return mcpCallRaw(mcpHttp, sessionId, name, args);
    }

    private static JsonNode mcpCallRaw(RestClient mcpHttp, String sessionId, String name, Map<String, Object> args) {
        JsonNode result = mcpCallRpc(mcpHttp, sessionId, name, args);
        String text = result.path("content").get(0).path("text").asString();
        return JSON.readTree(text);
    }

    private static JsonNode mcpCallRpc(RestClient mcpHttp, String sessionId, String name, Map<String, Object> args) {
        Map<String, Object> body = Map.of(
            "jsonrpc", "2.0", "id", 2, "method", "tools/call",
            "params", Map.of("name", name, "arguments", args)
        );
        String raw = mcpHttp.post().uri("/mcp")
            .header(HttpHeaders.AUTHORIZATION, "Bearer " + MCP_TOKEN)
            .header("Mcp-Session-Id", sessionId)
            .contentType(MediaType.APPLICATION_JSON)
            .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
            .body(JSON.writeValueAsString(body))
            .exchange((_, res) -> new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8), true);
        String payload = raw;
        for (String line : raw.split("\n")) {
            if (line.startsWith("data:")) {
                payload = line.substring(5).trim();
                break;
            }
        }
        return JSON.readTree(payload).path("result");
    }

    private static Reply adminGet(RestClient client, String path, String auth) {
        return client.get().uri(path)
            .header(HttpHeaders.AUTHORIZATION, auth)
            .exchange((_, res) -> new Reply(res.getStatusCode().value(), new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8)), true);
    }

    private static Reply adminPost(RestClient client, String path, String auth, String body) {
        return client.post().uri(path)
            .header(HttpHeaders.AUTHORIZATION, auth)
            .contentType(MediaType.APPLICATION_JSON)
            .body(body)
            .exchange((_, res) -> new Reply(res.getStatusCode().value(), new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8)), true);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1012")
    @Test
    @DisplayName("Fails closed when BRIDGE_UI_ENABLED=false, maintenance is active, or non-owner MCP requests owner-scoped resources")
    void blocksUiTicketsAndInteractiveToolsWhenUiDisabledOrInMaintenance(@TempDir Path root) throws Exception {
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
            """, StandardCharsets.UTF_8);

        String targetsJson = """
            [
              {
                "id": "default",
                "displayName": "Alpha",
                "readProfile": "alpha_ro",
                "writeProfile": "alpha_rw",
                "os": "linux"
              }
            ]
            """;

        Map<String, Object> disabledProps = new LinkedHashMap<>();
        disabledProps.put("bridge.data.dir", dataDir.resolve("disabled").toString());
        disabledProps.put("bridge.config.path", profiles.toString());
        disabledProps.put("bridge.mcp.token", MCP_TOKEN);
        disabledProps.put("bridge.admin.token", ADMIN_TOKEN);
        disabledProps.put("bridge.admin.origin", ADMIN_ORIGIN);
        disabledProps.put("bridge.admin.auth.mode", "token");
        disabledProps.put("bridge.targets", targetsJson);
        disabledProps.put("spring.datasource.url", "jdbc:h2:mem:ui_disabled_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        disabledProps.put("spring.datasource.username", "sa");
        disabledProps.put("spring.datasource.password", "");

        PortalServerApplication app = new PortalServerApplication();
        try (PortalServerApplication.RunningPortal portal = app.start(
            new String[0],
            disabledProps,
            Map.of(McpWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
            Map.of(AdminWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
            new Class<?>[]{DesktopStubConfig.class},
            new Class<?>[0]
        )) {
            RestClient mcpHttp = RestClient.create("http://127.0.0.1:" + portal.mcpPort());
            String mcpSessionId = initMcp(mcpHttp);
            ConfiguredTargets configuredTargets = portal.parent().getBean(ConfiguredTargets.class);
            TargetSource targetSource = portal.parent().getBean(TargetSource.class);
            ResolvedTarget resolved = ((TargetLookup.Found) targetSource.lookup(configuredTargets.entries().getFirst().id())).target();

            JsonNode submitted = mcpCall(mcpHttp, mcpSessionId, "submit", Map.of(
                "kind", "command",
                "operationKey", "ui-disabled-op-key-1",
                "target", "default",
                "expectedTargetRevision", resolved.revision().hex(),
                "command", "sudo id"
            ));
            String opId = submitted.path("data").path("id").asString();

            JsonNode showApp = mcpCallRpc(mcpHttp, mcpSessionId, "show-approval", Map.of("id", opId));
            assertThat(showApp.path("_meta").path("sshApproval").path("uiEnabled").asBoolean()).isFalse();
            assertThat(showApp.path("_meta").path("sshApproval").has("ticket")).isFalse();
            assertThat(showApp.path("_meta").path("sshApproval").has("decisionTicket")).isFalse();

            JsonNode showFt = mcpCallRpc(mcpHttp, mcpSessionId, "show-file-transfer", Map.of(
                "direction", "upload", "remotePath", "/tmp/sample.txt", "target", "default", "elevate", false, "overwrite", false
            ));
            assertThat(showFt.path("structuredContent").path("uiEnabled").asBoolean()).isFalse();
            assertThat(showFt.path("_meta").path("sshApproval").path("uiEnabled").asBoolean()).isFalse();
            assertThat(showFt.path("_meta").path("sshApproval").has("ticket")).isFalse();
            assertThat(showFt.path("_meta").path("sshApproval").has("bootstrapTicket")).isFalse();

            assertRefusedUi(mcpHttp, mcpSessionId, "ui-decide-request", Map.of("id", opId, "action", "approve", "ticket", "any"));
            assertRefusedUi(mcpHttp, mcpSessionId, "ui-upload-begin", Map.of(
                "transfer", Map.of("target", "default", "direction", "upload", "remotePath", "/tmp/sample.txt", "elevate", false, "overwrite", false),
                "ticket", "any", "fileName", "sample.txt", "size", 4, "sha256", "a".repeat(64)
            ));
            assertRefusedUi(mcpHttp, mcpSessionId, "ui-upload-chunk", Map.of("id", "b".repeat(48), "ticket", "any", "sequence", 0, "data", "YWFhYQ=="));
            assertRefusedUi(mcpHttp, mcpSessionId, "ui-upload-finish", Map.of("id", "b".repeat(48), "ticket", "any"));
            assertRefusedUi(mcpHttp, mcpSessionId, "ui-download-link", Map.of("id", opId, "ticket", "any"));
            assertRefusedUi(mcpHttp, mcpSessionId, "ui-read-command-output", Map.of("outputId", "c".repeat(48), "id", opId, "ticket", "any"));
        }

        Map<String, Object> maintProps = new LinkedHashMap<>(disabledProps);
        maintProps.put("bridge.data.dir", dataDir.resolve("maint").toString());
        maintProps.put("bridge.ui.enabled", "true");
        maintProps.put("spring.datasource.url", "jdbc:h2:mem:ui_maint_blocked_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");

        try (PortalServerApplication.RunningPortal portal = app.start(
            new String[0],
            maintProps,
            Map.of(McpWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
            Map.of(AdminWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
            new Class<?>[]{DesktopStubConfig.class},
            new Class<?>[0]
        )) {
            RestClient mcpHttp = RestClient.create("http://127.0.0.1:" + portal.mcpPort());
            String mcpSessionId = initMcp(mcpHttp);
            MaintenanceStore maintenance = portal.parent().getBean(MaintenanceStore.class);
            Clock clock = portal.parent().getBean(Clock.class);
            ConfiguredTargets configuredTargets = portal.parent().getBean(ConfiguredTargets.class);
            TargetSource targetSource = portal.parent().getBean(TargetSource.class);
            ResolvedTarget resolved = ((TargetLookup.Found) targetSource.lookup(configuredTargets.entries().getFirst().id())).target();

            JsonNode submitted = mcpCall(mcpHttp, mcpSessionId, "submit", Map.of(
                "kind", "command",
                "operationKey", "maint-blocked-op-key-1",
                "target", "default",
                "expectedTargetRevision", resolved.revision().hex(),
                "command", "sudo id"
            ));
            String opId = submitted.path("data").path("id").asString();
            JsonNode mcpShowApp = mcpCallRpc(mcpHttp, mcpSessionId, "show-approval", Map.of("id", opId));
            assertThat(mcpShowApp.path("_meta").path("sshApproval").path("uiEnabled").asBoolean()).isFalse();
            assertThat(mcpShowApp.path("_meta").path("sshApproval").has("ticket")).isFalse();

            McpJsonMapper mcpJson = new JacksonMcpJsonMapper(JSON);
            Map<String, SyncToolSpecification> uiSpecs = indexSpecs(portal.mcp().getBean(UiToolDefinitions.class).specifications(mcpJson));
            String validTicket;
            TestingAuthenticationToken ownerAuth = new TestingAuthenticationToken(
                new AdminPrincipal.OwnerToken(), null, BearerTokenAuthenticationProvider.ROLE_OWNER
            );
            ownerAuth.setAuthenticated(true);
            SecurityContext ownerCtx = SecurityContextHolder.createEmptyContext();
            ownerCtx.setAuthentication(ownerAuth);
            SecurityContextHolder.setContext(ownerCtx);
            try {
                CallToolResult ownerShowApp = uiSpecs.get("show-approval").callHandler().apply(
                    null, CallToolRequest.builder("show-approval").arguments(Map.of("id", opId)).build()
                );
                Map<?, ?> ownerMeta = sshApprovalMeta(ownerShowApp);
                assertThat(ownerMeta.get("uiEnabled")).isEqualTo(true);
                validTicket = String.valueOf(ownerMeta.get("ticket"));
                assertThat(validTicket).isNotBlank();
            } finally {
                SecurityContextHolder.clearContext();
            }

            // MCP artifact-read & desktop-status/close refuse resources owned by admin or device principals
            OperationIntake intake = portal.parent().getBean(OperationIntake.class);
            OperationJournal journal = portal.parent().getBean(OperationJournal.class);
            ClaimStore claimStore = portal.parent().getBean(ClaimStore.class);
            ConcurrencyLimits limits = portal.parent().getBean(ConcurrencyLimits.class);
            ArtifactRegistry artifactRegistry = portal.parent().getBean(ArtifactRegistry.class);
            ArtifactPayloadStore artifactPayloads = portal.parent().getBean(ArtifactPayloadStore.class);
            Digester digester = portal.parent().getBean(Digester.class);
            DirectTransferService directTransfer = portal.parent().getBean(DirectTransferService.class);
            DesktopLeaseService desktopLeases = portal.parent().getBean(DesktopLeaseService.class);
            TransactionTemplate writeTx = new TransactionTemplate(portal.parent().getBean(PlatformTransactionManager.class));

            byte[] dlBytes = "admin-private-download".getBytes(StandardCharsets.UTF_8);
            Operation adminOwnedDl = seedCompletedDownloadWithOwner(
                intake, journal, claimStore, limits, artifactRegistry, artifactPayloads, digester, clock, writeTx,
                directTransfer, resolved, new OwnerId("admin:owner"), dlBytes
            );
            JsonNode readOtherDl = mcpCallRaw(mcpHttp, mcpSessionId, "artifact-read", Map.of(
                "id", adminOwnedDl.id().value(), "offsetBytes", 0, "maxBytes", 1024
            ));
            assertThat(readOtherDl.path("ok").asBoolean()).isFalse();
            assertThat(readOtherDl.path("error").path("code").asString()).isEqualTo("OPERATION_NOT_FOUND");

            DesktopLeaseRecord adminLease = desktopLeases.open(
                new RequestKey("desk-w6-admin-key-001"),
                new OwnerId("admin:other"),
                resolved.target().id(),
                resolved.revision(),
                DesktopLeaseBackend.RFB
            );
            JsonNode statusOther = mcpCallRaw(mcpHttp, mcpSessionId, "desktop-status", Map.of(
                "sessionId", adminLease.sessionId(), "epoch", adminLease.epoch()
            ));
            assertThat(statusOther.path("ok").asBoolean()).isFalse();
            assertThat(statusOther.path("error").path("code").asString()).isEqualTo("DESKTOP_NOT_FOUND");

            JsonNode closeOther = mcpCallRaw(mcpHttp, mcpSessionId, "desktop-close", Map.of(
                "sessionId", adminLease.sessionId(), "epoch", adminLease.epoch()
            ));
            assertThat(closeOther.path("ok").asBoolean()).isFalse();
            assertThat(closeOther.path("error").path("code").asString()).isEqualTo("DESKTOP_NOT_FOUND");

            // 64->32-bit overflowing numeric arguments fail closed cleanly (rejected rather than truncated to 4)
            JsonNode observeOverflow = mcpCallRpc(mcpHttp, mcpSessionId, "observe", Map.of(
                "id", opId, "includeOutput", true, "maxBytes", 4_294_967_300L
            ));
            assertThat(observeOverflow.path("isError").asBoolean()).isTrue();

            maintenance.reserve(clock.instant());
            JsonNode duringMaint = mcpCallRpc(mcpHttp, mcpSessionId, "show-approval", Map.of("id", opId));
            assertThat(duringMaint.path("_meta").path("sshApproval").path("uiEnabled").asBoolean()).isFalse();
            assertThat(duringMaint.path("_meta").path("sshApproval").has("ticket")).isFalse();
            assertRefusedUi(mcpHttp, mcpSessionId, "ui-decide-request", Map.of("id", opId, "action", "approve", "ticket", validTicket));

            SecurityContextHolder.setContext(ownerCtx);
            try {
                CallToolResult ownerMaintShow = uiSpecs.get("show-approval").callHandler().apply(
                    null, CallToolRequest.builder("show-approval").arguments(Map.of("id", opId)).build()
                );
                Map<?, ?> maintMeta = sshApprovalMeta(ownerMaintShow);
                assertThat(maintMeta.get("uiEnabled")).isEqualTo(false);
                assertThat(maintMeta.containsKey("ticket")).isFalse();
                assertThat(invokeTool(uiSpecs, "ui-decide-request", Map.of("id", opId, "action", "approve", "ticket", validTicket))
                    .path("code").asString()).isEqualTo("REQUEST_REFUSED");
            } finally {
                SecurityContextHolder.clearContext();
            }
        }
    }

    private static Operation seedCompletedDownloadWithOwner(
        OperationIntake intake,
        OperationJournal journal,
        ClaimStore claimStore,
        ConcurrencyLimits limits,
        ArtifactRegistry registry,
        ArtifactPayloadStore payloadStore,
        Digester digester,
        Clock clock,
        TransactionTemplate writeTx,
        DirectTransferService directTransfer,
        ResolvedTarget resolved,
        OwnerId owner,
        byte[] bytes
    ) {
        RemotePath remotePath = directTransfer.parseRemotePath(resolved, "/tmp/admin-dl-secret.bin");
        DownloadInput input = new DownloadInput(
            remotePath,
            Elevation.NONE,
            new FileBinding.Bound(new FileTargetBinding(resolved.target().id(), resolved.revision())),
            new Utf8Text(""),
            new Utf8Text("")
        );
        Operation op = intake.submit(NewOperation.of(
            digester, new RequestKey("dl-w6-admin-key-0001"), owner, resolved.target().id(), resolved.revision(),
            resolved.target().writeProfile(), input, new ConflictKey.None(), new Deadline.None()
        ));
        Digest sha256 = digester.digest(bytes);
        Instant now = clock.instant();
        ExecutionOutcome completed = ExecutionOutcome.exited(0, List.of());
        ArtifactSpec artSpec = new ArtifactSpec(
            ArtifactDirection.DOWNLOAD, new FileName("admin-dl-secret.bin"), bytes.length,
            new ArtifactOrigin.Transfer(owner),
            new ArtifactDestination.Assigned(remotePath, resolved.target().id(), resolved.revision(), BindingKind.BOUND),
            OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.UNSPECIFIED,
            ArtifactRetention.RELEASABLE, StagingTimes.defaults().download()
        );
        ArtifactReservation.Reserved res = writeTx.execute(_ -> {
            Operation s1 = journal.save(op.enqueue(new StartAuthority.Owner(), now), op.version());
            Operation s2 = ((ClaimResult.Claimed) claimStore.claim(s1.id(), s1.version(), limits, now)).operation();
            Operation s3 = journal.save(s2.markRunning(now), s2.version());
            journal.save(s3.settle(completed, now), s3.version());
            return (ArtifactReservation.Reserved) registry.reserve(artSpec, now, DiskCheck.measure(payloadStore::usable));
        });
        payloadStore.append(res.id(), 0L, bytes);
        writeTx.executeWithoutResult(_ -> {
            registry.append(res.id(), 0, new ChunkDigest(bytes.length, sha256));
            registry.completeDownload(res.id(), sha256);
            registry.attachDownload(res.id(), op.id());
        });
        return journal.find(op.id()).orElseThrow();
    }

    private static Map<?, ?> sshApprovalMeta(CallToolResult result) {
        Object section = result.meta() != null ? result.meta().get("sshApproval") : null;
        assertThat(section).isInstanceOf(Map.class);
        return (Map<?, ?>) section;
    }

    private static void assertRefusedUi(RestClient mcpHttp, String sessionId, String tool, Map<String, Object> args) {
        JsonNode rpc = mcpCallRpc(mcpHttp, sessionId, tool, args);
        assertThat(rpc.path("isError").asBoolean()).as("expected %s isError=true", tool).isTrue();
        JsonNode res = JSON.readTree(rpc.path("content").get(0).path("text").asString());
        assertThat(res.path("ok").asBoolean()).as("expected %s to fail closed", tool).isFalse();
        assertThat(res.path("code").asString()).isEqualTo("REQUEST_REFUSED");
    }
}
