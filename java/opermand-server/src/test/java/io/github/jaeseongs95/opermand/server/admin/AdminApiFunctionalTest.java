package io.github.jaeseongs95.opermand.server.admin;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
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
import io.github.jaeseongs95.opermand.app.file.DirectTransferService;
import io.github.jaeseongs95.opermand.app.journal.ClaimResult;
import io.github.jaeseongs95.opermand.app.journal.ClaimStore;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.app.operation.OperationIntake;
import io.github.jaeseongs95.opermand.app.storage.DiskCheck;
import io.github.jaeseongs95.opermand.app.target.TargetSource;
import io.github.jaeseongs95.opermand.domain.error.ExecutionFailure;
import io.github.jaeseongs95.opermand.domain.file.FileBinding;
import io.github.jaeseongs95.opermand.domain.file.FileName;
import io.github.jaeseongs95.opermand.domain.file.FileTargetBinding;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.operation.CommandInput;
import io.github.jaeseongs95.opermand.domain.operation.ConflictKey;
import io.github.jaeseongs95.opermand.domain.operation.Deadline;
import io.github.jaeseongs95.opermand.domain.operation.DownloadInput;
import io.github.jaeseongs95.opermand.domain.operation.Elevation;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionOutcome;
import io.github.jaeseongs95.opermand.domain.operation.NewOperation;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.operation.OverwriteMode;
import io.github.jaeseongs95.opermand.domain.operation.StartAuthority;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * End-to-end functional integration tests for the U6 Admin HTTP API over real embedded Tomcat.
 */
@VeridgerKind("INT")
class AdminApiFunctionalTest {

    private static final String MCP_TOKEN = "mcp-admin-func-token";
    private static final String ADMIN_TOKEN = "admin-admin-func-token";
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

    private record Reply(int status, HttpHeaders headers, byte[] bodyBytes) {
        String text() {
            return new String(bodyBytes, StandardCharsets.UTF_8);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1008")
    @Test
    @DisplayName("exercises devices, reconciliation, approve/deny, transfers, staged uploads, capability downloads, capacity, policy, and maintenance")
    void exercisesAdminApiEndToEnd(@TempDir Path root) throws java.io.IOException {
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
            OperationJournal journal = portal.parent().getBean(OperationJournal.class);
            ClaimStore claimStore = portal.parent().getBean(ClaimStore.class);
            ConcurrencyLimits limits = portal.parent().getBean(ConcurrencyLimits.class);
            Digester digester = portal.parent().getBean(Digester.class);
            ConfiguredTargets configuredTargets = portal.parent().getBean(ConfiguredTargets.class);
            TargetSource targetSource = portal.parent().getBean(TargetSource.class);
            ArtifactRegistry artifactRegistry = portal.parent().getBean(ArtifactRegistry.class);
            ArtifactPayloadStore payloadStore = portal.parent().getBean(ArtifactPayloadStore.class);
            DirectTransferService directTransfer = portal.parent().getBean(DirectTransferService.class);
            Clock clock = portal.parent().getBean(Clock.class);
            JdbcTemplate jdbc = portal.parent().getBean(JdbcTemplate.class);
            TransactionTemplate writeTx = new TransactionTemplate(portal.parent().getBean(PlatformTransactionManager.class));

            Target target = configuredTargets.entries().getFirst();
            ResolvedTarget resolved = ((TargetLookup.Found) targetSource.lookup(target.id())).target();

            // ---- 1. Device tokens lifecycle ----
            Reply issueReply = postJson(http, "/api/devices", ownerAuth, "{\"name\":\"laptop-1\"}", Map.of());
            assertThat(issueReply.status()).isEqualTo(201);
            JsonNode issuedJson = MAPPER.readTree(issueReply.text());
            String deviceId = issuedJson.get("id").asString();
            String rawDeviceToken = issuedJson.get("token").asString();
            assertThat(rawDeviceToken).startsWith("pdt1." + deviceId + ".");

            Reply listDevices = get(http, "/api/devices", ownerAuth);
            assertThat(listDevices.status()).isEqualTo(200);
            assertThat(listDevices.text()).contains(deviceId).contains("laptop-1").doesNotContain(rawDeviceToken);

            // ---- 2. Staged file upload via device token + error checks ----
            String deviceAuth = "Bearer " + rawDeviceToken;
            byte[] stagedBytes = "staged-payload-via-device-token".getBytes(StandardCharsets.UTF_8);
            String stagedSha = digester.digest(stagedBytes).hex();
            Reply badQuery = postJson(http, "/api/artifacts?extra=1", deviceAuth, "{}", Map.of());
            assertThat(badQuery.status()).isEqualTo(400);
            assertThat(MAPPER.readTree(badQuery.text()).get("code").asString()).isEqualTo("INVALID_ARTIFACT_ROUTE");

            Reply badContentType = http.post().uri("/api/artifacts")
                .header(HttpHeaders.AUTHORIZATION, deviceAuth)
                .contentType(MediaType.TEXT_PLAIN)
                .body("{}")
                .exchange((req, res) -> new Reply(res.getStatusCode().value(), res.getHeaders(), res.getBody().readAllBytes()), true);
            assertThat(badContentType.status()).isEqualTo(415);
            assertThat(MAPPER.readTree(badContentType.text()).get("code").asString()).isEqualTo("UNSUPPORTED_ARTIFACT_CONTENT_TYPE");

            Reply createStaged = postJson(http, "/api/artifacts", deviceAuth,
                "{\"operationKey\":\"staged-op-key-0001\",\"fileName\":\"notes.txt\",\"size\":" + stagedBytes.length + ",\"sha256\":\"" + stagedSha + "\"}",
                Map.of());
            assertThat(createStaged.status()).isEqualTo(200);
            String stagedUuid = MAPPER.readTree(createStaged.text()).get("uuid").asString();

            Reply putChunk = http.put().uri("/api/artifacts/" + stagedUuid + "/chunks/0")
                .header(HttpHeaders.AUTHORIZATION, deviceAuth)
                .header("X-Chunk-Sha256", stagedSha)
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(stagedBytes)
                .exchange((req, res) -> new Reply(res.getStatusCode().value(), res.getHeaders(), res.getBody().readAllBytes()), true);
            assertThat(putChunk.status()).isEqualTo(200);
            assertThat(MAPPER.readTree(putChunk.text()).get("received").asLong()).isEqualTo(stagedBytes.length);

            Reply completeStaged = postJson(http, "/api/artifacts/" + stagedUuid + "/complete", deviceAuth, "{}", Map.of());
            assertThat(completeStaged.status()).isEqualTo(200);

            Reply statStaged = get(http, "/api/artifacts/" + stagedUuid, deviceAuth);
            assertThat(statStaged.status()).isEqualTo(200);
            assertThat(MAPPER.readTree(statStaged.text()).get("state").asString()).isEqualTo("ready");

            // ---- 3. Direct upload + capability download (HEAD non-consuming, GET one-time consuming) ----
            byte[] upBytes = "direct-upload-content".getBytes(StandardCharsets.UTF_8);
            String upSha = digester.digest(upBytes).hex();
            Reply upBegin = postJson(http, "/api/files/uploads", deviceAuth,
                "{\"fileName\":\"up.txt\",\"size\":" + upBytes.length + ",\"sha256\":\"" + upSha + "\",\"remotePath\":\"/tmp/up.txt\",\"target\":\"" + target.id().value() + "\"}",
                Map.of());
            assertThat(upBegin.status()).isEqualTo(200);
            String transferId = MAPPER.readTree(upBegin.text()).get("transferId").asString();

            Reply upStatusBefore = get(http, "/api/files/uploads/" + transferId, deviceAuth);
            assertThat(upStatusBefore.status()).isEqualTo(200);
            assertThat(MAPPER.readTree(upStatusBefore.text()).path("transfer").path("received").asLong()).isZero();

            Reply upChunk = postJson(http, "/api/files/uploads/" + transferId + "/chunks", deviceAuth,
                "{\"sequence\":0,\"data\":\"" + Base64.getEncoder().encodeToString(upBytes) + "\"}",
                Map.of());
            assertThat(upChunk.status()).isEqualTo(200);
            assertThat(MAPPER.readTree(upChunk.text()).get("received").asLong()).isEqualTo(upBytes.length);

            Reply upFinish = postJson(http, "/api/files/uploads/" + transferId + "/finish", deviceAuth, "{}", Map.of());
            assertThat(upFinish.status()).isEqualTo(200);
            String uploadOpId = MAPPER.readTree(upFinish.text()).get("id").asString();
            assertThat(uploadOpId).hasSize(48);

            // Seed a completed download operation owned by this device + READY artifact to test POST /api/{id}/download + HEAD/GET /downloads/...
            byte[] dlBytes = "verified-download-payload".getBytes(StandardCharsets.UTF_8);
            Digest dlSha = digester.digest(dlBytes);
            RemotePath reportPath = directTransfer.parseRemotePath(resolved, "/tmp/report.txt");
            Operation dlOp = seedCompletedDownload(
                intake, journal, claimStore, limits, artifactRegistry, payloadStore, digester, clock, writeTx, resolved,
                reportPath, dlBytes, dlSha, new OwnerId("device:" + deviceId), "dl-completed-key-0001"
            );

            Reply linkReply = postJson(http, "/api/" + dlOp.id().value() + "/download", deviceAuth, "{}", Map.of());
            assertThat(linkReply.status()).isEqualTo(200);
            String downloadUrl = MAPPER.readTree(linkReply.text()).get("downloadUrl").asString();
            assertThat(downloadUrl).startsWith("/downloads/" + dlOp.id().value() + "/").contains("?ticket=");

            // HEAD must verify WITHOUT consuming the one-time ticket (no auth header needed: download-capability)
            Reply headReply = http.head().uri(downloadUrl)
                .exchange((req, res) -> new Reply(res.getStatusCode().value(), res.getHeaders(), res.getBody().readAllBytes()), true);
            assertThat(headReply.status()).isEqualTo(200);
            assertThat(headReply.headers().getFirst(HttpHeaders.CONTENT_DISPOSITION)).contains("attachment; filename=\"download.bin\"; filename*=UTF-8''report.txt");
            assertThat(headReply.headers().getFirst(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
            assertThat(headReply.headers().getFirst("Referrer-Policy")).isEqualTo("no-referrer");
            assertThat(headReply.headers().getFirst("X-Content-Type-Options")).isEqualTo("nosniff");

            // First GET consumes the ticket and streams exact bytes
            Reply firstGet = get(http, downloadUrl, null);
            assertThat(firstGet.status()).isEqualTo(200);
            assertThat(firstGet.bodyBytes()).isEqualTo(dlBytes);

            // Second GET must be rejected (one-time ticket consumed)
            Reply secondGet = get(http, downloadUrl, null);
            assertThat(secondGet.status()).isEqualTo(403);

            // Revoke device token idempotently and confirm immediate refusal
            Reply revoke1 = postJson(http, "/api/devices/" + deviceId + "/revoke", ownerAuth, "{}", Map.of());
            assertThat(revoke1.status()).isEqualTo(200);
            long revokedAt1 = MAPPER.readTree(revoke1.text()).get("revokedAt").asLong();
            Reply revoke2 = postJson(http, "/api/devices/" + deviceId + "/revoke", ownerAuth, "{}", Map.of());
            assertThat(revoke2.status()).isEqualTo(200);
            assertThat(MAPPER.readTree(revoke2.text()).get("revokedAt").asLong()).isEqualTo(revokedAt1);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_record WHERE action = 'DEVICE_TOKEN_REVOKED'", Integer.class)).isEqualTo(1);
            assertThat(get(http, "/api/targets", deviceAuth).status()).isEqualTo(401);

            // ---- 4. Reconciliation of UNKNOWN operations ----
            Operation unknownCompleted = seedUnknownCommand(intake, journal, claimStore, limits, digester, clock, writeTx, resolved, "reconcile-unknown-0001");
            Operation unknownFailed = seedUnknownCommand(intake, journal, claimStore, limits, digester, clock, writeTx, resolved, "reconcile-unknown-0002");
            Operation unknownNeverRan = seedUnknownCommand(intake, journal, claimStore, limits, digester, clock, writeTx, resolved, "reconcile-unknown-0003");

            Reply recList = get(http, "/api/operations/reconciliation", ownerAuth);
            assertThat(recList.status()).isEqualTo(200);
            JsonNode recListJson = MAPPER.readTree(recList.text());
            assertThat(recListJson.get("unknownCount").asInt()).isEqualTo(3);
            assertThat(recListJson.get("operations").size()).isEqualTo(3);

            Reply recDone = postJson(http, "/api/operations/" + unknownCompleted.id().value() + "/reconcile", ownerAuth, "{\"outcome\":\"completed\"}", Map.of());
            assertThat(recDone.status()).isEqualTo(200);
            JsonNode recDoneJson = MAPPER.readTree(recDone.text());
            assertThat(recDoneJson.get("state").asString()).isEqualTo("completed");
            assertThat(recDoneJson.path("reconciliation").path("outcome").asString()).isEqualTo("completed");
            assertThat(recDoneJson.path("reconciliation").path("evidenceKind").asString()).isEqualTo("owner_confirmed");

            // Reconciling a non-UNKNOWN operation returns 409 INVALID_OPERATION_TRANSITION
            Reply recAgain = postJson(http, "/api/operations/" + unknownCompleted.id().value() + "/reconcile", ownerAuth, "{\"outcome\":\"failed\"}", Map.of());
            assertThat(recAgain.status()).isEqualTo(409);
            assertThat(MAPPER.readTree(recAgain.text()).get("code").asString()).isEqualTo("INVALID_OPERATION_TRANSITION");

            Reply recFail = postJson(http, "/api/operations/" + unknownFailed.id().value() + "/reconcile", ownerAuth, "{\"outcome\":\"failed\"}", Map.of());
            assertThat(recFail.status()).isEqualTo(200);
            assertThat(MAPPER.readTree(recFail.text()).get("state").asString()).isEqualTo("failed");

            Reply recNever = postJson(http, "/api/operations/" + unknownNeverRan.id().value() + "/reconcile", ownerAuth, "{\"outcome\":\"never_ran\"}", Map.of());
            assertThat(recNever.status()).isEqualTo(200);
            assertThat(MAPPER.readTree(recNever.text()).get("state").asString()).isEqualTo("cancelled");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_record WHERE action = 'OPERATION_RECONCILED'", Integer.class)).isEqualTo(3);

            // ---- 5. Maintenance durable-v1 lifecycle (while 0 active operations) ----
            Map<String, String> maintOwner = Map.of("X-Maintenance-Owner", "ops-upgrade-1");
            assertThat(postJson(http, "/api/maintenance/reserve", ownerAuth, "{}", maintOwner).status()).isEqualTo(200);
            assertThat(postJson(http, "/api/maintenance/preservation/capture", ownerAuth, "{}", maintOwner).status()).isEqualTo(200);
            Reply cmp = postJson(http, "/api/maintenance/preservation/compare", ownerAuth, "{}",
                Map.of("X-Maintenance-Owner", "ops-upgrade-1", "X-Maintenance-Preservation-Contract", "durable-v1"));
            assertThat(cmp.status()).isEqualTo(200);
            assertThat(MAPPER.readTree(cmp.text()).get("matched").asBoolean()).isTrue();
            Reply rel = postJson(http, "/api/maintenance/release", ownerAuth, "{}",
                Map.of("X-Maintenance-Owner", "ops-upgrade-1", "X-Maintenance-Compare-Required", "1", "X-Maintenance-Preservation-Contract", "durable-v1"));
            assertThat(rel.status()).isEqualTo(200);
            assertThat(MAPPER.readTree(rel.text()).get("released").asBoolean()).isTrue();

            // ---- 6. Approve (Prefer: respond-async -> 202 + Preference-Applied) & Deny ----
            Operation pending1 = submitCommand(intake, digester, resolved, "admin-approve-key-0001", "echo hi");
            Operation pending2 = submitCommand(intake, digester, resolved, "admin-deny-key-0000002", "echo bye");

            Reply pendingList = get(http, "/api/pending", ownerAuth);
            assertThat(pendingList.status()).isEqualTo(200);
            assertThat(pendingList.text()).contains(pending1.id().value()).contains(pending2.id().value());

            Reply approveAsync = postJson(http, "/api/" + pending1.id().value() + "/approve", ownerAuth, "{}", Map.of("Prefer", "respond-async"));
            assertThat(approveAsync.status()).isEqualTo(202);
            assertThat(approveAsync.headers().getFirst("Preference-Applied")).isEqualTo("respond-async");
            assertThat(MAPPER.readTree(approveAsync.text()).get("state").asString()).isEqualTo("queued");

            Reply denyReply = postJson(http, "/api/" + pending2.id().value() + "/deny", ownerAuth, "{}", Map.of());
            assertThat(denyReply.status()).isEqualTo(200);
            assertThat(MAPPER.readTree(denyReply.text()).get("state").asString()).isEqualTo("denied");

            // Observe by key & by id?observe=1 return Contract 3.0 envelope
            Reply obsByKey = get(http, "/api/operations/by-key?operationKey=admin-deny-key-0000002", ownerAuth);
            assertThat(obsByKey.status()).isEqualTo(200);
            JsonNode obsJson = MAPPER.readTree(obsByKey.text());
            assertThat(obsJson.get("contractVersion").asString()).isEqualTo("3.0");
            assertThat(obsJson.get("ok").asBoolean()).isTrue();
            assertThat(obsJson.path("data").path("state").asString()).isEqualTo("denied");

            Reply badObs = get(http, "/api/operations/by-key?operationKey=short", ownerAuth);
            assertThat(badObs.status()).isEqualTo(400);
            assertThat(MAPPER.readTree(badObs.text()).get("code").asString()).isEqualTo("INVALID_OPERATION_OBSERVER");

            // ---- 7. History, Version, Capacity, Command Policy ----
            Reply badHistory = get(http, "/api/history?unknown=1", ownerAuth);
            assertThat(badHistory.status()).isEqualTo(400);
            assertThat(MAPPER.readTree(badHistory.text()).get("code").asString()).isEqualTo("HISTORY_INVALID_FIELDS");

            Reply history = get(http, "/api/history?state=denied", ownerAuth);
            assertThat(history.status()).isEqualTo(200);
            assertThat(history.text()).contains(pending2.id().value());

            Reply version = get(http, "/api/version", ownerAuth);
            assertThat(version.status()).isEqualTo(200);
            assertThat(MAPPER.readTree(version.text()).get("currentVersion").asString()).isEqualTo("4.5.4");
            assertThat(MAPPER.readTree(version.text()).get("status").asString())
                .isIn("unavailable", "up_to_date", "update_available");

            Reply capGet = get(http, "/api/capacity", ownerAuth);
            assertThat(capGet.status()).isEqualTo(200);
            long capVer = MAPPER.readTree(capGet.text()).get("version").asLong();
            Reply capUpdate = postJson(http, "/api/capacity", ownerAuth,
                "{\"version\":" + capVer + ",\"queueCapacity\":32,\"maxConcurrency\":4,\"targets\":[]}", Map.of());
            assertThat(capUpdate.status()).isEqualTo(200);
            assertThat(MAPPER.readTree(capUpdate.text()).get("version").asLong()).isEqualTo(capVer + 1);
            Reply capStale = postJson(http, "/api/capacity", ownerAuth,
                "{\"version\":" + capVer + ",\"queueCapacity\":16,\"maxConcurrency\":2,\"targets\":[]}", Map.of());
            assertThat(capStale.status()).isEqualTo(409);
            assertThat(MAPPER.readTree(capStale.text()).get("code").asString()).isEqualTo("CAPACITY_REVISION_CONFLICT");

            // Command Policy review + set
            Reply polGet = get(http, "/api/command-policy", ownerAuth);
            assertThat(polGet.status()).isEqualTo(200);
            long polRev = MAPPER.readTree(polGet.text()).get("revision").asLong();
            String policyDoc = "{\"targets\":[{\"targetId\":\"" + target.id().value() + "\",\"commands\":[\"uname\"],\"deniedCommands\":[\"rm\"]}]}";
            Reply polReview = postJson(http, "/api/command-policy/review", ownerAuth,
                "{\"expectedRevision\":" + polRev + ",\"policy\":" + policyDoc + "}", Map.of());
            assertThat(polReview.status()).isEqualTo(200);
            String reviewToken = MAPPER.readTree(polReview.text()).get("reviewToken").asString();
            Reply polSet = postJson(http, "/api/command-policy", ownerAuth,
                "{\"expectedRevision\":" + polRev + ",\"reviewToken\":\"" + reviewToken + "\",\"acknowledged\":true,\"policy\":" + policyDoc + "}",
                Map.of());
            assertThat(polSet.status()).isEqualTo(200);
            assertThat(MAPPER.readTree(polSet.text()).get("revision").asLong()).isEqualTo(polRev + 1);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1009")
    @Test
    @DisplayName("isolates direct upload staging, operation observation, and download links by device token owner without blocking owner access")
    void enforcesDeviceOwnershipIsolationAcrossTransfersOperationsAndDownloads(@TempDir Path root) throws Exception {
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
            OperationJournal journal = portal.parent().getBean(OperationJournal.class);
            ClaimStore claimStore = portal.parent().getBean(ClaimStore.class);
            ConcurrencyLimits limits = portal.parent().getBean(ConcurrencyLimits.class);
            Digester digester = portal.parent().getBean(Digester.class);
            ConfiguredTargets configuredTargets = portal.parent().getBean(ConfiguredTargets.class);
            TargetSource targetSource = portal.parent().getBean(TargetSource.class);
            ArtifactRegistry artifactRegistry = portal.parent().getBean(ArtifactRegistry.class);
            ArtifactPayloadStore payloadStore = portal.parent().getBean(ArtifactPayloadStore.class);
            DirectTransferService directTransfer = portal.parent().getBean(DirectTransferService.class);
            Clock clock = portal.parent().getBean(Clock.class);
            TransactionTemplate writeTx = new TransactionTemplate(portal.parent().getBean(PlatformTransactionManager.class));

            Target target = configuredTargets.entries().getFirst();
            ResolvedTarget resolved = ((TargetLookup.Found) targetSource.lookup(target.id())).target();

            JsonNode devA = MAPPER.readTree(postJson(http, "/api/devices", ownerAuth, "{\"name\":\"dev-a\"}", Map.of()).text());
            JsonNode devB = MAPPER.readTree(postJson(http, "/api/devices", ownerAuth, "{\"name\":\"dev-b\"}", Map.of()).text());
            String devAId = devA.get("id").asString();
            String devAAuth = "Bearer " + devA.get("token").asString();
            String devBAuth = "Bearer " + devB.get("token").asString();

            byte[] upBytes = "device-a-staging-payload".getBytes(StandardCharsets.UTF_8);
            String upSha = digester.digest(upBytes).hex();
            Reply beginA = postJson(http, "/api/files/uploads", devAAuth,
                "{\"fileName\":\"a.txt\",\"size\":" + upBytes.length + ",\"sha256\":\"" + upSha + "\",\"remotePath\":\"/tmp/a.txt\",\"target\":\"" + target.id().value() + "\"}",
                Map.of());
            assertThat(beginA.status()).isEqualTo(200);
            String transferIdA = MAPPER.readTree(beginA.text()).get("transferId").asString();

            byte[] dlBytes = "dl-idor-payload".getBytes(StandardCharsets.UTF_8);
            Digest dlSha = digester.digest(dlBytes);
            RemotePath reportPath = directTransfer.parseRemotePath(resolved, "/tmp/idor-report.txt");
            Operation devADl = seedCompletedDownload(
                intake, journal, claimStore, limits, artifactRegistry, payloadStore, digester, clock, writeTx, resolved,
                reportPath, dlBytes, dlSha, new OwnerId("device:" + devAId), "dl-dev-a-00000001"
            );
            Operation ownerDl = seedCompletedDownload(
                intake, journal, claimStore, limits, artifactRegistry, payloadStore, digester, clock, writeTx, resolved,
                reportPath, dlBytes, dlSha, new OwnerId("owner"), "dl-owner-00000001"
            );

            // Device B must receive 404 across all Device A resources, and 404 on Owner downloads & full operation view
            assertThat(get(http, "/api/files/uploads/" + transferIdA, devBAuth).status()).isEqualTo(404);
            assertThat(postJson(http, "/api/files/uploads/" + transferIdA + "/chunks", devBAuth,
                "{\"sequence\":0,\"data\":\"" + Base64.getEncoder().encodeToString(upBytes) + "\"}", Map.of()).status()).isEqualTo(404);
            assertThat(postJson(http, "/api/files/uploads/" + transferIdA + "/finish", devBAuth, "{}", Map.of()).status()).isEqualTo(404);
            assertThat(postJson(http, "/api/" + devADl.id().value() + "/download", devBAuth, "{}", Map.of()).status()).isEqualTo(404);
            assertThat(postJson(http, "/api/" + ownerDl.id().value() + "/download", devBAuth, "{}", Map.of()).status()).isEqualTo(404);
            assertThat(get(http, "/api/operations/by-key?operationKey=dl-dev-a-00000001", devBAuth).status()).isEqualTo(404);
            assertThat(get(http, "/api/" + devADl.id().value() + "?observe=1", devBAuth).status()).isEqualTo(404);
            assertThat(get(http, "/api/" + devADl.id().value(), devBAuth).status()).isEqualTo(404);
            assertThat(get(http, "/api/" + ownerDl.id().value(), devBAuth).status()).isEqualTo(404);

            // Active device tokens can observe metadata-only completion status of owner/MCP operations
            // without gaining access to raw command/path views or download capabilities
            Reply ownerByKeyDevB = get(http, "/api/operations/by-key?operationKey=dl-owner-00000001", devBAuth);
            assertThat(ownerByKeyDevB.status()).isEqualTo(200);
            assertThat(ownerByKeyDevB.text()).doesNotContain("/tmp/idor-report.txt");
            Reply ownerObsDevB = get(http, "/api/" + ownerDl.id().value() + "?observe=1", devBAuth);
            assertThat(ownerObsDevB.status()).isEqualTo(200);
            assertThat(ownerObsDevB.text()).doesNotContain("/tmp/idor-report.txt");

            // Device A must receive 404 on Owner's downloads and full operation view, 200 on metadata-only observe, and 200 on its own
            assertThat(postJson(http, "/api/" + ownerDl.id().value() + "/download", devAAuth, "{}", Map.of()).status()).isEqualTo(404);
            assertThat(get(http, "/api/" + ownerDl.id().value(), devAAuth).status()).isEqualTo(404);
            assertThat(get(http, "/api/operations/by-key?operationKey=dl-owner-00000001", devAAuth).status()).isEqualTo(200);
            assertThat(get(http, "/api/" + ownerDl.id().value() + "?observe=1", devAAuth).status()).isEqualTo(200);

            assertThat(get(http, "/api/files/uploads/" + transferIdA, devAAuth).status()).isEqualTo(200);
            assertThat(get(http, "/api/" + devADl.id().value(), devAAuth).status()).isEqualTo(200);
            assertThat(get(http, "/api/" + devADl.id().value() + "?observe=1", devAAuth).status()).isEqualTo(200);
            assertThat(get(http, "/api/operations/by-key?operationKey=dl-dev-a-00000001", devAAuth).status()).isEqualTo(200);
            assertThat(postJson(http, "/api/" + devADl.id().value() + "/download", devAAuth, "{}", Map.of()).status()).isEqualTo(200);

            // Owner maintains full access across both Owner and Device A resources
            assertThat(get(http, "/api/files/uploads/" + transferIdA, ownerAuth).status()).isEqualTo(200);
            assertThat(get(http, "/api/" + devADl.id().value(), ownerAuth).status()).isEqualTo(200);
            assertThat(get(http, "/api/" + ownerDl.id().value(), ownerAuth).status()).isEqualTo(200);
            assertThat(postJson(http, "/api/" + devADl.id().value() + "/download", ownerAuth, "{}", Map.of()).status()).isEqualTo(200);
            assertThat(postJson(http, "/api/" + ownerDl.id().value() + "/download", ownerAuth, "{}", Map.of()).status()).isEqualTo(200);
        }
    }

    private static Operation submitCommand(OperationIntake intake, Digester digester, ResolvedTarget resolved, String key, String cmd) {
        NewOperation spec = NewOperation.of(
            digester,
            new RequestKey(key),
            new OwnerId("owner"),
            resolved.target().id(),
            resolved.revision(),
            resolved.target().writeProfile(),
            new CommandInput(new CommandText(cmd), new Utf8Text(""), new Utf8Text("")),
            new ConflictKey.None(),
            new Deadline.None()
        );
        return intake.submit(spec);
    }

    private static Operation seedUnknownCommand(
        OperationIntake intake,
        OperationJournal journal,
        ClaimStore claimStore,
        ConcurrencyLimits limits,
        Digester digester,
        Clock clock,
        TransactionTemplate writeTx,
        ResolvedTarget resolved,
        String key
    ) {
        Operation op = submitCommand(intake, digester, resolved, key, "sleep 1");
        Instant now = clock.instant();
        ExecutionOutcome unknownOutcome = ExecutionOutcome.transportLost(new ExecutionFailure.Unclassified(), java.util.List.of("lost"));
        Operation settled = writeTx.execute(tx -> {
            Operation s1 = journal.save(op.enqueue(new StartAuthority.Owner(), now), op.version());
            Operation s2 = ((ClaimResult.Claimed) claimStore.claim(s1.id(), s1.version(), limits, now)).operation();
            Operation s3 = journal.save(s2.markRunning(now), s2.version());
            return journal.save(s3.settle(unknownOutcome, now), s3.version());
        });
        assertThat(settled.state()).isEqualTo(OperationState.UNKNOWN);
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
        Digest sha256,
        OwnerId owner,
        String requestKey
    ) {
        DownloadInput input = new DownloadInput(
            reportPath,
            Elevation.NONE,
            new FileBinding.Bound(new FileTargetBinding(resolved.target().id(), resolved.revision())),
            new Utf8Text(""),
            new Utf8Text("")
        );
        NewOperation spec = NewOperation.of(
            digester,
            new RequestKey(requestKey),
            owner,
            resolved.target().id(),
            resolved.revision(),
            resolved.target().writeProfile(),
            input,
            new ConflictKey.None(),
            new Deadline.None()
        );
        Operation op = intake.submit(spec);
        Instant now = clock.instant();
        ExecutionOutcome completed = ExecutionOutcome.exited(0, java.util.List.of());
        ArtifactSpec artSpec = new ArtifactSpec(
            ArtifactDirection.DOWNLOAD,
            new FileName("report.txt"),
            bytes.length,
            new ArtifactOrigin.Transfer(),
            new ArtifactDestination.Assigned(reportPath, resolved.target().id(), resolved.revision(), BindingKind.BOUND),
            OverwriteMode.REPLACE,
            Elevation.NONE,
            UploadProtocol.UNSPECIFIED,
            ArtifactRetention.RELEASABLE,
            StagingTimes.defaults().download()
        );
        record Seeded(Operation operation, ArtifactReservation.Reserved reserved) {
        }
        Seeded seeded = writeTx.execute(tx -> {
            Operation s1 = journal.save(op.enqueue(new StartAuthority.Owner(), now), op.version());
            Operation s2 = ((ClaimResult.Claimed) claimStore.claim(s1.id(), s1.version(), limits, now)).operation();
            Operation s3 = journal.save(s2.markRunning(now), s2.version());
            Operation settled = journal.save(s3.settle(completed, now), s3.version());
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

    private static Reply get(RestClient client, String path, String authorization) {
        var req = client.get().uri(path);
        if (authorization != null) {
            req = req.header(HttpHeaders.AUTHORIZATION, authorization);
        }
        return req.exchange((r, res) -> new Reply(res.getStatusCode().value(), res.getHeaders(), res.getBody().readAllBytes()), true);
    }

    private static Reply postJson(RestClient client, String path, String authorization, String body, Map<String, String> extraHeaders) {
        var req = client.post().uri(path).contentType(MediaType.APPLICATION_JSON);
        if (authorization != null) {
            req = req.header(HttpHeaders.AUTHORIZATION, authorization);
        }
        for (Map.Entry<String, String> entry : extraHeaders.entrySet()) {
            req = req.header(entry.getKey(), entry.getValue());
        }
        return req.body(body)
            .exchange((r, res) -> new Reply(res.getStatusCode().value(), res.getHeaders(), res.getBody().readAllBytes()), true);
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
        props.put("spring.datasource.url", "jdbc:h2:mem:admin_func_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        props.put("spring.datasource.username", "sa");
        props.put("spring.datasource.password", "");
        return props;
    }
}
