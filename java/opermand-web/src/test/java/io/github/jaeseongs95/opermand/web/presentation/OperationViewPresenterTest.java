package io.github.jaeseongs95.opermand.web.presentation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ReadableByteChannel;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactBudget;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactDestination;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactDirection;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactOrigin;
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
import io.github.jaeseongs95.opermand.app.artifact.StagedActionKind;
import io.github.jaeseongs95.opermand.app.artifact.StagedActionState;
import io.github.jaeseongs95.opermand.app.artifact.UnpinReason;
import io.github.jaeseongs95.opermand.app.capacity.ConfiguredTargets;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseBackend;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseRecord;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseState;
import io.github.jaeseongs95.opermand.app.file.DirectTransferService;
import io.github.jaeseongs95.opermand.app.file.StagedFileView;
import io.github.jaeseongs95.opermand.app.journal.JournalInsert;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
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
import io.github.jaeseongs95.opermand.app.remote.FilePathPolicy;
import io.github.jaeseongs95.opermand.app.remote.PathPolicyDecision;
import io.github.jaeseongs95.opermand.app.storage.DiskCheck;
import io.github.jaeseongs95.opermand.app.storage.DiskSpace;
import io.github.jaeseongs95.opermand.app.storage.PayloadRead;
import io.github.jaeseongs95.opermand.app.target.TargetSource;
import io.github.jaeseongs95.opermand.domain.contract.CloseData;
import io.github.jaeseongs95.opermand.domain.contract.DesktopSessionStateWire;
import io.github.jaeseongs95.opermand.domain.contract.FileAccessModeWire;
import io.github.jaeseongs95.opermand.domain.contract.FilesActionWire;
import io.github.jaeseongs95.opermand.domain.contract.GuiBackendWire;
import io.github.jaeseongs95.opermand.domain.contract.GuiStatusWire;
import io.github.jaeseongs95.opermand.domain.contract.OperationData;
import io.github.jaeseongs95.opermand.domain.contract.OutputPage;
import io.github.jaeseongs95.opermand.domain.contract.OutputReferenceStateWire;
import io.github.jaeseongs95.opermand.domain.contract.RemoteCleanupWire;
import io.github.jaeseongs95.opermand.domain.contract.SessionData;
import io.github.jaeseongs95.opermand.domain.contract.StagedFile;
import io.github.jaeseongs95.opermand.domain.contract.StagedFileStateWire;
import io.github.jaeseongs95.opermand.domain.contract.StagedOperationStateWire;
import io.github.jaeseongs95.opermand.domain.contract.TargetsData;
import io.github.jaeseongs95.opermand.domain.contract.TransferStateWire;
import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.DispatchFailure;
import io.github.jaeseongs95.opermand.domain.error.DispatchReason;
import io.github.jaeseongs95.opermand.domain.error.DispatchStage;
import io.github.jaeseongs95.opermand.domain.error.ExecutionErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionFailure;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.file.FileBinding;
import io.github.jaeseongs95.opermand.domain.file.FileName;
import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
import io.github.jaeseongs95.opermand.domain.id.ArtifactUuid;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.Admission;
import io.github.jaeseongs95.opermand.domain.operation.ApprovalMode;
import io.github.jaeseongs95.opermand.domain.operation.AuditState;
import io.github.jaeseongs95.opermand.domain.operation.CancellationRequest;
import io.github.jaeseongs95.opermand.domain.operation.CaptureState;
import io.github.jaeseongs95.opermand.domain.operation.CleanupState;
import io.github.jaeseongs95.opermand.domain.operation.CommandInput;
import io.github.jaeseongs95.opermand.domain.operation.CompletionEvidence;
import io.github.jaeseongs95.opermand.domain.operation.ConflictKey;
import io.github.jaeseongs95.opermand.domain.operation.Deadline;
import io.github.jaeseongs95.opermand.domain.operation.DecisionKind;
import io.github.jaeseongs95.opermand.domain.operation.DecisionReason;
import io.github.jaeseongs95.opermand.domain.operation.DecisionRecord;
import io.github.jaeseongs95.opermand.domain.operation.DownloadInput;
import io.github.jaeseongs95.opermand.domain.operation.Elevation;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionOutcome;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionReason;
import io.github.jaeseongs95.opermand.domain.operation.ExitStatus;
import io.github.jaeseongs95.opermand.domain.operation.NewOperation;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OperationEvent;
import io.github.jaeseongs95.opermand.domain.operation.OperationInput;
import io.github.jaeseongs95.opermand.domain.operation.OperationKind;
import io.github.jaeseongs95.opermand.domain.operation.OperationSnapshot;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.operation.OutcomeCertainty;
import io.github.jaeseongs95.opermand.domain.operation.OverwriteMode;
import io.github.jaeseongs95.opermand.domain.operation.ReconciledAs;
import io.github.jaeseongs95.opermand.domain.operation.Reconciliation;
import io.github.jaeseongs95.opermand.domain.operation.ReconciliationEvidence;
import io.github.jaeseongs95.opermand.domain.operation.RecordedResult;
import io.github.jaeseongs95.opermand.domain.operation.RecoveryReason;
import io.github.jaeseongs95.opermand.domain.operation.RemoteState;
import io.github.jaeseongs95.opermand.domain.operation.ResultFlag;
import io.github.jaeseongs95.opermand.domain.operation.ReviewReason;
import io.github.jaeseongs95.opermand.domain.operation.Settlement;
import io.github.jaeseongs95.opermand.domain.operation.SignalDelivery;
import io.github.jaeseongs95.opermand.domain.operation.StreamCapture;
import io.github.jaeseongs95.opermand.domain.operation.TimeoutMs;
import io.github.jaeseongs95.opermand.domain.operation.Truncation;
import io.github.jaeseongs95.opermand.domain.operation.UploadInput;
import io.github.jaeseongs95.opermand.domain.operation.UploadProtocol;
import io.github.jaeseongs95.opermand.domain.path.PosixRemotePath;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.AuthMethod;
import io.github.jaeseongs95.opermand.domain.target.CapacityOverride;
import io.github.jaeseongs95.opermand.domain.target.ConnectionProfile;
import io.github.jaeseongs95.opermand.domain.target.DesktopGeometry;
import io.github.jaeseongs95.opermand.domain.target.DesktopSettings;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.target.SecretReference;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.domain.target.TargetDisplayName;
import io.github.jaeseongs95.opermand.domain.target.TargetLookup;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.domain.target.Toggle;
import io.github.jaeseongs95.opermand.domain.target.TtyMode;
import io.github.jaeseongs95.opermand.domain.target.WindowsRuntime;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.domain.auth.AdminAuthMode;
import io.github.jaeseongs95.opermand.web.security.WebSecuritySettings;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/** Comprehensive unit tests covering all wire-presentation branches in {@link OperationViewPresenter}. */
@VeridgerKind("UI")
class OperationViewPresenterTest {

    private static final Instant NOW = Instant.parse("2026-11-30T10:00:00Z");
    private static final Digest SHA = new Digest("a".repeat(64));
    private static final TargetRevision REV = TargetRevision.of("b".repeat(64));
    private static final OwnerId OWNER = new OwnerId("owner");
    private static final OperationId OP_ID = new OperationId("1".repeat(48));
    private static final ArtifactId ART_ID = new ArtifactId("2".repeat(48));
    private static final OutputId OUT_ID = new OutputId("3".repeat(48));
    private static final String VALID_KEY = "opkey_1234567890_abcdef";
    private static final Utf8Text EMPTY_TEXT = new Utf8Text("");
    private static final ProfileAlias WRITE_PROFILE = new ProfileAlias("write");

    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    private final Digester digester = new Sha256Digester();

    @VeridgerCase("SSH_PORTAL-TC-UI-0140")
    @Test
    @DisplayName("presentTargets covers empty, single, multi-default, GUI variants, and all FilePathPolicy decisions")
    void presentTargetsCoversGuiAndFilePolicyBranches() {
        Target linRfb = target("default", TargetOs.LINUX, new DesktopSettings.AttachedRfb(Toggle.ON, 5901, new DesktopGeometry(1280, 720)));
        Target linXvncOff = target("xvnc", TargetOs.LINUX, new DesktopSettings.ManagedXvnc(Toggle.OFF, new DesktopGeometry(1024, 768)));
        Target linNone = target("none", TargetOs.LINUX, new DesktopSettings.NoDesktop());
        Target winRdp = target("win", TargetOs.WINDOWS, new DesktopSettings.Rdp(Toggle.ON, new SecretReference("local", "win_rdp"), new DesktopGeometry(1920, 1080)));
        Target winRdpOff = target("winoff", TargetOs.WINDOWS, new DesktopSettings.Rdp(Toggle.OFF, new SecretReference("local", "win_rdp"), new DesktopGeometry(1920, 1080)));

        TargetSource source = id -> switch (id.value()) {
            case "default" -> new TargetLookup.Found(resolve(linRfb));
            case "xvnc" -> new TargetLookup.Disabled(id);
            case "win" -> new TargetLookup.Found(resolve(winRdp));
            case "winoff" -> new TargetLookup.Found(resolve(winRdpOff));
            default -> new TargetLookup.NotRegistered(id);
        };
        FilePathPolicy pathPolicy = (targetId, _) -> switch (targetId.value()) {
            case "default" -> new PathPolicyDecision.Enforce(new PosixRemotePath("/srv/work"));
            case "xvnc" -> new PathPolicyDecision.Bypass();
            case "none" -> new PathPolicyDecision.NotApplicable();
            default -> new PathPolicyDecision.Unconfirmed();
        };
        DesktopLeaseBackend backend = DesktopLeaseBackend.RFB;
        WebSecuritySettings sec = new WebSecuritySettings(
            AdminAuthMode.TOKEN, null, null, "https://custom.opermand.test", "", "", null, "", null, "", "", true
        );

        OperationViewPresenter presenter = presenter(List.of(linRfb, linXvncOff, linNone, winRdp, winRdpOff), source, pathPolicy,
            new StubArtifactRegistry(), new StubOutputManifestStore(), new StubOutputPayloadStore(), new StubJournal(), sec, backend);

        TargetsData data = presenter.presentTargets();
        assertThat(data.defaultTarget()).isEqualTo("default");
        assertThat(data.approval().ownerUrl()).isEqualTo("https://custom.opermand.test");
        assertThat(data.targets()).hasSize(5);
        assertThat(data.targets().getFirst().gui().backend()).isEqualTo(GuiBackendWire.RFB);
        assertThat(data.targets().getFirst().gui().status()).isEqualTo(GuiStatusWire.CONFIGURED);
        assertThat(data.targets().getFirst().filePolicy().mode()).isEqualTo(FileAccessModeWire.CONFIGURED_ROOT);
        assertThat(data.targets().get(1).gui().backend()).isEqualTo(GuiBackendWire.XVNC);
        assertThat(data.targets().get(1).gui().status()).isEqualTo(GuiStatusWire.DISABLED);
        assertThat(data.targets().get(1).filePolicy().mode()).isEqualTo(FileAccessModeWire.TEST_SERVER_BYPASS);
        assertThat(data.targets().get(2).gui().status()).isEqualTo(GuiStatusWire.DISABLED);
        assertThat(data.targets().get(3).platform()).isEqualTo(TargetOs.WINDOWS);
        assertThat(data.targets().get(3).gui().backend()).isEqualTo(GuiBackendWire.RDP);
        assertThat(data.targets().get(4).gui().status()).isEqualTo(GuiStatusWire.DISABLED);

        OperationViewPresenter emptyPresenter = presenter(List.of(), source, null,
            new StubArtifactRegistry(), new StubOutputManifestStore(), new StubOutputPayloadStore(), new StubJournal(), null, null);
        assertThat(emptyPresenter.presentTargets().defaultTarget()).isNull();

        OperationViewPresenter singlePresenter = presenter(List.of(linNone), source, null,
            new StubArtifactRegistry(), new StubOutputManifestStore(), new StubOutputPayloadStore(), new StubJournal(), null, null);
        TargetsData single = singlePresenter.presentTargets();
        assertThat(single.defaultTarget()).isEqualTo("none");
        assertThat(single.targets().getFirst().gui()).isNull();
        assertThat(single.targets().getFirst().filePolicy().mode()).isEqualTo(FileAccessModeWire.SSH_ACCOUNT_PERMISSIONS);
    }

    @VeridgerCase("SSH_PORTAL-TC-UI-0141")
    @Test
    @DisplayName("presentAdminOperationView and presentOperation cover UPLOAD, DOWNLOAD, reconciliations, and execution reasons")
    void presentOperationsAndReconciliations() {
        StubArtifactRegistry artifacts = new StubArtifactRegistry();
        StubOutputManifestStore outputs = new StubOutputManifestStore();
        StubOutputPayloadStore payloads = new StubOutputPayloadStore();
        StubJournal journal = new StubJournal();
        OperationViewPresenter presenter = presenter(List.of(), TargetLookup.NotRegistered::new, null,
            artifacts, outputs, payloads, journal, null, null);

        // 1. UPLOAD with Completed(OwnerConfirmed) reconciliation + denied decision diagnostic
        FileBinding binding = FileBinding.of("default", REV.hex());
        UploadInput uploadInput = new UploadInput(ART_ID, new PosixRemotePath("/tmp/up.bin"), new FileName("up.bin"), 10L, SHA, OverwriteMode.REPLACE, Elevation.NONE, binding, UploadProtocol.MCP_JSON_V1);
        Operation uploadOp = restoreOp(OP_ID, OperationKind.UPLOAD, uploadInput, OperationState.COMPLETED,
            ApprovalMode.AUTOMATIC, new DecisionRecord.Decided(DecisionKind.DENY, DecisionReason.POLICY_DENIED, ReviewReason.NONE, 1L),
            new Deadline.None(),
            new Settlement.Settled(new RecordedResult.NoResult(), OutcomeCertainty.EXITED, Reconciliation.NOT_REQUIRED, NOW),
            AuditState.NONE, new ReconciledAs(new ReconciliationEvidence.Completed(new CompletionEvidence.OwnerConfirmed(NOW)), NOW));
        AdminOperationView upView = presenter.presentAdminOperationView(uploadOp, false, null);
        assertThat(upView.operationKey()).isEqualTo(VALID_KEY);
        assertThat(upView.remotePath()).isEqualTo("/tmp/up.bin");
        assertThat(upView.fileName()).isEqualTo("up.bin");
        assertThat(upView.reconciliation().evidenceKind()).isEqualTo("owner_confirmed");
        assertThat(upView.diagnostic().policyReason()).isEqualTo("POLICY_DENIED");

        // 3. DOWNLOAD completed with sealed artifact + NeverRan reconciliation
        DownloadInput dlInput = new DownloadInput(new PosixRemotePath("/tmp/dl.bin"), Elevation.NONE, binding, EMPTY_TEXT, EMPTY_TEXT);
        ArtifactRecord dlArt = new ArtifactRecord(
            ART_ID,
            new ArtifactSpec(ArtifactDirection.DOWNLOAD, new FileName("dl.bin"), 12L, new ArtifactOrigin.Transfer(),
                new ArtifactDestination.Unassigned(), OverwriteMode.FAIL_IF_EXISTS, Elevation.NONE, UploadProtocol.MCP_JSON_V1, ArtifactRetention.RELEASABLE, Duration.ofMinutes(5), SHA),
            ArtifactState.READY, 12L, 1, new ContentDigest.Sealed(SHA),
            new ArtifactSubmission.SubmittedAs(OP_ID), new ArtifactProvenance.NoProvenance(),
            new ConsumeState.NotConsumed(), 1L, NOW, NOW.plusSeconds(300)
        );
        artifacts.byOperation.put(OP_ID, dlArt);
        Operation dlOp = restoreOp(OP_ID, OperationKind.DOWNLOAD, dlInput, OperationState.COMPLETED,
            ApprovalMode.OWNER, new DecisionRecord.NoDecision(), new Deadline.None(),
            new Settlement.Settled(new RecordedResult.Executed(ExecutionOutcome.exited(0, List.of())), OutcomeCertainty.EXITED, Reconciliation.NOT_REQUIRED, NOW),
            AuditState.NONE, new ReconciledAs(new ReconciliationEvidence.NeverRan(), NOW));
        AdminOperationView dlView = presenter.presentAdminOperationView(dlOp, false, null);
        assertThat(dlView.artifact()).isNotNull();
        assertThat(dlView.artifact().fileName()).isEqualTo("dl.bin");
        assertThat(dlView.reconciliation().outcome()).isEqualTo("never_ran");

        // 4. COMMAND with every ExecutionOutcome reason, signal, timeout, outputState, captureState, and outputManifest state
        CommandInput cmdInput = new CommandInput(new CommandText("echo hi"), EMPTY_TEXT, EMPTY_TEXT);
        for (ExecutionReason reason : ExecutionReason.values()) {
            ExecutionOutcome outcome = switch (reason) {
                case EXIT -> ExecutionOutcome.exited(0, List.of());
                case DEADLINE -> new ExecutionOutcome(ExecutionReason.DEADLINE, RemoteState.EXITED, new ExitStatus.Signaled("KILL"),
                    SignalDelivery.REQUESTED, CleanupState.INCOMPLETE, Reconciliation.REQUIRED,
                    io.github.jaeseongs95.opermand.domain.operation.OutputState.PARTIAL, CaptureState.FAILED,
                    new TimeoutMs.After(5000L),
                    new StreamCapture.Captured(10, 5, 10, Truncation.TRUNCATED), new StreamCapture.Captured(1, 1, 1, Truncation.COMPLETE),
                    new ExecutionFailure.Unclassified(), ResultFlag.FAILED, List.of("timeout"), new CompletionEvidence.NoEvidence());
                case CANCEL -> new ExecutionOutcome(ExecutionReason.CANCEL, RemoteState.UNKNOWN, new ExitStatus.NoExit(),
                    SignalDelivery.UNSUPPORTED, CleanupState.INCOMPLETE, Reconciliation.REQUIRED,
                    io.github.jaeseongs95.opermand.domain.operation.OutputState.NOT_REPORTED, CaptureState.NOT_REPORTED,
                    new TimeoutMs.None(), new StreamCapture.NotCaptured(), new StreamCapture.NotCaptured(),
                    new ExecutionFailure.Unclassified(), ResultFlag.FAILED, List.of(), new CompletionEvidence.NoEvidence());
                case TRANSPORT_LOST -> ExecutionOutcome.transportLost(new ExecutionFailure.Unclassified(), List.of());
                case CHANNEL_OPEN_FAILED -> new ExecutionOutcome(ExecutionReason.CHANNEL_OPEN_FAILED, RemoteState.NOT_DISPATCHED, new ExitStatus.NoExit(),
                    SignalDelivery.NOT_SENT, CleanupState.COMPLETE, Reconciliation.NOT_REQUIRED,
                    io.github.jaeseongs95.opermand.domain.operation.OutputState.NOT_REPORTED, CaptureState.NOT_REPORTED,
                    new TimeoutMs.None(), new StreamCapture.NotCaptured(), new StreamCapture.NotCaptured(),
                    new ExecutionFailure.Unclassified(), ResultFlag.FAILED, List.of(), new CompletionEvidence.NoEvidence());
                case INPUT_FAILED -> new ExecutionOutcome(ExecutionReason.INPUT_FAILED, RemoteState.NOT_DISPATCHED, new ExitStatus.NoExit(),
                    SignalDelivery.NOT_SENT, CleanupState.COMPLETE, Reconciliation.NOT_REQUIRED,
                    io.github.jaeseongs95.opermand.domain.operation.OutputState.NOT_REPORTED, CaptureState.NOT_REPORTED,
                    new TimeoutMs.None(), new StreamCapture.NotCaptured(), new StreamCapture.NotCaptured(),
                    new ExecutionFailure.Unclassified(), ResultFlag.FAILED, List.of(), new CompletionEvidence.NoEvidence());
            };
            boolean unknown = outcome.reconciliation() == Reconciliation.REQUIRED;
            OutcomeCertainty cert = unknown ? OutcomeCertainty.UNKNOWN : OutcomeCertainty.EXITED;
            OperationState opState = unknown ? OperationState.UNKNOWN : OperationState.FAILED;
            Operation cmdOp = restoreOp(OP_ID, OperationKind.COMMAND, cmdInput, opState,
                ApprovalMode.OWNER, new DecisionRecord.NoDecision(), new Deadline.None(),
                new Settlement.Settled(new RecordedResult.Executed(outcome), cert, outcome.reconciliation(), NOW),
                AuditState.NONE, null);
            OperationData presented = presenter.presentOperation(cmdOp, false, null);
            assertThat(presented.execution()).isNotNull();
            assertThat(presented.remoteCleanup()).isIn(RemoteCleanupWire.CONFIRMED, RemoteCleanupWire.UNCONFIRMED);
        }

        // Refused settlement diagnostic
        Operation refusedOp = restoreOp(OP_ID, OperationKind.COMMAND, cmdInput, OperationState.FAILED,
            ApprovalMode.OWNER, new DecisionRecord.NoDecision(), new Deadline.None(),
            new Settlement.Settled(
                new RecordedResult.Refused(DispatchFailure.refused(DispatchReason.POLICY_DENIED, DispatchStage.POLICY_GUARD)),
                OutcomeCertainty.NOT_DISPATCHED, Reconciliation.NOT_REQUIRED, NOW),
            AuditState.NONE, null);
        OperationData refusedData = presenter.presentOperation(refusedOp, false, null);
        assertThat(refusedData.failureCode()).isEqualTo("POLICY_DENIED");
        assertThat(refusedData.diagnostic().policyReason()).isEqualTo("POLICY_DENIED");

        // OutputReference states: PENDING, READY (with CompleteStream), UNAVAILABLE, EXPIRED
        FormatSpan span = new FormatSpan(0L, 10L, SHA, List.of(SHA));
        OutputBinding outBinding = new OutputBinding(OP_ID, new OutputTarget.Bound(new TargetId("default"), REV));
        for (OutputState outState : OutputState.values()) {
            outputs.byOperation.put(OP_ID, new OutputManifest(
                OUT_ID, outBinding, outState, NOW.plusSeconds(60), 10L, 10L,
                new OutputFormats(Map.of(OutputFormat.TEXT, span)),
                new StreamInfo.CompleteStream(10L, 10L, SHA, 10L, 0L, StreamInfo.Truncation.COMPLETE), 1L
            ));
            OperationData d = presenter.presentOperation(refusedOp, false, null);
            assertThat(d.output()).isNotNull();
        }
        outputs.byOperation.put(OP_ID, new OutputManifest(
            OUT_ID, outBinding, OutputState.READY, NOW.minusSeconds(1), 10L, 10L,
            new OutputFormats(Map.of(OutputFormat.TEXT, span)),
            new StreamInfo.NoStream(), 1L
        ));
        assertThat(presenter.presentOperation(refusedOp, false, null).output().state()).isEqualTo(OutputReferenceStateWire.EXPIRED);
    }

    @VeridgerCase("SSH_PORTAL-TC-UI-0142")
    @Test
    @DisplayName("readObserveOutputPage and readAdminOutputPage handle missing, expired, pending, non-seekable skip, range errors, and IOException")
    void outputPagingAndErrorPaths() {
        StubOutputManifestStore outputs = new StubOutputManifestStore();
        StubOutputPayloadStore payloads = new StubOutputPayloadStore();
        OperationViewPresenter presenter = presenter(List.of(), TargetLookup.NotRegistered::new, null,
            new StubArtifactRegistry(), outputs, payloads, new StubJournal(), null, null);

        Operation cmdOp = restoreOp(OP_ID, OperationKind.COMMAND, new CommandInput(new CommandText("ls"), EMPTY_TEXT, EMPTY_TEXT),
            OperationState.COMPLETED, ApprovalMode.OWNER, new DecisionRecord.NoDecision(), new Deadline.None(),
            new Settlement.Settled(new RecordedResult.Executed(ExecutionOutcome.exited(0, List.of())), OutcomeCertainty.EXITED, Reconciliation.NOT_REQUIRED, NOW), AuditState.NONE, null);

        FormatSpan span5 = new FormatSpan(0L, 5L, SHA, List.of(SHA));
        OutputBinding outBinding = new OutputBinding(OP_ID, new OutputTarget.Bound(new TargetId("default"), REV));

        assertThat(presenter.readObserveOutputPage(cmdOp, 0, 10)).isNull();
        assertThatThrownBy(() -> presenter.readAdminOutputPage(OP_ID, 0, 10))
            .isInstanceOf(RequestRefusedException.class).extracting(e -> ((RequestRefusedException) e).code()).isEqualTo(ArtifactErrorCode.ARTIFACT_NOT_FOUND);

        outputs.byOperation.put(OP_ID, new OutputManifest(OUT_ID, outBinding, OutputState.READY, NOW.minusSeconds(5), 5L, 5L,
            new OutputFormats(Map.of(OutputFormat.TEXT, span5)), new StreamInfo.NoStream(), 1L));
        assertThat(presenter.readObserveOutputPage(cmdOp, 0, 10)).isNull();
        assertThatThrownBy(() -> presenter.readAdminOutputPage(OP_ID, 0, 10))
            .isInstanceOf(RequestRefusedException.class).extracting(e -> ((RequestRefusedException) e).code()).isEqualTo(ArtifactErrorCode.ARTIFACT_EXPIRED);

        outputs.byOperation.put(OP_ID, new OutputManifest(OUT_ID, outBinding, OutputState.PENDING, NOW.plusSeconds(60), 5L, 5L,
            new OutputFormats(Map.of(OutputFormat.TEXT, span5)), new StreamInfo.NoStream(), 1L));
        assertThat(presenter.readObserveOutputPage(cmdOp, 0, 10)).isNull();
        assertThatThrownBy(() -> presenter.readAdminOutputPage(OP_ID, 0, 10))
            .isInstanceOf(RequestRefusedException.class).extracting(e -> ((RequestRefusedException) e).code()).isEqualTo(ArtifactErrorCode.ARTIFACT_NOT_READY);

        outputs.byOperation.put(OP_ID, new OutputManifest(OUT_ID, outBinding, OutputState.READY, NOW.plusSeconds(60), 5L, 5L,
            new OutputFormats(Map.of()), new StreamInfo.NoStream(), 1L));
        assertThatThrownBy(() -> presenter.readAdminOutputPage(OP_ID, 0, 10))
            .isInstanceOf(RequestRefusedException.class).extracting(e -> ((RequestRefusedException) e).code()).isEqualTo(ExecutionErrorCode.OUTPUT_CAPTURE_FAILED);

        byte[] textBytes = "hello-opermand-output".getBytes(StandardCharsets.UTF_8);
        FormatSpan textSpan = new FormatSpan(0L, textBytes.length, SHA, List.of(SHA));
        outputs.byOperation.put(OP_ID, new OutputManifest(OUT_ID, outBinding, OutputState.READY, NOW.plusSeconds(60), textBytes.length, textBytes.length,
            new OutputFormats(Map.of(OutputFormat.TEXT, textSpan)), new StreamInfo.NoStream(), 1L));
        payloads.bytes = textBytes;

        OutputPage page = presenter.readObserveOutputPage(cmdOp, 6, 8);
        assertThat(page.text()).isEqualTo("opermand");
        assertThat(page.eof()).isFalse();

        OutputPage emptyAtEnd = presenter.readAdminOutputPage(OP_ID, textBytes.length, 8);
        assertThat(emptyAtEnd.text()).isEmpty();
        assertThat(emptyAtEnd.eof()).isTrue();

        assertThatThrownBy(() -> presenter.readAdminOutputPage(OP_ID, -1, 8))
            .isInstanceOf(RequestRefusedException.class).extracting(e -> ((RequestRefusedException) e).code()).isEqualTo(ArtifactErrorCode.ARTIFACT_INVALID_RANGE);
        assertThatThrownBy(() -> presenter.readAdminOutputPage(OP_ID, 0, 0))
            .isInstanceOf(RequestRefusedException.class).extracting(e -> ((RequestRefusedException) e).code()).isEqualTo(ArtifactErrorCode.ARTIFACT_INVALID_RANGE);
        assertThatThrownBy(() -> presenter.readAdminOutputPage(OP_ID, textBytes.length + 1, 8))
            .isInstanceOf(RequestRefusedException.class).extracting(e -> ((RequestRefusedException) e).code()).isEqualTo(ArtifactErrorCode.ARTIFACT_INVALID_RANGE);

        payloads.throwOnRead = true;
        assertThatThrownBy(() -> presenter.readAdminOutputPage(OP_ID, 0, 8))
            .isInstanceOf(RequestRefusedException.class).extracting(e -> ((RequestRefusedException) e).code()).isEqualTo(ExecutionErrorCode.OUTPUT_CAPTURE_FAILED);
    }

    @VeridgerCase("SSH_PORTAL-TC-UI-0143")
    @Test
    @DisplayName("readAdminOutputPage honors OutputFormat.JSON when present and falls back to TEXT when absent")
    void adminOutputPageSupportsFormatAndFallback() {
        StubOutputManifestStore outputs = new StubOutputManifestStore();
        StubOutputPayloadStore payloads = new StubOutputPayloadStore();
        OperationViewPresenter presenter = presenter(List.of(), TargetLookup.NotRegistered::new, null,
            new StubArtifactRegistry(), outputs, payloads, new StubJournal(), null, null);

        byte[] textBytes = "plain-text".getBytes(StandardCharsets.UTF_8);
        byte[] jsonBytes = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
        byte[] combined = new byte[textBytes.length + jsonBytes.length];
        System.arraycopy(textBytes, 0, combined, 0, textBytes.length);
        System.arraycopy(jsonBytes, 0, combined, textBytes.length, jsonBytes.length);
        payloads.bytes = combined;

        FormatSpan textSpan = new FormatSpan(0L, textBytes.length, SHA, List.of(SHA));
        FormatSpan jsonSpan = new FormatSpan(textBytes.length, jsonBytes.length, SHA, List.of(SHA));
        OutputBinding outBinding = new OutputBinding(OP_ID, new OutputTarget.Bound(new TargetId("default"), REV));
        outputs.byOperation.put(OP_ID, new OutputManifest(OUT_ID, outBinding, OutputState.READY, NOW.plusSeconds(60),
            combined.length, combined.length, new OutputFormats(Map.of(OutputFormat.TEXT, textSpan, OutputFormat.JSON, jsonSpan)),
            new StreamInfo.NoStream(), 1L));

        assertThat(presenter.readAdminOutputPage(OP_ID, 0, 64, OutputFormat.TEXT).text()).isEqualTo("plain-text");
        assertThat(payloads.lastFormat).isEqualTo(OutputFormat.TEXT);
        assertThat(presenter.readAdminOutputPage(OP_ID, 0, 64, OutputFormat.JSON).text()).isEqualTo("{\"ok\":true}");
        assertThat(payloads.lastFormat).isEqualTo(OutputFormat.JSON);

        // Fallback to TEXT when JSON format span is absent
        outputs.byOperation.put(OP_ID, new OutputManifest(OUT_ID, outBinding, OutputState.READY, NOW.plusSeconds(60),
            textBytes.length, textBytes.length, new OutputFormats(Map.of(OutputFormat.TEXT, textSpan)),
            new StreamInfo.NoStream(), 1L));
        payloads.bytes = textBytes;
        assertThat(presenter.readAdminOutputPage(OP_ID, 0, 64, OutputFormat.JSON).text()).isEqualTo("plain-text");
        assertThat(payloads.lastFormat).isEqualTo(OutputFormat.TEXT);
    }

    @VeridgerCase("SSH_PORTAL-TC-UI-0144")
    @Test
    @DisplayName("presentStagedFile, presentTransferStatus, and presentDesktopSession/Close cover all states")
    void presentStagedTransferAndDesktopViews() {
        StubJournal journal = new StubJournal();
        OperationViewPresenter presenter = presenter(List.of(), TargetLookup.NotRegistered::new, null,
            new StubArtifactRegistry(), new StubOutputManifestStore(), new StubOutputPayloadStore(), journal, null, null);

        ArtifactUuid uuid = new ArtifactUuid(java.util.UUID.fromString("11111111-2222-4333-8444-555555555555"));
        ArtifactSpec stagedSpec = new ArtifactSpec(ArtifactDirection.UPLOAD, new FileName("a.txt"), 10L,
            new ArtifactOrigin.Staged(uuid, OWNER, VALID_KEY), new ArtifactDestination.Unassigned(), OverwriteMode.FAIL_IF_EXISTS, Elevation.NONE, UploadProtocol.MCP_JSON_V1,
            ArtifactRetention.RELEASABLE, Duration.ofMinutes(5), SHA);

        ArtifactRecord consuming = new ArtifactRecord(ART_ID, stagedSpec, ArtifactState.CONSUMING, 10L, 1, new ContentDigest.Pending(),
            new ArtifactSubmission.NotSubmitted(), new ArtifactProvenance.NoProvenance(), new ConsumeState.Consuming(ConsumeReason.MOVED), 1L, NOW, NOW.plusSeconds(60));
        assertThat(presenter.presentStagedFile(new StagedFileView(consuming, List.of())).state()).isEqualTo(StagedFileStateWire.CONSUMING);

        ArtifactRecord moved = new ArtifactRecord(ART_ID, stagedSpec, ArtifactState.CONSUMED, 10L, 1, new ContentDigest.Sealed(SHA),
            new ArtifactSubmission.NotSubmitted(), new ArtifactProvenance.NoProvenance(), new ConsumeState.ConsumedBecause(ConsumeReason.MOVED), 1L, NOW, NOW.plusSeconds(60));
        assertThat(presenter.presentStagedFile(new StagedFileView(moved, List.of())).state()).isEqualTo(StagedFileStateWire.MOVED);

        ArtifactRecord removed = new ArtifactRecord(ART_ID, stagedSpec, ArtifactState.CONSUMED, 10L, 1, new ContentDigest.Sealed(SHA),
            new ArtifactSubmission.NotSubmitted(), new ArtifactProvenance.NoProvenance(), new ConsumeState.ConsumedBecause(ConsumeReason.REMOVED), 1L, NOW, NOW.plusSeconds(60));
        assertThat(presenter.presentStagedFile(new StagedFileView(removed, List.of())).state()).isEqualTo(StagedFileStateWire.REMOVED);

        ArtifactRecord expired = new ArtifactRecord(ART_ID, stagedSpec, ArtifactState.READY, 10L, 1, new ContentDigest.Sealed(SHA),
            new ArtifactSubmission.NotSubmitted(), new ArtifactProvenance.NoProvenance(), new ConsumeState.NotConsumed(), 1L, NOW.minusSeconds(120), NOW.minusSeconds(1));
        assertThat(presenter.presentStagedFile(new StagedFileView(expired, List.of())).state()).isEqualTo(StagedFileStateWire.EXPIRED);

        for (ArtifactState st : ArtifactState.values()) {
            ArtifactRecord r = new ArtifactRecord(ART_ID, stagedSpec, st, 10L, 1, new ContentDigest.Sealed(SHA),
                new ArtifactSubmission.NotSubmitted(), new ArtifactProvenance.NoProvenance(), new ConsumeState.NotConsumed(), 1L, NOW, NOW.plusSeconds(60));
            assertThat(presenter.presentStagedFile(new StagedFileView(r, List.of())).uuid()).isEqualTo(uuid.text());
        }

        ArtifactRecord ready = new ArtifactRecord(ART_ID, stagedSpec, ArtifactState.READY, 10L, 1, new ContentDigest.Sealed(SHA),
            new ArtifactSubmission.NotSubmitted(), new ArtifactProvenance.NoProvenance(), new ConsumeState.NotConsumed(), 1L, NOW, NOW.plusSeconds(60));
        List<StagedAction> actions = new ArrayList<>();
        actions.add(new StagedAction(ART_ID, "key_refused_000001", new RequestKey("req_refused_000001"), SHA, OP_ID,
            StagedActionKind.COPY, StagedActionState.REFUSED, new TargetId("default"), REV, new PosixRemotePath("/tmp/a"), OverwriteMode.FAIL_IF_EXISTS, Elevation.NONE));
        actions.add(new StagedAction(ART_ID, "key_reserved_00001", new RequestKey("req_reserved_00001"), SHA, OP_ID,
            StagedActionKind.MOVE, StagedActionState.RESERVED, new TargetId("default"), REV, new PosixRemotePath("/tmp/b"), OverwriteMode.FAIL_IF_EXISTS, Elevation.NONE));
        int idx = 0;
        for (OperationState opState : OperationState.values()) {
            OperationId id = new OperationId(String.format("%048x", ++idx));
            Settlement st = switch (opState) {
                case PENDING, QUEUED, STARTING, RUNNING, TERMINATING -> new Settlement.Unsettled();
                case UNKNOWN -> new Settlement.Settled(new RecordedResult.NoResult(), OutcomeCertainty.UNKNOWN, Reconciliation.REQUIRED, NOW);
                case COMPLETED -> new Settlement.Settled(new RecordedResult.Executed(ExecutionOutcome.exited(0, List.of())), OutcomeCertainty.EXITED, Reconciliation.NOT_REQUIRED, NOW);
                case FAILED, CANCELLED, EXPIRED, DENIED -> new Settlement.Settled(new RecordedResult.NoResult(), OutcomeCertainty.EXITED, Reconciliation.NOT_REQUIRED, NOW);
            };
            ApprovalMode mode = (opState == OperationState.PENDING || opState == OperationState.DENIED || opState == OperationState.EXPIRED)
                ? ApprovalMode.NOT_DECIDED : ApprovalMode.OWNER;
            Operation op = restoreOp(id, OperationKind.COMMAND, new CommandInput(new CommandText("echo"), EMPTY_TEXT, EMPTY_TEXT),
                opState, mode, new DecisionRecord.NoDecision(), new Deadline.None(), st, AuditState.NONE, null);
            journal.ops.put(id, op);
            actions.add(new StagedAction(ART_ID, "key_admitted_" + idx + "_abcd", new RequestKey("req_admitted_" + idx + "_abcd"), SHA, id,
                StagedActionKind.COPY, StagedActionState.SUBMITTED, new TargetId("default"), REV, new PosixRemotePath("/tmp/c"), OverwriteMode.FAIL_IF_EXISTS, Elevation.NONE));
        }
        StagedFile sf = presenter.presentFilesData(FilesActionWire.STAT, uuid.text(), new StagedFileView(ready, actions), null).file();
        assertThat(sf.operations().get(0).state()).isEqualTo(StagedOperationStateWire.REFUSED);
        assertThat(sf.operations().get(1).state()).isEqualTo(StagedOperationStateWire.ADMISSION_UNCONFIRMED);
        assertThat(sf.operations()).hasSize(2 + OperationState.values().length);

        ArtifactSpec transferSpec = new ArtifactSpec(ArtifactDirection.UPLOAD, new FileName("t.bin"), 10L,
            new ArtifactOrigin.Transfer(), new ArtifactDestination.Assigned(new PosixRemotePath("/tmp/t.bin"), new TargetId("default"), REV, BindingKind.BOUND),
            OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.MCP_JSON_V1, ArtifactRetention.RELEASABLE, Duration.ofMinutes(5), SHA);
        ArtifactRecord transferRec = new ArtifactRecord(ART_ID, transferSpec, ArtifactState.STAGING, 0L, 0, new ContentDigest.Pending(),
            new ArtifactSubmission.NotSubmitted(), new ArtifactProvenance.NoProvenance(), new ConsumeState.NotConsumed(), 1L, NOW, NOW.plusSeconds(60));
        assertThatThrownBy(() -> presenter.presentStagedFile(new StagedFileView(transferRec, List.of())))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> presenter.presentTransferData(ready))
            .isInstanceOf(IllegalArgumentException.class);

        assertThat(presenter.presentTransferStatus(new DirectTransferService.TransferStatusView(transferRec, null, false)).state())
            .isEqualTo(TransferStateWire.STAGING);
        assertThat(presenter.presentTransferStatus(new DirectTransferService.TransferStatusView(transferRec, null, true)).state())
            .isEqualTo(TransferStateWire.EXPIRED);
        ArtifactRecord transferReady = new ArtifactRecord(ART_ID, transferSpec, ArtifactState.READY, 10L, 1, new ContentDigest.Sealed(SHA),
            new ArtifactSubmission.NotSubmitted(), new ArtifactProvenance.NoProvenance(), new ConsumeState.NotConsumed(), 1L, NOW, NOW.plusSeconds(60));
        assertThat(presenter.presentTransferStatus(new DirectTransferService.TransferStatusView(transferReady, null, false)).state())
            .isEqualTo(TransferStateWire.READY);
        ArtifactRecord transferDone = new ArtifactRecord(ART_ID, transferSpec, ArtifactState.CONSUMED, 10L, 1, new ContentDigest.Sealed(SHA),
            new ArtifactSubmission.NotSubmitted(), new ArtifactProvenance.NoProvenance(), new ConsumeState.NotConsumed(), 1L, NOW, NOW.plusSeconds(60));
        assertThat(presenter.presentTransferStatus(new DirectTransferService.TransferStatusView(transferDone, null, false)).state())
            .isEqualTo(TransferStateWire.EXPIRED);
        Operation firstOp = journal.ops.values().iterator().next();
        assertThat(presenter.presentTransferStatus(new DirectTransferService.TransferStatusView(transferReady, firstOp, false)).state())
            .isEqualTo(TransferStateWire.SUBMITTED);

        String sessionId = "22222222-3333-4444-8555-666666666666";
        DesktopLeaseRecord openLease = new DesktopLeaseRecord(sessionId, new RequestKey(VALID_KEY), SHA, new TargetId("default"), REV, DesktopLeaseBackend.RFB, 1L, DesktopLeaseState.OPEN, NOW, NOW.plusSeconds(60), null, 1L);
        SessionData sessData = presenter.presentDesktopSession(openLease);
        assertThat(sessData.sessionId()).isEqualTo(sessionId);
        DesktopLeaseRecord closedLease = new DesktopLeaseRecord(sessionId, new RequestKey(VALID_KEY), SHA, new TargetId("default"), REV, DesktopLeaseBackend.RFB, 1L, DesktopLeaseState.CLOSED, NOW, NOW.plusSeconds(60), NOW, 2L);
        CloseData closed = presenter.presentDesktopClose(closedLease);
        assertThat(closed.sessionState()).isEqualTo(DesktopSessionStateWire.TERMINATED);
        DesktopLeaseRecord expiredLease = new DesktopLeaseRecord(sessionId, new RequestKey(VALID_KEY), SHA, new TargetId("default"), REV, DesktopLeaseBackend.RFB, 1L, DesktopLeaseState.EXPIRED, NOW, NOW.plusSeconds(60), NOW, 2L);
        assertThat(presenter.presentDesktopClose(expiredLease).sessionState()).isEqualTo(DesktopSessionStateWire.UNKNOWN);
    }

    @VeridgerCase("SSH_PORTAL-TC-UI-0145")
    @Test
    @DisplayName("Covers remaining GUI/file-policy/reconciliation/output-channel/artifact presenter branches")
    void coversRemainingPresenterEdgeBranches() {
        // 1. Blank adminOrigin, AttachedRfb OFF, ManagedXvnc ON, null filePathPolicy
        Target rfbOff = target("rfb-off", TargetOs.LINUX, new DesktopSettings.AttachedRfb(Toggle.OFF, 5901, new DesktopGeometry(800, 600)));
        Target xvncOn = target("xvnc-on", TargetOs.LINUX, new DesktopSettings.ManagedXvnc(Toggle.ON, new DesktopGeometry(800, 600)));
        WebSecuritySettings blankOriginSec = new WebSecuritySettings(
            AdminAuthMode.TOKEN, null, null, "", "", "", null, "", null, "", "", false
        );
        TargetSource source = id -> switch (id.value()) {
            case "rfb-off" -> new TargetLookup.Found(resolve(rfbOff));
            case "xvnc-on" -> new TargetLookup.Found(resolve(xvncOn));
            default -> new TargetLookup.NotRegistered(id);
        };
        OperationViewPresenter nullPolicyPresenter = presenter(List.of(rfbOff, xvncOn), source, null,
            new StubArtifactRegistry(), new StubOutputManifestStore(), new StubOutputPayloadStore(), new StubJournal(),
            blankOriginSec, DesktopLeaseBackend.XVNC);
        TargetsData td = nullPolicyPresenter.presentTargets();
        assertThat(td.targets().get(0).gui().status()).isEqualTo(GuiStatusWire.DISABLED);
        assertThat(td.targets().get(1).gui().status()).isEqualTo(GuiStatusWire.CONFIGURED);
        assertThat(td.targets().get(0).filePolicy().mode()).isEqualTo(FileAccessModeWire.SSH_ACCOUNT_PERMISSIONS);

        // 2. Non-matching short requestKey, AuditState.FAILED via presentOperation & Unsettled via presentAdminOperationView,
        //    verified reconciliation evidence, NoResult failed flags for DENIED/EXPIRED/UNKNOWN/CANCELLED
        StubArtifactRegistry artifacts = new StubArtifactRegistry();
        StubOutputManifestStore outputs = new StubOutputManifestStore();
        StubOutputPayloadStore payloads = new StubOutputPayloadStore();
        OperationViewPresenter p = presenter(List.of(), TargetLookup.NotRegistered::new, null,
            artifacts, outputs, payloads, new StubJournal(), null, null);

        CommandInput dummyCmd = new CommandInput(new CommandText("ls"), EMPTY_TEXT, EMPTY_TEXT);
        Operation unsettledCmd = restoreOp(OP_ID, OperationKind.COMMAND, dummyCmd, OperationState.RUNNING,
            ApprovalMode.OWNER, new DecisionRecord.NoDecision(), new Deadline.None(),
            new Settlement.Unsettled(), AuditState.FAILED, null);
        AdminOperationView cmdUnsettledView = p.presentAdminOperationView(unsettledCmd, false, null);
        assertThat(cmdUnsettledView.finishedAt()).isNull();
        OperationData cmdOpData = p.presentOperation(unsettledCmd, false, null);
        assertThat(cmdOpData.operationKey()).isEqualTo(VALID_KEY);
        assertThat(cmdOpData.auditFailure()).isTrue();

        Operation verifiedCmd = restoreOp(OP_ID, OperationKind.COMMAND, dummyCmd, OperationState.COMPLETED,
            ApprovalMode.OWNER, new DecisionRecord.NoDecision(), new Deadline.None(),
            new Settlement.Settled(new RecordedResult.NoResult(), OutcomeCertainty.EXITED, Reconciliation.NOT_REQUIRED, NOW),
            AuditState.NONE,
            new ReconciledAs(new ReconciliationEvidence.Completed(new CompletionEvidence.CommandExited(0)), NOW));
        assertThat(p.presentAdminOperationView(verifiedCmd, false, null).reconciliation().evidenceKind()).isEqualTo("verified");

        for (OperationState st : List.of(OperationState.DENIED, OperationState.EXPIRED, OperationState.UNKNOWN, OperationState.CANCELLED)) {
            ApprovalMode mode = (st == OperationState.DENIED || st == OperationState.EXPIRED) ? ApprovalMode.NOT_DECIDED : ApprovalMode.OWNER;
            OutcomeCertainty cert = st == OperationState.UNKNOWN ? OutcomeCertainty.UNKNOWN : OutcomeCertainty.EXITED;
            Reconciliation rec = st == OperationState.UNKNOWN ? Reconciliation.REQUIRED : Reconciliation.NOT_REQUIRED;
            Operation op = restoreOp(OP_ID, OperationKind.COMMAND, new CommandInput(new CommandText("ls"), EMPTY_TEXT, EMPTY_TEXT),
                st, mode, new DecisionRecord.NoDecision(), new Deadline.None(),
                new Settlement.Settled(new RecordedResult.NoResult(), cert, rec, NOW),
                AuditState.NONE, null);
            assertThat(p.presentOperation(op, false, null).failed()).isEqualTo(st != OperationState.CANCELLED);
        }

        // 3. OutputManifest READY with no TEXT span -> sha256 null; Download with unready/pending artifact -> null summary
        OutputBinding outBinding = new OutputBinding(OP_ID, new OutputTarget.Bound(new TargetId("default"), REV));
        outputs.byOperation.put(OP_ID, new OutputManifest(OUT_ID, outBinding, OutputState.READY, NOW.plusSeconds(60),
            0L, 0L, new OutputFormats(Map.of()), new StreamInfo.NoStream(), 1L));
        Operation cmdOp = restoreOp(OP_ID, OperationKind.COMMAND, new CommandInput(new CommandText("ls"), EMPTY_TEXT, EMPTY_TEXT),
            OperationState.COMPLETED, ApprovalMode.OWNER, new DecisionRecord.NoDecision(), new Deadline.None(),
            new Settlement.Settled(new RecordedResult.Executed(ExecutionOutcome.exited(0, List.of())), OutcomeCertainty.EXITED, Reconciliation.NOT_REQUIRED, NOW), AuditState.NONE, null);
        assertThat(p.presentOperation(cmdOp, false, null).output().sha256()).isNull();

        FileBinding binding = FileBinding.of("default", REV.hex());
        DownloadInput dlInput = new DownloadInput(new PosixRemotePath("/tmp/dl.bin"), Elevation.NONE, binding, EMPTY_TEXT, EMPTY_TEXT);
        Operation dlOp = restoreOp(OP_ID, OperationKind.DOWNLOAD, dlInput, OperationState.COMPLETED,
            ApprovalMode.OWNER, new DecisionRecord.NoDecision(), new Deadline.None(),
            new Settlement.Settled(new RecordedResult.Executed(ExecutionOutcome.exited(0, List.of())), OutcomeCertainty.EXITED, Reconciliation.NOT_REQUIRED, NOW), AuditState.NONE, null);
        ArtifactSpec unsealedSpec = new ArtifactSpec(ArtifactDirection.DOWNLOAD, new FileName("dl.bin"), 10L, new ArtifactOrigin.Transfer(),
            new ArtifactDestination.Assigned(new PosixRemotePath("/tmp/dl.bin"), new TargetId("default"), REV, BindingKind.BOUND),
            OverwriteMode.FAIL_IF_EXISTS, Elevation.NONE, UploadProtocol.MCP_JSON_V1, ArtifactRetention.RELEASABLE, Duration.ofMinutes(5), null);
        artifacts.byOperation.put(OP_ID, new ArtifactRecord(ART_ID, unsealedSpec, ArtifactState.STAGING, 0L, 0, new ContentDigest.Pending(),
            new ArtifactSubmission.NotSubmitted(), new ArtifactProvenance.NoProvenance(), new ConsumeState.NotConsumed(), 1L, NOW, NOW.plusSeconds(60)));
        assertThat(p.presentOperation(dlOp, false, null).artifact()).isNull();
        artifacts.byOperation.put(OP_ID, new ArtifactRecord(ART_ID, unsealedSpec, ArtifactState.READY, 0L, 0, new ContentDigest.Pending(),
            new ArtifactSubmission.NotSubmitted(), new ArtifactProvenance.NoProvenance(), new ConsumeState.NotConsumed(), 1L, NOW, NOW.plusSeconds(60)));
        assertThat(p.presentOperation(dlOp, false, null).artifact()).isNull();
        assertThat(p.presentTransferData(artifacts.byOperation.get(OP_ID)).sha256()).isEqualTo("0".repeat(64));

        // 4. Staged artifact PINNED past expiresAt and null expectedSha256
        ArtifactUuid uuid = new ArtifactUuid(java.util.UUID.fromString("11111111-2222-4333-8444-555555555556"));
        ArtifactSpec pinnedSpec = new ArtifactSpec(ArtifactDirection.UPLOAD, new FileName("pin.txt"), 10L,
            new ArtifactOrigin.Staged(uuid, OWNER, VALID_KEY), new ArtifactDestination.Unassigned(), OverwriteMode.FAIL_IF_EXISTS, Elevation.NONE,
            UploadProtocol.MCP_JSON_V1, ArtifactRetention.PINNED, Duration.ofMinutes(5), null);
        ArtifactRecord pinnedRec = new ArtifactRecord(ART_ID, pinnedSpec, ArtifactState.READY, 10L, 1, new ContentDigest.Pending(),
            new ArtifactSubmission.NotSubmitted(), new ArtifactProvenance.NoProvenance(), new ConsumeState.NotConsumed(), 1L, NOW.minusSeconds(600), NOW.minusSeconds(1));
        StagedFile pinnedView = p.presentStagedFile(new StagedFileView(pinnedRec, List.of()));
        assertThat(pinnedView.state()).isEqualTo(StagedFileStateWire.READY);
        assertThat(pinnedView.sha256()).isEqualTo("0".repeat(64));

        // 5. Output page maxBytes > OUTPUT_PAGE_BYTES, multi-chunk read + skip (>16384), SeekableByteChannel position, early EOF
        byte[] big = new byte[40_000];
        java.util.Arrays.fill(big, (byte) 'A');
        FormatSpan bigSpan = new FormatSpan(0L, big.length, SHA, List.of(SHA));
        outputs.byOperation.put(OP_ID, new OutputManifest(OUT_ID, outBinding, OutputState.READY, NOW.plusSeconds(60),
            big.length, big.length, new OutputFormats(Map.of(OutputFormat.TEXT, bigSpan)), new StreamInfo.NoStream(), 1L));
        payloads.bytes = big;

        assertThatThrownBy(() -> p.readAdminOutputPage(OP_ID, 0, OperationViewPresenter.OUTPUT_PAGE_BYTES + 1))
            .isInstanceOf(RequestRefusedException.class);
        // Non-seekable skip > 16384 and read full page
        OutputPage bigRead = p.readAdminOutputPage(OP_ID, 17_000, OperationViewPresenter.OUTPUT_PAGE_BYTES);
        assertThat(bigRead.bytes()).isEqualTo(OperationViewPresenter.OUTPUT_PAGE_BYTES);

        // SeekableByteChannel cursor > 0 & early EOF in both skipChannel and readFormatRange
        OutputPayloadStore seekableAndShortStore = new OutputPayloadStore() {
            final boolean useSeekable = true;
            final boolean shortStream = false;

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
                if (useSeekable) {
                    byte[] data = "0123456789".getBytes(StandardCharsets.UTF_8);
                    return new PayloadRead(new java.nio.channels.SeekableByteChannel() {
                        private int pos;
                        private boolean open = true;

                        @Override
                        public int read(ByteBuffer dst) {
                            if (pos >= data.length) {
                                return -1;
                            }
                            int n = Math.min(dst.remaining(), data.length - pos);
                            dst.put(data, pos, n);
                            pos += n;
                            return n;
                        }

                        @Override
                        public int write(ByteBuffer src) {
                            throw new UnsupportedOperationException();
                        }

                        @Override
                        public long position() {
                            return pos;
                        }

                        @Override
                        public java.nio.channels.SeekableByteChannel position(long newPosition) {
                            pos = (int) newPosition;
                            return this;
                        }

                        @Override
                        public long size() {
                            return data.length;
                        }

                        @Override
                        public java.nio.channels.SeekableByteChannel truncate(long size) {
                            throw new UnsupportedOperationException();
                        }

                        @Override
                        public boolean isOpen() {
                            return open;
                        }

                        @Override
                        public void close() {
                            open = false;
                        }
                    }, data.length);
                }
                byte[] truncated = shortStream ? new byte[] {'x', 'y'} : new byte[0];
                return new PayloadRead(Channels.newChannel(new ByteArrayInputStream(truncated)), truncated.length);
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
                return Set.of();
            }

            @Override
            public DiskSpace usable() {
                return new DiskSpace(10_000_000L);
            }
        };
        OperationViewPresenter seekPresenter = presenter(List.of(), TargetLookup.NotRegistered::new, null,
            artifacts, outputs, seekableAndShortStore, new StubJournal(), null, null);
        assertThat(seekPresenter.readAdminOutputPage(OP_ID, 4, 4).text()).isEqualTo("4567");
    }

    private static Operation restoreOp(
        OperationId id,
        OperationKind kind,
        OperationInput input,
        OperationState state,
        ApprovalMode approvalMode,
        DecisionRecord decision,
        Deadline expiry,
        Settlement settlement,
        AuditState audit,
        ReconciledAs reconciledAs
    ) {
        CancellationRequest cancel = state == OperationState.TERMINATING
            ? new CancellationRequest.RequestedAt(NOW)
            : new CancellationRequest.NotRequested();
        return Operation.restore(new OperationSnapshot(
            id, new RequestKey(VALID_KEY), OWNER, new TargetId("default"), REV, kind, input, SHA,
            NOW, expiry, new ConflictKey.None(), state, 1L, NOW, approvalMode, decision, settlement,
            RecoveryReason.NONE, cancel, WRITE_PROFILE, audit, reconciledAs
        ));
    }

    private ResolvedTarget resolve(Target t) {
        ConnectionProfile reader = new ConnectionProfile("127.0.0.1", 22, "u", Setting.given("SHA256:test"), Setting.unset(), AuthMethod.KEY, Setting.given("k"), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY);
        ConnectionProfile writer = new ConnectionProfile("127.0.0.1", 22, "u", Setting.given("SHA256:test"), Setting.unset(), AuthMethod.KEY, Setting.given("k"), Setting.unset(), AccessMode.READ_WRITE, TtyMode.NO_TTY);
        return ResolvedTarget.of(t, reader, writer, digester);
    }

    private OperationViewPresenter presenter(
        List<Target> targets,
        TargetSource source,
        FilePathPolicy pathPolicy,
        ArtifactRegistry artifacts,
        OutputManifestStore outputs,
        OutputPayloadStore payloads,
        OperationJournal journal,
        WebSecuritySettings sec,
        DesktopLeaseBackend backend
    ) {
        ConfiguredTargets ct = () -> targets;
        FilePathPolicy effectivePolicy = pathPolicy != null ? pathPolicy : (_, _) -> new PathPolicyDecision.NotApplicable();
        return new OperationViewPresenter(ct, source, effectivePolicy, artifacts, outputs, payloads, journal, clock,
            fixedProvider(sec), fixedProvider(backend));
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

    private static Target target(String id, TargetOs os, DesktopSettings desktop) {
        return new Target(
            new TargetId(id),
            new TargetDisplayName("Target " + id),
            new ProfileAlias("read"),
            new ProfileAlias("write"),
            new ProfileAlias("rev1"),
            Toggle.ON,
            os,
            WindowsRuntime.none(),
            new CapacityOverride.Inherited(),
            new CapacityOverride.Inherited(),
            desktop
        );
    }

    private static final class StubArtifactRegistry implements ArtifactRegistry {

        private final Map<OperationId, ArtifactRecord> byOperation = new LinkedHashMap<>();

        @Override
        public ArtifactReservation reserve(ArtifactSpec spec, Instant at, DiskCheck disk) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ArtifactRecord append(ArtifactId id, int chunkNo, ChunkDigest chunk) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ArtifactRecord markReady(ArtifactId id, Digest sha256) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ArtifactRecord completeDownload(ArtifactId id, Digest sha256) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ArtifactReservation sizeDownload(ArtifactId id, long sizeBytes, DiskCheck disk) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<ArtifactRecord> find(ArtifactId id) {
            return Optional.empty();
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
            return Optional.ofNullable(byOperation.get(operationId));
        }

        @Override
        public List<ArtifactRecord> holding() {
            return List.of();
        }

        @Override
        public List<ChunkDigest> chunks(ArtifactId id) {
            return List.of();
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
            throw new UnsupportedOperationException();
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

    private static final class StubOutputManifestStore implements OutputManifestStore {

        private final Map<OperationId, OutputManifest> byOperation = new LinkedHashMap<>();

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

    private static final class StubOutputPayloadStore implements OutputPayloadStore {

        private byte[] bytes = new byte[0];
        private boolean throwOnRead;
        private OutputFormat lastFormat;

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
            this.lastFormat = format;
            if (throwOnRead) {
                ReadableByteChannel failing = new ReadableByteChannel() {
                    @Override
                    public int read(ByteBuffer dst) throws IOException {
                        throw new IOException("simulated read failure");
                    }

                    @Override
                    public boolean isOpen() {
                        return true;
                    }

                    @Override
                    public void close() {
                    }
                };
                return new PayloadRead(failing, bytes.length);
            }
            int start = span != null ? (int) Math.min(span.offsetBytes(), bytes.length) : 0;
            int end = span != null ? (int) Math.min(bytes.length, span.offsetBytes() + span.sizeBytes()) : bytes.length;
            byte[] slice = java.util.Arrays.copyOfRange(bytes, start, end);
            ReadableByteChannel nonSeekable = Channels.newChannel(new ByteArrayInputStream(slice));
            return new PayloadRead(nonSeekable, slice.length);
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
            return Set.of();
        }

        @Override
        public DiskSpace usable() {
            return new DiskSpace(1_000_000L);
        }
    }

    private static final class StubJournal implements OperationJournal {

        private final Map<OperationId, Operation> ops = new LinkedHashMap<>();

        @Override
        public JournalInsert accept(NewOperation spec, Admission admission) {
            throw new UnsupportedOperationException();
        }

        @Override
        public JournalInsert accept(NewOperation spec, Admission admission, OperationId id, Instant at, Runnable beforeInsert) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<Operation> find(OperationId id) {
            return Optional.ofNullable(ops.get(id));
        }

        @Override
        public Optional<Operation> findByRequestKey(RequestKey key) {
            return Optional.empty();
        }

        @Override
        public Operation save(Operation next, long expectedVersion) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Operation save(Operation next, long expectedVersion, Runnable beforeWrite) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<OperationEvent> events(OperationId id) {
            return List.of();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UI-0263")
    @Test
    @DisplayName("readAdminOutputPage fails closed with OUTPUT_CAPTURE_FAILED on premature EOF or zero-byte channel reads")
    void readOutputPageFailsClosedOnPrematureEofAndZeroByteRead() {
        StubArtifactRegistry artifacts = new StubArtifactRegistry();
        StubOutputManifestStore outputs = new StubOutputManifestStore();
        OutputBinding outBinding = new OutputBinding(OP_ID, new OutputTarget.Bound(new TargetId("default"), REV));
        byte[] content = "hello world".getBytes(StandardCharsets.UTF_8);
        FormatSpan span = new FormatSpan(0L, content.length, SHA, List.of(SHA));
        outputs.byOperation.put(OP_ID, new OutputManifest(
            OUT_ID, outBinding, OutputState.READY, NOW.plusSeconds(3600),
            content.length, content.length, new OutputFormats(Map.of(OutputFormat.TEXT, span)), new StreamInfo.NoStream(), 1L
        ));
        for (int readReturn : new int[]{-1, 0}) {
            OutputPayloadStore payloads = new OutputPayloadStore() {
                @Override
                public long append(OutputId id, StreamFrame frame) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public OutputFormats finish(OutputId id, byte[] json, byte[] text) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public PayloadRead openFormat(OutputId id, OutputFormat format, FormatSpan sp) {
                    ReadableByteChannel bad = new ReadableByteChannel() {
                        private boolean closed;

                        @Override
                        public int read(ByteBuffer dst) {
                            return readReturn;
                        }

                        @Override
                        public boolean isOpen() {
                            return !closed;
                        }

                        @Override
                        public void close() {
                            closed = true;
                        }
                    };
                    return new PayloadRead(bad, sp.sizeBytes());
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
                    return Set.of();
                }

                @Override
                public DiskSpace usable() {
                    return new DiskSpace(1_000_000L);
                }
            };
            OperationViewPresenter p = presenter(
                List.of(), TargetLookup.NotRegistered::new, null,
                artifacts, outputs, payloads, new StubJournal(), null, null
            );
            assertThatThrownBy(() -> p.readAdminOutputPage(OP_ID, 0L, 8))
                .isInstanceOf(RequestRefusedException.class)
                .extracting(ex -> ((RequestRefusedException) ex).code())
                .isEqualTo(ExecutionErrorCode.OUTPUT_CAPTURE_FAILED);
            assertThatThrownBy(() -> p.readAdminOutputPage(OP_ID, 4L, 4))
                .isInstanceOf(RequestRefusedException.class)
                .extracting(ex -> ((RequestRefusedException) ex).code())
                .isEqualTo(ExecutionErrorCode.OUTPUT_CAPTURE_FAILED);
        }
    }
}
