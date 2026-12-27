package io.github.jaeseongs95.opermand.web.mcp;

import io.github.jaeseongs95.opermand.web.codec.ArtifactChunkCodec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.ImageContent;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.concurrent.SimpleAsyncTaskScheduler;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.admission.AdmissionGate;
import io.github.jaeseongs95.opermand.app.admission.IntakeRateLimiter;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactBudget;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactOrigin;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactPayloadStore;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRecord;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRefusal;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRegistry;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactReservation;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactSpec;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactState;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactSubmission;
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
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseRecord;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseService;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseState;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseStore;
import io.github.jaeseongs95.opermand.app.event.ChangeWaiters;
import io.github.jaeseongs95.opermand.app.event.OperationEvents;
import io.github.jaeseongs95.opermand.app.execution.SourcePlanRegistry;
import io.github.jaeseongs95.opermand.app.file.DirectTransferService;
import io.github.jaeseongs95.opermand.app.file.StagedFileService;
import io.github.jaeseongs95.opermand.app.file.StagedPlacement;
import io.github.jaeseongs95.opermand.app.file.StagedPlacementRequest;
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
import io.github.jaeseongs95.opermand.app.operation.Observation;
import io.github.jaeseongs95.opermand.app.operation.OperationIntake;
import io.github.jaeseongs95.opermand.app.operation.OperationWrites;
import io.github.jaeseongs95.opermand.app.operation.OperationsService;
import io.github.jaeseongs95.opermand.app.operation.OutcomeAudit;
import io.github.jaeseongs95.opermand.app.operation.OwnerReconciliation;
import io.github.jaeseongs95.opermand.app.operation.ReconcileOutcome;
import io.github.jaeseongs95.opermand.app.operation.ReconciliationBacklog;
import io.github.jaeseongs95.opermand.app.operation.RunningExecutions;
import io.github.jaeseongs95.opermand.app.operation.TerminalNotifier;
import io.github.jaeseongs95.opermand.app.output.FormatSpan;
import io.github.jaeseongs95.opermand.app.output.OutputBinding;
import io.github.jaeseongs95.opermand.app.output.OutputBudget;
import io.github.jaeseongs95.opermand.app.output.OutputFormat;
import io.github.jaeseongs95.opermand.app.output.OutputLookup;
import io.github.jaeseongs95.opermand.app.output.OutputManifest;
import io.github.jaeseongs95.opermand.app.output.OutputManifestStore;
import io.github.jaeseongs95.opermand.app.output.OutputPayloadStore;
import io.github.jaeseongs95.opermand.app.output.OutputReservation;
import io.github.jaeseongs95.opermand.app.output.OutputState;
import io.github.jaeseongs95.opermand.app.output.RetainedBytes;
import io.github.jaeseongs95.opermand.app.output.StreamFrame;
import io.github.jaeseongs95.opermand.app.policy.CommandPolicyStore;
import io.github.jaeseongs95.opermand.app.remote.CancelToken;
import io.github.jaeseongs95.opermand.app.remote.ElevationPlan;
import io.github.jaeseongs95.opermand.app.remote.ExecReply;
import io.github.jaeseongs95.opermand.app.remote.PathPolicyBinding;
import io.github.jaeseongs95.opermand.app.remote.PathPolicyDecision;
import io.github.jaeseongs95.opermand.app.remote.PermissionSupport;
import io.github.jaeseongs95.opermand.app.remote.PreparedCommand;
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
import io.github.jaeseongs95.opermand.domain.contract.CloseData;
import io.github.jaeseongs95.opermand.domain.contract.DesktopCapabilitiesData;
import io.github.jaeseongs95.opermand.domain.contract.DesktopSessionStateWire;
import io.github.jaeseongs95.opermand.domain.contract.FrameData;
import io.github.jaeseongs95.opermand.domain.contract.GuiLifecycleWire;
import io.github.jaeseongs95.opermand.domain.contract.InputReceipt;
import io.github.jaeseongs95.opermand.domain.contract.SessionData;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopAction;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopActions;
import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.file.FileName;
import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
import io.github.jaeseongs95.opermand.domain.id.ArtifactUuid;
import io.github.jaeseongs95.opermand.domain.id.ArtifactUuidGenerator;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.OperationIdGenerator;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.Admission;
import io.github.jaeseongs95.opermand.domain.operation.Elevation;
import io.github.jaeseongs95.opermand.domain.operation.NewOperation;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OperationEvent;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.operation.OverwriteMode;
import io.github.jaeseongs95.opermand.domain.operation.ReconciliationEvidence;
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
import io.github.jaeseongs95.opermand.domain.target.DesktopGeometry;
import io.github.jaeseongs95.opermand.domain.target.DesktopSettings;
import io.github.jaeseongs95.opermand.domain.target.PosixPythonExecutable;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.target.SecretReference;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.domain.target.SourceRuntime;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.domain.target.TargetCapabilities;
import io.github.jaeseongs95.opermand.domain.target.TargetDisplayName;
import io.github.jaeseongs95.opermand.domain.target.TargetLookup;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.domain.target.Toggle;
import io.github.jaeseongs95.opermand.domain.target.TtyMode;
import io.github.jaeseongs95.opermand.domain.target.WindowsDirectory;
import io.github.jaeseongs95.opermand.domain.target.WindowsPythonExecutable;
import io.github.jaeseongs95.opermand.domain.target.WindowsRuntime;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.domain.text.SourceText;
import io.github.jaeseongs95.opermand.web.desktop.DesktopMcpPort;
import io.github.jaeseongs95.opermand.web.presentation.HttpStatusTable;
import io.github.jaeseongs95.opermand.web.presentation.OperationViewPresenter;
import io.github.jaeseongs95.opermand.web.presentation.ResultPresenter;
import io.github.jaeseongs95.opermand.web.presentation.SourceOffer;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/** Direct unit tests for all 15 public MCP tools and edge/error branches in {@link PublicToolDefinitions}. */
@VeridgerKind("INT")
class PublicToolDefinitionsTest {

    private static final Instant NOW = Instant.parse("2026-12-01T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Digester DIGESTER = new Sha256Digester();

    private final JsonMapper json = JsonMapper.builder().build();
    private final McpJsonMapper mcpJson = new JacksonMcpJsonMapper(json);

    @org.junit.jupiter.api.BeforeEach
    void authenticateOwner() {
        var ctx = org.springframework.security.core.context.SecurityContextHolder.createEmptyContext();
        ctx.setAuthentication(org.springframework.security.authentication.UsernamePasswordAuthenticationToken.authenticated(
            new OwnerId("owner"),
            null,
            List.of()
        ));
        org.springframework.security.core.context.SecurityContextHolder.setContext(ctx);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1173")
    @Test
    @DisplayName("McpToolSupport.resolveCallerOwner fails closed when unauthenticated or holding an unrecognized principal")
    void resolveCallerOwnerFailsClosedWithoutAuthenticatedOwner() {
        io.github.jaeseongs95.opermand.web.mcp.tool.McpToolSupport support = new io.github.jaeseongs95.opermand.web.mcp.tool.McpToolSupport();
        org.springframework.security.core.context.SecurityContextHolder.clearContext();
        assertThatThrownBy(support::resolveCallerOwner)
            .isInstanceOf(io.github.jaeseongs95.opermand.domain.error.RequestRefusedException.class)
            .extracting(ex -> ((io.github.jaeseongs95.opermand.domain.error.RequestRefusedException) ex).code())
            .isEqualTo(RequestErrorCode.REQUEST_REFUSED);

        var unknownCtx = org.springframework.security.core.context.SecurityContextHolder.createEmptyContext();
        unknownCtx.setAuthentication(org.springframework.security.authentication.UsernamePasswordAuthenticationToken.authenticated(
            "unexpected-string-principal", null, List.of()
        ));
        org.springframework.security.core.context.SecurityContextHolder.setContext(unknownCtx);
        assertThatThrownBy(support::resolveCallerOwner)
            .isInstanceOf(io.github.jaeseongs95.opermand.domain.error.RequestRefusedException.class)
            .extracting(ex -> ((io.github.jaeseongs95.opermand.domain.error.RequestRefusedException) ex).code())
            .isEqualTo(RequestErrorCode.REQUEST_REFUSED);

        var unauthCtx = org.springframework.security.core.context.SecurityContextHolder.createEmptyContext();
        unauthCtx.setAuthentication(org.springframework.security.authentication.UsernamePasswordAuthenticationToken.unauthenticated(
            new OwnerId("owner"), null
        ));
        org.springframework.security.core.context.SecurityContextHolder.setContext(unauthCtx);
        assertThatThrownBy(support::resolveCallerOwner)
            .isInstanceOf(io.github.jaeseongs95.opermand.domain.error.RequestRefusedException.class)
            .extracting(ex -> ((io.github.jaeseongs95.opermand.domain.error.RequestRefusedException) ex).code())
            .isEqualTo(RequestErrorCode.REQUEST_REFUSED);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0411")
    @Test
    @DisplayName("Covers submit command/source/download validation, Windows drive roots, target resolution, and source plan cleanup")
    void coversSubmitKindsValidationAndSourceCleanup() {
        ResolvedTarget linuxDefault = resolvedTarget("default", TargetOs.LINUX, true, new DesktopSettings.AttachedRfb(Toggle.ON, 5901, DesktopGeometry.standard()));
        ResolvedTarget winNoSrc = resolvedTarget("no-src", TargetOs.WINDOWS, false, new DesktopSettings.NoDesktop());
        ResolvedTarget windowsSrc = resolvedTarget("win-src", TargetOs.WINDOWS, true, new DesktopSettings.Rdp(Toggle.ON, SecretReference.parse("secret://local-file/rdp"), DesktopGeometry.standard()));
        ResolvedTarget linuxXvnc = resolvedTarget("xvnc", TargetOs.LINUX, true, new DesktopSettings.ManagedXvnc(Toggle.ON, DesktopGeometry.standard()));

        Fixture f = new Fixture(List.of(linuxDefault, winNoSrc, windowsSrc, linuxXvnc));

        // 1. targets tool
        CallToolResult targetsRes = invoke(f.specs, "targets", Map.of());
        assertThat(targetsRes.isError()).isFalse();

        // 2. submit with null request / missing required / unknown kind / conflicting fields / missing kind-specific fields
        assertError(invokeSubmitNull(f.specs), "OPERATION_INPUT_REQUIRED");
        assertError(invoke(f.specs, "submit", Map.of("kind", "bogus", "operationKey", "op_key_1234567890_01")), "INVALID_OPERATION_INPUT");
        assertError(invoke(f.specs, "submit", Map.of("kind", "command", "operationKey", "op_key_1234567890_01", "remotePath", "/tmp/x")), "OPERATION_INPUT_CONFLICT");
        assertError(invoke(f.specs, "submit", Map.of("kind", "command", "operationKey", "op_key_1234567890_01")), "OPERATION_INPUT_REQUIRED");
        assertError(invoke(f.specs, "submit", Map.of("kind", "source", "operationKey", "op_key_1234567890_01", "source", "print(1)")), "OPERATION_INPUT_REQUIRED");
        assertError(invoke(f.specs, "submit", Map.of("kind", "source", "operationKey", "op_key_1234567890_01", "cwd", "/tmp")), "OPERATION_INPUT_REQUIRED");
        assertError(invoke(f.specs, "submit", Map.of("kind", "download", "operationKey", "op_key_1234567890_01")), "OPERATION_INPUT_REQUIRED");

        // 3. submit command with omitted target resolves "default" among multiple targets; invalid CommandText & Utf8Text refused
        CallToolResult cmdOk = invoke(f.specs, "submit", Map.of(
            "kind", "command",
            "operationKey", "op_cmd_default_00001",
            "expectedTargetRevision", linuxDefault.revision().hex(),
            "command", "echo hi"
        ));
        assertThat(cmdOk.isError()).isFalse();

        // Duplicate key with same contract returns existing; with different command returns OPERATION_KEY_CONFLICT
        CallToolResult cmdDup = invoke(f.specs, "submit", Map.of(
            "kind", "command",
            "operationKey", "op_cmd_default_00001",
            "expectedTargetRevision", linuxDefault.revision().hex(),
            "command", "echo hi"
        ));
        assertThat(cmdDup.isError()).isFalse();
        assertError(invoke(f.specs, "submit", Map.of(
            "kind", "command",
            "operationKey", "op_cmd_default_00001",
            "expectedTargetRevision", linuxDefault.revision().hex(),
            "command", "echo different"
        )), "OPERATION_KEY_CONFLICT");

        // Invalid CommandText (NUL), SourceText (NUL), Utf8Text (lone surrogate), RemotePath, WorkingDirectory
        assertError(invoke(f.specs, "submit", Map.of(
            "kind", "command", "operationKey", "op_bad_cmd_000000001",
            "target", "default", "expectedTargetRevision", linuxDefault.revision().hex(), "command", "bad\u0000cmd"
        )), "INVALID_OPERATION_INPUT");
        assertError(invoke(f.specs, "submit", Map.of(
            "kind", "command", "operationKey", "op_bad_utf8_00000001",
            "target", "default", "expectedTargetRevision", linuxDefault.revision().hex(), "command", "echo ok", "context", "\uD800"
        )), "INVALID_OPERATION_INPUT");
        assertError(invoke(f.specs, "submit", Map.of(
            "kind", "source", "operationKey", "op_bad_src_000000001",
            "target", "default", "expectedTargetRevision", linuxDefault.revision().hex(), "source", "bad\u0000src", "cwd", "/tmp"
        )), "INVALID_OPERATION_INPUT");
        assertError(invoke(f.specs, "submit", Map.of(
            "kind", "download", "operationKey", "op_bad_dl_0000000001",
            "target", "default", "expectedTargetRevision", linuxDefault.revision().hex(), "remotePath", "relative/path"
        )), "INVALID_REMOTE_PATH");

        // 4. submit source on target without SourceRuntime -> TARGET_CAPABILITY_UNSUPPORTED
        assertError(invoke(f.specs, "submit", Map.of(
            "kind", "source", "operationKey", "op_nosrc_00000000001",
            "target", "no-src", "expectedTargetRevision", winNoSrc.revision().hex(), "source", "print(1)", "cwd", "C:\\Temp"
        )), "TARGET_CAPABILITY_UNSUPPORTED");

        // 5. submit source on Windows with C:\ and C:/ drive roots and regular dir, plus invalid argv types
        CallToolResult winDriveBack = invoke(f.specs, "submit", Map.of(
            "kind", "source", "operationKey", "op_win_drive_back_01",
            "target", "win-src", "expectedTargetRevision", windowsSrc.revision().hex(),
            "source", "print('win')", "cwd", "C:\\", "argv", List.of("--flag"), "elevate", true
        ));
        assertThat(winDriveBack.isError()).isFalse();

        CallToolResult winDriveFwd = invoke(f.specs, "submit", Map.of(
            "kind", "source", "operationKey", "op_win_drive_fwd_001",
            "target", "win-src", "expectedTargetRevision", windowsSrc.revision().hex(),
            "source", "print('win2')", "cwd", "D:/", "elevate", false
        ));
        assertThat(winDriveFwd.isError()).isFalse();

        CallToolResult winSubdir = invoke(f.specs, "submit", Map.of(
            "kind", "source", "operationKey", "op_win_subdir_000001",
            "target", "win-src", "expectedTargetRevision", windowsSrc.revision().hex(),
            "source", "print('win3')", "cwd", "C:\\work"
        ));
        assertThat(winSubdir.isError()).isFalse();

        assertError(invoke(f.specs, "submit", Map.of(
            "kind", "source", "operationKey", "op_bad_argv_00000001",
            "target", "default", "expectedTargetRevision", linuxDefault.revision().hex(),
            "source", "print(1)", "cwd", "/tmp", "argv", "not-a-list"
        )), "INVALID_OPERATION_INPUT");
        assertError(invoke(f.specs, "submit", Map.of(
            "kind", "source", "operationKey", "op_bad_argv2_0000001",
            "target", "default", "expectedTargetRevision", linuxDefault.revision().hex(),
            "source", "print(1)", "cwd", "/tmp", "argv", List.of(123)
        )), "INVALID_OPERATION_INPUT");

        // 6. submit download
        CallToolResult dlOk = invoke(f.specs, "submit", Map.of(
            "kind", "download", "operationKey", "op_dl_ok_00000000001",
            "target", "default", "expectedTargetRevision", linuxDefault.revision().hex(),
            "remotePath", "/tmp/report.txt", "elevate", true
        ));
        assertThat(dlOk.isError()).isFalse();

        // 7. Source plan cleanup when intake.submit throws or returns a different OperationId
        f.failNextSubmit.set(new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED));
        assertError(invoke(f.specs, "submit", Map.of(
            "kind", "source", "operationKey", "op_src_fail_cleanup1",
            "target", "default", "expectedTargetRevision", linuxDefault.revision().hex(),
            "source", "print('cleanup')", "cwd", "/tmp"
        )), "REQUEST_REFUSED");

        f.returnExistingOnSubmit.set(true);
        CallToolResult srcMismatchId = invoke(f.specs, "submit", Map.of(
            "kind", "source", "operationKey", "op_src_id_mismatch_1",
            "target", "default", "expectedTargetRevision", linuxDefault.revision().hex(),
            "source", "print('mismatch')", "cwd", "/tmp"
        ));
        assertThat(srcMismatchId.isError()).isFalse();
        f.returnExistingOnSubmit.set(false);

        // 8. Reconciliation backlog full -> OPERATION_RECONCILIATION_CAPACITY
        f.backlogFull.set(true);
        assertError(invoke(f.specs, "submit", Map.of(
            "kind", "command", "operationKey", "op_backlog_full_0001",
            "target", "default", "expectedTargetRevision", linuxDefault.revision().hex(), "command", "echo hi"
        )), "OPERATION_RECONCILIATION_CAPACITY");
        f.backlogFull.set(false);

        // 9. Multi-target without "default" refuses omitted target with OPERATION_INPUT_REQUIRED
        Fixture noDefaultFixture = new Fixture(List.of(winNoSrc, windowsSrc));
        assertError(invoke(noDefaultFixture.specs, "submit", Map.of(
            "kind", "command", "operationKey", "op_no_default_000001",
            "expectedTargetRevision", winNoSrc.revision().hex(), "command", "echo hi"
        )), "OPERATION_INPUT_REQUIRED");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0412")
    @Test
    @DisplayName("Covers observe error paths, cancel, files, artifact tools, numeric parsers, and desktop session states")
    void coversObserveFilesArtifactsNumbersAndDesktopStates() {
        ResolvedTarget linuxDefault = resolvedTarget("default", TargetOs.LINUX, true, new DesktopSettings.AttachedRfb(Toggle.ON, 5901, DesktopGeometry.standard()));
        ResolvedTarget linuxNoDesk = resolvedTarget("no-desk", TargetOs.LINUX, true, new DesktopSettings.NoDesktop());
        ResolvedTarget linuxXvnc = resolvedTarget("xvnc", TargetOs.LINUX, true, new DesktopSettings.ManagedXvnc(Toggle.ON, DesktopGeometry.standard()));
        ResolvedTarget winRdp = resolvedTarget("win-rdp", TargetOs.WINDOWS, true, new DesktopSettings.Rdp(Toggle.ON, SecretReference.parse("secret://local-file/rdp"), DesktopGeometry.standard()));

        Fixture f = new Fixture(List.of(linuxDefault, linuxNoDesk, linuxXvnc, winRdp));

        // Submit one command to observe and cancel
        CallToolResult submitted = invoke(f.specs, "submit", Map.of(
            "kind", "command", "operationKey", "op_obs_target_000001",
            "target", "default", "expectedTargetRevision", linuxDefault.revision().hex(), "command", "echo test"
        ));
        String opId = textJson(submitted).path("data").path("id").asString();

        // observe validation: neither/both id & key, includeOutput=false with non-default cursor or maxBytes
        assertError(invoke(f.specs, "observe", Map.of()), "OPERATION_LOOKUP_REQUIRED");
        assertError(invoke(f.specs, "observe", Map.of("id", opId, "operationKey", "op_obs_target_000001")), "OPERATION_LOOKUP_REQUIRED");
        assertError(invoke(f.specs, "observe", Map.of("id", opId, "cursor", 10)), "OUTPUT_READ_NOT_REQUESTED");
        assertError(invoke(f.specs, "observe", Map.of("id", opId, "maxBytes", 1024)), "OUTPUT_READ_NOT_REQUESTED");

        // observe CompletionException wrapping RuntimeException vs checked IOException
        f.nextObserveFailure.set(new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND));
        assertError(invoke(f.specs, "observe", Map.of("id", opId)), "OPERATION_NOT_FOUND");

        f.nextObserveFailure.set(new IOException("checked observe failure"));
        CallToolResult checkedErr = invoke(f.specs, "observe", Map.of("operationKey", "op_obs_target_000001"));
        assertThat(checkedErr.isError()).isTrue();

        // optLong / optIntInRange numeric edge branches via observe (Byte, Short, Float, Double, BigInteger, BigDecimal, NaN, Infinity, out-of-range)
        assertThat(invoke(f.specs, "observe", Map.of("id", opId, "waitMs", (byte) 0)).isError()).isFalse();
        assertThat(invoke(f.specs, "observe", Map.of("id", opId, "waitMs", (short) 0)).isError()).isFalse();
        assertThat(invoke(f.specs, "observe", Map.of("id", opId, "waitMs", 0.0f)).isError()).isFalse();
        assertThat(invoke(f.specs, "observe", Map.of("id", opId, "waitMs", 0.0d)).isError()).isFalse();
        assertThat(invoke(f.specs, "observe", Map.of("id", opId, "waitMs", BigInteger.ZERO)).isError()).isFalse();
        assertThat(invoke(f.specs, "observe", Map.of("id", opId, "waitMs", BigDecimal.ZERO)).isError()).isFalse();
        assertError(invoke(f.specs, "observe", Map.of("id", opId, "waitMs", Double.NaN)), "INVALID_OPERATION_INPUT");
        assertError(invoke(f.specs, "observe", Map.of("id", opId, "waitMs", Double.POSITIVE_INFINITY)), "INVALID_OPERATION_INPUT");
        assertError(invoke(f.specs, "observe", Map.of("id", opId, "waitMs", 1.5d)), "INVALID_OPERATION_INPUT");
        assertError(invoke(f.specs, "observe", Map.of("id", opId, "waitMs", -1e20d)), "INVALID_OPERATION_INPUT");
        assertError(invoke(f.specs, "observe", Map.of("id", opId, "waitMs", 1e20d)), "INVALID_OPERATION_INPUT");
        assertError(invoke(f.specs, "observe", Map.of("id", opId, "waitMs", BigInteger.ONE.shiftLeft(80))), "INVALID_OPERATION_INPUT");
        assertError(invoke(f.specs, "observe", Map.of("id", opId, "waitMs", new BigDecimal("1.5"))), "INVALID_OPERATION_INPUT");
        assertError(invoke(f.specs, "observe", Map.of("id", opId, "waitMs", "not-num")), "INVALID_OPERATION_INPUT");
        assertError(invoke(f.specs, "observe", Map.of("id", opId, "includeOutput", "yes")), "INVALID_OPERATION_INPUT");
        assertError(invoke(f.specs, "observe", Map.of("id", opId, "includeOutput", true, "maxBytes", 0)), "INVALID_OPERATION_INPUT");
        assertError(invoke(f.specs, "observe", Map.of("id", opId, "includeOutput", true, "maxBytes", 3)), "INVALID_OPERATION_INPUT");
        assertError(invoke(f.specs, "observe", Map.of("id", opId, "includeOutput", true, "maxBytes", 16385)), "INVALID_OPERATION_INPUT");
        assertError(invoke(f.specs, "observe", Map.of("id", opId, "includeOutput", true, "cursor", -1)), "INVALID_OPERATION_INPUT");
        assertError(invoke(f.specs, "observe", Map.of("id", opId, "waitMs", -1)), "INVALID_OPERATION_INPUT");
        assertError(invoke(f.specs, "observe", Map.of("id", opId, "waitMs", 60001)), "INVALID_OPERATION_INPUT");
        assertError(invoke(f.specs, "observe", Map.of("id", opId, "includeOutput", true, "maxBytes", 1L << 33)), "INVALID_OPERATION_INPUT");

        // cancel
        assertThat(invoke(f.specs, "cancel", Map.of("id", opId)).isError()).isFalse();

        // files tool: missing/conflicting/unknown actions, copy/move, and StagedPlacement.Refused
        String uuid = "12345678-1234-4123-8123-1234567890ab";
        assertError(invoke(f.specs, "files", Map.of("action", "bogus", "uuid", uuid, "operationKey", "op_files_00000000001")), "INVALID_OPERATION_INPUT");
        assertError(invoke(f.specs, "files", Map.of("action", "stat", "uuid", uuid, "operationKey", "op_files_00000000001", "target", "default")), "FILE_ACTION_INPUT_CONFLICT");
        assertError(invoke(f.specs, "files", Map.of("action", "copy", "uuid", uuid, "operationKey", "op_files_00000000001", "extra", "x")), "FILE_ACTION_INPUT_CONFLICT");
        assertError(invoke(f.specs, "files", Map.of("action", "copy", "uuid", uuid, "operationKey", "op_files_00000000001")), "FILE_ACTION_INPUT_REQUIRED");
        assertError(invoke(f.specs, "files", Map.of("action", "copy", "uuid", uuid, "operationKey", "op_files_00000000001", "target", "default")), "FILE_ACTION_INPUT_REQUIRED");
        assertError(invoke(f.specs, "files", Map.of("action", "copy", "uuid", uuid, "operationKey", "op_files_00000000001", "target", "default", "expectedTargetRevision", linuxDefault.revision().hex())), "FILE_ACTION_INPUT_REQUIRED");

        f.refuseNextPlacement.set(true);
        assertError(invoke(f.specs, "files", Map.of(
            "action", "move", "uuid", uuid, "operationKey", "op_files_refuse_0001",
            "target", "default", "expectedTargetRevision", linuxDefault.revision().hex(),
            "remotePath", "/tmp/dest.bin", "overwrite", false, "elevate", true
        )), "ARTIFACT_STORAGE_FULL");
        f.refuseNextPlacement.set(false);

        // artifact-begin refusal branch
        f.refuseNextDirectBegin.set(true);
        assertError(invoke(f.specs, "artifact-begin", Map.of(
            "operationKey", "op_art_refuse_000001",
            "target", "default", "expectedTargetRevision", linuxDefault.revision().hex(),
            "fileName", "a.bin", "size", 5, "sha256", DIGESTER.digestUtf8("hello").hex(),
            "remotePath", "/tmp/a.bin", "overwrite", true, "elevate", true
        )), "ARTIFACT_STORAGE_FULL");
        f.refuseNextDirectBegin.set(false);

        // desktop-open for NoDesktop (without configured backend -> DESKTOP_NOT_CONFIGURED), AttachedRfb, ManagedXvnc, Rdp, and requestKey rejection
        assertError(invoke(f.specs, "desktop-open", Map.of("requestKey", "forbidden")), "INVALID_OPERATION_INPUT");
        assertError(invoke(f.specs, "desktop-open", Map.of(
            "target", "no-desk", "expectedTargetRevision", linuxNoDesk.revision().hex(), "operationKey", "op_desk_nodesk_00001"
        )), "DESKTOP_NOT_CONFIGURED");

        CallToolResult rfbDesk = invoke(f.specs, "desktop-open", Map.of(
            "target", "default", "expectedTargetRevision", linuxDefault.revision().hex(), "operationKey", "op_desk_rfb_00000001"
        ));
        assertThat(rfbDesk.isError()).isFalse();
        String rfbSessionId = textJson(rfbDesk).path("data").path("sessionId").asString();

        CallToolResult xvncDesk = invoke(f.specs, "desktop-open", Map.of(
            "target", "xvnc", "expectedTargetRevision", linuxXvnc.revision().hex(), "operationKey", "op_desk_xvnc_0000001"
        ));
        assertThat(xvncDesk.isError()).isFalse();
        String xvncSessionId = textJson(xvncDesk).path("data").path("sessionId").asString();

        CallToolResult rdpDesk = invoke(f.specs, "desktop-open", Map.of(
            "target", "win-rdp", "expectedTargetRevision", winRdp.revision().hex(), "operationKey", "op_desk_rdp_00000001"
        ));
        assertThat(rdpDesk.isError()).isFalse();

        // desktop-status, desktop-observe, desktop-input on OPEN, wrong epoch, CLOSED, and EXPIRED leases
        assertThat(invoke(f.specs, "desktop-status", Map.of("sessionId", rfbSessionId, "epoch", 1)).isError()).isFalse();
        assertError(invoke(f.specs, "desktop-status", Map.of("sessionId", rfbSessionId, "epoch", 99)), "DESKTOP_STALE_LEASE");
        assertError(invoke(f.specs, "desktop-observe", Map.of("sessionId", rfbSessionId, "epoch", 1)), "DESKTOP_CAPTURE_UNAVAILABLE");
        assertError(invoke(f.specs, "desktop-observe", Map.of("sessionId", rfbSessionId, "epoch", 99)), "DESKTOP_STALE_LEASE");
        assertError(invoke(f.specs, "desktop-input", Map.of("sessionId", rfbSessionId, "epoch", 1, "requestKey", "rk-1")), "DESKTOP_INPUT_UNSUPPORTED");
        assertError(invoke(f.specs, "desktop-input", Map.of("sessionId", rfbSessionId, "epoch", 99, "requestKey", "rk-1")), "DESKTOP_STALE_LEASE");

        // Close rfbSession -> CLOSED state triggers DESKTOP_STALE_LEASE across status/observe/input
        assertThat(invoke(f.specs, "desktop-close", Map.of("sessionId", rfbSessionId, "epoch", 1)).isError()).isFalse();
        assertError(invoke(f.specs, "desktop-status", Map.of("sessionId", rfbSessionId, "epoch", 1)), "DESKTOP_STALE_LEASE");
        assertError(invoke(f.specs, "desktop-observe", Map.of("sessionId", rfbSessionId, "epoch", 1)), "DESKTOP_STALE_LEASE");
        assertError(invoke(f.specs, "desktop-input", Map.of("sessionId", rfbSessionId, "epoch", 1, "requestKey", "rk-2")), "DESKTOP_STALE_LEASE");

        // Expire xvncSession -> EXPIRED state triggers DESKTOP_EXPIRED across status/observe/input
        f.desktopLeases.expireAllOpenOnStartup();
        assertError(invoke(f.specs, "desktop-status", Map.of("sessionId", xvncSessionId, "epoch", 1)), "DESKTOP_EXPIRED");
        assertError(invoke(f.specs, "desktop-observe", Map.of("sessionId", xvncSessionId, "epoch", 1)), "DESKTOP_EXPIRED");
        assertError(invoke(f.specs, "desktop-input", Map.of("sessionId", xvncSessionId, "epoch", 1, "requestKey", "rk-3")), "DESKTOP_EXPIRED");

        // NoDesktop with configured fallback backend succeeds
        Fixture withFallbackBackend = new Fixture(List.of(linuxNoDesk), DesktopLeaseBackend.XVNC);
        CallToolResult fallbackOpen = invoke(withFallbackBackend.specs, "desktop-open", Map.of(
            "target", "no-desk", "expectedTargetRevision", linuxNoDesk.revision().hex(), "operationKey", "op_desk_fallback_001"
        ));
        assertThat(fallbackOpen.isError()).isFalse();

        // Single-target submit with omitted target resolves the sole target directly
        CallToolResult soleSubmit = invoke(withFallbackBackend.specs, "submit", Map.of(
            "kind", "command", "operationKey", "op_sole_target_00001",
            "expectedTargetRevision", linuxNoDesk.revision().hex(), "command", "echo sole"
        ));
        assertThat(soleSubmit.isError()).isFalse();

        // Happy-path artifact-begin -> artifact-chunk -> artifact-status -> artifact-finish -> artifact-read
        byte[] artBytes = "direct-artifact-body".getBytes(StandardCharsets.UTF_8);
        String artSha = DIGESTER.digest(artBytes).hex();
        String artB64 = Base64.getEncoder().encodeToString(artBytes);
        CallToolResult artBegin = invoke(f.specs, "artifact-begin", Map.of(
            "operationKey", "op_art_happy_0000001",
            "target", "default", "expectedTargetRevision", linuxDefault.revision().hex(),
            "fileName", "payload.bin", "size", artBytes.length, "sha256", artSha,
            "remotePath", "/tmp/payload.bin", "overwrite", false, "elevate", false
        ));
        assertThat(artBegin.isError()).isFalse();
        String artId = textJson(artBegin).path("data").path("id").asString();
        // Missing sequence must fail with ARTIFACT_SEQUENCE_OR_SIZE, not IndexOutOfBoundsException
        assertError(invoke(f.specs, "artifact-chunk", Map.of("id", artId, "data", artB64)), "ARTIFACT_SEQUENCE_OR_SIZE");
        assertThat(invoke(f.specs, "artifact-chunk", Map.of("id", artId, "sequence", 0, "data", artB64)).isError()).isFalse();
        assertError(invoke(f.specs, "artifact-chunk", Map.of("id", artId, "data", artB64)), "ARTIFACT_SEQUENCE_OR_SIZE");
        assertThat(invoke(f.specs, "artifact-status", Map.of("id", artId)).isError()).isFalse();
        assertThat(invoke(f.specs, "artifact-finish", Map.of("id", artId)).isError()).isFalse();
        // artifact-read rejects negative offsetBytes and returns ARTIFACT_NOT_READY when download artifact is absent
        assertError(invoke(f.specs, "artifact-read", Map.of("id", opId, "offsetBytes", -1, "maxBytes", 64)), "ARTIFACT_INVALID_RANGE");
        assertError(invoke(f.specs, "artifact-read", Map.of("id", opId, "offsetBytes", 0, "maxBytes", 64)), "ARTIFACT_NOT_READY");

        // Staged files happy path: stat, copy, remove
        io.github.jaeseongs95.opermand.app.file.StagedBegin.Begun staged = (io.github.jaeseongs95.opermand.app.file.StagedBegin.Begun)
            f.stagedFiles.begin(new OwnerId("owner"), "op_staged_seed_00001", new FileName("stage.txt"), artBytes.length, DIGESTER.digest(artBytes));
        f.stagedFiles.append(new OwnerId("owner"), staged.uuid(), 0, artBytes, DIGESTER.digest(artBytes));
        f.stagedFiles.complete(new OwnerId("owner"), staged.uuid());
        assertThat(invoke(f.specs, "files", Map.of("action", "stat", "uuid", staged.uuid().text(), "operationKey", "op_files_stat_000001")).isError()).isFalse();
        assertThat(invoke(f.specs, "files", Map.of(
            "action", "copy", "uuid", staged.uuid().text(), "operationKey", "op_files_copy_000001",
            "target", "default", "expectedTargetRevision", linuxDefault.revision().hex(),
            "remotePath", "/tmp/copied.txt", "overwrite", true, "elevate", false
        )).isError()).isFalse();
        io.github.jaeseongs95.opermand.app.file.StagedBegin.Begun stagedToRemove = (io.github.jaeseongs95.opermand.app.file.StagedBegin.Begun)
            f.stagedFiles.begin(new OwnerId("owner"), "op_staged_seed_00002", new FileName("rm.txt"), artBytes.length, DIGESTER.digest(artBytes));
        f.stagedFiles.append(new OwnerId("owner"), stagedToRemove.uuid(), 0, artBytes, DIGESTER.digest(artBytes));
        f.stagedFiles.complete(new OwnerId("owner"), stagedToRemove.uuid());
        assertThat(invoke(f.specs, "files", Map.of("action", "remove", "uuid", stagedToRemove.uuid().text(), "operationKey", "op_files_rm_00000001")).isError()).isFalse();

        // Parser error branches: negative size, bad key/target/rev/opId/artifactId/uuid/fileName/digest/cwd/optString
        assertError(invoke(f.specs, "artifact-begin", Map.of(
            "operationKey", "op_art_neg_000000001", "target", "default", "expectedTargetRevision", linuxDefault.revision().hex(),
            "fileName", "a.bin", "size", -1, "sha256", artSha, "remotePath", "/tmp/a.bin"
        )), "INVALID_FILE_SIZE");
        assertError(invoke(f.specs, "submit", Map.of("kind", "command", "operationKey", "short")), "INVALID_OPERATION_REQUEST_KEY");
        assertError(invoke(f.specs, "submit", Map.of("kind", "command", "operationKey", "op_bad_tgt_000000001", "target", "BAD!", "command", "ls")), "INVALID_OPERATION_INPUT");
        assertError(invoke(f.specs, "submit", Map.of("kind", "command", "operationKey", "op_bad_rev_000000001", "target", "default", "expectedTargetRevision", "bad", "command", "ls")), "INVALID_OPERATION_INPUT");
        assertError(invoke(f.specs, "submit", Map.of("kind", "command", "operationKey", "op_bad_ctx_000000001", "target", "default", "expectedTargetRevision", linuxDefault.revision().hex(), "command", "ls", "context", 123)), "INVALID_OPERATION_INPUT");
        assertError(invoke(f.specs, "submit", Map.of("kind", "source", "operationKey", "op_bad_cwd_000000001", "target", "default", "expectedTargetRevision", linuxDefault.revision().hex(), "source", "print(1)", "cwd", "rel/dir")), "INVALID_OPERATION_INPUT");
        assertError(invoke(f.specs, "cancel", Map.of("id", "bad-op-id")), "INVALID_OPERATION_INPUT");
        assertError(invoke(f.specs, "artifact-status", Map.of("id", "bad-art-id")), "ARTIFACT_NOT_FOUND");
        assertError(invoke(f.specs, "files", Map.of("action", "stat", "uuid", "bad-uuid", "operationKey", "op_files_baduuid_001")), "INVALID_OPERATION_KEY");
        assertError(invoke(f.specs, "artifact-begin", Map.of(
            "operationKey", "op_art_badfn_0000001", "target", "default", "expectedTargetRevision", linuxDefault.revision().hex(),
            "fileName", "../bad", "size", 1, "sha256", artSha, "remotePath", "/tmp/a.bin"
        )), "ARTIFACT_INVALID_FILENAME");
        assertError(invoke(f.specs, "artifact-begin", Map.of(
            "operationKey", "op_art_badsha_000001", "target", "default", "expectedTargetRevision", linuxDefault.revision().hex(),
            "fileName", "a.bin", "size", 1, "sha256", "not-sha", "remotePath", "/tmp/a.bin"
        )), "ARTIFACT_INVALID_HASH");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0413")
    @Test
    @DisplayName("Delegates all five desktop MCP tools through DesktopMcpPort with PNG image content, input validation, and error propagation")
    void delegatesDesktopToolsThroughDesktopMcpPort() {
        ResolvedTarget linuxDefault = resolvedTarget("default", TargetOs.LINUX, true,
            new DesktopSettings.AttachedRfb(Toggle.ON, 5901, DesktopGeometry.standard()));
        String sessionUuid = "11111111-2222-4333-8444-555555555555";
        String revHex = linuxDefault.revision().hex();
        byte[] samplePng = new byte[] {(byte) 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a};

        AtomicReference<DesktopActions> receivedActions = new AtomicReference<>();
        AtomicReference<RuntimeException> failNext = new AtomicReference<>();

        SessionData sessionData = new SessionData(
            sessionUuid, 1L, "default", revHex,
            NOW.plusSeconds(900).toEpochMilli(), NOW.plusSeconds(120).toEpochMilli(),
            SessionData.DESKTOP_KIND, null, new DesktopCapabilitiesData(true, true, true, true),
            GuiLifecycleWire.ATTACHED, 1L, null
        );
        FrameData frameData = new FrameData(
            sessionUuid, 1L, "default", revHex,
            NOW.plusSeconds(900).toEpochMilli(), NOW.plusSeconds(120).toEpochMilli(),
            SessionData.DESKTOP_KIND, null, new DesktopCapabilitiesData(true, true, true, true),
            GuiLifecycleWire.ATTACHED, 1L, null,
            sessionUuid + ":1", 800, 600, 1L,
            FrameData.COORDINATE_SPACE, FrameData.MIME_TYPE, FrameData.IMAGE_CONTENT_INDEX
        );

        // ObservedFrame defensive copy and value semantics
        byte[] mutablePng = samplePng.clone();
        DesktopMcpPort.ObservedFrame f1 = new DesktopMcpPort.ObservedFrame(frameData, mutablePng);
        mutablePng[0] = 0;
        assertThat(f1.pngBytes()).containsExactly(samplePng);
        assertThat(f1).isEqualTo(new DesktopMcpPort.ObservedFrame(frameData, samplePng));
        assertThat(f1.hashCode()).isEqualTo(new DesktopMcpPort.ObservedFrame(frameData, samplePng).hashCode());
        Object otherType = new Object();
        assertThat(f1.equals(otherType)).isFalse();
        assertThat(f1).isNotEqualTo(new DesktopMcpPort.ObservedFrame(frameData, new byte[] {1, 2}));
        FrameData otherFrame = new FrameData(
            sessionUuid, 1L, "default", revHex,
            NOW.plusSeconds(900).toEpochMilli(), NOW.plusSeconds(120).toEpochMilli(),
            SessionData.DESKTOP_KIND, null, new DesktopCapabilitiesData(true, true, true, true),
            GuiLifecycleWire.ATTACHED, 1L, null,
            sessionUuid + ":2", 800, 600, 1L,
            FrameData.COORDINATE_SPACE, FrameData.MIME_TYPE, FrameData.IMAGE_CONTENT_INDEX
        );
        assertThat(f1).isNotEqualTo(new DesktopMcpPort.ObservedFrame(otherFrame, samplePng));
        assertThat(f1.toString()).contains("pngBytes=8");
        assertThatThrownBy(() -> new DesktopMcpPort.ObservedFrame(frameData, new byte[0]))
            .isInstanceOf(IllegalArgumentException.class);

        DesktopMcpPort port = new DesktopMcpPort() {
            @Override
            public SessionData open(OwnerId owner, TargetId targetId, TargetRevision expectedRevision, RequestKey operationKey) {
                throwIfConfigured();
                assertThat(owner.value()).isEqualTo("owner");
                assertThat(targetId.value()).isEqualTo("default");
                return sessionData;
            }

            @Override
            public SessionData status(OwnerId owner, String sessionId, long epoch) {
                throwIfConfigured();
                assertThat(sessionId).isEqualTo(sessionUuid);
                assertThat(epoch).isEqualTo(1L);
                return sessionData;
            }

            @Override
            public ObservedFrame observe(OwnerId owner, String sessionId, long epoch) {
                throwIfConfigured();
                assertThat(sessionId).isEqualTo(sessionUuid);
                assertThat(epoch).isEqualTo(1L);
                return new ObservedFrame(frameData, samplePng);
            }

            @Override
            public InputReceipt input(
                OwnerId owner, String sessionId, long epoch, String frameId,
                long geometryRevision, long sequence, String requestKey, DesktopActions actions
            ) {
                throwIfConfigured();
                receivedActions.set(actions);
                return new InputReceipt(sessionId, sequence, requestKey, InputReceipt.SENT);
            }

            @Override
            public CloseData close(OwnerId owner, String sessionId, long epoch) {
                throwIfConfigured();
                return new CloseData(sessionId, true, true, false, DesktopSessionStateWire.PRESERVED, null);
            }

            private void throwIfConfigured() {
                RuntimeException ex = failNext.getAndSet(null);
                if (ex != null) {
                    throw ex;
                }
            }
        };

        Fixture f = new Fixture(List.of(linuxDefault), fixedProvider(port));

        // 1. desktop-open
        CallToolResult opened = invoke(f.specs, "desktop-open", Map.of(
            "target", "default", "expectedTargetRevision", revHex, "operationKey", "op_desk_bridge_00001"
        ));
        assertThat(opened.isError()).isFalse();
        assertThat(textJson(opened).path("data").path("sessionId").asString()).isEqualTo(sessionUuid);
        assertThat(textJson(opened).path("data").path("lifecycle").asString()).isEqualTo("attached");

        // 2. desktop-status
        CallToolResult status = invoke(f.specs, "desktop-status", Map.of("sessionId", sessionUuid, "epoch", 1));
        assertThat(status.isError()).isFalse();
        assertThat(textJson(status).path("data").path("epoch").asLong()).isEqualTo(1L);

        // 3. desktop-observe returns structured FrameData at content[0] and PNG ImageContent at content[1]
        CallToolResult observed = invoke(f.specs, "desktop-observe", Map.of("sessionId", sessionUuid, "epoch", 1));
        assertThat(observed.isError()).isFalse();
        assertThat(observed.content()).hasSize(2);
        JsonNode obsJson = textJson(observed);
        assertThat(obsJson.path("data").path("frameId").asString()).isEqualTo(sessionUuid + ":1");
        assertThat(obsJson.path("data").path("width").asInt()).isEqualTo(800);
        assertThat(obsJson.path("data").path("height").asInt()).isEqualTo(600);
        assertThat(obsJson.path("data").path("mimeType").asString()).isEqualTo("image/png");
        assertThat(obsJson.path("data").path("imageContentIndex").asInt()).isEqualTo(1);
        assertThat(observed.content().get(1)).isInstanceOf(ImageContent.class);
        ImageContent img = (ImageContent) observed.content().get(1);
        assertThat(img.mimeType()).isEqualTo("image/png");
        assertThat(Base64.getDecoder().decode(img.data())).containsExactly(samplePng);

        // 4. desktop-input parses key, pointer, and text actions cleanly
        CallToolResult inputRes = invoke(f.specs, "desktop-input", Map.of(
            "sessionId", sessionUuid,
            "epoch", 1,
            "frameId", sessionUuid + ":1",
            "geometryRevision", 1,
            "sequence", 1,
            "requestKey", "rk-bridge-1",
            "actions", List.of(
                Map.of("type", "key", "keysym", 65, "down", true),
                Map.of("type", "pointer", "x", 10, "y", 20, "buttons", 1),
                Map.of("type", "text", "text", "hello")
            )
        ));
        assertThat(inputRes.isError()).isFalse();
        assertThat(textJson(inputRes).path("data").path("state").asString()).isEqualTo("sent");
        assertThat(receivedActions.get().actions()).containsExactly(
            new DesktopAction.KeyAction(65, true),
            new DesktopAction.PointerAction(10, 20, 1),
            new DesktopAction.TextAction("hello")
        );

        // 5. desktop-input validation errors
        Map<String, Object> baseInput = new LinkedHashMap<>();
        baseInput.put("sessionId", sessionUuid);
        baseInput.put("epoch", 1);
        baseInput.put("frameId", sessionUuid + ":1");
        baseInput.put("geometryRevision", 1);
        baseInput.put("sequence", 1);
        baseInput.put("requestKey", "rk-err");

        assertError(invoke(f.specs, "desktop-input", Map.of("sessionId", sessionUuid, "epoch", 1, "requestKey", "rk-1")), "DESKTOP_INVALID_INPUT");
        assertError(invoke(f.specs, "desktop-input", Map.of(
            "sessionId", sessionUuid, "epoch", 1, "frameId", "f1", "requestKey", "rk-1"
        )), "DESKTOP_INVALID_INPUT");
        assertError(invoke(f.specs, "desktop-input", Map.of(
            "sessionId", sessionUuid, "epoch", 1, "frameId", "f1", "geometryRevision", 0, "sequence", 1, "requestKey", "rk-1", "actions", List.of()
        )), "DESKTOP_INVALID_INPUT");
        assertError(invoke(f.specs, "desktop-input", withActions(baseInput, "not-a-list")), "DESKTOP_INVALID_INPUT");
        assertError(invoke(f.specs, "desktop-input", withActions(baseInput, List.of())), "DESKTOP_INVALID_INPUT");
        assertError(invoke(f.specs, "desktop-input", withActions(baseInput, List.of("not-a-map"))), "DESKTOP_INVALID_INPUT");
        assertError(invoke(f.specs, "desktop-input", withActions(baseInput, List.of(Map.of("type", 123)))), "DESKTOP_INVALID_INPUT");
        assertError(invoke(f.specs, "desktop-input", withActions(baseInput, List.of(Map.of("type", "unknown")))), "DESKTOP_INVALID_INPUT");
        assertError(invoke(f.specs, "desktop-input", withActions(baseInput, List.of(Map.of("type", "key", "keysym", 65, "down", true, "extra", 1)))), "DESKTOP_INVALID_INPUT");
        assertError(invoke(f.specs, "desktop-input", withActions(baseInput, List.of(Map.of("type", "key", "keysym", 65, "down", "yes")))), "DESKTOP_INVALID_INPUT");
        assertError(invoke(f.specs, "desktop-input", withActions(baseInput, List.of(Map.of("type", "key", "keysym", 0, "down", true)))), "DESKTOP_INVALID_INPUT");
        assertError(invoke(f.specs, "desktop-input", withActions(baseInput, List.of(Map.of("type", "pointer", "x", 1, "y", 2, "buttons", 0, "extra", 1)))), "DESKTOP_INVALID_INPUT");
        assertError(invoke(f.specs, "desktop-input", withActions(baseInput, List.of(Map.of("type", "pointer", "x", 1L << 40, "y", 2, "buttons", 0)))), "DESKTOP_INVALID_INPUT");
        assertError(invoke(f.specs, "desktop-input", withActions(baseInput, List.of(Map.of("type", "pointer", "x", -(1L << 40), "y", 2, "buttons", 0)))), "DESKTOP_INVALID_INPUT");
        assertError(invoke(f.specs, "desktop-input", withActions(baseInput, List.of(Map.of("type", "pointer", "x", -1, "y", 2, "buttons", 0)))), "DESKTOP_INVALID_INPUT");
        assertError(invoke(f.specs, "desktop-input", withActions(baseInput, List.of(Map.of("type", "pointer", "y", 2, "buttons", 0, "z", 1)))), "DESKTOP_INVALID_INPUT");
        assertError(invoke(f.specs, "desktop-input", withActions(baseInput, List.of(Map.of("type", "text", "text", "a", "extra", 1)))), "DESKTOP_INVALID_INPUT");
        assertError(invoke(f.specs, "desktop-input", withActions(baseInput, List.of(Map.of("type", "text", "text", 123)))), "DESKTOP_INVALID_INPUT");
        assertError(invoke(f.specs, "desktop-input", withActions(baseInput, List.of(Map.of("type", "text", "text", "")))), "DESKTOP_INVALID_INPUT");
        assertError(invoke(f.specs, "desktop-input", withActions(baseInput, List.of(Map.of("type", "text", "text", "\uD800")))), "DESKTOP_INVALID_INPUT");

        List<Map<String, Object>> tooMany = new ArrayList<>();
        for (int i = 0; i < 129; i++) {
            tooMany.add(Map.of("type", "key", "keysym", 65, "down", true));
        }
        assertError(invoke(f.specs, "desktop-input", withActions(baseInput, tooMany)), "DESKTOP_INVALID_INPUT");

        // 6. desktop-close
        CallToolResult closed = invoke(f.specs, "desktop-close", Map.of("sessionId", sessionUuid, "epoch", 1));
        assertThat(closed.isError()).isFalse();
        assertThat(textJson(closed).path("data").path("closed").asBoolean()).isTrue();
        assertThat(textJson(closed).path("data").path("sessionState").asString()).isEqualTo("preserved");

        // 7. Error propagation from DesktopMcpPort
        failNext.set(new RequestRefusedException(DesktopErrorCode.DESKTOP_RESOURCE_BUSY));
        assertError(invoke(f.specs, "desktop-open", Map.of(
            "target", "default", "expectedTargetRevision", revHex, "operationKey", "op_desk_bridge_00002"
        )), "DESKTOP_RESOURCE_BUSY");

        failNext.set(new RequestRefusedException(DesktopErrorCode.DESKTOP_TRANSPORT_CLOSED));
        assertError(invoke(f.specs, "desktop-observe", Map.of("sessionId", sessionUuid, "epoch", 1)), "DESKTOP_TRANSPORT_CLOSED");

        // 8. 20-arg constructor handles null ObjectProvider cleanly
        Fixture nullProviderFixture = new Fixture(List.of(linuxDefault), (ObjectProvider<DesktopMcpPort>) null);
        assertThat(nullProviderFixture.specs).containsKey("desktop-open");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0414")
    @Test
    @DisplayName("isolates MCP agent callers across submit key collisions and observe/cancel operations")
    void isolatesMcpAgentCallers() {
        ResolvedTarget linuxDefault = resolvedTarget("default", TargetOs.LINUX, true, new DesktopSettings.NoDesktop());
        Fixture f = new Fixture(List.of(linuxDefault));
        String revHex = linuxDefault.revision().hex();

        try {
            var claudeAuth = org.springframework.security.authentication.UsernamePasswordAuthenticationToken.authenticated(
                new OwnerId("mcp:claude"), null, java.util.List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_MCP"))
            );
            var codexAuth = org.springframework.security.authentication.UsernamePasswordAuthenticationToken.authenticated(
                new OwnerId("mcp:codex"), null, java.util.List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_MCP"))
            );
            var ctxClaude = org.springframework.security.core.context.SecurityContextHolder.createEmptyContext();
            ctxClaude.setAuthentication(claudeAuth);
            org.springframework.security.core.context.SecurityContextHolder.setContext(ctxClaude);

            CallToolResult created = invoke(f.specs, "submit", Map.of(
                "kind", "command",
                "operationKey", "shared-agent-op-key-0001",
                "target", "default",
                "expectedTargetRevision", revHex,
                "command", "uname -a"
            ));
            assertThat(created.isError()).isFalse();
            String opId = textJson(created).path("data").path("id").asString();
            assertThat(f.journal.find(new OperationId(opId)).orElseThrow().owner()).isEqualTo(new OwnerId("mcp:claude"));

            var ctxCodex = org.springframework.security.core.context.SecurityContextHolder.createEmptyContext();
            ctxCodex.setAuthentication(codexAuth);
            org.springframework.security.core.context.SecurityContextHolder.setContext(ctxCodex);

            // Different agent reusing the same operationKey receives OPERATION_KEY_CONFLICT
            assertError(invoke(f.specs, "submit", Map.of(
                "kind", "command",
                "operationKey", "shared-agent-op-key-0001",
                "target", "default",
                "expectedTargetRevision", revHex,
                "command", "uname -a"
            )), "OPERATION_KEY_CONFLICT");

            // Different agent observing or cancelling another agent's operation receives OPERATION_NOT_FOUND
            assertError(invoke(f.specs, "observe", Map.of("id", opId)), "OPERATION_NOT_FOUND");
            assertError(invoke(f.specs, "cancel", Map.of("id", opId)), "OPERATION_NOT_FOUND");
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
    }

    private static Map<String, Object> withActions(Map<String, Object> base, Object actions) {
        Map<String, Object> copy = new LinkedHashMap<>(base);
        copy.put("actions", actions);
        return copy;
    }

    private static CallToolResult invoke(Map<String, SyncToolSpecification> specs, String name, Map<String, Object> args) {
        return specs.get(name).callHandler().apply(null, CallToolRequest.builder(name).arguments(args).build());
    }

    private static CallToolResult invokeSubmitNull(Map<String, SyncToolSpecification> specs) {
        return specs.get("submit").callHandler().apply(null, null);
    }

    private JsonNode textJson(CallToolResult result) {
        String text = ((TextContent) result.content().getFirst()).text();
        return json.readTree(text);
    }

    private final List<SimpleAsyncTaskScheduler> createdSchedulers = new ArrayList<>();

    @org.junit.jupiter.api.AfterEach
    void tearDownAfterEach() {
        try {
            closeSchedulers();
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
    }

    void closeSchedulers() {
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

    private void assertError(CallToolResult result, String expectedCode) {
        assertThat(result.isError()).isTrue();
        JsonNode body = textJson(result);
        assertThat(body.path("ok").asBoolean()).isFalse();
        assertThat(body.path("error").path("code").asString()).isEqualTo(expectedCode);
    }

    private final class Fixture {
        final InMemoryJournal journal = new InMemoryJournal();
        final InMemoryLeaseStore leaseStore = new InMemoryLeaseStore();
        final DesktopLeaseService desktopLeases = new DesktopLeaseService(leaseStore, DIGESTER, CLOCK);
        final AtomicBoolean backlogFull = new AtomicBoolean();
        final AtomicBoolean refuseNextPlacement = new AtomicBoolean();
        final AtomicBoolean refuseNextDirectBegin = new AtomicBoolean();
        final AtomicBoolean returnExistingOnSubmit = new AtomicBoolean();
        final AtomicReference<RuntimeException> failNextSubmit = new AtomicReference<>();
        final AtomicReference<java.util.function.Function<CancelToken, CompletionStage<Observation>>> nextObserveHook = new AtomicReference<>();
        final AtomicReference<Throwable> nextObserveFailure = new AtomicReference<>();
        final StagedFileService stagedFiles;
        final List<McpTool> tools;
        final Map<String, SyncToolSpecification> specs;

        Fixture(List<ResolvedTarget> targets) {
            this(targets, null, null, false);
        }

        Fixture(List<ResolvedTarget> targets, DesktopLeaseBackend configuredBackend) {
            this(targets, configuredBackend, null, false);
        }

        Fixture(List<ResolvedTarget> targets, ObjectProvider<DesktopMcpPort> desktopMcpPortProvider) {
            this(targets, null, desktopMcpPortProvider, true);
        }

        private Fixture(
            List<ResolvedTarget> targets,
            DesktopLeaseBackend configuredBackend,
            ObjectProvider<DesktopMcpPort> desktopMcpPortProvider,
            boolean useExtendedCtor
        ) {
            Map<TargetId, ResolvedTarget> byId = new LinkedHashMap<>();
            for (ResolvedTarget rt : targets) {
                byId.put(rt.target().id(), rt);
            }
            ConfiguredTargets configuredTargets = () -> targets.stream().map(ResolvedTarget::target).toList();
            TargetSource targetSource = id -> byId.containsKey(id) ? new TargetLookup.Found(byId.get(id)) : new TargetLookup.NotRegistered(id);
            CurrentTargets currentTargets = new CurrentTargets(targetSource);
            TargetPlatformRegistry platforms = new TargetPlatformRegistry(List.of(platform(TargetOs.LINUX), platform(TargetOs.WINDOWS)));
            MaintenanceStore maintenanceStore = new MaintenanceStore() {
                @Override
                public boolean occupied() {
                    return false;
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
            OperationIdGenerator idGen = new OperationIdGenerator(new SecureRandom());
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
                idGen,
                new OperationScheduler(),
                ConcurrencyLimits.defaults(),
                new AdmissionGate(),
                auditGate,
                outcomeAudit,
                writes,
                IntakeRateLimiter.unlimited(CLOCK),
                CLOCK
            ) {
                @Override
                public Operation submit(NewOperation spec, OperationId id) {
                    RuntimeException err = failNextSubmit.getAndSet(null);
                    if (err != null) {
                        throw err;
                    }
                    if (returnExistingOnSubmit.get()) {
                        return super.submit(spec, idGen.next());
                    }
                    return super.submit(spec, id);
                }
            };
            OperationsService operations = new OperationsService(
                journal, currentTargets, new ChangeWaiters(scheduler, ConcurrencyLimits.defaults(), CLOCK), new RunningExecutions(), writes, outcomeAudit, CLOCK
            ) {
                @Override
                public CompletionStage<Observation> observe(OperationId id, Duration wait, CancelToken cancel, OwnerId caller) {
                    var hook = nextObserveHook.getAndSet(null);
                    if (hook != null) {
                        return hook.apply(cancel);
                    }
                    Throwable fail = nextObserveFailure.getAndSet(null);
                    if (fail != null) {
                        return CompletableFuture.failedFuture(fail);
                    }
                    return super.observe(id, wait, cancel, caller);
                }
            };
            OwnerReconciliation reconciliation = new OwnerReconciliation() {
                @Override
                public ReconciliationBacklog backlog() {
                    return backlogFull.get() ? new ReconciliationBacklog(10, 10) : new ReconciliationBacklog(0, 10);
                }

                @Override
                public List<Operation> awaiting(TargetFilter target, int limit) {
                    return List.of();
                }

                @Override
                public ReconcileOutcome reconcile(OperationId id, ReconciliationEvidence evidence) {
                    throw new UnsupportedOperationException();
                }
            };
            SourcePlanRegistry sourcePlans = new SourcePlanRegistry(100);
            InMemoryArtifactRegistry artifactRegistry = new InMemoryArtifactRegistry();
            InMemoryArtifactPayloadStore artifactPayloads = new InMemoryArtifactPayloadStore();
            this.stagedFiles = new StagedFileService(
                artifactRegistry, artifactPayloads,
                new io.github.jaeseongs95.opermand.app.artifact.ArtifactImporter(artifactRegistry, artifactPayloads, DIGESTER, CLOCK),
                maintenanceStore, (spec, id) -> intake.submit(spec, id).id(), journal, StagingTimes.defaults(),
                new ArtifactUuidGenerator(new SecureRandom()), idGen, DIGESTER, CLOCK
            ) {
                @Override
                public StagedPlacement place(StagedPlacementRequest request) {
                    if (refuseNextPlacement.get()) {
                        return new StagedPlacement.Refused(ArtifactRefusal.of(new ArtifactReservation.DiskSpaceInsufficient(100L, 10L, 10L)));
                    }
                    return super.place(request);
                }
            };
            DirectTransferService directTransfers = new DirectTransferService(
                artifactRegistry, artifactPayloads, maintenanceStore, currentTargets, platforms,
                StagingTimes.defaults(), DIGESTER, idGen, CLOCK, (spec, id) -> intake.submit(spec, id).id(), journal
            ) {
                @Override
                public DirectBegin beginUpload(
                    OwnerId owner, RequestKey operationKey, TargetId targetId, TargetRevision expectedRevision,
                    RemotePath remotePath, FileName fileName, long sizeBytes, Digest expectedSha256,
                    OverwriteMode overwrite, Elevation elevation, UploadProtocol protocol
                ) {
                    if (refuseNextDirectBegin.get()) {
                        return new DirectBegin.Refused(ArtifactRefusal.of(new ArtifactReservation.DiskSpaceInsufficient(100L, 10L, 10L)));
                    }
                    return super.beginUpload(owner, operationKey, targetId, expectedRevision, remotePath, fileName, sizeBytes, expectedSha256, overwrite, elevation, protocol);
                }
            };
            OperationViewPresenter presenter = new OperationViewPresenter(
                configuredTargets, targetSource, (_, _) -> new PathPolicyDecision.NotApplicable(),
                artifactRegistry, new EmptyOutputManifestStore(), new EmptyOutputPayloadStore(), journal, CLOCK,
                fixedProvider(null), fixedProvider(configuredBackend)
            );
            PublicToolDefinitions defs = useExtendedCtor
                ? new PublicToolDefinitions(
                    new McpToolCatalog(json, new CardResource(), SourceOffer.resolve("", "3.0.1")),
                    new McpEnvelopeFormatter(json, new ResultPresenter(new HttpStatusTable())),
                    presenter,
                    new ArtifactChunkCodec(),
                    json,
                    configuredTargets,
                    currentTargets,
                    platforms,
                    intake,
                    operations,
                    journal,
                    reconciliation,
                    sourcePlans,
                    stagedFiles,
                    directTransfers,
                    desktopLeases,
                    idGen,
                    DIGESTER,
                    fixedProvider(configuredBackend),
                    desktopMcpPortProvider
                )
                : new PublicToolDefinitions(
                    new McpToolCatalog(json, new CardResource(), SourceOffer.resolve("", "3.0.1")),
                    new McpEnvelopeFormatter(json, new ResultPresenter(new HttpStatusTable())),
                    presenter,
                    new ArtifactChunkCodec(),
                    json,
                    configuredTargets,
                    currentTargets,
                    platforms,
                    intake,
                    operations,
                    journal,
                    reconciliation,
                    sourcePlans,
                    stagedFiles,
                    directTransfers,
                    desktopLeases,
                    idGen,
                    DIGESTER,
                    fixedProvider(configuredBackend)
                );
            this.tools = defs.tools();
            Map<String, SyncToolSpecification> map = new LinkedHashMap<>();
            for (SyncToolSpecification spec : defs.specifications(mcpJson)) {
                map.put(spec.tool().name(), spec);
            }
            this.specs = map;
        }
    }

    static List<McpTool> registeredPublicTools() {
        PublicToolDefinitionsTest holder = new PublicToolDefinitionsTest();
        try {
            return holder.new Fixture(List.of(resolvedTarget("default", TargetOs.LINUX, true, new DesktopSettings.NoDesktop()))).tools;
        } finally {
            holder.closeSchedulers();
        }
    }

    private static ResolvedTarget resolvedTarget(String id, TargetOs os, boolean withSourceRuntime, DesktopSettings desktop) {
        ConnectionProfile ro = new ConnectionProfile("127.0.0.1", 22, "ops",
            Setting.given("SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"),
            Setting.unset(), AuthMethod.KEY, Setting.given("key-ref"),
            os == TargetOs.LINUX ? Setting.given("/home/ops") : Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY);
        ConnectionProfile rw = new ConnectionProfile("127.0.0.1", 22, "ops",
            Setting.given("SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"),
            Setting.unset(), AuthMethod.KEY, Setting.given("key-ref"),
            os == TargetOs.LINUX ? Setting.given("/home/ops") : Setting.unset(), AccessMode.READ_WRITE, TtyMode.NO_TTY);
        WindowsRuntime winRt = os == TargetOs.WINDOWS && withSourceRuntime
            ? new WindowsRuntime(Setting.given(new WindowsDirectory("C:\\Temp")), Setting.given(new WindowsPythonExecutable("C:\\Python312\\python.exe")))
            : WindowsRuntime.none();
        Setting<PosixPythonExecutable> posixPy = os == TargetOs.LINUX && withSourceRuntime
            ? Setting.given(PosixPythonExecutable.DEFAULT)
            : Setting.unset();
        Target target = new Target(
            new TargetId(id), new TargetDisplayName(id), new ProfileAlias("ro"), new ProfileAlias("rw"), new ProfileAlias("rev1"),
            Toggle.ON, os, winRt, posixPy, new CapacityOverride.Inherited(), new CapacityOverride.Inherited(), desktop
        );
        return ResolvedTarget.of(target, ro, rw, DIGESTER);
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
            public boolean deniesName(io.github.jaeseongs95.opermand.domain.command.TargetRule rule, CommandText command) {
                return false;
            }

            @Override
            public PreparedCommand prepareCommand(CommandText command, WorkingDirectory workdir) {
                return new PreparedCommand(command.value(), io.github.jaeseongs95.opermand.app.remote.StdinBytes.none(), io.github.jaeseongs95.opermand.app.remote.CommandKind.COMMAND);
            }

            @Override
            public PreparedCommand prepareSource(SourceText source, SourceArguments arguments, WorkingDirectory workingDirectory, SourceRuntime runtime, Elevation elevation) {
                return new PreparedCommand("python3 -", new io.github.jaeseongs95.opermand.app.remote.StdinBytes(source.value().getBytes(StandardCharsets.UTF_8)), io.github.jaeseongs95.opermand.app.remote.CommandKind.SOURCE);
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
                if (value == null) {
                    throw new IllegalStateException("absent");
                }
                return value;
            }

            @Override
            public @NonNull T getObject(Object @NonNull ... args) {
                return getObject();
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
        final Map<OperationId, Operation> byId = new ConcurrentHashMap<>();

        @Override
        public JournalInsert accept(NewOperation spec, Admission admission) {
            return accept(spec, admission, new OperationId(String.format("%048x", byId.size() + 1)), NOW, () -> { });
        }

        @Override
        public JournalInsert accept(NewOperation spec, Admission admission, OperationId id, Instant at, Runnable beforeInsert) {
            Optional<Operation> existing = findByRequestKey(spec.requestKey());
            if (existing.isPresent()) {
                return new JournalInsert.Existing(existing.get());
            }
            beforeInsert.run();
            Operation created = Operation.admit(spec, id, at, admission);
            byId.put(id, created);
            return new JournalInsert.Inserted(created);
        }

        @Override
        public Optional<Operation> find(OperationId id) {
            return Optional.ofNullable(byId.get(id));
        }

        @Override
        public Optional<Operation> findByRequestKey(RequestKey key) {
            return byId.values().stream().filter(op -> op.requestKey().equals(key)).findFirst();
        }

        @Override
        public Operation save(Operation next, long expectedVersion) {
            byId.put(next.id(), next);
            return next;
        }

        @Override
        public Operation save(Operation next, long expectedVersion, Runnable beforeWrite) {
            beforeWrite.run();
            return save(next, expectedVersion);
        }

        @Override
        public List<OperationEvent> events(OperationId id) {
            return List.of();
        }
    }

    private static final class InMemoryLeaseStore implements DesktopLeaseStore {
        private final Map<String, DesktopLeaseRecord> bySession = new ConcurrentHashMap<>();

        @Override
        public Optional<DesktopLeaseRecord> findByOperationKey(RequestKey operationKey) {
            return bySession.values().stream().filter(r -> r.operationKey().equals(operationKey)).findFirst();
        }

        @Override
        public Optional<DesktopLeaseRecord> findBySessionId(String sessionId) {
            return Optional.ofNullable(bySession.get(sessionId));
        }

        @Override
        public void insert(DesktopLeaseRecord record) {
            bySession.put(record.sessionId(), record);
        }

        @Override
        public boolean closeIfOpen(String sessionId, long expectedVersion, Instant closedAt) {
            DesktopLeaseRecord cur = bySession.get(sessionId);
            if (cur == null || cur.state() != DesktopLeaseState.OPEN || cur.version() != expectedVersion) {
                return false;
            }
            bySession.put(sessionId, new DesktopLeaseRecord(
                cur.sessionId(), cur.operationKey(), cur.inputDigest(), cur.targetId(),
                cur.targetRevision(), cur.backend(), cur.epoch(), DesktopLeaseState.CLOSED,
                cur.openedAt(), cur.expiresAt(), closedAt, cur.version() + 1L, cur.owner()
            ));
            return true;
        }

        @Override
        public boolean expireIfOpen(String sessionId, long expectedVersion, Instant expiredAt) {
            DesktopLeaseRecord cur = bySession.get(sessionId);
            if (cur == null || cur.state() != DesktopLeaseState.OPEN || cur.version() != expectedVersion) {
                return false;
            }
            bySession.put(sessionId, new DesktopLeaseRecord(
                cur.sessionId(), cur.operationKey(), cur.inputDigest(), cur.targetId(),
                cur.targetRevision(), cur.backend(), cur.epoch(), DesktopLeaseState.EXPIRED,
                cur.openedAt(), cur.expiresAt(), expiredAt, cur.version() + 1L, cur.owner()
            ));
            return true;
        }

        @Override
        public int expireAllOpen(Instant expiredAt) {
            int count = 0;
            for (DesktopLeaseRecord r : List.copyOf(bySession.values())) {
                if (expireIfOpen(r.sessionId(), r.version(), expiredAt)) {
                    count++;
                }
            }
            return count;
        }

        @Override
        public List<DesktopLeaseRecord> listOpen() {
            return bySession.values().stream().filter(r -> r.state() == DesktopLeaseState.OPEN).toList();
        }

        @Override
        public long countOpen() {
            return listOpen().size();
        }
    }

    private static final class InMemoryArtifactRegistry implements ArtifactRegistry {
        private final AtomicInteger seq = new AtomicInteger(1);
        private final Map<ArtifactId, ArtifactRecord> records = new ConcurrentHashMap<>();
        private final Map<ArtifactId, List<ChunkDigest>> chunkLists = new ConcurrentHashMap<>();
        private final Map<ArtifactId, List<StagedAction>> actionLists = new ConcurrentHashMap<>();

        @Override
        public ArtifactReservation reserve(ArtifactSpec spec, Instant at, DiskCheck disk) {
            ArtifactId id = new ArtifactId(String.format("%048x", seq.getAndIncrement()));
            ArtifactRecord rec = new ArtifactRecord(
                id, spec, ArtifactState.STAGING, 0L, 0, new ContentDigest.Pending(),
                new ArtifactSubmission.NotSubmitted(), new io.github.jaeseongs95.opermand.app.artifact.ArtifactProvenance.NoProvenance(),
                new ConsumeState.NotConsumed(), 1L, at, at.plus(spec.timeToLive())
            );
            records.put(id, rec);
            chunkLists.put(id, new ArrayList<>());
            actionLists.put(id, new ArrayList<>());
            return new ArtifactReservation.Reserved(id);
        }

        @Override
        public ArtifactRecord append(ArtifactId id, int chunkNo, ChunkDigest chunk) {
            ArtifactRecord cur = records.get(id);
            chunkLists.get(id).add(chunk);
            ArtifactRecord next = new ArtifactRecord(cur.id(), cur.spec(), cur.state(), cur.receivedBytes() + chunk.sizeBytes(),
                cur.chunkCount() + 1, cur.content(), cur.submission(), cur.provenance(), cur.consumption(),
                cur.version() + 1L, cur.createdAt(), cur.expiresAt());
            records.put(id, next);
            return next;
        }

        @Override
        public ArtifactRecord markReady(ArtifactId id, Digest sha256) {
            ArtifactRecord cur = records.get(id);
            ArtifactRecord next = new ArtifactRecord(cur.id(), cur.spec(), ArtifactState.READY, cur.receivedBytes(),
                cur.chunkCount(), new ContentDigest.Sealed(sha256), cur.submission(), cur.provenance(), cur.consumption(),
                cur.version() + 1L, cur.createdAt(), cur.expiresAt());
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
            return records.values().stream()
                .filter(r -> r.spec().origin() instanceof ArtifactOrigin.Staged s && s.publicUuid().equals(publicUuid))
                .findFirst();
        }

        @Override
        public Optional<ArtifactRecord> findStagedByKey(OwnerId owner, String operationKey) {
            return records.values().stream()
                .filter(r -> r.spec().origin() instanceof ArtifactOrigin.Staged s && s.owner().equals(owner) && s.operationKey().equals(operationKey))
                .findFirst();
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
            ArtifactRecord cur = records.get(id);
            ArtifactRecord next = new ArtifactRecord(cur.id(), cur.spec(), cur.state(), cur.receivedBytes(), cur.chunkCount(),
                cur.content(), new ArtifactSubmission.SubmittedAs(operationId), cur.provenance(), cur.consumption(),
                cur.version() + 1L, cur.createdAt(), cur.expiresAt());
            records.put(id, next);
            return next;
        }

        @Override
        public ArtifactRecord attachDownload(ArtifactId id, OperationId operationId) {
            return records.get(id);
        }

        @Override
        public ArtifactRecord unpin(ArtifactId id, UnpinReason reason) {
            return records.get(id);
        }

        @Override
        public ArtifactRecord beginConsume(ArtifactId id, ConsumeReason reason) {
            ArtifactRecord cur = records.get(id);
            ArtifactRecord next = new ArtifactRecord(cur.id(), cur.spec(), ArtifactState.CONSUMING, cur.receivedBytes(), cur.chunkCount(),
                cur.content(), cur.submission(), cur.provenance(), new ConsumeState.Consuming(reason),
                cur.version() + 1L, cur.createdAt(), cur.expiresAt());
            records.put(id, next);
            return next;
        }

        @Override
        public ArtifactRecord completeConsume(ArtifactId id, ConsumeReason reason) {
            ArtifactRecord cur = records.get(id);
            ArtifactRecord next = new ArtifactRecord(cur.id(), cur.spec(), ArtifactState.CONSUMED, cur.receivedBytes(), cur.chunkCount(),
                cur.content(), cur.submission(), cur.provenance(), new ConsumeState.ConsumedBecause(reason),
                cur.version() + 1L, cur.createdAt(), cur.expiresAt());
            records.put(id, next);
            return next;
        }

        @Override
        public List<ArtifactRecord> consuming() {
            return List.of();
        }

        @Override
        public ArtifactRecord beginDelete(ArtifactId id) {
            return records.get(id);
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
            actionLists.computeIfAbsent(action.artifactId(), _ -> new ArrayList<>()).add(action);
        }

        @Override
        public List<StagedAction> actions(ArtifactId id) {
            return actionLists.getOrDefault(id, List.of());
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

    private static final class EmptyOutputManifestStore implements OutputManifestStore {
        @Override
        public OutputLookup find(io.github.jaeseongs95.opermand.app.output.OutputId id, Instant now) {
            throw new UnsupportedOperationException();
        }

        @Override
        public OutputReservation reserve(OutputBinding binding, long expectedBytes, Instant at, DiskSpace disk) {
            throw new UnsupportedOperationException();
        }

        @Override
        public OutputManifest recordStream(io.github.jaeseongs95.opermand.app.output.OutputId id, io.github.jaeseongs95.opermand.app.output.StreamInfo stream) {
            throw new UnsupportedOperationException();
        }

        @Override
        public OutputManifest markReady(io.github.jaeseongs95.opermand.app.output.OutputId id, io.github.jaeseongs95.opermand.app.output.OutputFormats formats, long sizeBytes) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void markUnavailable(io.github.jaeseongs95.opermand.app.output.OutputId id, Instant expiresAt, RetainedBytes retained) {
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
        public void delete(io.github.jaeseongs95.opermand.app.output.OutputId id) {
        }
    }

    private static final class EmptyOutputPayloadStore implements OutputPayloadStore {
        @Override
        public long append(io.github.jaeseongs95.opermand.app.output.OutputId id, StreamFrame frame) {
            throw new UnsupportedOperationException();
        }

        @Override
        public io.github.jaeseongs95.opermand.app.output.OutputFormats finish(io.github.jaeseongs95.opermand.app.output.OutputId id, byte[] json, byte[] text) {
            throw new UnsupportedOperationException();
        }

        @Override
        public PayloadRead openFormat(io.github.jaeseongs95.opermand.app.output.OutputId id, OutputFormat format, FormatSpan span) {
            return new PayloadRead(Channels.newChannel(new ByteArrayInputStream(new byte[0])), 0L);
        }

        @Override
        public PayloadRead openStream(io.github.jaeseongs95.opermand.app.output.OutputId id) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Digest streamDigest(io.github.jaeseongs95.opermand.app.output.OutputId id) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void delete(io.github.jaeseongs95.opermand.app.output.OutputId id) {
        }

        @Override
        public long retainedBytes(io.github.jaeseongs95.opermand.app.output.OutputId id) {
            return 0L;
        }

        @Override
        public void quarantine(io.github.jaeseongs95.opermand.app.output.OutputId id) {
        }

        @Override
        public Set<io.github.jaeseongs95.opermand.app.output.OutputId> stored() {
            return Set.of();
        }

        @Override
        public DiskSpace usable() {
            return new DiskSpace(10_000_000L);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1183")
    @Test
    @DisplayName("ObserveMcpTool cancels CancelSource and restores interrupt flag on wait interruption, and rejects timeout")
    void observeMcpToolPropagatesCancelOnInterruptAndTimeout() {
        ResolvedTarget linuxDefault = resolvedTarget("default", TargetOs.LINUX, true, new DesktopSettings.NoDesktop());
        Fixture f = new Fixture(List.of(linuxDefault));
        String revHex = linuxDefault.revision().hex();
        try {
            var auth = org.springframework.security.authentication.UsernamePasswordAuthenticationToken.authenticated(
                new OwnerId("mcp:observer"), null, List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_MCP"))
            );
            var ctx = org.springframework.security.core.context.SecurityContextHolder.createEmptyContext();
            ctx.setAuthentication(auth);
            org.springframework.security.core.context.SecurityContextHolder.setContext(ctx);

            CallToolResult created = invoke(f.specs, "submit", Map.of(
                "kind", "command",
                "operationKey", "obs-cancel-timeout-key-01",
                "target", "default",
                "expectedTargetRevision", revHex,
                "command", "uname -a"
            ));
            assertThat(created.isError()).isFalse();
            String opId = textJson(created).path("data").path("id").asString();

            // (a) Interrupt path: cancels CancelSource and restores thread interrupt flag
            java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean();
            f.nextObserveHook.set(cancel -> {
                cancel.onCancel(() -> cancelled.set(true));
                return new CompletableFuture<>();
            });
            Thread.currentThread().interrupt();
            try {
                CallToolResult res = invoke(f.specs, "observe", Map.of("id", opId, "waitMs", 5000));
                assertError(res, "REQUEST_REFUSED");
                assertThat(Thread.currentThread().isInterrupted()).isTrue();
                assertThat(cancelled.get()).isTrue();
            } finally {
                Thread.interrupted();
            }

            // (b) Timeout path (synthetic, 0ms): cancels CancelSource and returns REQUEST_REFUSED
            java.util.concurrent.atomic.AtomicBoolean timeoutCancelled = new java.util.concurrent.atomic.AtomicBoolean();
            f.nextObserveHook.set(cancel -> {
                cancel.onCancel(() -> timeoutCancelled.set(true));
                return new CompletableFuture<>() {
                    @Override
                    public Observation get(long timeout, java.util.concurrent.TimeUnit unit)
                        throws java.util.concurrent.TimeoutException {
                        throw new java.util.concurrent.TimeoutException("synthetic-timeout");
                    }
                };
            });
            CallToolResult timeoutRes = invoke(f.specs, "observe", Map.of("id", opId, "waitMs", 5000));
            assertError(timeoutRes, "REQUEST_REFUSED");
            assertThat(timeoutCancelled.get()).isTrue();
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
    }
}
