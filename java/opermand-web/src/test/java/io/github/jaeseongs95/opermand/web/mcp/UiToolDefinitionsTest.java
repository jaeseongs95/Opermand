package io.github.jaeseongs95.opermand.web.mcp;

import io.github.jaeseongs95.opermand.web.codec.ArtifactChunkCodec;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.math.BigInteger;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.concurrent.SimpleAsyncTaskScheduler;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.admission.AdmissionGate;
import io.github.jaeseongs95.opermand.app.admission.IntakeRateLimiter;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactBudget;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactDestination;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactDirection;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactOrigin;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactPayloadStore;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactProvenance;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRecord;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRegistry;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactReservation;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRetention;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactSpec;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactState;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactSubmission;
import io.github.jaeseongs95.opermand.app.artifact.BindingKind;
import io.github.jaeseongs95.opermand.app.artifact.ChunkDigest;
import io.github.jaeseongs95.opermand.app.artifact.ConsumeReason;
import io.github.jaeseongs95.opermand.app.artifact.ConsumeState;
import io.github.jaeseongs95.opermand.app.artifact.ContentDigest;
import io.github.jaeseongs95.opermand.app.artifact.ReleaseReason;
import io.github.jaeseongs95.opermand.app.artifact.StagedAction;
import io.github.jaeseongs95.opermand.app.artifact.StagedActionState;
import io.github.jaeseongs95.opermand.app.artifact.StagingTimes;
import io.github.jaeseongs95.opermand.app.artifact.UnpinReason;
import io.github.jaeseongs95.opermand.app.capacity.ConfiguredTargets;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseBackend;
import io.github.jaeseongs95.opermand.app.event.OperationEvents;
import io.github.jaeseongs95.opermand.app.file.DirectTransferService;
import io.github.jaeseongs95.opermand.app.journal.JournalInsert;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.app.journal.OperationQueueView;
import io.github.jaeseongs95.opermand.app.journal.TargetFilter;
import io.github.jaeseongs95.opermand.app.maintenance.MaintenanceStore;
import io.github.jaeseongs95.opermand.app.operation.ApprovalJudge;
import io.github.jaeseongs95.opermand.app.operation.AuditGate;
import io.github.jaeseongs95.opermand.app.operation.CurrentTargets;
import io.github.jaeseongs95.opermand.app.operation.ExpiryTimers;
import io.github.jaeseongs95.opermand.app.operation.MaintenanceView;
import io.github.jaeseongs95.opermand.app.operation.OperationIntake;
import io.github.jaeseongs95.opermand.app.operation.OperationWrites;
import io.github.jaeseongs95.opermand.app.operation.OutcomeAudit;
import io.github.jaeseongs95.opermand.app.operation.TerminalNotifier;
import io.github.jaeseongs95.opermand.app.output.FormatSpan;
import io.github.jaeseongs95.opermand.app.output.OutputBinding;
import io.github.jaeseongs95.opermand.app.output.OutputBudget;
import io.github.jaeseongs95.opermand.app.output.OutputFormat;
import io.github.jaeseongs95.opermand.app.output.OutputFormats;
import io.github.jaeseongs95.opermand.app.output.OutputId;
import io.github.jaeseongs95.opermand.app.output.OutputLookup;
import io.github.jaeseongs95.opermand.app.output.OutputManifest;
import io.github.jaeseongs95.opermand.app.output.OutputManifestStore;
import io.github.jaeseongs95.opermand.app.output.OutputPayloadStore;
import io.github.jaeseongs95.opermand.app.output.OutputReservation;
import io.github.jaeseongs95.opermand.app.output.OutputState;
import io.github.jaeseongs95.opermand.app.output.OutputTarget;
import io.github.jaeseongs95.opermand.app.output.RetainedBytes;
import io.github.jaeseongs95.opermand.app.output.StreamFrame;
import io.github.jaeseongs95.opermand.app.output.StreamInfo;
import io.github.jaeseongs95.opermand.app.policy.CommandPolicyStore;
import io.github.jaeseongs95.opermand.app.remote.ElevationPlan;
import io.github.jaeseongs95.opermand.app.remote.ExecReply;
import io.github.jaeseongs95.opermand.app.remote.PathPolicyBinding;
import io.github.jaeseongs95.opermand.app.remote.PathPolicyDecision;
import io.github.jaeseongs95.opermand.app.remote.PermissionSupport;
import io.github.jaeseongs95.opermand.app.remote.PreparedCommand;
import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.app.remote.SourceArguments;
import io.github.jaeseongs95.opermand.app.remote.WorkingDirectory;
import io.github.jaeseongs95.opermand.app.storage.DiskCheck;
import io.github.jaeseongs95.opermand.app.storage.DiskSpace;
import io.github.jaeseongs95.opermand.app.storage.PayloadRead;
import io.github.jaeseongs95.opermand.app.storage.PayloadWrite;
import io.github.jaeseongs95.opermand.app.target.TargetPlatform;
import io.github.jaeseongs95.opermand.app.target.TargetPlatformRegistry;
import io.github.jaeseongs95.opermand.app.target.TargetSource;
import io.github.jaeseongs95.opermand.domain.approval.ApprovalPolicy;
import io.github.jaeseongs95.opermand.domain.approval.MaintenanceState;
import io.github.jaeseongs95.opermand.domain.capacity.Capacity;
import io.github.jaeseongs95.opermand.domain.classify.CommandClassification;
import io.github.jaeseongs95.opermand.domain.classify.VendorCommandClassifier;
import io.github.jaeseongs95.opermand.domain.command.CommandLineAnalysis;
import io.github.jaeseongs95.opermand.domain.command.CommandLineGrammar;
import io.github.jaeseongs95.opermand.domain.command.CommandPolicyDocument;
import io.github.jaeseongs95.opermand.domain.command.Completeness;
import io.github.jaeseongs95.opermand.domain.command.LinuxPolicyName;
import io.github.jaeseongs95.opermand.domain.command.NormalizedName;
import io.github.jaeseongs95.opermand.domain.command.PolicySnapshot;
import io.github.jaeseongs95.opermand.domain.command.RuleApprovalPolicy;
import io.github.jaeseongs95.opermand.domain.command.SudoUse;
import io.github.jaeseongs95.opermand.domain.command.TargetPolicy;
import io.github.jaeseongs95.opermand.domain.command.TargetRule;
import io.github.jaeseongs95.opermand.domain.operation.DecisionReason;
import io.github.jaeseongs95.opermand.domain.operation.OperationKind;
import io.github.jaeseongs95.opermand.domain.file.FileBinding;
import io.github.jaeseongs95.opermand.domain.file.FileName;
import io.github.jaeseongs95.opermand.domain.file.FileTargetBinding;
import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
import io.github.jaeseongs95.opermand.domain.id.ArtifactUuid;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.OperationIdGenerator;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.Admission;
import io.github.jaeseongs95.opermand.domain.operation.CommandInput;
import io.github.jaeseongs95.opermand.domain.operation.ConflictKey;
import io.github.jaeseongs95.opermand.domain.operation.Deadline;
import io.github.jaeseongs95.opermand.domain.operation.DownloadInput;
import io.github.jaeseongs95.opermand.domain.operation.Elevation;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionOutcome;
import io.github.jaeseongs95.opermand.domain.operation.NewOperation;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OperationEvent;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.operation.OverwriteMode;
import io.github.jaeseongs95.opermand.domain.operation.StateCounts;
import io.github.jaeseongs95.opermand.domain.operation.UploadProtocol;
import io.github.jaeseongs95.opermand.domain.path.PathSyntax;
import io.github.jaeseongs95.opermand.domain.path.RemotePath;
import io.github.jaeseongs95.opermand.domain.schedule.ConcurrencyLimits;
import io.github.jaeseongs95.opermand.domain.schedule.OperationScheduler;
import io.github.jaeseongs95.opermand.domain.schedule.SchedulingView;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.AuthMethod;
import io.github.jaeseongs95.opermand.domain.target.CapacityOverride;
import io.github.jaeseongs95.opermand.domain.target.ConnectionProfile;
import io.github.jaeseongs95.opermand.domain.target.DesktopSettings;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.domain.target.SourceRuntime;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.domain.target.TargetCapabilities;
import io.github.jaeseongs95.opermand.domain.target.TargetDisplayName;
import io.github.jaeseongs95.opermand.domain.target.TargetLookup;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.Toggle;
import io.github.jaeseongs95.opermand.domain.target.TtyMode;
import io.github.jaeseongs95.opermand.domain.target.WindowsRuntime;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.domain.text.SourceText;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.web.presentation.HttpStatusTable;
import io.github.jaeseongs95.opermand.web.presentation.OperationViewPresenter;
import io.github.jaeseongs95.opermand.web.presentation.ResultPresenter;
import io.github.jaeseongs95.opermand.web.presentation.SourceOffer;
import io.github.jaeseongs95.opermand.web.mcp.tool.SubmitKind;
import io.github.jaeseongs95.opermand.web.mcp.tool.TransferDirection;
import io.github.jaeseongs95.opermand.web.security.CardTicketScope;
import io.github.jaeseongs95.opermand.domain.auth.AdminAuthMode;
import io.github.jaeseongs95.opermand.web.security.AdminPrincipal;
import io.github.jaeseongs95.opermand.web.security.BearerTokenAuthenticationProvider;
import io.github.jaeseongs95.opermand.web.security.McpSecurityConfiguration;
import io.github.jaeseongs95.opermand.web.security.UiTicketSigner;
import io.github.jaeseongs95.opermand.web.security.WebSecuritySettings;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Direct unit tests for {@link UiToolDefinitions} covering caller role enforcement, owner isolation,
 * outputId verification, and strict numeric bounds/type validation.
 */
@VeridgerKind("INT")
class UiToolDefinitionsTest {

    private static final Instant NOW = Instant.parse("2026-12-01T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Digester DIGESTER = new Sha256Digester();
    private static final OwnerId UI_OWNER = new OwnerId("owner");
    private static final OwnerId OTHER_OWNER = new OwnerId("admin:other");
    private static final TargetId TARGET_ID = new TargetId("default");

    private final JsonMapper json = JsonMapper.builder().build();
    private final McpJsonMapper mcpJson = new JacksonMcpJsonMapper(json);

    private final List<SimpleAsyncTaskScheduler> createdSchedulers = new ArrayList<>();

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
        for (SimpleAsyncTaskScheduler s : createdSchedulers) {
            s.close();
        }
        createdSchedulers.clear();
    }

    private SimpleAsyncTaskScheduler trackedScheduler() {
        SimpleAsyncTaskScheduler scheduler = new SimpleAsyncTaskScheduler();
        createdSchedulers.add(scheduler);
        return scheduler;
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0415")
    @Test
    @DisplayName("Without ROLE_OWNER (empty context or ROLE_MCP), show-* omits all tickets with uiEnabled=false and ui-* tools refuse")
    void suppressesTicketsAndRefusesInteractiveToolsWithoutOwnerRole() {
        Fixture f = new Fixture(true);
        Operation pending = f.seedPendingCommand(UI_OWNER, "ui-no-role-pending-1");
        SeededOutput out = f.seedCompletedCommandWithOutput(UI_OWNER, "ui-no-role-out-00001", "hello output");
        Operation dl = f.seedCompletedDownload(UI_OWNER, "ui-no-role-dl-000001", "secret-dl".getBytes(StandardCharsets.UTF_8));

        String pendingTicket = f.ticketSigner.signCardTicket(CardTicketScope.APPROVAL_DECIDE, pending.id().value(), Duration.ofMinutes(5));
        String outputTicket = f.ticketSigner.signCardTicket(CardTicketScope.APPROVAL_OUTPUT, out.operation().id().value(), Duration.ofMinutes(5));
        String downloadTicket = f.ticketSigner.signCardTicket(CardTicketScope.APPROVAL_DOWNLOAD, dl.id().value(), Duration.ofMinutes(5));
        String transferTicket = f.ticketSigner.signCardTicket(CardTicketScope.TRANSFER, "upload:default:/tmp/up.txt:false:false", Duration.ofMinutes(5));
        String uploadId = "a".repeat(48);
        String uploadTicket = f.ticketSigner.signCardTicket(CardTicketScope.UPLOAD, uploadId, Duration.ofMinutes(5));

        List<Runnable> contexts = List.of(
            SecurityContextHolder::clearContext,
            () -> setRole(McpSecurityConfiguration.ROLE_MCP, UI_OWNER)
        );

        for (int idx = 0; idx < contexts.size(); idx++) {
            boolean isEmptyContext = idx == 0;
            contexts.get(idx).run();

            for (Operation op : List.of(pending, out.operation(), dl)) {
                if (isEmptyContext) {
                    assertUiRefused(f.uiSpecs, "show-approval", Map.of("id", op.id().value()), "REQUEST_REFUSED");
                } else {
                    CallToolResult showApp = invokeRaw(f.uiSpecs, "show-approval", Map.of("id", op.id().value()));
                    assertThat(showApp.isError()).isFalse();
                    Map<?, ?> sshApproval = sshApprovalMeta(showApp);
                    assertThat(sshApproval.get("uiEnabled")).isEqualTo(false);
                    assertThat(sshApproval.containsKey("ticket")).isFalse();
                    assertThat(sshApproval.containsKey("decisionTicket")).isFalse();
                    assertThat(sshApproval.containsKey("downloadTicket")).isFalse();
                    assertThat(sshApproval.containsKey("outputTicket")).isFalse();
                }
            }

            if (isEmptyContext) {
                assertUiRefused(f.uiSpecs, "show-file-transfer", Map.of(
                    "direction", "bogus", "remotePath", "/tmp/up.txt", "target", "default"
                ), "REQUEST_REFUSED");
                assertUiRefused(f.uiSpecs, "show-file-transfer", Map.of(
                    "direction", "upload", "remotePath", "/tmp/up.txt", "target", "default", "elevate", false, "overwrite", false
                ), "REQUEST_REFUSED");
            } else {
                assertUiRefused(f.uiSpecs, "show-file-transfer", Map.of(
                    "direction", "bogus", "remotePath", "/tmp/up.txt", "target", "default"
                ), "INVALID_OPERATION_INPUT");

                CallToolResult showFt = invokeRaw(f.uiSpecs, "show-file-transfer", Map.of(
                    "direction", "upload", "remotePath", "/tmp/up.txt", "target", "default", "elevate", false, "overwrite", false
                ));
                assertThat(showFt.isError()).isFalse();
                assertThat(textJson(showFt).path("uiEnabled").asBoolean()).isFalse();
                Map<?, ?> ftMeta = sshApprovalMeta(showFt);
                assertThat(ftMeta.get("uiEnabled")).isEqualTo(false);
                assertThat(ftMeta.containsKey("ticket")).isFalse();
                assertThat(ftMeta.containsKey("bootstrapTicket")).isFalse();
            }

            assertUiRefused(f.uiSpecs, "ui-decide-request", Map.of(
                "id", pending.id().value(), "action", "approve", "ticket", pendingTicket
            ), "REQUEST_REFUSED");
            assertUiRefused(f.uiSpecs, "ui-download-link", Map.of(
                "id", dl.id().value(), "ticket", downloadTicket
            ), "REQUEST_REFUSED");
            assertUiRefused(f.uiSpecs, "ui-read-command-output", Map.of(
                "id", out.operation().id().value(), "outputId", out.outputId().value(), "ticket", outputTicket
            ), "REQUEST_REFUSED");
            assertUiRefused(f.uiSpecs, "ui-upload-begin", Map.of(
                "transfer", Map.of("target", "default", "direction", "upload", "remotePath", "/tmp/up.txt", "elevate", false, "overwrite", false),
                "ticket", transferTicket, "fileName", "up.txt", "size", 3, "sha256", DIGESTER.digest("abc".getBytes(StandardCharsets.UTF_8)).hex()
            ), "REQUEST_REFUSED");
            assertUiRefused(f.uiSpecs, "ui-upload-chunk", Map.of(
                "id", uploadId, "ticket", uploadTicket, "sequence", 0, "data", Base64.getEncoder().encodeToString("abc".getBytes(StandardCharsets.UTF_8))
            ), "REQUEST_REFUSED");
            assertUiRefused(f.uiSpecs, "ui-upload-finish", Map.of(
                "id", uploadId, "ticket", uploadTicket
            ), "REQUEST_REFUSED");
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0416")
    @Test
    @DisplayName("With ROLE_OWNER and uiEnabled=true: succeeds for UI_OWNER, enforces cross-owner isolation, validates outputId, and rejects overflow/float numbers")
    void enforcesOwnerIsolationOutputIdAndNumericValidationWithOwnerRole() {
        Fixture f = new Fixture(true);
        Fixture disabledFixture = new Fixture(false);
        setRole(BearerTokenAuthenticationProvider.ROLE_OWNER, new AdminPrincipal.OwnerToken());

        // Seed owner-scoped operations
        Operation ownerPending = f.seedPendingCommand(UI_OWNER, "ui-owner-pending-001");
        SeededOutput ownerOut = f.seedCompletedCommandWithOutput(UI_OWNER, "ui-owner-out-000001", "owner output payload");
        Operation ownerDl = f.seedCompletedDownload(UI_OWNER, "ui-owner-dl-0000001", "owner download bytes".getBytes(StandardCharsets.UTF_8));

        // Seed cross-owner operations into both enabled and disabled fixtures
        Operation otherPending = f.seedPendingCommand(OTHER_OWNER, "ui-other-pending-001");
        SeededOutput otherOut = f.seedCompletedCommandWithOutput(OTHER_OWNER, "ui-other-out-000001", "other secret output");
        Operation otherDl = f.seedCompletedDownload(OTHER_OWNER, "ui-other-dl-0000001", "other secret download".getBytes(StandardCharsets.UTF_8));
        disabledFixture.copyOperationAndOutputFrom(f, otherPending, otherOut, otherDl);

        // 1. UI_OWNER succeeds on show-approval -> ui-decide-request, ui-read-command-output, ui-download-link
        CallToolResult showPending = invokeRaw(f.uiSpecs, "show-approval", Map.of("id", ownerPending.id().value()));
        assertThat(showPending.isError()).isFalse();
        Map<?, ?> pendingMeta = sshApprovalMeta(showPending);
        assertThat(pendingMeta.get("uiEnabled")).isEqualTo(true);
        String decideTicket = sshApprovalMetaString(showPending, "decisionTicket");
        assertThat(decideTicket).isNotBlank();

        CallToolResult decided = invokeRaw(f.uiSpecs, "ui-decide-request", Map.of(
            "id", ownerPending.id().value(), "action", "deny", "ticket", decideTicket
        ));
        assertThat(decided.isError()).isFalse();
        assertThat(textJson(decided).path("state").asString()).isEqualTo("denied");

        CallToolResult showOut = invokeRaw(f.uiSpecs, "show-approval", Map.of("id", ownerOut.operation().id().value()));
        assertThat(showOut.isError()).isFalse();
        String outputTicket = sshApprovalMetaString(showOut, "outputTicket");
        assertThat(outputTicket).isNotBlank();

        CallToolResult readOut = invokeRaw(f.uiSpecs, "ui-read-command-output", Map.of(
            "id", ownerOut.operation().id().value(), "outputId", ownerOut.outputId().value(), "ticket", outputTicket, "offsetBytes", 0, "maxBytes", 64
        ));
        assertThat(readOut.isError()).isFalse();
        assertThat(String.valueOf(readOut.meta().get("sshOutput"))).contains("owner output payload");

        // Omitted maxBytes defaults to 4096 bytes per ui-read-command-output.json schema
        SeededOutput largeOut = f.seedCompletedCommandWithOutput(UI_OWNER, "ui-owner-large-out-01", "x".repeat(5000));
        CallToolResult showLarge = invokeRaw(f.uiSpecs, "show-approval", Map.of("id", largeOut.operation().id().value()));
        String largeTicket = sshApprovalMetaString(showLarge, "outputTicket");
        assertThat(largeTicket).isNotNull();
        CallToolResult readDefault = invokeRaw(f.uiSpecs, "ui-read-command-output", Map.of(
            "id", largeOut.operation().id().value(), "outputId", largeOut.outputId().value(), "ticket", largeTicket
        ));
        assertThat(readDefault.isError()).isFalse();
        assertThat(textJson(readDefault).path("bytes").asInt()).isEqualTo(4096);
        assertThat(textJson(readDefault).path("eof").asBoolean()).isFalse();

        CallToolResult showDl = invokeRaw(f.uiSpecs, "show-approval", Map.of("id", ownerDl.id().value()));
        assertThat(showDl.isError()).isFalse();
        String downloadTicket = sshApprovalMetaString(showDl, "downloadTicket");
        assertThat(downloadTicket).isNotBlank();

        CallToolResult dlLink = invokeRaw(f.uiSpecs, "ui-download-link", Map.of(
            "id", ownerDl.id().value(), "ticket", downloadTicket
        ));
        assertThat(dlLink.isError()).isFalse();
        assertThat(textJson(dlLink).path("ready").asBoolean()).isTrue();

        // 2. Cross-owner refusal (OPERATION_NOT_FOUND) across show-approval (both uiEnabled=true and uiEnabled=false) and ui-* tools
        for (Operation crossOp : List.of(otherPending, otherOut.operation(), otherDl)) {
            assertUiRefused(f.uiSpecs, "show-approval", Map.of("id", crossOp.id().value()), "OPERATION_NOT_FOUND");
            assertUiRefused(disabledFixture.uiSpecs, "show-approval", Map.of("id", crossOp.id().value()), "OPERATION_NOT_FOUND");
        }
        String crossDecideTicket = f.ticketSigner.signCardTicket(CardTicketScope.APPROVAL_DECIDE, otherPending.id().value(), Duration.ofMinutes(5));
        assertUiRefused(f.uiSpecs, "ui-decide-request", Map.of(
            "id", otherPending.id().value(), "action", "approve", "ticket", crossDecideTicket
        ), "OPERATION_NOT_FOUND");
        String crossOutTicket = f.ticketSigner.signCardTicket(CardTicketScope.APPROVAL_OUTPUT, otherOut.operation().id().value(), Duration.ofMinutes(5));
        assertUiRefused(f.uiSpecs, "ui-read-command-output", Map.of(
            "id", otherOut.operation().id().value(), "outputId", otherOut.outputId().value(), "ticket", crossOutTicket
        ), "OPERATION_NOT_FOUND");
        String crossDlTicket = f.ticketSigner.signCardTicket(CardTicketScope.APPROVAL_DOWNLOAD, otherDl.id().value(), Duration.ofMinutes(5));
        assertUiRefused(f.uiSpecs, "ui-download-link", Map.of(
            "id", otherDl.id().value(), "ticket", crossDlTicket
        ), "OPERATION_NOT_FOUND");

        // 3. Mismatched outputId is refused
        assertUiRefused(f.uiSpecs, "ui-read-command-output", Map.of(
            "id", ownerOut.operation().id().value(), "outputId", "f".repeat(48), "ticket", outputTicket
        ), "REQUEST_REFUSED");

        // 4. 64-bit overflow and floating-point numeric rejections -> INVALID_OPERATION_INPUT
        CallToolResult showFt = invokeRaw(f.uiSpecs, "show-file-transfer", Map.of(
            "direction", "upload", "remotePath", "/tmp/ui-num.txt", "target", "default", "elevate", false, "overwrite", false
        ));
        String ftTicket = sshApprovalMetaString(showFt, "bootstrapTicket");
        assertThat(ftTicket).isNotNull();
        byte[] upBytes = "num-check".getBytes(StandardCharsets.UTF_8);
        String upSha = DIGESTER.digest(upBytes).hex();
        Map<String, Object> transferMap = Map.of(
            "target", "default", "direction", "upload", "remotePath", "/tmp/ui-num.txt", "elevate", false, "overwrite", false
        );

        assertUiRefused(f.uiSpecs, "ui-upload-begin", Map.of(
            "transfer", transferMap, "ticket", ftTicket, "fileName", "num.txt", "size", 1L << 33, "sha256", upSha
        ), "INVALID_OPERATION_INPUT");
        assertUiRefused(f.uiSpecs, "ui-upload-begin", Map.of(
            "transfer", transferMap, "ticket", ftTicket, "fileName", "num.txt", "size", 1.5, "sha256", upSha
        ), "INVALID_OPERATION_INPUT");

        CallToolResult begun = invokeRaw(f.uiSpecs, "ui-upload-begin", Map.of(
            "transfer", transferMap, "ticket", ftTicket, "fileName", "num.txt", "size", upBytes.length, "sha256", upSha
        ));
        assertThat(begun.isError()).isFalse();
        String transferId = textJson(begun).path("transferId").asString();
        String uploadTicket = sshApprovalMetaString(begun, "uploadTicket");
        assertThat(uploadTicket).isNotNull();
        String chunkB64 = Base64.getEncoder().encodeToString(upBytes);

        assertUiRefused(f.uiSpecs, "ui-upload-chunk", Map.of(
            "id", transferId, "ticket", uploadTicket, "sequence", 1L << 32, "data", chunkB64
        ), "INVALID_OPERATION_INPUT");
        assertUiRefused(f.uiSpecs, "ui-upload-chunk", Map.of(
            "id", transferId, "ticket", uploadTicket, "sequence", 1.5, "data", chunkB64
        ), "INVALID_OPERATION_INPUT");

        assertUiRefused(f.uiSpecs, "ui-read-command-output", Map.of(
            "id", ownerOut.operation().id().value(), "outputId", ownerOut.outputId().value(), "ticket", outputTicket, "offsetBytes", 1.5
        ), "INVALID_OPERATION_INPUT");
        assertUiRefused(f.uiSpecs, "ui-read-command-output", Map.of(
            "id", ownerOut.operation().id().value(), "outputId", ownerOut.outputId().value(), "ticket", outputTicket,
            "offsetBytes", BigInteger.ONE.shiftLeft(64)
        ), "INVALID_OPERATION_INPUT");
        assertUiRefused(f.uiSpecs, "ui-read-command-output", Map.of(
            "id", ownerOut.operation().id().value(), "outputId", ownerOut.outputId().value(), "ticket", outputTicket, "maxBytes", 1.5
        ), "INVALID_OPERATION_INPUT");
        assertUiRefused(f.uiSpecs, "ui-read-command-output", Map.of(
            "id", ownerOut.operation().id().value(), "outputId", ownerOut.outputId().value(), "ticket", outputTicket, "maxBytes", 1L << 32
        ), "INVALID_OPERATION_INPUT");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0417")
    @Test
    @DisplayName("Covers show-ui-probe, all job input kinds, ticket error branches, upload finish, numeric types, and multi-target resolution")
    void coversRemainingUiToolBranchesAndNumericTypes() {
        Fixture f = new Fixture(true);
        setRole(BearerTokenAuthenticationProvider.ROLE_OWNER, new AdminPrincipal.OwnerToken());

        // 1. show-ui-probe with settings present
        CallToolResult probe = invokeRaw(f.uiSpecs, "show-ui-probe", Map.of());
        assertThat(probe.isError()).isFalse();
        assertThat(textJson(probe).path("probe").asString()).isEqualTo("SSH_UI_PUBLIC_PROBE");

        // 2. show-file-transfer without target / blank target
        CallToolResult ftNoTarget = invokeRaw(f.uiSpecs, "show-file-transfer", Map.of(
            "direction", "upload", "remotePath", "/tmp/no-target.txt", "target", "  ", "elevate", true, "overwrite", true
        ));
        assertThat(ftNoTarget.isError()).isFalse();
        String noTargetTicket = sshApprovalMetaString(ftNoTarget, "bootstrapTicket");
        assertThat(noTargetTicket).isNotBlank();

        // 3. ui-upload-begin -> ui-upload-chunk (with Short/Byte/BigInteger) -> ui-upload-finish (PENDING op -> decisionTicket)
        byte[] payload = "ui-upload-ok".getBytes(StandardCharsets.UTF_8);
        String sha = DIGESTER.digest(payload).hex();
        Map<Object, Object> transferNoTarget = new LinkedHashMap<>();
        transferNoTarget.put("direction", "upload");
        transferNoTarget.put("remotePath", "/tmp/no-target.txt");
        transferNoTarget.put("elevate", true);
        transferNoTarget.put("overwrite", true);
        transferNoTarget.put(123, "non-string-key-ignored");

        CallToolResult begun = invokeRaw(f.uiSpecs, "ui-upload-begin", Map.of(
            "transfer", transferNoTarget,
            "ticket", noTargetTicket,
            "fileName", "upload.bin",
            "size", BigInteger.valueOf(payload.length),
            "sha256", sha
        ));
        assertThat(begun.isError()).isFalse();
        String transferId = textJson(begun).path("transferId").asString();
        String uploadTicket = sshApprovalMetaString(begun, "uploadTicket");
        assertThat(uploadTicket).isNotNull();

        CallToolResult chunkOk = invokeRaw(f.uiSpecs, "ui-upload-chunk", Map.of(
            "id", transferId, "ticket", uploadTicket, "sequence", (short) 0, "data", Base64.getEncoder().encodeToString(payload)
        ));
        assertThat(chunkOk.isError()).isFalse();

        // Bad ticket on upload-chunk and upload-finish
        assertUiRefused(f.uiSpecs, "ui-upload-chunk", Map.of(
            "id", transferId, "ticket", "bad.ticket", "sequence", (byte) 0, "data", Base64.getEncoder().encodeToString(payload)
        ), "REQUEST_REFUSED");
        assertUiRefused(f.uiSpecs, "ui-upload-finish", Map.of(
            "id", transferId, "ticket", "bad.ticket"
        ), "REQUEST_REFUSED");

        CallToolResult finished = invokeRaw(f.uiSpecs, "ui-upload-finish", Map.of(
            "id", transferId, "ticket", uploadTicket
        ));
        assertThat(finished.isError()).isFalse();
        String uploadOpId = textJson(finished).path("id").asString();
        assertThat(textJson(finished).path("kind").asString()).isEqualTo("upload");
        String uploadDecisionTicket = sshApprovalMetaString(finished, "decisionTicket");
        assertThat(uploadDecisionTicket).isNotBlank();

        // Approve the upload operation via ui-decide-request, then verify invalid action / non-pending / invalid ticket
        CallToolResult approved = invokeRaw(f.uiSpecs, "ui-decide-request", Map.of(
            "id", uploadOpId, "action", "approve", "ticket", uploadDecisionTicket
        ));
        assertThat(approved.isError()).isFalse();
        // Calling again on non-pending operation refuses
        assertUiRefused(f.uiSpecs, "ui-decide-request", Map.of(
            "id", uploadOpId, "action", "approve", "ticket", uploadDecisionTicket
        ), "REQUEST_REFUSED");
        // Show approval for completed/queued upload (ticketScopeForApproval returns null)
        CallToolResult showQueuedUpload = invokeRaw(f.uiSpecs, "show-approval", Map.of("id", uploadOpId));
        assertThat(showQueuedUpload.isError()).isFalse();

        Operation pending2 = f.seedPendingCommand(UI_OWNER, "ui-decide-err-000001");
        String pending2Ticket = f.ticketSigner.signCardTicket(CardTicketScope.APPROVAL_DECIDE, pending2.id().value(), Duration.ofMinutes(5));
        assertUiRefused(f.uiSpecs, "ui-decide-request", Map.of(
            "id", pending2.id().value(), "action", "unknown", "ticket", pending2Ticket
        ), "INVALID_OPERATION_INPUT");
        assertUiRefused(f.uiSpecs, "ui-decide-request", Map.of(
            "id", pending2.id().value(), "action", "approve", "ticket", "invalid.ticket"
        ), "REQUEST_REFUSED");

        // Invalid transfer type, non-boolean/non-string transfer attributes, bad transfer ticket, negative BigInteger/Long, empty/non-string required arg
        assertUiRefused(f.uiSpecs, "show-file-transfer", Map.of(
            "direction", "upload", "remotePath", "/tmp/up.txt", "elevate", "true"
        ), "INVALID_OPERATION_INPUT");
        assertUiRefused(f.uiSpecs, "show-file-transfer", Map.of(
            "direction", "upload", "remotePath", "/tmp/up.txt", "overwrite", 1
        ), "INVALID_OPERATION_INPUT");
        assertUiRefused(f.uiSpecs, "show-file-transfer", Map.of(
            "direction", "upload", "remotePath", "/tmp/up.txt", "target", 123
        ), "INVALID_OPERATION_INPUT");
        assertUiRefused(f.uiSpecs, "ui-upload-begin", Map.of(
            "transfer", Map.of("direction", "upload", "remotePath", "/tmp/up.txt", "elevate", "true"),
            "ticket", noTargetTicket, "fileName", "x.bin", "size", 1, "sha256", sha
        ), "INVALID_OPERATION_INPUT");
        assertUiRefused(f.uiSpecs, "ui-upload-begin", Map.of(
            "transfer", Map.of("direction", "upload", "remotePath", "/tmp/up.txt", "overwrite", 1),
            "ticket", noTargetTicket, "fileName", "x.bin", "size", 1, "sha256", sha
        ), "INVALID_OPERATION_INPUT");
        assertUiRefused(f.uiSpecs, "ui-upload-begin", Map.of(
            "transfer", Map.of("direction", "upload", "remotePath", "/tmp/up.txt", "target", 123),
            "ticket", noTargetTicket, "fileName", "x.bin", "size", 1, "sha256", sha
        ), "INVALID_OPERATION_INPUT");
        assertUiRefused(f.uiSpecs, "ui-upload-begin", Map.of(
            "transfer", "not-a-map", "ticket", noTargetTicket
        ), "INVALID_OPERATION_INPUT");
        assertUiRefused(f.uiSpecs, "ui-upload-begin", Map.of(
            "transfer", transferNoTarget, "ticket", "wrong.ticket", "fileName", "x.bin", "size", 1, "sha256", sha
        ), "REQUEST_REFUSED");
        assertUiRefused(f.uiSpecs, "ui-upload-begin", Map.of(
            "transfer", transferNoTarget, "ticket", noTargetTicket, "fileName", "x.bin", "size", BigInteger.valueOf(-1), "sha256", sha
        ), "INVALID_OPERATION_INPUT");
        assertUiRefused(f.uiSpecs, "ui-upload-begin", Map.of(
            "transfer", transferNoTarget, "ticket", noTargetTicket, "fileName", "x.bin", "size", -5L, "sha256", sha
        ), "INVALID_OPERATION_INPUT");
        assertUiRefused(f.uiSpecs, "show-approval", Map.of("id", ""), "INVALID_OPERATION_INPUT");
        assertUiRefused(f.uiSpecs, "show-approval", Map.of("id", 12345), "INVALID_OPERATION_INPUT");

        // SourceInput presentation via show-approval
        Operation sourceOp = f.seedSourceCommand();
        CallToolResult showSource = invokeRaw(f.uiSpecs, "show-approval", Map.of("id", sourceOp.id().value()));
        assertThat(showSource.isError()).isFalse();
        assertThat(textJson(showSource).path("kind").asString()).isEqualTo("command");

        // ui-download-link with bad ticket & ui-read-command-output with bad ticket, json format, missing output, and Byte/Short optional ints
        Operation dl = f.seedCompletedDownload(UI_OWNER, "ui-dl-edge-000000001", "bytes".getBytes(StandardCharsets.UTF_8));
        assertUiRefused(f.uiSpecs, "ui-download-link", Map.of("id", dl.id().value(), "ticket", "bad.ticket"), "REQUEST_REFUSED");

        SeededOutput out = f.seedCompletedCommandWithOutput(UI_OWNER, "ui-out-edge-00000001", "hello-json-output");
        String outTicket = f.ticketSigner.signCardTicket(CardTicketScope.APPROVAL_OUTPUT, out.operation().id().value(), Duration.ofMinutes(5));
        assertUiRefused(f.uiSpecs, "ui-read-command-output", Map.of(
            "id", out.operation().id().value(), "outputId", out.outputId().value(), "ticket", "bad.ticket"
        ), "REQUEST_REFUSED");
        CallToolResult readJsonFmt = invokeRaw(f.uiSpecs, "ui-read-command-output", Map.of(
            "id", out.operation().id().value(), "outputId", out.outputId().value(), "ticket", outTicket,
            "offsetBytes", (byte) 0, "maxBytes", (short) 32, "format", "json"
        ));
        assertThat(readJsonFmt.isError()).isFalse();
        CallToolResult readTextFmt = invokeRaw(f.uiSpecs, "ui-read-command-output", Map.of(
            "id", out.operation().id().value(), "outputId", out.outputId().value(), "ticket", outTicket,
            "format", "text"
        ));
        assertThat(readTextFmt.isError()).isFalse();
        assertUiRefused(f.uiSpecs, "ui-read-command-output", Map.of(
            "id", out.operation().id().value(), "outputId", out.outputId().value(), "ticket", outTicket,
            "format", "xml"
        ), "INVALID_OPERATION_INPUT");
        assertUiRefused(f.uiSpecs, "ui-read-command-output", Map.of(
            "id", out.operation().id().value(), "outputId", out.outputId().value(), "ticket", outTicket,
            "format", ""
        ), "INVALID_OPERATION_INPUT");
        assertUiRefused(f.uiSpecs, "ui-read-command-output", Map.of(
            "id", out.operation().id().value(), "outputId", out.outputId().value(), "ticket", outTicket,
            "format", 123
        ), "INVALID_OPERATION_INPUT");
        // Omitted offsetBytes/maxBytes uses defaults
        CallToolResult readDefaults = invokeRaw(f.uiSpecs, "ui-read-command-output", Map.of(
            "id", out.operation().id().value(), "outputId", out.outputId().value(), "ticket", outTicket
        ));
        assertThat(readDefaults.isError()).isFalse();
        // Operation without output manifest -> presented.output() == null -> REQUEST_REFUSED
        String noOutTicket = f.ticketSigner.signCardTicket(CardTicketScope.APPROVAL_OUTPUT, sourceOp.id().value(), Duration.ofMinutes(5));
        assertUiRefused(f.uiSpecs, "ui-read-command-output", Map.of(
            "id", sourceOp.id().value(), "outputId", "a".repeat(48), "ticket", noOutTicket
        ), "REQUEST_REFUSED");

        // Unauthenticated Authentication object & non-AdminPrincipal owner fallback
        TestingAuthenticationToken unauth = new TestingAuthenticationToken("raw-user", null, BearerTokenAuthenticationProvider.ROLE_OWNER);
        unauth.setAuthenticated(false);
        SecurityContext unauthCtx = SecurityContextHolder.createEmptyContext();
        unauthCtx.setAuthentication(unauth);
        SecurityContextHolder.setContext(unauthCtx);
        assertUiRefused(f.uiSpecs, "ui-decide-request", Map.of(
            "id", pending2.id().value(), "action", "approve", "ticket", pending2Ticket
        ), "REQUEST_REFUSED");

        // Non-AdminPrincipal authenticated ROLE_OWNER fails closed without falling back to UI_OWNER
        setRole(BearerTokenAuthenticationProvider.ROLE_OWNER, "plain-principal");
        assertUiRefused(f.uiSpecs, "ui-decide-request", Map.of(
            "id", pending2.id().value(), "action", "deny", "ticket", pending2Ticket
        ), "REQUEST_REFUSED");
        setRole(BearerTokenAuthenticationProvider.ROLE_OWNER, new AdminPrincipal.OwnerToken());

        // Fixture with null securitySettings / occupied maintenance / blank adminOrigin / multiple non-default targets
        Fixture nullSecFixture = new Fixture(true, true, false, false, List.of());
        CallToolResult nullSecProbe = invokeRaw(nullSecFixture.uiSpecs, "show-ui-probe", Map.of());
        assertThat(nullSecProbe.isError()).isFalse();
        assertThat(textJson(nullSecProbe).path("uiEnabled").asBoolean()).isFalse();

        Fixture maintFixture = new Fixture(true, false, true, false, List.of());
        CallToolResult maintProbe = invokeRaw(maintFixture.uiSpecs, "show-ui-probe", Map.of());
        assertThat(textJson(maintProbe).path("uiEnabled").asBoolean()).isFalse();

        Fixture blankOriginMulti = new Fixture(true, false, false, true, List.of("node-a", "node-b"));
        Operation dlBlankOrigin = blankOriginMulti.seedCompletedDownload(UI_OWNER, "ui-dl-blank-origin-1", "dl".getBytes(StandardCharsets.UTF_8));
        String dlBlankTicket = blankOriginMulti.ticketSigner.signCardTicket(CardTicketScope.APPROVAL_DOWNLOAD, dlBlankOrigin.id().value(), Duration.ofMinutes(5));
        CallToolResult dlBlankRes = invokeRaw(blankOriginMulti.uiSpecs, "ui-download-link", Map.of(
            "id", dlBlankOrigin.id().value(), "ticket", dlBlankTicket
        ));
        assertThat(dlBlankRes.isError()).isFalse();
        String url1 = String.valueOf(sshApprovalMeta(dlBlankRes).get("downloadUrl"));
        assertThat(url1).contains("https://127.0.0.1:39125/downloads/");

        // Re-issuing download link generates a distinct random nonce so prior ticket consumption never collides
        CallToolResult dlReissuedRes = invokeRaw(blankOriginMulti.uiSpecs, "ui-download-link", Map.of(
            "id", dlBlankOrigin.id().value(), "ticket", dlBlankTicket
        ));
        assertThat(dlReissuedRes.isError()).isFalse();
        String url2 = String.valueOf(sshApprovalMeta(dlReissuedRes).get("downloadUrl"));
        assertThat(url2).isNotEqualTo(url1);

        // Multi-target without "default" rejects omitted target in ui-upload-begin with TARGET_UNAVAILABLE
        String multiNoTargetTicket = blankOriginMulti.ticketSigner.signCardTicket(CardTicketScope.TRANSFER, "upload::/tmp/x.bin:false:false", Duration.ofMinutes(5));
        assertUiRefused(blankOriginMulti.uiSpecs, "ui-upload-begin", Map.of(
            "transfer", Map.of("direction", "upload", "remotePath", "/tmp/x.bin"),
            "ticket", multiNoTargetTicket, "fileName", "x.bin", "size", 2, "sha256", sha
        ), "TARGET_UNAVAILABLE");

        // Multi-target WITH "default" resolves "default" when target is omitted
        Fixture multiWithDefault = new Fixture(true, false, false, false, List.of("node-a", "default"));
        String multiDefTicket = multiWithDefault.ticketSigner.signCardTicket(CardTicketScope.TRANSFER, "upload::/tmp/x.bin:false:false", Duration.ofMinutes(5));
        CallToolResult multiDefRes = invokeRaw(multiWithDefault.uiSpecs, "ui-upload-begin", Map.of(
            "transfer", Map.of("direction", "upload", "remotePath", "/tmp/x.bin"),
            "ticket", multiDefTicket, "fileName", "x.bin", "size", 2, "sha256", sha
        ));
        assertThat(multiDefRes.isError()).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0418")
    @Test
    @DisplayName("SubmitKind and TransferDirection round-trip wire values and reject null or unknown inputs")
    void submitKindAndTransferDirectionRoundTripWireValues() {
        for (SubmitKind kind : SubmitKind.values()) {
            assertThat(SubmitKind.fromWireValue(kind.wireValue())).contains(kind);
        }
        assertThat(SubmitKind.COMMAND.wireValue()).isEqualTo("command");
        assertThat(SubmitKind.SOURCE.wireValue()).isEqualTo("source");
        assertThat(SubmitKind.DOWNLOAD.wireValue()).isEqualTo("download");
        assertThat(SubmitKind.fromWireValue(null)).isEmpty();
        assertThat(SubmitKind.fromWireValue("")).isEmpty();
        assertThat(SubmitKind.fromWireValue("COMMAND")).isEmpty();
        assertThat(SubmitKind.fromWireValue("upload")).isEmpty();

        for (TransferDirection dir : TransferDirection.values()) {
            assertThat(TransferDirection.fromWireValue(dir.wireValue())).contains(dir);
        }
        assertThat(TransferDirection.UPLOAD.wireValue()).isEqualTo("upload");
        assertThat(TransferDirection.DOWNLOAD.wireValue()).isEqualTo("download");
        assertThat(TransferDirection.fromWireValue(null)).isEmpty();
        assertThat(TransferDirection.fromWireValue("")).isEmpty();
        assertThat(TransferDirection.fromWireValue("UPLOAD")).isEmpty();
        assertThat(TransferDirection.fromWireValue("copy")).isEmpty();
    }

    private static void setRole(String role, Object principal) {
        TestingAuthenticationToken auth = new TestingAuthenticationToken(principal, null, role);
        auth.setAuthenticated(true);
        SecurityContext ctx = SecurityContextHolder.createEmptyContext();
        ctx.setAuthentication(auth);
        SecurityContextHolder.setContext(ctx);
    }

    private static Map<?, ?> sshApprovalMeta(CallToolResult result) {
        Object sectionObj = result.meta() != null ? result.meta().get("sshApproval") : null;
        assertThat(sectionObj).isInstanceOf(Map.class);
        return (Map<?, ?>) sectionObj;
    }

    private static String sshApprovalMetaString(CallToolResult result, String key) {
        Object sectionObj = result.meta() != null ? result.meta().get("sshApproval") : null;
        if (sectionObj instanceof Map<?, ?> map && map.get(key) instanceof String s) {
            return s;
        }
        return null;
    }

    private static CallToolResult invokeRaw(Map<String, SyncToolSpecification> specs, String name, Map<String, Object> args) {
        return specs.get(name).callHandler().apply(null, CallToolRequest.builder(name).arguments(args).build());
    }

    private JsonNode textJson(CallToolResult result) {
        String text = ((TextContent) result.content().getFirst()).text();
        return json.readTree(text);
    }

    private void assertUiRefused(Map<String, SyncToolSpecification> specs, String name, Map<String, Object> args, String expectedCode) {
        CallToolResult res = invokeRaw(specs, name, args);
        assertThat(res.isError()).as("expected %s to fail", name).isTrue();
        JsonNode body = textJson(res);
        assertThat(body.path("ok").asBoolean()).as("expected %s ok=false", name).isFalse();
        assertThat(body.path("code").asString()).as("expected %s error code", name).isEqualTo(expectedCode);
    }

    private record SeededOutput(Operation operation, OutputId outputId) {
    }

    static List<McpTool> registeredUiTools() {
        UiToolDefinitionsTest holder = new UiToolDefinitionsTest();
        try {
            return holder.new Fixture(true).tools;
        } finally {
            holder.clearSecurityContext();
        }
    }

    private final class Fixture {
        final WebSecuritySettings settings;
        final UiTicketSigner ticketSigner;
        final InMemoryJournal journal = new InMemoryJournal();
        final InMemoryArtifactRegistry artifactRegistry = new InMemoryArtifactRegistry();
        final InMemoryArtifactPayloadStore artifactPayloads = new InMemoryArtifactPayloadStore();
        final InMemoryOutputManifestStore outputManifests = new InMemoryOutputManifestStore();
        final InMemoryOutputPayloadStore outputPayloads = new InMemoryOutputPayloadStore();
        final ResolvedTarget resolvedTarget;
        final List<McpTool> tools;
        final Map<String, SyncToolSpecification> uiSpecs;
        final AtomicInteger opSeq = new AtomicInteger(100);
        final AtomicInteger outSeq = new AtomicInteger(100);

        Fixture(boolean uiEnabled) {
            this(uiEnabled, false, false, false, List.of());
        }

        Fixture(boolean uiEnabled, boolean nullSettings, boolean maintenanceOccupied, boolean blankOrigin, List<String> extraTargets) {
            this.settings = new WebSecuritySettings(
                AdminAuthMode.TOKEN,
                SecretValue.of("mcp-test-token-123456"),
                SecretValue.of("admin-test-token-1234"),
                blankOrigin ? "" : "https://admin.opermand.test",
                "", "", null, "",
                SecretValue.of("ui-ticket-secret-key-1234"),
                "Bridge", "Alpha", false, uiEnabled, false
            );
            this.ticketSigner = new UiTicketSigner(settings, CLOCK);
            this.resolvedTarget = resolvedLinuxTarget();
            List<Target> targetList = extraTargets.isEmpty()
                ? List.of(resolvedTarget.target())
                : extraTargets.stream().map(UiToolDefinitionsTest::linuxTargetNamed).toList();
            ConfiguredTargets configuredTargets = () -> targetList;
            TargetSource targetSource = id -> id.equals(TARGET_ID) ? new TargetLookup.Found(resolvedTarget) : new TargetLookup.NotRegistered(id);
            CurrentTargets currentTargets = new CurrentTargets(targetSource);
            TargetPlatformRegistry platforms = new TargetPlatformRegistry(List.of(platform(TargetOs.LINUX), platform(TargetOs.WINDOWS)));
            MaintenanceStore maintenanceStore = new MaintenanceStore() {
                @Override
                public boolean occupied() {
                    return maintenanceOccupied;
                }

                @Override
                public Optional<Instant> reservedAt() {
                    return Optional.empty();
                }

                @Override
                public void reserve(Instant reservedAt) {
                }

                @Override
                public void release() {
                }
            };
            OperationQueueView queueView = new OperationQueueView() {
                @Override
                public StateCounts counts() {
                    return StateCounts.none();
                }

                @Override
                public SchedulingView schedulingView(ConcurrencyLimits limits, Instant now, int limit) {
                    return new SchedulingView(List.of(), 0, Map.of(), 0, Map.of(), Set.of(), limits, now);
                }

                @Override
                public List<Operation> inStates(Set<OperationState> states, TargetFilter filter, int limit) {
                    return List.of();
                }
            };
            CommandPolicyStore policyStore = new CommandPolicyStore() {
                @Override
                public PolicySnapshot current() {
                    return new PolicySnapshot(0L, CommandPolicyDocument.empty());
                }

                @Override
                public TargetPolicy targetPolicy(TargetId targetId) {
                    return TargetPolicy.none();
                }

                @Override
                public PolicySnapshot replace(CommandPolicyDocument next, long expectedRevision) {
                    return new PolicySnapshot(expectedRevision + 1, next);
                }
            };
            AuditGate auditGate = new AuditGate(_ -> { });
            OutcomeAudit outcomeAudit = new OutcomeAudit(auditGate, journal, CLOCK);
            SimpleAsyncTaskScheduler scheduler = trackedScheduler();
            OperationWrites writes = new OperationWrites(
                journal,
                new OperationEvents(_ -> { }),
                new TerminalNotifier(null) {
                    @Override
                    public void ended(Operation op) {
                    }
                },
                new ExpiryTimers(scheduler, null)
            );
            OperationIntake intake = new OperationIntake(
                journal,
                queueView,
                new MaintenanceView(maintenanceStore) {
                    @Override
                    public MaintenanceState state() {
                        return new MaintenanceState.Open();
                    }
                },
                currentTargets,
                new ApprovalPolicy(new Capacity(100)),
                new ApprovalJudge(policyStore, platforms, new RuleApprovalPolicy()),
                new OperationIdGenerator(new SecureRandom()),
                new OperationScheduler(),
                ConcurrencyLimits.defaults(),
                new AdmissionGate(),
                auditGate,
                outcomeAudit,
                writes,
                IntakeRateLimiter.unlimited(CLOCK),
                CLOCK
            );
            DirectTransferService directTransfers = new DirectTransferService(
                artifactRegistry,
                artifactPayloads,
                maintenanceStore,
                currentTargets,
                platforms,
                StagingTimes.defaults(),
                DIGESTER,
                new OperationIdGenerator(new SecureRandom()),
                CLOCK,
                (spec, id) -> intake.submit(spec, id).id(),
                journal
            );
            OperationViewPresenter presenter = new OperationViewPresenter(
                configuredTargets,
                targetSource,
                (_, _) -> new PathPolicyDecision.NotApplicable(),
                artifactRegistry,
                outputManifests,
                outputPayloads,
                journal,
                CLOCK,
                fixedProvider(settings),
                fixedProvider(DesktopLeaseBackend.XVNC)
            );
            UiToolDefinitions defs = new UiToolDefinitions(
                new McpToolCatalog(json, new CardResource(), SourceOffer.resolve("", "3.0.1")),
                new McpEnvelopeFormatter(json, new ResultPresenter(new HttpStatusTable())),
                presenter,
                new ArtifactChunkCodec(),
                intake,
                journal,
                configuredTargets,
                currentTargets,
                directTransfers,
                ticketSigner,
                fixedProvider(nullSettings ? null : settings),
                fixedProvider(maintenanceStore)
            );
            this.tools = defs.tools();
            Map<String, SyncToolSpecification> map = new LinkedHashMap<>();
            for (SyncToolSpecification spec : defs.specifications(mcpJson)) {
                map.put(spec.tool().name(), spec);
            }
            this.uiSpecs = map;
        }

        Operation seedPendingCommand(OwnerId owner, String key) {
            OperationId id = new OperationId(String.format("%048x", opSeq.incrementAndGet()));
            NewOperation spec = NewOperation.of(
                DIGESTER, new RequestKey(key), owner, TARGET_ID, resolvedTarget.revision(), resolvedTarget.target().writeProfile(),
                new CommandInput(new CommandText("sudo id"), new Utf8Text(""), new Utf8Text("")),
                new ConflictKey.None(), new Deadline.At(NOW.plusSeconds(600))
            );
            Operation created = Operation.admit(spec, id, NOW, Admission.of(DecisionReason.NO_MATCHING_RULE, OperationKind.COMMAND, 0L));
            journal.put(created);
            return created;
        }

        Operation seedSourceCommand() {
            OperationId id = new OperationId(String.format("%048x", opSeq.incrementAndGet()));
            Digest sha = DIGESTER.digestUtf8("print(1)");
            NewOperation spec = NewOperation.of(
                DIGESTER, new RequestKey("ui-source-op-0000001"), UI_OWNER, TARGET_ID, resolvedTarget.revision(), resolvedTarget.target().writeProfile(),
                new io.github.jaeseongs95.opermand.domain.operation.SourceInput(
                    new CommandText("python3 -"), sha, sha, 8, new Utf8Text("[]"), new Utf8Text("/tmp"),
                    Elevation.NONE, resolvedTarget.revision().value(), new Utf8Text(""), new Utf8Text("")
                ),
                new ConflictKey.None(), new Deadline.None()
            );
            Operation settled = Operation.admit(spec, id, NOW, Admission.of(DecisionReason.NO_MATCHING_RULE, OperationKind.SOURCE, 0L))
                .enqueue(new io.github.jaeseongs95.opermand.domain.operation.StartAuthority.Owner(), NOW)
                .claim(NOW)
                .markRunning(NOW)
                .settle(ExecutionOutcome.exited(0, List.of()), NOW);
            journal.put(settled);
            return settled;
        }

        SeededOutput seedCompletedCommandWithOutput(OwnerId owner, String key, String text) {
            OperationId id = new OperationId(String.format("%048x", opSeq.incrementAndGet()));
            NewOperation spec = NewOperation.of(
                DIGESTER, new RequestKey(key), owner, TARGET_ID, resolvedTarget.revision(), resolvedTarget.target().writeProfile(),
                new CommandInput(new CommandText("echo out"), new Utf8Text(""), new Utf8Text("")),
                new ConflictKey.None(), new Deadline.None()
            );
            Operation settled = Operation.admit(spec, id, NOW, Admission.of(DecisionReason.NO_MATCHING_RULE, OperationKind.COMMAND, 0L))
                .enqueue(new io.github.jaeseongs95.opermand.domain.operation.StartAuthority.Owner(), NOW)
                .claim(NOW)
                .markRunning(NOW)
                .settle(ExecutionOutcome.exited(0, List.of()), NOW);
            journal.put(settled);

            OutputId outputId = new OutputId(String.format("%048x", outSeq.incrementAndGet()));
            byte[] textBytes = text.getBytes(StandardCharsets.UTF_8);
            Digest textSha = DIGESTER.digest(textBytes);
            OutputFormats formats = new OutputFormats(Map.of(OutputFormat.TEXT, new FormatSpan(0L, textBytes.length, textSha, List.of(textSha))));
            OutputManifest manifest = new OutputManifest(
                outputId,
                new OutputBinding(id, new OutputTarget.Bound(TARGET_ID, resolvedTarget.revision())),
                OutputState.READY,
                NOW.plusSeconds(600),
                textBytes.length,
                textBytes.length,
                formats,
                new StreamInfo.CompleteStream(textBytes.length, textBytes.length, textSha, textBytes.length, 0L, StreamInfo.Truncation.COMPLETE),
                1L
            );
            outputManifests.byOperation.put(id, manifest);
            outputPayloads.byOutput.put(outputId, textBytes);
            return new SeededOutput(settled, outputId);
        }

        Operation seedCompletedDownload(OwnerId owner, String key, byte[] bytes) {
            OperationId opId = new OperationId(String.format("%048x", opSeq.incrementAndGet()));
            RemotePath remotePath = PathSyntax.POSIX.path("/tmp/dl-test.bin");
            NewOperation spec = NewOperation.of(
                DIGESTER, new RequestKey(key), owner, TARGET_ID, resolvedTarget.revision(), resolvedTarget.target().writeProfile(),
                new DownloadInput(
                    remotePath, Elevation.NONE,
                    new FileBinding.Bound(new FileTargetBinding(TARGET_ID, resolvedTarget.revision())),
                    new Utf8Text(""), new Utf8Text("")
                ),
                new ConflictKey.None(), new Deadline.None()
            );
            Operation settled = Operation.admit(spec, opId, NOW, Admission.of(DecisionReason.NO_MATCHING_RULE, OperationKind.DOWNLOAD, 0L))
                .enqueue(new io.github.jaeseongs95.opermand.domain.operation.StartAuthority.Owner(), NOW)
                .claim(NOW)
                .markRunning(NOW)
                .settle(ExecutionOutcome.exited(0, List.of()), NOW);
            journal.put(settled);

            Digest sha = DIGESTER.digest(bytes);
            ArtifactSpec artSpec = new ArtifactSpec(
                ArtifactDirection.DOWNLOAD, new FileName("dl-test.bin"), bytes.length,
                new ArtifactOrigin.Transfer(owner),
                new ArtifactDestination.Assigned(remotePath, TARGET_ID, resolvedTarget.revision(), BindingKind.BOUND),
                OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.UNSPECIFIED,
                ArtifactRetention.RELEASABLE, StagingTimes.defaults().download()
            );
            ArtifactReservation.Reserved res = (ArtifactReservation.Reserved) artifactRegistry.reserve(
                artSpec, NOW, DiskCheck.measure(() -> new DiskSpace(10_000_000L))
            );
            artifactPayloads.append(res.id(), 0L, bytes);
            artifactRegistry.append(res.id(), 0, new ChunkDigest(bytes.length, sha));
            artifactRegistry.completeDownload(res.id(), sha);
            artifactRegistry.attachDownload(res.id(), opId);
            return settled;
        }

        void copyOperationAndOutputFrom(Fixture src, Operation pending, SeededOutput out, Operation dl) {
            journal.put(pending);
            journal.put(out.operation());
            outputManifests.byOperation.put(out.operation().id(), src.outputManifests.byOperation.get(out.operation().id()));
            outputPayloads.byOutput.put(out.outputId(), src.outputPayloads.byOutput.get(out.outputId()));
            journal.put(dl);
        }
    }

    private static ResolvedTarget resolvedLinuxTarget() {
        ConnectionProfile ro = new ConnectionProfile("127.0.0.1", 22, "ops", Setting.given("SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"),
            Setting.unset(), AuthMethod.KEY, Setting.given("key-ref"), Setting.given("/home/ops"), AccessMode.READ_ONLY, TtyMode.NO_TTY);
        ConnectionProfile rw = new ConnectionProfile("127.0.0.1", 22, "ops", Setting.given("SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"),
            Setting.unset(), AuthMethod.KEY, Setting.given("key-ref"), Setting.given("/home/ops"), AccessMode.READ_WRITE, TtyMode.NO_TTY);
        Target target = linuxTargetNamed(TARGET_ID.value());
        return ResolvedTarget.of(target, ro, rw, DIGESTER);
    }

    private static Target linuxTargetNamed(String name) {
        return new Target(
            new TargetId(name), new TargetDisplayName(name), new ProfileAlias("ro"), new ProfileAlias("rw"), new ProfileAlias("rev1"),
            Toggle.ON, TargetOs.LINUX, WindowsRuntime.none(),
            new CapacityOverride.Inherited(), new CapacityOverride.Inherited(), new DesktopSettings.NoDesktop()
        );
    }

    private static TargetPlatform platform(TargetOs os) {
        VendorCommandClassifier classifier = new VendorCommandClassifier();
        return new TargetPlatform() {
            @Override
            public TargetOs os() {
                return os;
            }

            @Override
            public PathSyntax pathSyntax() {
                return os == TargetOs.WINDOWS ? PathSyntax.WINDOWS : PathSyntax.POSIX;
            }

            @Override
            public TargetCapabilities capabilities(Target target) {
                return target.capabilities();
            }

            @Override
            public CommandClassification classify(CommandText command) {
                return classifier.classify(command);
            }

            @Override
            public CommandLineGrammar commandLineGrammar() {
                return new CommandLineGrammar() {
                    @Override
                    public CommandLineAnalysis analyze(CommandText command) {
                        return new CommandLineAnalysis(List.of(), Completeness.INCOMPLETE, SudoUse.NO_SUDO);
                    }

                    @Override
                    public NormalizedName normalize(String proposedName) {
                        return new NormalizedName.Accepted(new LinuxPolicyName(proposedName));
                    }

                    @Override
                    public TargetOs platform() {
                        return os;
                    }
                };
            }

            @Override
            public boolean deniesName(TargetRule rule, CommandText command) {
                return false;
            }

            @Override
            public PreparedCommand prepareCommand(CommandText command, WorkingDirectory workdir) {
                throw new IllegalStateException("unused");
            }

            @Override
            public PreparedCommand prepareSource(SourceText source, SourceArguments args, WorkingDirectory workdir, SourceRuntime runtime, Elevation elevation) {
                throw new IllegalStateException("unused");
            }

            @Override
            public PathPolicyBinding pathPolicy(Target target) {
                throw new IllegalStateException("unused");
            }

            @Override
            public PermissionSupport permissionSupport() {
                throw new IllegalStateException("unused");
            }

            @Override
            public ElevationPlan elevationPlan() {
                throw new IllegalStateException("unused");
            }

            @Override
            public ExecReply execReply() {
                return ExecReply.AWAITED;
            }
        };
    }

    private static <T> ObjectProvider<T> fixedProvider(T value) {
        return new ObjectProvider<>() {
            @Override
            public @NonNull T getObject() {
                return value;
            }

            @Override
            public @NonNull T getObject(Object @NonNull ... args) {
                return value;
            }

            @Override
            public T getIfAvailable() {
                return value;
            }

            @Override
            public T getIfUnique() {
                return value;
            }
        };
    }

    private static final class InMemoryJournal implements OperationJournal {
        private final Map<OperationId, Operation> byId = new ConcurrentHashMap<>();
        private final Map<RequestKey, OperationId> byKey = new ConcurrentHashMap<>();
        private final AtomicInteger seq = new AtomicInteger();

        void put(Operation op) {
            byId.put(op.id(), op);
            byKey.put(op.requestKey(), op.id());
        }

        @Override
        public JournalInsert accept(NewOperation spec, Admission admission) {
            return accept(spec, admission, new OperationId(String.format("%048x", seq.incrementAndGet())), NOW, () -> { });
        }

        @Override
        public JournalInsert accept(NewOperation spec, Admission admission, OperationId id, Instant at, Runnable beforeInsert) {
            OperationId existing = byKey.get(spec.requestKey());
            if (existing != null) {
                return new JournalInsert.Existing(byId.get(existing));
            }
            beforeInsert.run();
            Operation created = Operation.admit(spec, id, at, admission);
            put(created);
            return new JournalInsert.Inserted(created);
        }

        @Override
        public Optional<Operation> find(OperationId id) {
            return Optional.ofNullable(byId.get(id));
        }

        @Override
        public Optional<Operation> findByRequestKey(RequestKey key) {
            OperationId id = byKey.get(key);
            return id == null ? Optional.empty() : Optional.ofNullable(byId.get(id));
        }

        @Override
        public Operation save(Operation next, long expectedVersion) {
            return save(next, expectedVersion, () -> { });
        }

        @Override
        public Operation save(Operation next, long expectedVersion, Runnable beforeWrite) {
            beforeWrite.run();
            put(next);
            return next;
        }

        @Override
        public List<OperationEvent> events(OperationId id) {
            return List.of();
        }
    }

    private static final class InMemoryArtifactRegistry implements ArtifactRegistry {
        private final AtomicInteger seq = new AtomicInteger(1);
        private final Map<ArtifactId, ArtifactRecord> records = new ConcurrentHashMap<>();
        private final Map<ArtifactId, List<ChunkDigest>> chunkLists = new ConcurrentHashMap<>();
        private final Map<OperationId, ArtifactId> byOp = new ConcurrentHashMap<>();

        @Override
        public ArtifactReservation reserve(ArtifactSpec spec, Instant at, DiskCheck disk) {
            ArtifactId id = new ArtifactId(String.format("%048x", seq.getAndIncrement()));
            ArtifactRecord rec = new ArtifactRecord(
                id, spec, ArtifactState.STAGING, 0L, 0, new ContentDigest.Pending(),
                new ArtifactSubmission.NotSubmitted(), new ArtifactProvenance.NoProvenance(),
                new ConsumeState.NotConsumed(), 1L, at, at.plus(spec.timeToLive())
            );
            records.put(id, rec);
            chunkLists.put(id, new ArrayList<>());
            return new ArtifactReservation.Reserved(id);
        }

        @Override
        public ArtifactRecord append(ArtifactId id, int chunkNo, ChunkDigest chunk) {
            ArtifactRecord current = records.get(id);
            List<ChunkDigest> list = chunkLists.get(id);
            if (chunkNo < list.size()) {
                return current;
            }
            list.add(chunk);
            ArtifactRecord next = new ArtifactRecord(
                current.id(), current.spec(), current.state(), current.receivedBytes() + chunk.sizeBytes(),
                current.chunkCount() + 1, current.content(), current.submission(), current.provenance(),
                current.consumption(), current.version() + 1L, current.createdAt(), current.expiresAt()
            );
            records.put(id, next);
            return next;
        }

        @Override
        public ArtifactRecord markReady(ArtifactId id, Digest sha256) {
            ArtifactRecord current = records.get(id);
            ArtifactRecord next = new ArtifactRecord(
                current.id(), current.spec(), ArtifactState.READY, current.receivedBytes(), current.chunkCount(),
                new ContentDigest.Sealed(sha256), current.submission(), current.provenance(),
                current.consumption(), current.version() + 1L, current.createdAt(), current.expiresAt()
            );
            records.put(id, next);
            return next;
        }

        @Override
        public ArtifactRecord completeDownload(ArtifactId id, Digest sha256) {
            return markReady(id, sha256);
        }

        @Override
        public ArtifactReservation sizeDownload(ArtifactId id, long sizeBytes, DiskCheck disk) {
            return new ArtifactReservation.Reserved(id);
        }

        @Override
        public Optional<ArtifactRecord> find(ArtifactId id) {
            return Optional.ofNullable(records.get(id));
        }

        @Override
        public Optional<ArtifactRecord> findStaged(ArtifactUuid publicUuid) {
            return Optional.empty();
        }

        @Override
        public Optional<ArtifactRecord> findStagedByKey(OwnerId owner, String operationKey) {
            return Optional.empty();
        }

        @Override
        public Optional<ArtifactRecord> findByOperation(OperationId operationId) {
            ArtifactId id = byOp.get(operationId);
            return id == null ? Optional.empty() : Optional.ofNullable(records.get(id));
        }

        @Override
        public List<ArtifactRecord> holding() {
            return List.copyOf(records.values());
        }

        @Override
        public List<ChunkDigest> chunks(ArtifactId id) {
            return chunkLists.getOrDefault(id, List.of());
        }

        @Override
        public ArtifactBudget budget() {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<ArtifactRecord> expired(Instant now) {
            return List.of();
        }

        @Override
        public List<ArtifactRecord> deleting() {
            return List.of();
        }

        @Override
        public ArtifactRecord submit(ArtifactId id, OperationId operationId) {
            ArtifactRecord current = records.get(id);
            ArtifactRecord next = new ArtifactRecord(
                current.id(), current.spec(), current.state(), current.receivedBytes(), current.chunkCount(),
                current.content(), new ArtifactSubmission.SubmittedAs(operationId), current.provenance(),
                current.consumption(), current.version() + 1L, current.createdAt(), current.expiresAt()
            );
            records.put(id, next);
            byOp.put(operationId, id);
            return next;
        }

        @Override
        public ArtifactRecord attachDownload(ArtifactId id, OperationId operationId) {
            byOp.put(operationId, id);
            return records.get(id);
        }

        @Override
        public ArtifactRecord unpin(ArtifactId id, UnpinReason reason) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ArtifactRecord beginConsume(ArtifactId id, ConsumeReason reason) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ArtifactRecord completeConsume(ArtifactId id, ConsumeReason reason) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<ArtifactRecord> consuming() {
            return List.of();
        }

        @Override
        public ArtifactRecord beginDelete(ArtifactId id) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean beginDeleteIfPresent(ArtifactId id) {
            return false;
        }

        @Override
        public void release(ArtifactId id, ReleaseReason reason) {
        }

        @Override
        public void addAction(StagedAction action) {
        }

        @Override
        public List<StagedAction> actions(ArtifactId id) {
            return List.of();
        }

        @Override
        public Optional<StagedAction> actionOf(OperationId operation) {
            return Optional.empty();
        }

        @Override
        public void updateAction(ArtifactId id, String operationKey, StagedActionState state) {
        }
    }

    private static final class InMemoryArtifactPayloadStore implements ArtifactPayloadStore {
        private final Map<ArtifactId, byte[]> payloads = new ConcurrentHashMap<>();

        @Override
        public PayloadWrite append(ArtifactId id, long offset, byte[] data) {
            byte[] existing = payloads.getOrDefault(id, new byte[0]);
            byte[] next = new byte[existing.length + data.length];
            System.arraycopy(existing, 0, next, 0, existing.length);
            System.arraycopy(data, 0, next, existing.length, data.length);
            payloads.put(id, next);
            return new PayloadWrite(next.length);
        }

        @Override
        public void truncate(ArtifactId id, long length) {
        }

        @Override
        public long length(ArtifactId id) {
            return payloads.getOrDefault(id, new byte[0]).length;
        }

        @Override
        public PayloadRead open(ArtifactId id) {
            byte[] data = payloads.getOrDefault(id, new byte[0]);
            return new PayloadRead(Channels.newChannel(new ByteArrayInputStream(data)), data.length);
        }

        @Override
        public void delete(ArtifactId id) {
            payloads.remove(id);
        }

        @Override
        public void quarantine(ArtifactId id) {
        }

        @Override
        public Set<ArtifactId> stored() {
            return payloads.keySet();
        }

        @Override
        public DiskSpace usable() {
            return new DiskSpace(10_000_000L);
        }
    }

    private static final class InMemoryOutputManifestStore implements OutputManifestStore {
        final Map<OperationId, OutputManifest> byOperation = new ConcurrentHashMap<>();

        @Override
        public OutputLookup find(OutputId id, Instant now) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<OutputManifest> findByOperation(OperationId operationId) {
            return Optional.ofNullable(byOperation.get(operationId));
        }

        @Override
        public OutputReservation reserve(OutputBinding binding, long expectedBytes, Instant at, DiskSpace disk) {
            throw new UnsupportedOperationException();
        }

        @Override
        public OutputManifest recordStream(OutputId id, StreamInfo stream) {
            throw new UnsupportedOperationException();
        }

        @Override
        public OutputManifest markReady(OutputId id, OutputFormats formats, long sizeBytes) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void markUnavailable(OutputId id, Instant expiresAt, RetainedBytes retained) {
        }

        @Override
        public OutputBudget budget() {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<OutputManifest> expired(Instant now) {
            return List.of();
        }

        @Override
        public List<OutputManifest> inState(OutputState state) {
            return List.of();
        }

        @Override
        public void delete(OutputId id) {
        }
    }

    private static final class InMemoryOutputPayloadStore implements OutputPayloadStore {
        final Map<OutputId, byte[]> byOutput = new ConcurrentHashMap<>();

        @Override
        public long append(OutputId id, StreamFrame frame) {
            throw new UnsupportedOperationException();
        }

        @Override
        public OutputFormats finish(OutputId id, byte[] json, byte[] text) {
            throw new UnsupportedOperationException();
        }

        @Override
        public PayloadRead openFormat(OutputId id, OutputFormat format, FormatSpan span) {
            byte[] data = byOutput.getOrDefault(id, new byte[0]);
            return new PayloadRead(Channels.newChannel(new ByteArrayInputStream(data)), data.length);
        }

        @Override
        public PayloadRead openStream(OutputId id) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Digest streamDigest(OutputId id) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void delete(OutputId id) {
        }

        @Override
        public long retainedBytes(OutputId id) {
            return 0L;
        }

        @Override
        public void quarantine(OutputId id) {
        }

        @Override
        public Set<OutputId> stored() {
            return byOutput.keySet();
        }

        @Override
        public DiskSpace usable() {
            return new DiskSpace(10_000_000L);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1184")
    @Test
    @DisplayName("ShowFileTransferMcpTool rejects unauthenticated callers and validates remotePath when target is omitted")
    void showFileTransferRequiresAuthAndValidatesRemotePathWithoutTarget() {
        Fixture f = new Fixture(true);
        // 1. Unauthenticated call is refused fail-closed
        SecurityContextHolder.clearContext();
        assertUiRefused(f.uiSpecs, "show-file-transfer", Map.of(
            "direction", "upload", "remotePath", "/tmp/file.txt"
        ), "REQUEST_REFUSED");

        // 2. Authenticated call without target accepts valid POSIX and Windows paths, rejects invalid paths
        setRole(io.github.jaeseongs95.opermand.web.security.BearerTokenAuthenticationProvider.ROLE_OWNER, UI_OWNER);
        CallToolResult posixOk = invokeRaw(f.uiSpecs, "show-file-transfer", Map.of(
            "direction", "upload", "remotePath", "/tmp/file.txt"
        ));
        assertThat(posixOk.isError()).isFalse();
        CallToolResult winOk = invokeRaw(f.uiSpecs, "show-file-transfer", Map.of(
            "direction", "upload", "remotePath", "C:\\temp\\file.txt"
        ));
        assertThat(winOk.isError()).isFalse();
        for (String badPath : List.of("relative/path.txt", "/tmp/../escape.txt", "/tmp/bad\u0000name", "  ")) {
            assertUiRefused(f.uiSpecs, "show-file-transfer", Map.of(
                "direction", "upload", "remotePath", badPath
            ), "INVALID_REMOTE_PATH");
        }
    }
}
