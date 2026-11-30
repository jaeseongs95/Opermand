package io.github.jaeseongs95.opermand.web.presentation;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactDestination;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactOrigin;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRecord;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRegistry;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactState;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactSubmission;
import io.github.jaeseongs95.opermand.app.artifact.ChunkDigest;
import io.github.jaeseongs95.opermand.app.artifact.ConsumeReason;
import io.github.jaeseongs95.opermand.app.artifact.ConsumeState;
import io.github.jaeseongs95.opermand.app.artifact.ContentDigest;
import io.github.jaeseongs95.opermand.app.artifact.StagedAction;
import io.github.jaeseongs95.opermand.app.artifact.StagedActionKind;
import io.github.jaeseongs95.opermand.app.artifact.StagedActionState;
import io.github.jaeseongs95.opermand.app.capacity.ConfiguredTargets;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseBackend;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseRecord;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseState;
import io.github.jaeseongs95.opermand.app.file.DirectTransferService;
import io.github.jaeseongs95.opermand.app.file.StagedFileView;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.app.output.FormatSpan;
import io.github.jaeseongs95.opermand.app.output.OutputFormat;
import io.github.jaeseongs95.opermand.app.output.OutputManifest;
import io.github.jaeseongs95.opermand.app.output.OutputManifestStore;
import io.github.jaeseongs95.opermand.app.output.OutputPayloadStore;
import io.github.jaeseongs95.opermand.app.output.OutputState;
import io.github.jaeseongs95.opermand.app.output.StreamInfo;
import io.github.jaeseongs95.opermand.app.remote.FilePathPolicy;
import io.github.jaeseongs95.opermand.app.remote.PathPolicyDecision;
import io.github.jaeseongs95.opermand.app.storage.PayloadRead;
import io.github.jaeseongs95.opermand.app.target.TargetSource;
import io.github.jaeseongs95.opermand.domain.contract.ApprovalData;
import io.github.jaeseongs95.opermand.domain.contract.ApprovalModeWire;
import io.github.jaeseongs95.opermand.domain.contract.ArtifactSummary;
import io.github.jaeseongs95.opermand.domain.contract.CloseData;
import io.github.jaeseongs95.opermand.domain.contract.CommandShellWire;
import io.github.jaeseongs95.opermand.domain.contract.DesktopSessionStateWire;
import io.github.jaeseongs95.opermand.domain.contract.Diagnostic;
import io.github.jaeseongs95.opermand.domain.contract.DiagnosticOriginWire;
import io.github.jaeseongs95.opermand.domain.contract.ExecutionData;
import io.github.jaeseongs95.opermand.domain.contract.ExecutionPhaseWire;
import io.github.jaeseongs95.opermand.domain.contract.ExecutionReasonWire;
import io.github.jaeseongs95.opermand.domain.contract.FileAccessModeWire;
import io.github.jaeseongs95.opermand.domain.contract.FilePlacementWire;
import io.github.jaeseongs95.opermand.domain.contract.FilePolicyData;
import io.github.jaeseongs95.opermand.domain.contract.FilesActionWire;
import io.github.jaeseongs95.opermand.domain.contract.FilesData;
import io.github.jaeseongs95.opermand.domain.contract.GuiActionWire;
import io.github.jaeseongs95.opermand.domain.contract.GuiBackendWire;
import io.github.jaeseongs95.opermand.domain.contract.GuiDescriptor;
import io.github.jaeseongs95.opermand.domain.contract.GuiLifecycleWire;
import io.github.jaeseongs95.opermand.domain.contract.GuiStatusWire;
import io.github.jaeseongs95.opermand.domain.contract.LimitsData;
import io.github.jaeseongs95.opermand.domain.contract.OperationData;
import io.github.jaeseongs95.opermand.domain.contract.OperationKindWire;
import io.github.jaeseongs95.opermand.domain.contract.OutputPage;
import io.github.jaeseongs95.opermand.domain.contract.OutputReference;
import io.github.jaeseongs95.opermand.domain.contract.OutputReferenceStateWire;
import io.github.jaeseongs95.opermand.domain.contract.OutputStateWire;
import io.github.jaeseongs95.opermand.domain.contract.PlatformWire;
import io.github.jaeseongs95.opermand.domain.contract.RemoteCleanupWire;
import io.github.jaeseongs95.opermand.domain.contract.RemoteOutcomeWire;
import io.github.jaeseongs95.opermand.domain.contract.RemoteStateWire;
import io.github.jaeseongs95.opermand.domain.contract.SessionData;
import io.github.jaeseongs95.opermand.domain.contract.SignalDeliveryWire;
import io.github.jaeseongs95.opermand.domain.contract.StagedFile;
import io.github.jaeseongs95.opermand.domain.contract.StagedFileStateWire;
import io.github.jaeseongs95.opermand.domain.contract.StagedOperation;
import io.github.jaeseongs95.opermand.domain.contract.StagedOperationStateWire;
import java.util.regex.Pattern;

import io.github.jaeseongs95.opermand.domain.contract.StreamMetadata;
import io.github.jaeseongs95.opermand.domain.contract.TargetCapabilitiesData;
import io.github.jaeseongs95.opermand.domain.contract.TargetData;
import io.github.jaeseongs95.opermand.domain.contract.TargetsData;
import io.github.jaeseongs95.opermand.domain.contract.TransferData;
import io.github.jaeseongs95.opermand.domain.contract.TransferStateWire;
import io.github.jaeseongs95.opermand.domain.contract.TransferStatus;
import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.operation.ApprovalMode;
import io.github.jaeseongs95.opermand.domain.operation.AuditState;
import io.github.jaeseongs95.opermand.domain.operation.CaptureState;
import io.github.jaeseongs95.opermand.domain.operation.CleanupState;
import io.github.jaeseongs95.opermand.domain.operation.CommandInput;
import io.github.jaeseongs95.opermand.domain.operation.CompletionEvidence;
import io.github.jaeseongs95.opermand.domain.operation.Deadline;
import io.github.jaeseongs95.opermand.domain.operation.DecisionKind;
import io.github.jaeseongs95.opermand.domain.operation.DecisionRecord;
import io.github.jaeseongs95.opermand.domain.operation.DownloadInput;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionOutcome;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionReason;
import io.github.jaeseongs95.opermand.domain.operation.ExitStatus;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OperationKind;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.operation.OutcomeCertainty;
import io.github.jaeseongs95.opermand.domain.operation.ReconciledAs;
import io.github.jaeseongs95.opermand.domain.operation.Reconciliation;
import io.github.jaeseongs95.opermand.domain.operation.ReconciliationEvidence;
import io.github.jaeseongs95.opermand.domain.operation.RecordedResult;
import io.github.jaeseongs95.opermand.domain.operation.RemoteState;
import io.github.jaeseongs95.opermand.domain.operation.ResultFlag;
import io.github.jaeseongs95.opermand.domain.operation.Settlement;
import io.github.jaeseongs95.opermand.domain.operation.SignalDelivery;
import io.github.jaeseongs95.opermand.domain.operation.SourceInput;
import io.github.jaeseongs95.opermand.domain.operation.StreamCapture;
import io.github.jaeseongs95.opermand.domain.operation.TimeoutMs;
import io.github.jaeseongs95.opermand.domain.operation.Truncation;
import io.github.jaeseongs95.opermand.domain.operation.UploadInput;
import io.github.jaeseongs95.opermand.domain.target.CommandShell;
import io.github.jaeseongs95.opermand.domain.target.DesktopSettings;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.domain.target.TargetCapabilities;
import io.github.jaeseongs95.opermand.domain.target.TargetLookup;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.domain.text.SourceText;
import io.github.jaeseongs95.opermand.web.security.WebSecuritySettings;

/**
 * Shared Contract 3.0 view presenter converting domain/app aggregates into wire DTOs and admin API views without
 * introducing cycles between {@code web.mcp} and {@code web.admin} ({@code A-CYCLE}).
 */
@Component
public class OperationViewPresenter {

    public static final int OUTPUT_PAGE_BYTES = 16 * 1024;
    public static final long MAX_WAIT_MS = 60_000L;
    private static final String DEFAULT_APPROVAL_ORIGIN = "https://127.0.0.1:39125";
    private static final long DESKTOP_IDLE_TIMEOUT_MS = 15 * 60 * 1000L;
    private static final Pattern OPERATION_KEY_PATTERN = Pattern.compile("^[A-Za-z0-9_.:-]{16,128}$");

    private final ConfiguredTargets configuredTargets;
    private final TargetSource targetSource;
    private final FilePathPolicy filePathPolicy;
    private final ArtifactRegistry artifactRegistry;
    private final OutputManifestStore outputManifests;
    private final OutputPayloadStore outputPayloads;
    private final OperationJournal operationJournal;
    private final Clock clock;
    private final WebSecuritySettings securitySettings;
    private final DesktopLeaseBackend desktopBackend;

    @Autowired
    public OperationViewPresenter(
        ConfiguredTargets configuredTargets,
        TargetSource targetSource,
        FilePathPolicy filePathPolicy,
        ArtifactRegistry artifactRegistry,
        OutputManifestStore outputManifests,
        OutputPayloadStore outputPayloads,
        OperationJournal operationJournal,
        Clock clock,
        ObjectProvider<WebSecuritySettings> securitySettings,
        ObjectProvider<DesktopLeaseBackend> desktopBackend
    ) {
        this.configuredTargets = Objects.requireNonNull(configuredTargets, "configuredTargets");
        this.targetSource = Objects.requireNonNull(targetSource, "targetSource");
        this.filePathPolicy = Objects.requireNonNull(filePathPolicy, "filePathPolicy");
        this.artifactRegistry = Objects.requireNonNull(artifactRegistry, "artifactRegistry");
        this.outputManifests = Objects.requireNonNull(outputManifests, "outputManifests");
        this.outputPayloads = Objects.requireNonNull(outputPayloads, "outputPayloads");
        this.operationJournal = Objects.requireNonNull(operationJournal, "operationJournal");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.securitySettings = securitySettings.getIfAvailable();
        this.desktopBackend = desktopBackend.getIfAvailable();
    }

    /** Builds Contract 3.0 {@link TargetsData} for MCP {@code targets} and Admin target listings. */
    public TargetsData presentTargets() {
        List<Target> entries = configuredTargets.entries();
        String defaultId = resolveDefaultTarget(entries);
        List<TargetData> presented = new ArrayList<>(entries.size());
        for (Target target : entries) {
            presented.add(presentTarget(target, target.id().value().equals(defaultId)));
        }
        String adminOrigin = securitySettings != null && !securitySettings.adminOrigin().isBlank()
            ? securitySettings.adminOrigin() : DEFAULT_APPROVAL_ORIGIN;
        LimitsData limits = new LimitsData(
            CommandText.MAX_BYTES,
            SourceText.MAX_BYTES,
            UploadInput.MAX_BYTES,
            ChunkDigest.MAX_CHUNK_BYTES,
            OUTPUT_PAGE_BYTES,
            MAX_WAIT_MS
        );
        return new TargetsData(presented, defaultId, limits, ApprovalData.of(adminOrigin));
    }

    private String resolveDefaultTarget(List<Target> entries) {
        if (entries.isEmpty()) {
            return null;
        }
        if (entries.size() == 1) {
            return entries.getFirst().id().value();
        }
        return entries.stream()
            .filter(t -> "default".equals(t.id().value()))
            .findFirst()
            .map(t -> t.id().value())
            .orElse(null);
    }

    private TargetData presentTarget(Target target, boolean isDefault) {
        TargetLookup lookup = targetSource.lookup(target.id());
        String revision = switch (lookup) {
            case TargetLookup.Found f -> f.target().revision().hex();
            case TargetLookup.Disabled ignored -> null;
            case TargetLookup.NotRegistered n -> null;
        };
        PlatformWire platform = target.os() == TargetOs.WINDOWS ? PlatformWire.WINDOWS : PlatformWire.LINUX;
        TargetCapabilities caps = target.capabilities();
        TargetCapabilitiesData capsData = new TargetCapabilitiesData(
            caps.commandShell() == CommandShell.WINDOWS_POWERSHELL_5_1 ? CommandShellWire.WINDOWS_POWERSHELL_5_1 : CommandShellWire.POSIX,
            caps.fileTransfer(),
            caps.elevatedFileTransfer(),
            caps.pythonSource(),
            caps.agentCli(),
            caps.commandNameApproval(),
            desktopBackend != null && !(target.desktop() instanceof DesktopSettings.NoDesktop)
        );
        GuiDescriptor gui = presentGui(target.desktop());
        FilePolicyData filePolicy = presentFilePolicy(target);
        return new TargetData(
            target.id().value(),
            target.displayName().value(),
            target.isEnabled(),
            isDefault,
            revision,
            platform,
            capsData,
            gui,
            filePolicy
        );
    }

    private GuiDescriptor presentGui(DesktopSettings desktop) {
        if (desktopBackend == null) {
            return null;
        }
        return switch (desktop) {
            case DesktopSettings.NoDesktop ignored -> new GuiDescriptor(false, null, null, GuiStatusWire.DISABLED, null, List.of(), false);
            case DesktopSettings.AttachedRfb rfb -> new GuiDescriptor(
                rfb.enabled().isOn(),
                GuiBackendWire.RFB,
                GuiLifecycleWire.ATTACHED,
                rfb.enabled().isOn() ? GuiStatusWire.CONFIGURED : GuiStatusWire.DISABLED,
                null,
                List.of(GuiActionWire.OBSERVE, GuiActionWire.POINTER, GuiActionWire.KEY, GuiActionWire.TEXT),
                false
            );
            case DesktopSettings.ManagedXvnc xvnc -> new GuiDescriptor(
                xvnc.enabled().isOn(),
                GuiBackendWire.XVNC,
                GuiLifecycleWire.MANAGED,
                xvnc.enabled().isOn() ? GuiStatusWire.CONFIGURED : GuiStatusWire.DISABLED,
                null,
                List.of(GuiActionWire.OBSERVE, GuiActionWire.POINTER, GuiActionWire.KEY, GuiActionWire.TEXT),
                false
            );
            case DesktopSettings.Rdp rdp -> new GuiDescriptor(
                rdp.enabled().isOn(),
                GuiBackendWire.RDP,
                GuiLifecycleWire.MANAGED,
                rdp.enabled().isOn() ? GuiStatusWire.CONFIGURED : GuiStatusWire.DISABLED,
                null,
                List.of(GuiActionWire.OBSERVE, GuiActionWire.POINTER, GuiActionWire.KEY, GuiActionWire.TEXT),
                false
            );
        };
    }

    private FilePolicyData presentFilePolicy(Target target) {
        if (filePathPolicy == null) {
            return FilePolicyData.of(false, false, FileAccessModeWire.SSH_ACCOUNT_PERMISSIONS, null, null);
        }
        PathPolicyDecision decision = filePathPolicy.decide(target.id(), null);
        return switch (decision) {
            case PathPolicyDecision.Unconfirmed ignored ->
                FilePolicyData.of(false, false, FileAccessModeWire.SSH_ACCOUNT_PERMISSIONS, null, null);
            case PathPolicyDecision.NotApplicable ignored ->
                FilePolicyData.of(false, false, FileAccessModeWire.SSH_ACCOUNT_PERMISSIONS, null, null);
            case PathPolicyDecision.Enforce enforce ->
                FilePolicyData.of(false, false, FileAccessModeWire.CONFIGURED_ROOT, enforce.allowedRoot().value(), null);
            case PathPolicyDecision.Bypass ignored ->
                FilePolicyData.of(true, true, FileAccessModeWire.TEST_SERVER_BYPASS, null, null);
        };
    }

    /** Converts an {@link Operation} into strict Contract 3.0 {@link OperationData}. */
    public OperationData presentOperation(Operation op, boolean waitTimedOut, OutputPage outputPage) {
        Objects.requireNonNull(op, "op");
        Instant now = clock.instant();
        String opKey = OPERATION_KEY_PATTERN.matcher(op.requestKey().value()).matches() ? op.requestKey().value() : null;
        OperationKindWire kindWire = toKindWire(op.kind());
        ApprovalModeWire approvalMode = switch (op.approvalMode()) {
            case OWNER -> ApprovalModeWire.OWNER;
            case AUTOMATIC -> ApprovalModeWire.AUTOMATIC;
            case NOT_DECIDED -> null;
        };
        Long expiresAt = op.expiry() instanceof Deadline.At at ? at.instant().toEpochMilli() : null;
        Settlement settlement = op.settlement();
        Long finishedAt = settlement instanceof Settlement.Settled s ? s.finishedAt().toEpochMilli() : null;
        Boolean failed = computeFailed(op);
        String failureCode = computeFailureCode(op);
        RemoteOutcomeWire remoteOutcome = settlement instanceof Settlement.Settled s ? toRemoteOutcome(s.certainty()) : null;
        Diagnostic diagnostic = computeDiagnostic(op);
        RemoteCleanupWire remoteCleanup = computeRemoteCleanup(op);
        ExecutionData execution = computeExecution(op);
        OutputReference output = presentOutputReference(op, now);
        ArtifactSummary artifact = presentDownloadArtifact(op);
        return new OperationData(
            op.id().value(),
            opKey,
            kindWire,
            op.state(),
            op.targetId().value(),
            op.targetRevision().hex(),
            approvalMode,
            op.createdAt().toEpochMilli(),
            expiresAt,
            finishedAt,
            failed,
            op.audit() == AuditState.FAILED,
            failureCode,
            remoteOutcome,
            null,
            diagnostic,
            remoteCleanup,
            execution,
            output,
            artifact,
            outputPage,
            null,
            waitTimedOut
        );
    }

    /** Presents an admin HTTP operation as a strongly-typed {@link AdminOperationView} record (A-WEB, S4-RC-02). */
    public AdminOperationView presentAdminOperationView(Operation op, boolean waitTimedOut, OutputPage outputPage) {
        Objects.requireNonNull(op, "op");
        String command = op.input() instanceof CommandInput cmd ? cmd.command().value() : null;
        String remotePath = switch (op.input()) {
            case UploadInput up -> up.remotePath().value();
            case DownloadInput dl -> dl.remotePath().value();
            default -> null;
        };
        String fileName = op.input() instanceof UploadInput up ? up.fileName().value() : null;
        AdminOperationView.ReconciliationView reconciliation = op.reconciledAs().map(this::presentReconciliationView).orElse(null);
        if (op.kind() == OperationKind.AGENT_CLI) {
            return new AdminOperationView(
                op.id().value(),
                op.requestKey().value(),
                op.kind().wire(),
                op.state().wire(),
                op.targetId().value(),
                op.targetRevision().hex(),
                null,
                op.createdAt().toEpochMilli(),
                op.expiry() instanceof Deadline.At at ? at.instant().toEpochMilli() : null,
                op.settlement() instanceof Settlement.Settled s ? s.finishedAt().toEpochMilli() : null,
                computeFailed(op),
                op.audit() == AuditState.FAILED,
                computeFailureCode(op),
                op.settlement() instanceof Settlement.Settled s ? toRemoteOutcome(s.certainty()).wire() : null,
                null,
                computeDiagnostic(op),
                null,
                computeExecution(op),
                null,
                null,
                null,
                null,
                waitTimedOut,
                null,
                null,
                null,
                reconciliation
            );
        }
        OperationData data = presentOperation(op, waitTimedOut, outputPage);
        return new AdminOperationView(
            data.id(),
            data.operationKey(),
            data.kind().wire(),
            data.state().wire(),
            data.targetId(),
            data.targetRevision(),
            data.approvalMode() != null ? data.approvalMode().wire() : null,
            data.createdAt(),
            data.expiresAt(),
            data.finishedAt(),
            data.failed(),
            data.auditFailure(),
            data.failureCode(),
            data.remoteOutcome() != null ? data.remoteOutcome().wire() : null,
            data.allowedRoot(),
            data.diagnostic(),
            data.remoteCleanup() != null ? data.remoteCleanup().wire() : null,
            data.execution(),
            data.output(),
            data.artifact(),
            data.outputPage(),
            data.streamPage(),
            data.waitTimedOut(),
            command,
            remotePath,
            fileName,
            reconciliation
        );
    }

    private AdminOperationView.ReconciliationView presentReconciliationView(ReconciledAs rec) {
        return switch (rec.evidence()) {
            case ReconciliationEvidence.Completed c -> new AdminOperationView.ReconciliationView(
                rec.at().toEpochMilli(),
                "completed",
                c.evidence() instanceof CompletionEvidence.OwnerConfirmed ? "owner_confirmed" : "verified"
            );
            case ReconciliationEvidence.Failed ignored -> new AdminOperationView.ReconciliationView(
                rec.at().toEpochMilli(),
                "failed",
                null
            );
            case ReconciliationEvidence.NeverRan ignored -> new AdminOperationView.ReconciliationView(
                rec.at().toEpochMilli(),
                "never_ran",
                null
            );
        };
    }

    /** Presents an admin HTTP operation map, adding {@code reconciliation} when present ({@code S4-RC-02}) or supporting {@code AGENT_CLI}. */
    public Map<String, Object> presentAdminOperation(Operation op, boolean waitTimedOut, OutputPage outputPage) {
        Map<String, Object> map = new LinkedHashMap<>();
        if (op.kind() == OperationKind.AGENT_CLI) {
            map.put("id", op.id().value());
            map.put("operationKey", op.requestKey().value());
            map.put("kind", op.kind().wire());
            map.put("state", op.state().wire());
            map.put("targetId", op.targetId().value());
            map.put("targetRevision", op.targetRevision().hex());
            map.put("createdAt", op.createdAt().toEpochMilli());
            map.put("updatedAt", op.updatedAt().toEpochMilli());
        } else {
            OperationData data = presentOperation(op, waitTimedOut, outputPage);
            map.put("id", data.id());
            map.put("operationKey", data.operationKey());
            map.put("kind", data.kind().wire());
            map.put("state", data.state().wire());
            map.put("targetId", data.targetId());
            map.put("targetRevision", data.targetRevision());
            map.put("approvalMode", data.approvalMode() != null ? data.approvalMode().wire() : null);
            map.put("createdAt", data.createdAt());
            map.put("expiresAt", data.expiresAt());
            map.put("finishedAt", data.finishedAt());
            map.put("failed", data.failed());
            map.put("auditFailure", data.auditFailure());
            map.put("failureCode", data.failureCode());
            map.put("remoteOutcome", data.remoteOutcome() != null ? data.remoteOutcome().wire() : null);
            map.put("allowedRoot", data.allowedRoot());
            map.put("diagnostic", data.diagnostic());
            map.put("remoteCleanup", data.remoteCleanup() != null ? data.remoteCleanup().wire() : null);
            map.put("execution", data.execution());
            map.put("output", data.output());
            map.put("artifact", data.artifact());
            map.put("outputPage", data.outputPage());
            map.put("streamPage", data.streamPage());
            map.put("waitTimedOut", data.waitTimedOut());
        }
        Optional<ReconciledAs> reconciled = op.reconciledAs();
        map.put("reconciliation", reconciled.map(this::presentReconciliation).orElse(null));
        return map;
    }

    private Map<String, Object> presentReconciliation(ReconciledAs rec) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("reconciledAt", rec.at().toEpochMilli());
        switch (rec.evidence()) {
            case ReconciliationEvidence.Completed c -> {
                m.put("outcome", "completed");
                m.put("evidenceKind", c.evidence() instanceof CompletionEvidence.OwnerConfirmed ? "owner_confirmed" : "verified");
            }
            case ReconciliationEvidence.Failed ignored -> {
                m.put("outcome", "failed");
                m.put("evidenceKind", null);
            }
            case ReconciliationEvidence.NeverRan ignored -> {
                m.put("outcome", "never_ran");
                m.put("evidenceKind", null);
            }
        }
        return m;
    }

    /** Reads one {@link OutputPage} for MCP {@code observe(includeOutput=true)} (returns null if output is not yet ready). */
    public OutputPage readObserveOutputPage(Operation op, long cursor, int maxBytes) {
        Objects.requireNonNull(op, "op");
        Instant now = clock.instant();
        Optional<OutputManifest> found = outputManifests.findByOperation(op.id());
        if (found.isEmpty()) {
            return null;
        }
        OutputManifest manifest = found.orElseThrow();
        if (manifest.state() != OutputState.READY || !now.isBefore(manifest.expiresAt())) {
            return null;
        }
        return readOutputPageFromManifest(manifest, cursor, maxBytes);
    }

    /** Reads one {@link OutputPage} for Admin {@code GET /api/outputs/{id}}, throwing when missing/expired/unavailable. */
    public OutputPage readAdminOutputPage(OperationId operationId, long cursor, int maxBytes) {
        Objects.requireNonNull(operationId, "operationId");
        OutputManifest manifest = outputManifests.findByOperation(operationId)
            .orElseThrow(() -> new RequestRefusedException(ArtifactErrorCode.ARTIFACT_NOT_FOUND));
        if (!clock.instant().isBefore(manifest.expiresAt())) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_EXPIRED);
        }
        if (manifest.state() != OutputState.READY) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_NOT_READY);
        }
        return readOutputPageFromManifest(manifest, cursor, maxBytes);
    }

    private OutputPage readOutputPageFromManifest(OutputManifest manifest, long cursor, int maxBytes) {
        if (cursor < 0 || maxBytes < 1 || maxBytes > OUTPUT_PAGE_BYTES) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_INVALID_RANGE);
        }
        FormatSpan span = manifest.formats().spans().get(OutputFormat.TEXT);
        if (span == null) {
            throw new RequestRefusedException(ExecutionErrorCode.OUTPUT_CAPTURE_FAILED);
        }
        long total = span.sizeBytes();
        if (cursor > total) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_INVALID_RANGE);
        }
        int toRead = (int) Math.min(maxBytes, total - cursor);
        byte[] bytes = readFormatRange(manifest.id(), span, cursor, toRead);
        long nextCursor = cursor + bytes.length;
        boolean eof = nextCursor >= total;
        return new OutputPage(
            new String(bytes, StandardCharsets.UTF_8),
            cursor,
            nextCursor,
            bytes.length,
            total,
            span.sha256().hex(),
            eof,
            manifest.expiresAt().toEpochMilli()
        );
    }

    private byte[] readFormatRange(io.github.jaeseongs95.opermand.app.output.OutputId id, FormatSpan span, long cursor, int length) {
        if (length == 0) {
            return new byte[0];
        }
        try (PayloadRead read = outputPayloads.openFormat(id, OutputFormat.TEXT, span)) {
            if (cursor > 0) {
                if (read.channel() instanceof SeekableByteChannel seekable) {
                    seekable.position(cursor);
                } else {
                    skipChannel(read.channel(), cursor);
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream(length);
            ByteBuffer buf = ByteBuffer.allocate(Math.min(16384, length));
            int remaining = length;
            while (remaining > 0) {
                buf.clear();
                if (buf.capacity() > remaining) {
                    buf.limit(remaining);
                }
                int n = read.channel().read(buf);
                if (n <= 0) {
                    break;
                }
                buf.flip();
                out.write(buf.array(), 0, n);
                remaining -= n;
            }
            return out.toByteArray();
        } catch (IOException e) {
            throw new RequestRefusedException(ExecutionErrorCode.OUTPUT_CAPTURE_FAILED, e);
        }
    }

    private void skipChannel(ReadableByteChannel channel, long bytes) throws IOException {
        ByteBuffer scratch = ByteBuffer.allocate((int) Math.min(16384L, bytes));
        long remaining = bytes;
        while (remaining > 0) {
            scratch.clear();
            if (scratch.capacity() > remaining) {
                scratch.limit((int) remaining);
            }
            int n = channel.read(scratch);
            if (n < 0) {
                break;
            }
            remaining -= n;
        }
    }

    /** Presents a staged file and its actions as Contract 3.0 {@link StagedFile}. */
    public StagedFile presentStagedFile(StagedFileView view) {
        Objects.requireNonNull(view, "view");
        ArtifactRecord r = view.artifact();
        if (!(r.spec().origin() instanceof ArtifactOrigin.Staged staged)) {
            throw new IllegalArgumentException("Not a staged artifact");
        }
        StagedFileStateWire state = switch (r.consumption()) {
            case ConsumeState.Consuming ignored -> StagedFileStateWire.CONSUMING;
            case ConsumeState.ConsumedBecause done -> done.reason() == ConsumeReason.MOVED ? StagedFileStateWire.MOVED : StagedFileStateWire.REMOVED;
            case ConsumeState.NotConsumed ignored -> {
                if (r.spec().retention() != io.github.jaeseongs95.opermand.app.artifact.ArtifactRetention.PINNED
                    && !clock.instant().isBefore(r.expiresAt())) {
                    yield StagedFileStateWire.EXPIRED;
                }
                yield switch (r.state()) {
                    case STAGING -> StagedFileStateWire.STAGING;
                    case READY -> StagedFileStateWire.READY;
                    case DELETING -> StagedFileStateWire.CONSUMING;
                    case CONSUMING -> StagedFileStateWire.CONSUMING;
                    case CONSUMED -> StagedFileStateWire.REMOVED;
                };
            }
        };
        String sha256 = r.content() instanceof ContentDigest.Sealed s
            ? s.sha256().hex()
            : (r.spec().expectedSha256() != null ? r.spec().expectedSha256().hex() : "0".repeat(64));
        List<StagedOperation> ops = new ArrayList<>(view.actions().size());
        for (StagedAction a : view.actions()) {
            ops.add(new StagedOperation(
                a.operationKey(),
                a.kind() == StagedActionKind.MOVE ? FilePlacementWire.MOVE : FilePlacementWire.COPY,
                a.requestId().value(),
                presentStagedOpState(a)
            ));
        }
        return new StagedFile(
            staged.publicUuid().text(),
            state,
            r.spec().fileName().value(),
            r.spec().sizeBytes(),
            sha256,
            r.expiresAt().toEpochMilli(),
            r.receivedBytes(),
            r.chunkCount(),
            ops
        );
    }

    private StagedOperationStateWire presentStagedOpState(StagedAction action) {
        if (action.state() == StagedActionState.REFUSED) {
            return StagedOperationStateWire.REFUSED;
        }
        if (action.state() == StagedActionState.RESERVED) {
            return StagedOperationStateWire.ADMISSION_UNCONFIRMED;
        }
        return operationJournal.find(action.requestId())
            .map(op -> switch (op.state()) {
                case PENDING -> StagedOperationStateWire.PENDING;
                case QUEUED -> StagedOperationStateWire.QUEUED;
                case STARTING -> StagedOperationStateWire.STARTING;
                case RUNNING -> StagedOperationStateWire.RUNNING;
                case TERMINATING -> StagedOperationStateWire.TERMINATING;
                case COMPLETED -> StagedOperationStateWire.COMPLETED;
                case FAILED -> StagedOperationStateWire.FAILED;
                case CANCELLED -> StagedOperationStateWire.CANCELLED;
                case EXPIRED -> StagedOperationStateWire.EXPIRED;
                case DENIED -> StagedOperationStateWire.DENIED;
                case UNKNOWN -> StagedOperationStateWire.UNKNOWN;
            })
            .orElse(StagedOperationStateWire.ADMISSION_UNCONFIRMED);
    }

    /** Builds {@link FilesData} for {@code files} tool replies. */
    public FilesData presentFilesData(FilesActionWire action, String uuid, StagedFileView view, Operation placedOp) {
        return new FilesData(
            action,
            uuid,
            presentStagedFile(view),
            placedOp != null ? presentOperation(placedOp, false, null) : null
        );
    }

    /** Converts an {@link ArtifactRecord} transfer upload into {@link TransferData}. */
    public TransferData presentTransferData(ArtifactRecord record) {
        if (!(record.spec().destination() instanceof ArtifactDestination.Assigned assigned)) {
            throw new IllegalArgumentException("Transfer artifact must have an assigned destination");
        }
        String sha = record.content() instanceof ContentDigest.Sealed s
            ? s.sha256().hex()
            : (record.spec().expectedSha256() != null ? record.spec().expectedSha256().hex() : "0".repeat(64));
        return new TransferData(
            record.id().value(),
            record.receivedBytes(),
            record.chunkCount(),
            record.spec().sizeBytes(),
            sha,
            record.expiresAt().toEpochMilli(),
            assigned.targetId().value(),
            assigned.targetRevision().hex()
        );
    }

    /** Converts a {@link DirectTransferService.TransferStatusView} into {@link TransferStatus}. */
    public TransferStatus presentTransferStatus(DirectTransferService.TransferStatusView view) {
        ArtifactRecord r = view.artifact();
        if (view.operation() != null) {
            return new TransferStatus(TransferStateWire.SUBMITTED, null, presentOperation(view.operation(), false, null));
        }
        if (view.expired()) {
            return new TransferStatus(TransferStateWire.EXPIRED, presentTransferData(r), null);
        }
        TransferStateWire state = switch (r.state()) {
            case STAGING -> TransferStateWire.STAGING;
            case READY -> TransferStateWire.READY;
            case DELETING, CONSUMING, CONSUMED -> TransferStateWire.EXPIRED;
        };
        return new TransferStatus(state, presentTransferData(r), null);
    }

    /** Converts a {@link DesktopLeaseRecord} into {@link SessionData}. */
    public SessionData presentDesktopSession(DesktopLeaseRecord lease) {
        return new SessionData(
            lease.sessionId(),
            lease.epoch(),
            lease.targetId().value(),
            lease.targetRevision().hex(),
            lease.expiresAt().toEpochMilli(),
            lease.openedAt().toEpochMilli() + DESKTOP_IDLE_TIMEOUT_MS,
            SessionData.DESKTOP_KIND,
            null,
            null,
            null,
            1L,
            null
        );
    }

    /** Converts a closed {@link DesktopLeaseRecord} into {@link CloseData}. */
    public CloseData presentDesktopClose(DesktopLeaseRecord lease) {
        return new CloseData(
            lease.sessionId(),
            true,
            true,
            false,
            lease.state() == DesktopLeaseState.CLOSED ? DesktopSessionStateWire.TERMINATED : DesktopSessionStateWire.UNKNOWN,
            null
        );
    }

    private OperationKindWire toKindWire(OperationKind kind) {
        return switch (kind) {
            case COMMAND -> OperationKindWire.COMMAND;
            case SOURCE -> OperationKindWire.SOURCE;
            case UPLOAD -> OperationKindWire.UPLOAD;
            case DOWNLOAD -> OperationKindWire.DOWNLOAD;
            case AGENT_CLI -> OperationKindWire.COMMAND;
        };
    }

    private Boolean computeFailed(Operation op) {
        if (!(op.settlement() instanceof Settlement.Settled settled)) {
            return null;
        }
        return switch (settled.result()) {
            case RecordedResult.Executed executed -> executed.outcome().failed() == ResultFlag.FAILED;
            case RecordedResult.Refused ignored -> Boolean.TRUE;
            case RecordedResult.NoResult ignored -> op.state() == OperationState.FAILED || op.state() == OperationState.DENIED
                || op.state() == OperationState.EXPIRED || op.state() == OperationState.UNKNOWN;
        };
    }

    private String computeFailureCode(Operation op) {
        if (op.settlement() instanceof Settlement.Settled settled) {
            if (settled.result() instanceof RecordedResult.Refused refused) {
                return refused.failure().reason().name();
            }
            if (settled.result() instanceof RecordedResult.Executed exec && exec.outcome().failed() == ResultFlag.FAILED) {
                return exec.outcome().failure().code().name();
            }
        }
        if (op.decision() instanceof DecisionRecord.Decided d && d.kind() == DecisionKind.DENY) {
            return d.reason().name();
        }
        return null;
    }

    private RemoteOutcomeWire toRemoteOutcome(OutcomeCertainty certainty) {
        return switch (certainty) {
            case NOT_DISPATCHED -> RemoteOutcomeWire.NOT_STARTED;
            case EXITED -> RemoteOutcomeWire.COMPLETED;
            case UNKNOWN -> RemoteOutcomeWire.UNKNOWN;
        };
    }

    private Diagnostic computeDiagnostic(Operation op) {
        if (op.settlement() instanceof Settlement.Settled settled && settled.result() instanceof RecordedResult.Refused refused) {
            return new Diagnostic(DiagnosticOriginWire.POLICY, refused.failure().reason().name(), refused.failure().stage().name(), null);
        }
        if (op.decision() instanceof DecisionRecord.Decided d && d.kind() == DecisionKind.DENY) {
            return new Diagnostic(DiagnosticOriginWire.POLICY, d.reason().name(), null, null);
        }
        return null;
    }

    private RemoteCleanupWire computeRemoteCleanup(Operation op) {
        if (op.settlement() instanceof Settlement.Settled settled
            && settled.result() instanceof RecordedResult.Executed exec) {
            return exec.outcome().cleanup() == CleanupState.COMPLETE ? RemoteCleanupWire.CONFIRMED : RemoteCleanupWire.UNCONFIRMED;
        }
        return null;
    }

    private ExecutionData computeExecution(Operation op) {
        if (!(op.settlement() instanceof Settlement.Settled settled)
            || !(settled.result() instanceof RecordedResult.Executed exec)) {
            return null;
        }
        ExecutionOutcome o = exec.outcome();
        ExecutionReasonWire reason = switch (o.reason()) {
            case EXIT -> ExecutionReasonWire.EXIT;
            case DEADLINE -> ExecutionReasonWire.DEADLINE;
            case CANCEL -> ExecutionReasonWire.CANCEL;
            case TRANSPORT_LOST -> ExecutionReasonWire.TRANSPORT_LOST;
            case CHANNEL_OPEN_FAILED -> ExecutionReasonWire.CHANNEL_OPEN_FAILED;
            case INPUT_FAILED -> ExecutionReasonWire.INPUT_FAILED;
        };
        RemoteStateWire remoteState = switch (o.remoteState()) {
            case NOT_DISPATCHED -> RemoteStateWire.NOT_DISPATCHED;
            case EXITED -> RemoteStateWire.EXITED;
            case UNKNOWN -> RemoteStateWire.UNKNOWN;
        };
        Long exitCode = o.exit() instanceof ExitStatus.Exited ex ? (long) ex.code() : null;
        String signal = o.exit() instanceof ExitStatus.Signaled sig ? sig.name() : null;
        SignalDeliveryWire sigDelivery = switch (o.signalDelivery()) {
            case REQUESTED -> SignalDeliveryWire.REQUESTED;
            case UNSUPPORTED -> SignalDeliveryWire.UNSUPPORTED;
            case NOT_SENT -> null;
        };
        Long timeoutMs = o.timeout() instanceof TimeoutMs.After after ? after.millis() : null;
        Boolean cleanupComplete = o.cleanup() == CleanupState.COMPLETE;
        Boolean requiresRec = o.reconciliation() == Reconciliation.REQUIRED;
        OutputStateWire outputState = switch (o.outputState()) {
            case PARTIAL -> OutputStateWire.PARTIAL;
            case COMPLETE -> OutputStateWire.COMPLETE;
            case NOT_REPORTED -> null;
        };
        Boolean captureFailed = switch (o.capture()) {
            case FAILED -> Boolean.TRUE;
            case OK -> Boolean.FALSE;
            case NOT_REPORTED -> null;
        };
        return new ExecutionData(
            ExecutionPhaseWire.SETTLED,
            reason,
            remoteState,
            exitCode,
            signal,
            Boolean.FALSE,
            sigDelivery,
            timeoutMs,
            cleanupComplete,
            requiresRec,
            outputState,
            captureFailed,
            presentStream(o.stdout()),
            presentStream(o.stderr())
        );
    }

    private StreamMetadata presentStream(StreamCapture capture) {
        if (!(capture instanceof StreamCapture.Captured c)) {
            return null;
        }
        return new StreamMetadata(c.receivedBytes(), c.retainedBytes(), c.cursor(), c.truncation() == Truncation.TRUNCATED);
    }

    private OutputReference presentOutputReference(Operation op, Instant now) {
        if (op.kind() != OperationKind.COMMAND && op.kind() != OperationKind.SOURCE) {
            return null;
        }
        Optional<OutputManifest> found = outputManifests.findByOperation(op.id());
        if (found.isEmpty()) {
            return null;
        }
        OutputManifest manifest = found.orElseThrow();
        OutputReferenceStateWire state;
        if (!now.isBefore(manifest.expiresAt())) {
            state = OutputReferenceStateWire.EXPIRED;
        } else {
            state = switch (manifest.state()) {
                case PENDING -> OutputReferenceStateWire.PENDING;
                case READY -> OutputReferenceStateWire.READY;
                case UNAVAILABLE -> OutputReferenceStateWire.UNAVAILABLE;
            };
        }
        String sha256 = null;
        Long bytes = null;
        if (manifest.state() == OutputState.READY) {
            bytes = manifest.sizeBytes();
            FormatSpan textSpan = manifest.formats().spans().get(OutputFormat.TEXT);
            if (textSpan != null) {
                sha256 = textSpan.sha256().hex();
            }
        }
        Long snapshotBytes = manifest.stream() instanceof StreamInfo.CompleteStream cs ? cs.size() : null;
        return OutputReference.of(
            manifest.id().value(),
            state,
            bytes,
            snapshotBytes,
            sha256,
            manifest.expiresAt().toEpochMilli()
        );
    }

    private ArtifactSummary presentDownloadArtifact(Operation op) {
        if (op.kind() != OperationKind.DOWNLOAD || op.state() != OperationState.COMPLETED) {
            return null;
        }
        return artifactRegistry.findByOperation(op.id())
            .filter(r -> r.state() == ArtifactState.READY && r.content() instanceof ContentDigest.Sealed)
            .map(r -> new ArtifactSummary(
                r.spec().fileName().value(),
                r.spec().sizeBytes(),
                ((ContentDigest.Sealed) r.content()).sha256().hex()
            ))
            .orElse(null);
    }
}
