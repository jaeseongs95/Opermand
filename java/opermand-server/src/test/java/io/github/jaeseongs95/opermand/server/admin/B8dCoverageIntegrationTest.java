package io.github.jaeseongs95.opermand.server.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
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
import io.github.jaeseongs95.opermand.web.presentation.OperationViewPresenter;

/**
 * Comprehensive B8d-1 integration test covering all 9 MCP Apps {@code show-*} / {@code ui-*} tools,
 * {@code submit(source|download)}, {@code observe(includeOutput=true)}, {@code artifact-read},
 * {@code desktop-status/observe/input/close}, Admin outputs/source/history/agent-cli/capacity/policy edge cases,
 * {@link DirectTransferService} conflict/replay paths, and {@link OperationViewPresenter} outcome variants.
 */
class B8dCoverageIntegrationTest {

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

    @Test
    @DisplayName("Exercises all 9 MCP UI tools, source/download/output/desktop MCP tools, Admin edge routes, DirectTransferService, and OperationViewPresenter")
    void exercisesFullMcpAndAdminEdgeSurface(@TempDir Path root) throws Exception {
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
                "desktop": { "enabled": true, "provider": "managed-xvnc" }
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
        props.put("spring.datasource.url", "jdbc:h2:mem:b8d_cov_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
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
                intake, journal, claimStore, limits, outputManifests, outputPayloads, digester, clock, writeTx, resolved,
                "cmd-with-output-0001", "hello output line 1\nline 2\n"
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

            // ---- 5. All 9 MCP Apps UI tools (show-* and ui-*) ----
            JsonNode probeRes = mcpCallRpc(mcpHttp, mcpSessionId, "show-ui-probe", Map.of());
            assertThat(probeRes.path("structuredContent").path("probe").asString()).isEqualTo("SSH_UI_PUBLIC_PROBE");
            assertThat(probeRes.path("_meta").path("sshApproval").path("privateMarker").asString()).isEqualTo("SSH_UI_PRIVATE_PROBE_NOT_FOR_MODEL");

            JsonNode showApp = mcpCallRpc(mcpHttp, mcpSessionId, "show-approval", Map.of("id", srcOpId));
            assertThat(showApp.path("structuredContent").path("id").asString()).isEqualTo(srcOpId);
            String approvalTicket = showApp.path("_meta").path("sshApproval").path("ticket").asString();
            assertThat(showApp.path("_meta").path("sshApproval").path("decisionTicket").asString()).isEqualTo(approvalTicket);

            JsonNode badDecide = mcpCallRaw(mcpHttp, mcpSessionId, "ui-decide-request", Map.of(
                "id", srcOpId, "action", "deny", "ticket", "bad.ticket"
            ));
            assertThat(badDecide.path("ok").asBoolean()).isFalse();

            JsonNode showCmdOut = mcpCallRpc(mcpHttp, mcpSessionId, "show-approval", Map.of("id", cmdWithOut.id().value()));
            String cmdOutTicket = showCmdOut.path("_meta").path("sshApproval").path("ticket").asString();
            assertThat(showCmdOut.path("_meta").path("sshApproval").path("outputTicket").asString()).isEqualTo(cmdOutTicket);
            assertThat(mcpCallRaw(mcpHttp, mcpSessionId, "ui-decide-request", Map.of(
                "id", cmdWithOut.id().value(), "action", "approve", "ticket", cmdOutTicket
            )).path("ok").asBoolean()).isFalse();
            assertThat(mcpCallRaw(mcpHttp, mcpSessionId, "ui-read-command-output", Map.of(
                "outputId", outputManifests.findByOperation(cmdWithOut.id()).orElseThrow().id().value(),
                "id", cmdWithOut.id().value(),
                "ticket", approvalTicket,
                "offsetBytes", 0,
                "maxBytes", 1024
            )).path("ok").asBoolean()).isFalse();

            JsonNode uiDeny = mcpCallRpc(mcpHttp, mcpSessionId, "ui-decide-request", Map.of(
                "id", srcOpId, "action", "deny", "ticket", approvalTicket
            ));
            assertThat(uiDeny.path("structuredContent").path("state").asString()).isEqualTo("denied");
            String outputId = outputManifests.findByOperation(cmdWithOut.id()).orElseThrow().id().value();
            JsonNode uiReadOut = mcpCallRpc(mcpHttp, mcpSessionId, "ui-read-command-output", Map.of(
                "outputId", outputId, "id", cmdWithOut.id().value(), "ticket", cmdOutTicket, "offsetBytes", 0, "maxBytes", 1024
            ));
            assertThat(uiReadOut.path("structuredContent").path("outputId").asString()).isEqualTo(outputId);
            assertThat(uiReadOut.path("_meta").path("sshOutput").path("text").asString()).contains("hello output");

            JsonNode showDl = mcpCallRpc(mcpHttp, mcpSessionId, "show-approval", Map.of("id", completedDl.id().value()));
            String dlCardTicket = showDl.path("_meta").path("sshApproval").path("ticket").asString();
            assertThat(showDl.path("_meta").path("sshApproval").path("downloadTicket").asString()).isEqualTo(dlCardTicket);
            assertThat(mcpCallRaw(mcpHttp, mcpSessionId, "ui-decide-request", Map.of(
                "id", completedDl.id().value(), "action", "approve", "ticket", dlCardTicket
            )).path("ok").asBoolean()).isFalse();
            assertThat(mcpCallRaw(mcpHttp, mcpSessionId, "ui-download-link", Map.of(
                "id", completedDl.id().value(), "ticket", approvalTicket
            )).path("ok").asBoolean()).isFalse();
            JsonNode uiDlLink = mcpCallRpc(mcpHttp, mcpSessionId, "ui-download-link", Map.of(
                "id", completedDl.id().value(), "ticket", dlCardTicket
            ));
            assertThat(uiDlLink.path("structuredContent").path("ready").asBoolean()).isTrue();
            assertThat(uiDlLink.path("_meta").path("sshApproval").path("downloadUrl").asString()).contains("/downloads/" + completedDl.id().value() + "/");

            JsonNode showFt = mcpCallRpc(mcpHttp, mcpSessionId, "show-file-transfer", Map.of(
                "direction", "upload", "remotePath", "/tmp/ui-up.txt", "target", "default", "elevate", false, "overwrite", false
            ));
            assertThat(showFt.path("structuredContent").path("uiEnabled").asBoolean()).isTrue();
            String ftTicket = showFt.path("_meta").path("sshApproval").path("bootstrapTicket").asString();

            byte[] uiUpBytes = "ui-upload-bytes".getBytes(StandardCharsets.UTF_8);
            String uiUpSha = digester.digest(uiUpBytes).hex();
            JsonNode uiBegin = mcpCallRpc(mcpHttp, mcpSessionId, "ui-upload-begin", Map.of(
                "transfer", Map.of("target", "default", "direction", "upload", "remotePath", "/tmp/ui-up.txt", "elevate", false, "overwrite", false),
                "ticket", ftTicket,
                "fileName", "ui-up.txt",
                "size", uiUpBytes.length,
                "sha256", uiUpSha
            ));
            String uiTransferId = uiBegin.path("structuredContent").path("transferId").asString();
            String uploadTicket = uiBegin.path("_meta").path("sshApproval").path("uploadTicket").asString();

            JsonNode uiChunk = mcpCallRpc(mcpHttp, mcpSessionId, "ui-upload-chunk", Map.of(
                "id", uiTransferId, "ticket", uploadTicket, "sequence", 0, "data", Base64.getEncoder().encodeToString(uiUpBytes)
            ));
            assertThat(uiChunk.path("structuredContent").path("received").asLong()).isEqualTo(uiUpBytes.length);

            JsonNode uiFinish = mcpCallRpc(mcpHttp, mcpSessionId, "ui-upload-finish", Map.of("id", uiTransferId, "ticket", uploadTicket));
            assertThat(uiFinish.path("structuredContent").path("kind").asString()).isEqualTo("upload");
            assertThat(adminGet(adminHttp, "/api/files/uploads/" + uiTransferId, ownerAuth).status()).isEqualTo(200);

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

            // ---- 7. Admin edge routes: requests, metrics, history filters, agent-cli, capacity overrides, policy refusals ----
            assertThat(adminGet(adminHttp, "/api/requests?target=default", ownerAuth).status()).isEqualTo(200);
            assertThat(adminGet(adminHttp, "/api/automation-metrics?target=default", ownerAuth).status()).isEqualTo(200);
            assertThat(adminGet(adminHttp, "/api/history?from=0&to=9999999999999&target=default&q=hello", ownerAuth).status()).isEqualTo(200);
            assertThat(adminGet(adminHttp, "/api/history?from=200&to=100", ownerAuth).status()).isEqualTo(400);
            assertThat(adminGet(adminHttp, "/api/history?cursor=bad", ownerAuth).status()).isEqualTo(400);
            assertThat(adminGet(adminHttp, "/api/history?state=nonexistent", ownerAuth).status()).isEqualTo(400);

            assertThat(adminGet(adminHttp, "/api/agent-cli/history?targetId=default&provider=codex", ownerAuth).status()).isEqualTo(200);
            assertThat(adminGet(adminHttp, "/api/agent-cli/history?targetId=default", ownerAuth).status()).isEqualTo(400);
            assertThat(adminGet(adminHttp, "/api/agent-cli/lookup?key=missing-cli-key-0001&targetId=default&provider=codex", ownerAuth).status()).isEqualTo(200);
            assertThat(adminGet(adminHttp, "/api/agent-cli/lookup?key=missing", ownerAuth).status()).isEqualTo(400);
            assertThat(adminGet(adminHttp, "/api/agent-cli/requests/" + "e".repeat(48), ownerAuth).status()).isEqualTo(404);
            assertThat(adminPost(adminHttp, "/api/agent-cli/preview", ownerAuth, "{\"targetId\":\"default\",\"provider\":\"codex\"}").status()).isEqualTo(409);
            assertThat(adminPost(adminHttp, "/api/agent-cli/preview", ownerAuth, "{}").status()).isEqualTo(400);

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
            directTransfer.appendChunk(art1.id(), 0, dBytes, dSha, UploadProtocol.MCP_JSON_V1);
            directTransfer.appendChunk(art1.id(), 0, dBytes, dSha, UploadProtocol.MCP_JSON_V1);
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
            Operation running = baseCmd.enqueue(new StartAuthority.Owner(), now).claim(now).markRunning(now);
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
            Operation settledRich = running.settle(richOutcome, now);
            assertThat(presenter.presentAdminOperationView(settledRich, false, null).execution()).isNotNull();
            assertThat(presenter.presentAdminOperationView(settledRich, false, null).execution().signal()).isEqualTo("TERM");

            Operation refusedOp = baseCmd.refuseBeforeDispatch(DispatchFailure.refused(DispatchReason.POLICY_DENIED, DispatchStage.POLICY_GUARD), now);
            assertThat(presenter.presentOperation(refusedOp, false, null).diagnostic().policyReason()).isEqualTo("POLICY_DENIED");
        }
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
        ResolvedTarget resolved,
        String key,
        String outputText
    ) {
        Operation op = intake.submit(NewOperation.of(
            digester, new RequestKey(key), new OwnerId("owner"),
            resolved.target().id(), resolved.revision(), resolved.target().writeProfile(),
            new CommandInput(new CommandText("echo out"), new Utf8Text(""), new Utf8Text("")),
            new ConflictKey.None(), new Deadline.None()
        ));
        Instant now = clock.instant();
        Operation settled = writeTx.execute(tx -> {
            Operation s1 = journal.save(op.enqueue(new StartAuthority.Owner(), now), op.version());
            Operation s2 = ((ClaimResult.Claimed) claimStore.claim(s1.id(), s1.version(), limits, now)).operation();
            Operation s3 = journal.save(s2.markRunning(now), s2.version());
            return journal.save(s3.settle(ExecutionOutcome.exited(0, List.of("ok")), now), s3.version());
        });
        byte[] textBytes = outputText.getBytes(StandardCharsets.UTF_8);
        byte[] jsonBytes = ("{\"text\":\"" + outputText.replace("\n", "\\n") + "\"}").getBytes(StandardCharsets.UTF_8);
        OutputBinding binding = new OutputBinding(settled.id(), new OutputTarget.Bound(resolved.target().id(), resolved.revision()));
        OutputReservation.Reserved res = (OutputReservation.Reserved) writeTx.execute(tx ->
            manifests.reserve(binding, textBytes.length + jsonBytes.length, now, payloads.usable())
        );
        OutputFormats formats = payloads.finish(res.id(), jsonBytes, textBytes);
        writeTx.executeWithoutResult(tx -> manifests.markReady(res.id(), formats, textBytes.length + jsonBytes.length));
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
        Seeded seeded = writeTx.execute(tx -> {
            Operation s1 = journal.save(op.enqueue(new StartAuthority.Owner(), now), op.version());
            Operation s2 = ((ClaimResult.Claimed) claimStore.claim(s1.id(), s1.version(), limits, now)).operation();
            Operation s3 = journal.save(s2.markRunning(now), s2.version());
            Operation settled = journal.save(s3.settle(ExecutionOutcome.exited(0, List.of()), now), s3.version());
            ArtifactReservation.Reserved res = (ArtifactReservation.Reserved) registry.reserve(artSpec, now, DiskCheck.measure(payloadStore::usable));
            return new Seeded(settled, res);
        });
        payloadStore.append(seeded.reserved().id(), 0L, bytes);
        writeTx.executeWithoutResult(tx -> {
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
        String sessionId = mcpHttp.post().uri("/mcp")
            .header(HttpHeaders.AUTHORIZATION, "Bearer " + MCP_TOKEN)
            .contentType(MediaType.APPLICATION_JSON)
            .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
            .body(JSON.writeValueAsString(body))
            .exchange((req, res) -> res.getHeaders().getFirst("Mcp-Session-Id"), true);
        mcpHttp.post().uri("/mcp")
            .header(HttpHeaders.AUTHORIZATION, "Bearer " + MCP_TOKEN)
            .header("Mcp-Session-Id", sessionId)
            .contentType(MediaType.APPLICATION_JSON)
            .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
            .body("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}")
            .exchange((req, res) -> res.getStatusCode().value(), true);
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
            .exchange((req, res) -> new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8), true);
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
            .exchange((req, res) -> new Reply(res.getStatusCode().value(), new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8)), true);
    }

    private static Reply adminPost(RestClient client, String path, String auth, String body) {
        return client.post().uri(path)
            .header(HttpHeaders.AUTHORIZATION, auth)
            .contentType(MediaType.APPLICATION_JSON)
            .body(body)
            .exchange((req, res) -> new Reply(res.getStatusCode().value(), new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8)), true);
    }

    @Test
    @DisplayName("SEC-01: fails closed when BRIDGE_UI_ENABLED=false or maintenance is active")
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
        disabledProps.put("spring.datasource.url", "jdbc:h2:mem:b8d_sec01_off_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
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
                "operationKey", "sec01-disabled-op-key-1",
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
                "direction", "upload", "remotePath", "/tmp/sec01.txt", "target", "default", "elevate", false, "overwrite", false
            ));
            assertThat(showFt.path("structuredContent").path("uiEnabled").asBoolean()).isFalse();
            assertThat(showFt.path("_meta").path("sshApproval").path("uiEnabled").asBoolean()).isFalse();
            assertThat(showFt.path("_meta").path("sshApproval").has("ticket")).isFalse();
            assertThat(showFt.path("_meta").path("sshApproval").has("bootstrapTicket")).isFalse();

            assertRefusedUi(mcpHttp, mcpSessionId, "ui-decide-request", Map.of("id", opId, "action", "approve", "ticket", "any"));
            assertRefusedUi(mcpHttp, mcpSessionId, "ui-upload-begin", Map.of(
                "transfer", Map.of("target", "default", "direction", "upload", "remotePath", "/tmp/sec01.txt", "elevate", false, "overwrite", false),
                "ticket", "any", "fileName", "sec01.txt", "size", 4, "sha256", "a".repeat(64)
            ));
            assertRefusedUi(mcpHttp, mcpSessionId, "ui-upload-chunk", Map.of("id", "b".repeat(48), "ticket", "any", "sequence", 0, "data", "YWFhYQ=="));
            assertRefusedUi(mcpHttp, mcpSessionId, "ui-upload-finish", Map.of("id", "b".repeat(48), "ticket", "any"));
            assertRefusedUi(mcpHttp, mcpSessionId, "ui-download-link", Map.of("id", opId, "ticket", "any"));
            assertRefusedUi(mcpHttp, mcpSessionId, "ui-read-command-output", Map.of("outputId", "c".repeat(48), "id", opId, "ticket", "any"));
        }

        Map<String, Object> maintProps = new LinkedHashMap<>(disabledProps);
        maintProps.put("bridge.data.dir", dataDir.resolve("maint").toString());
        maintProps.put("bridge.ui.enabled", "true");
        maintProps.put("spring.datasource.url", "jdbc:h2:mem:b8d_sec01_maint_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");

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
                "operationKey", "sec01-maint-op-key-1",
                "target", "default",
                "expectedTargetRevision", resolved.revision().hex(),
                "command", "sudo id"
            ));
            String opId = submitted.path("data").path("id").asString();
            String validTicket = mcpCallRpc(mcpHttp, mcpSessionId, "show-approval", Map.of("id", opId))
                .path("_meta").path("sshApproval").path("ticket").asString();
            assertThat(validTicket).isNotBlank();

            // W6-SEC-02: MCP artifact-read & desktop-status/close refuse resources owned by admin or device principals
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
                directTransfer, resolved, new OwnerId("admin:owner"), "dl-w6-admin-key-0001", dlBytes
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

            // W6-SEC-06: 64->32-bit overflowing numeric arguments fail closed cleanly (rejected rather than truncated to 4)
            JsonNode observeOverflow = mcpCallRpc(mcpHttp, mcpSessionId, "observe", Map.of(
                "id", opId, "includeOutput", true, "maxBytes", 4_294_967_300L
            ));
            assertThat(observeOverflow.path("isError").asBoolean()).isTrue();

            maintenance.reserve(clock.instant());
            JsonNode duringMaint = mcpCallRpc(mcpHttp, mcpSessionId, "show-approval", Map.of("id", opId));
            assertThat(duringMaint.path("_meta").path("sshApproval").path("uiEnabled").asBoolean()).isFalse();
            assertThat(duringMaint.path("_meta").path("sshApproval").has("ticket")).isFalse();
            assertRefusedUi(mcpHttp, mcpSessionId, "ui-decide-request", Map.of("id", opId, "action", "approve", "ticket", validTicket));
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
        String requestKey,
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
            digester, new RequestKey(requestKey), owner, resolved.target().id(), resolved.revision(),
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
        ArtifactReservation.Reserved res = writeTx.execute(tx -> {
            Operation s1 = journal.save(op.enqueue(new StartAuthority.Owner(), now), op.version());
            Operation s2 = ((ClaimResult.Claimed) claimStore.claim(s1.id(), s1.version(), limits, now)).operation();
            Operation s3 = journal.save(s2.markRunning(now), s2.version());
            journal.save(s3.settle(completed, now), s3.version());
            return (ArtifactReservation.Reserved) registry.reserve(artSpec, now, DiskCheck.measure(payloadStore::usable));
        });
        payloadStore.append(res.id(), 0L, bytes);
        writeTx.executeWithoutResult(tx -> {
            registry.append(res.id(), 0, new ChunkDigest(bytes.length, sha256));
            registry.completeDownload(res.id(), sha256);
            registry.attachDownload(res.id(), op.id());
        });
        return journal.find(op.id()).orElseThrow();
    }

    private static void assertRefusedUi(RestClient mcpHttp, String sessionId, String tool, Map<String, Object> args) {
        JsonNode res = mcpCallRaw(mcpHttp, sessionId, tool, args);
        assertThat(res.path("ok").asBoolean()).as("expected %s to fail closed", tool).isFalse();
        assertThat(res.path("code").asString()).isEqualTo("REQUEST_REFUSED");
    }
}
