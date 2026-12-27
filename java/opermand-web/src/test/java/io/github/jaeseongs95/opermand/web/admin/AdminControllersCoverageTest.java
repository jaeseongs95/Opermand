package io.github.jaeseongs95.opermand.web.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.Serial;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ReadableByteChannel;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockAsyncContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.scheduling.concurrent.SimpleAsyncTaskScheduler;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.admission.AdmissionGate;
import io.github.jaeseongs95.opermand.app.admission.IntakeRateLimiter;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactBudget;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactDestination;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactDirection;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactImporter;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactOrigin;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactPayloadStore;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactProvenance;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRecord;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRefusal;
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
import io.github.jaeseongs95.opermand.app.capacity.CapacityService;
import io.github.jaeseongs95.opermand.app.capacity.CapacityState;
import io.github.jaeseongs95.opermand.app.capacity.ConfiguredTargets;
import io.github.jaeseongs95.opermand.app.capacity.RuntimeCapacityStore;
import io.github.jaeseongs95.opermand.app.device.DeviceTokenService;
import io.github.jaeseongs95.opermand.app.device.DeviceTokenStore;
import io.github.jaeseongs95.opermand.app.event.ChangeWaiters;
import io.github.jaeseongs95.opermand.app.event.OperationEvents;
import io.github.jaeseongs95.opermand.app.event.WaitResult;
import io.github.jaeseongs95.opermand.app.execution.SourcePlanRegistry;
import io.github.jaeseongs95.opermand.app.file.DirectTransferService;
import io.github.jaeseongs95.opermand.app.file.StagedBegin;
import io.github.jaeseongs95.opermand.app.file.StagedFileService;
import io.github.jaeseongs95.opermand.app.history.HistoryService;
import io.github.jaeseongs95.opermand.app.journal.HistoryCursor;
import io.github.jaeseongs95.opermand.app.journal.HistoryFilter;
import io.github.jaeseongs95.opermand.app.journal.HistoryPage;
import io.github.jaeseongs95.opermand.app.journal.HistoryQuery;
import io.github.jaeseongs95.opermand.app.journal.JournalInsert;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.app.journal.OperationQueueView;
import io.github.jaeseongs95.opermand.app.journal.TargetFilter;
import io.github.jaeseongs95.opermand.app.lifecycle.MaintenanceService;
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
import io.github.jaeseongs95.opermand.app.policy.CommandPolicyService;
import io.github.jaeseongs95.opermand.app.policy.CommandPolicyStore;
import io.github.jaeseongs95.opermand.app.remote.CancelToken;
import io.github.jaeseongs95.opermand.app.remote.CommandKind;
import io.github.jaeseongs95.opermand.app.remote.ElevationPlan;
import io.github.jaeseongs95.opermand.app.remote.ExecReply;
import io.github.jaeseongs95.opermand.app.remote.PathPolicyBinding;
import io.github.jaeseongs95.opermand.app.remote.PathPolicyDecision;
import io.github.jaeseongs95.opermand.app.remote.PermissionSupport;
import io.github.jaeseongs95.opermand.app.remote.PreparedCommand;
import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.app.remote.SourceArguments;
import io.github.jaeseongs95.opermand.app.remote.StdinBytes;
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
import io.github.jaeseongs95.opermand.domain.device.DeviceToken;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenId;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenSummary;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.file.FileBinding;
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
import io.github.jaeseongs95.opermand.domain.operation.ApprovalMode;
import io.github.jaeseongs95.opermand.domain.operation.AuditState;
import io.github.jaeseongs95.opermand.domain.operation.CancellationRequest;
import io.github.jaeseongs95.opermand.domain.operation.CommandInput;
import io.github.jaeseongs95.opermand.domain.operation.ConflictKey;
import io.github.jaeseongs95.opermand.domain.operation.Deadline;
import io.github.jaeseongs95.opermand.domain.operation.DecisionRecord;
import io.github.jaeseongs95.opermand.domain.operation.DownloadInput;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionOutcome;
import io.github.jaeseongs95.opermand.domain.operation.Elevation;
import io.github.jaeseongs95.opermand.domain.operation.NewOperation;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OperationEvent;
import io.github.jaeseongs95.opermand.domain.operation.OperationInput;
import io.github.jaeseongs95.opermand.domain.operation.OperationKind;
import io.github.jaeseongs95.opermand.domain.operation.OperationSnapshot;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.operation.OutcomeCertainty;
import io.github.jaeseongs95.opermand.domain.operation.OverwriteMode;
import io.github.jaeseongs95.opermand.domain.operation.Reconciliation;
import io.github.jaeseongs95.opermand.domain.operation.ReconciliationEvidence;
import io.github.jaeseongs95.opermand.domain.operation.RecordedResult;
import io.github.jaeseongs95.opermand.domain.operation.RecoveryReason;
import io.github.jaeseongs95.opermand.domain.operation.Settlement;
import io.github.jaeseongs95.opermand.domain.operation.SourceInput;
import io.github.jaeseongs95.opermand.domain.operation.StateCounts;
import io.github.jaeseongs95.opermand.domain.operation.UploadInput;
import io.github.jaeseongs95.opermand.domain.operation.UploadProtocol;
import io.github.jaeseongs95.opermand.domain.path.PathSyntax;
import io.github.jaeseongs95.opermand.domain.path.PosixRemotePath;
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
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.domain.target.Toggle;
import io.github.jaeseongs95.opermand.domain.target.TtyMode;
import io.github.jaeseongs95.opermand.domain.target.WindowsRuntime;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.domain.text.SourceText;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.web.presentation.AdminExceptionHandler;
import io.github.jaeseongs95.opermand.web.presentation.HttpStatusTable;
import io.github.jaeseongs95.opermand.web.presentation.OperationViewPresenter;
import io.github.jaeseongs95.opermand.web.presentation.ResultPresenter;
import io.github.jaeseongs95.opermand.domain.auth.AdminAuthMode;
import io.github.jaeseongs95.opermand.web.security.AdminPrincipal;
import io.github.jaeseongs95.opermand.web.security.BrowserSessionAdapter;
import io.github.jaeseongs95.opermand.web.security.UiTicketSigner;
import io.github.jaeseongs95.opermand.web.security.WebSecuritySettings;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/** Standalone MockMvc behavioral and boundary tests for admin controllers. */
@VeridgerKind("INT")
class AdminControllersCoverageTest {

    private static final Instant NOW = Instant.parse("2026-12-01T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Digester DIGESTER = new Sha256Digester();
    private static final Digest SHA = DIGESTER.digestUtf8("sample");
    private static final String ADMIN_TOKEN = "admin-test-secret-token-1234";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final List<SimpleAsyncTaskScheduler> createdSchedulers = new ArrayList<>();

    @org.junit.jupiter.api.AfterEach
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

    @VeridgerCase("SSH_PORTAL-TC-INT-0395")
    @Test
    @DisplayName("AdminSystemController validates capacity, command-policy, maintenance, and per-target automation metrics")
    void exercisesAdminSystemControllerBranches() throws Exception {
        ResolvedTarget defTarget = resolvedLinuxTarget();
        ConfiguredTargets ct = () -> List.of(defTarget.target());
        TargetSource source = id -> "default".equals(id.value()) ? new TargetLookup.Found(defTarget) : new TargetLookup.NotRegistered(id);

        InMemoryMaintenanceStore maintStore = new InMemoryMaintenanceStore();
        CapacityService capacityService = newCapacityService(maintStore, ct);

        AtomicReference<PolicySnapshot> policyRef = new AtomicReference<>(new PolicySnapshot(0L, CommandPolicyDocument.empty()));
        CommandPolicyService policyService = newInMemoryPolicyService(policyRef, maintStore);

        List<Operation> metricsOps = new ArrayList<>();
        int seq = 0;
        for (OperationState st : OperationState.values()) {
            metricsOps.add(operationInState(String.format("%048x", ++seq), "metric_key_000000000" + seq, defTarget, OperationKind.COMMAND,
                new CommandInput(new CommandText("echo"), new Utf8Text(""), new Utf8Text("")), st));
        }
        AtomicBoolean reportRunningCounts = new AtomicBoolean(false);
        OperationQueueView queueView = new OperationQueueView() {
            @Override
            public StateCounts counts() {
                if (!reportRunningCounts.get()) {
                    return StateCounts.none();
                }
                Map<OperationState, Integer> map = new EnumMap<>(OperationState.class);
                map.put(OperationState.PENDING, 1);
                map.put(OperationState.RUNNING, 2);
                return new StateCounts(map);
            }

            @Override
            public StateCounts countsForTarget(TargetId targetId) {
                Map<OperationState, Integer> map = new EnumMap<>(OperationState.class);
                for (Operation op : metricsOps) {
                    if (op.targetId().equals(targetId)) {
                        map.merge(op.state(), 1, Integer::sum);
                    }
                }
                return new StateCounts(map);
            }

            @Override
            public SchedulingView schedulingView(ConcurrencyLimits limits, Instant now, int limit) {
                return new SchedulingView(List.of(), 0, Map.of(), 0, Map.of(), Set.of(), limits, now);
            }

            @Override
            public List<Operation> inStates(Set<OperationState> states, TargetFilter filter, int limit) {
                return metricsOps;
            }
        };
        MaintenanceService maintenanceService = new MaintenanceService(maintStore, queueView, CLOCK);
        AdminRequestHelper helper = newHelper(ct, source, new InMemoryDeviceStore());
        ReleaseCheckPort releasePort = _ -> new ReleaseCheckPort.ReleaseStatusView("3.0.1", "3.0.1", false, ReleaseCheckStatus.UP_TO_DATE, ReleaseCheckPort.DEFAULT_RELEASE_URL, null, NOW.toEpochMilli());

        MockMvc mvc = MockMvcBuilders.standaloneSetup(new AdminSystemController(releasePort, capacityService, policyService, maintenanceService, queueView, helper))
            .setControllerAdvice(new AdminExceptionHandler(new ResultPresenter(new HttpStatusTable())))
            .build();

        // Version & self-update input/unavailable branches
        TestingAuthenticationToken ownerPrincipal = new TestingAuthenticationToken(
            new io.github.jaeseongs95.opermand.web.security.AdminPrincipal.OwnerToken(),
            null,
            List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_OWNER"))
        );
        ownerPrincipal.setAuthenticated(true);
        mvc.perform(get("/api/version?refresh=1"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("up_to_date"));
        mvc.perform(post("/api/version/update").principal(ownerPrincipal).header(org.springframework.http.HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON)
            .content("{\"acknowledged\":false}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));
        mvc.perform(post("/api/version/update").principal(ownerPrincipal).header(org.springframework.http.HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON)
            .content("{\"acknowledged\":true,\"expectedTag\":123}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));
        mvc.perform(post("/api/version/update").principal(ownerPrincipal).header(org.springframework.http.HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON)
            .content("{\"acknowledged\":true,\"expectedTag\":\"  \"}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));
        mvc.perform(post("/api/version/update").principal(ownerPrincipal).header(org.springframework.http.HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON)
            .content("{\"acknowledged\":true,\"expectedTag\":\"v3.4.0\"}"))
            .andExpect(status().isServiceUnavailable())
            .andExpect(jsonPath("$.code").value("SELF_UPDATE_UNAVAILABLE"));
        mvc.perform(post("/api/version/update").principal(ownerPrincipal).contentType(MediaType.APPLICATION_JSON)
            .content("{\"acknowledged\":true,\"expectedTag\":\"v3.4.0\"}"))
            .andExpect(status().isUnauthorized())
            .andExpect(jsonPath("$.code").value("OWNER_REAUTH_REQUIRED"));

        // Capacity valid & invalid branches
        mvc.perform(get("/api/capacity")).andExpect(status().isOk()).andExpect(jsonPath("$.version").value(1));
        mvc.perform(post("/api/capacity").principal(ownerPrincipal).header(org.springframework.http.HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON)
            .content("{\"version\":1,\"queueCapacity\":50,\"maxConcurrency\":4,\"targets\":null}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(2));
        mvc.perform(post("/api/capacity").principal(ownerPrincipal).header(org.springframework.http.HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON)
            .content("{\"expectedVersion\":2,\"queueCapacity\":50,\"maxConcurrency\":4,\"targets\":[{\"targetId\":\"default\",\"queueCapacity\":10,\"maxConcurrency\":null}]}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(3));

        for (Map.Entry<String, String> badCap : List.of(
            Map.entry("{\"queueCapacity\":50,\"maxConcurrency\":4}", "INVALID_CAPACITY_STATE"),
            Map.entry("{\"version\":\"bad\",\"queueCapacity\":50,\"maxConcurrency\":4}", "INVALID_CAPACITY_STATE"),
            Map.entry("{\"version\":0,\"queueCapacity\":50,\"maxConcurrency\":4}", "INVALID_CAPACITY_STATE"),
            Map.entry("{\"version\":3,\"queueCapacity\":\"bad\",\"maxConcurrency\":4}", "INVALID_CAPACITY_STATE"),
            Map.entry("{\"version\":3,\"queueCapacity\":0,\"maxConcurrency\":4}", "INVALID_CAPACITY_STATE"),
            Map.entry("{\"version\":3,\"queueCapacity\":50,\"maxConcurrency\":4,\"targets\":{}}", "INVALID_CAPACITY_TARGETS"),
            Map.entry("{\"version\":3,\"queueCapacity\":50,\"maxConcurrency\":4,\"targets\":[\"not-obj\"]}", "INVALID_CAPACITY_TARGET"),
            Map.entry("{\"version\":3,\"queueCapacity\":50,\"maxConcurrency\":4,\"targets\":[{\"targetId\":123}]}", "INVALID_CAPACITY_TARGET"),
            Map.entry("{\"version\":3,\"queueCapacity\":50,\"maxConcurrency\":4,\"targets\":[{\"targetId\":\"BAD TARGET!\"}]}", "INVALID_CAPACITY_TARGET"),
            Map.entry("{\"version\":3,\"queueCapacity\":4294967297,\"maxConcurrency\":4}", "INVALID_CAPACITY_STATE"),
            Map.entry("{\"version\":3,\"queueCapacity\":-2147483649,\"maxConcurrency\":4}", "INVALID_CAPACITY_STATE"),
            Map.entry("{\"version\":18446744073709551617,\"queueCapacity\":50,\"maxConcurrency\":4}", "INVALID_CAPACITY_STATE"),
            Map.entry("{\"version\":-18446744073709551617,\"queueCapacity\":50,\"maxConcurrency\":4}", "INVALID_CAPACITY_STATE"),
            Map.entry("{\"version\":3,\"queueCapacity\":1.5,\"maxConcurrency\":4}", "INVALID_CAPACITY_STATE"),
            Map.entry("{\"version\":1e30,\"queueCapacity\":50,\"maxConcurrency\":4}", "INVALID_CAPACITY_STATE")
        )) {
            mvc.perform(post("/api/capacity").principal(ownerPrincipal).header(org.springframework.http.HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON).content(badCap.getKey()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(badCap.getValue()));
        }

        // Command policy review & set reject wrong Content-Type / Content-Encoding with 415
        mvc.perform(post("/api/command-policy/review").contentType(MediaType.TEXT_PLAIN).content("{}"))
            .andExpect(status().isUnsupportedMediaType())
            .andExpect(jsonPath("$.code").value("JSON_REQUIRED"));
        mvc.perform(post("/api/command-policy/review").contentType(MediaType.APPLICATION_JSON).header("Content-Encoding", "gzip").content("{}"))
            .andExpect(status().isUnsupportedMediaType())
            .andExpect(jsonPath("$.code").value("JSON_REQUIRED"));
        mvc.perform(post("/api/command-policy").principal(ownerPrincipal).contentType(MediaType.TEXT_PLAIN).content("{}"))
            .andExpect(status().isUnsupportedMediaType())
            .andExpect(jsonPath("$.code").value("JSON_REQUIRED"));
        mvc.perform(post("/api/command-policy").principal(ownerPrincipal).contentType(MediaType.APPLICATION_JSON).header("Content-Encoding", "gzip").content("{}"))
            .andExpect(status().isUnsupportedMediaType())
            .andExpect(jsonPath("$.code").value("JSON_REQUIRED"));

        // Command policy review & set: valid (explicit Linux & Windows rules, omitted connection fallback, null/explicit toggles & source contracts)
        mvc.perform(get("/api/command-policy")).andExpect(status().isOk());
        String connHex = defTarget.connection().hex();
        String validPolicyJson = "{\"policy\":{\"targets\":["
            + "{\"targetId\":\"default\",\"targetConnection\":\"" + connHex + "\",\"profile\":\"rw\",\"os\":\"linux\","
            + "\"commands\":[\"ls\"],\"deniedCommands\":[\"rm\"],\"automaticUploads\":true,\"automaticDownloads\":false,"
            + "\"automaticSudo\":null,\"testServer\":false,\"sourceExecutionContract\":\"python-source-v1\"}"
            + "]},\"expectedRevision\":0}";
        String reviewResp = mvc.perform(post("/api/command-policy/review").principal(ownerPrincipal).header(org.springframework.http.HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON).content(validPolicyJson))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String reviewToken = JSON.readTree(reviewResp).path("reviewToken").asString();

        TestingAuthenticationToken staleOwnerSession = new TestingAuthenticationToken(new AdminPrincipal.OwnerSession("stale-owner"), null, "ROLE_OWNER");
        staleOwnerSession.setAuthenticated(true);
        mvc.perform(post("/api/command-policy").principal(staleOwnerSession).contentType(MediaType.APPLICATION_JSON)
            .content("{\"policy\":{\"targets\":[]},\"expectedRevision\":0,\"reviewToken\":\"t\",\"acknowledged\":true}"))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("OWNER_REAUTH_REQUIRED"));

        mvc.perform(post("/api/command-policy").principal(ownerPrincipal).header(org.springframework.http.HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON)
            .content("{\"policy\":{\"targets\":["
                + "{\"targetId\":\"default\",\"targetConnection\":\"" + connHex + "\",\"profile\":\"rw\",\"os\":\"linux\","
                + "\"commands\":[\"ls\"],\"deniedCommands\":[\"rm\"],\"automaticUploads\":true,\"automaticDownloads\":false,"
                + "\"automaticSudo\":null,\"testServer\":false,\"sourceExecutionContract\":\"python-source-v1\"}"
                + "]},\"expectedRevision\":0,\"reviewToken\":\"" + reviewToken + "\",\"acknowledged\":true}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.revision").value(1));
        mvc.perform(post("/api/command-policy").principal(ownerPrincipal).contentType(MediaType.APPLICATION_JSON)
            .content("{\"policy\":{\"targets\":[]},\"expectedRevision\":1,\"reviewToken\":\"" + reviewToken + "\",\"acknowledged\":true}"))
            .andExpect(status().isUnauthorized())
            .andExpect(jsonPath("$.code").value("OWNER_REAUTH_REQUIRED"));

        // Policy with Windows rule, fallback target resolution, and null targets -> empty doc
        mvc.perform(post("/api/command-policy/review").principal(ownerPrincipal).header(org.springframework.http.HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON)
            .content("{\"policy\":{\"targets\":null},\"expectedRevision\":1}"))
            .andExpect(status().isOk());
        mvc.perform(post("/api/command-policy/review").principal(ownerPrincipal).header(org.springframework.http.HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON)
            .content("{\"policy\":{\"targets\":[{\"targetId\":\"default\",\"sourceExecutionContract\":\"none\"}]},\"expectedRevision\":1}"))
            .andExpect(status().isOk());
        mvc.perform(post("/api/command-policy/review").principal(ownerPrincipal).header(org.springframework.http.HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON)
            .content("{\"policy\":{\"targets\":[{\"targetId\":\"win1\",\"targetConnection\":\"" + connHex + "\",\"profile\":\"rw\",\"os\":\"windows\",\"commands\":[\"dir.exe\"]}]},\"expectedRevision\":1}"))
            .andExpect(status().isOk());

        // Invalid policy payloads covering all parse errors
        for (String badSet : List.of(
            "{\"policy\":{},\"expectedRevision\":-1,\"reviewToken\":\"t\",\"acknowledged\":true}",
            "{\"policy\":{},\"expectedRevision\":\"x\",\"reviewToken\":\"t\",\"acknowledged\":true}",
            "{\"policy\":{},\"expectedRevision\":1,\"reviewToken\":123,\"acknowledged\":true}",
            "{\"policy\":{},\"expectedRevision\":1,\"reviewToken\":\"t\",\"acknowledged\":\"yes\"}"
        )) {
            mvc.perform(post("/api/command-policy").principal(ownerPrincipal).header(org.springframework.http.HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON).content(badSet))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));
        }
        // Invalid policy payloads covering all parse errors (including overlapping commands/deniedCommands -> TargetRule IAE)
        for (String badReview : List.of(
            "{\"policy\":\"not-obj\",\"expectedRevision\":1}",
            "{\"policy\":{\"targets\":{}},\"expectedRevision\":1}",
            "{\"policy\":{\"targets\":[\"bad\"]},\"expectedRevision\":1}",
            "{\"policy\":{\"targets\":[{\"targetId\":123}]},\"expectedRevision\":1}",
            "{\"policy\":{\"targets\":[{\"targetId\":\"BAD!\"}]},\"expectedRevision\":1}",
            "{\"policy\":{\"targets\":[{\"targetId\":\"default\",\"targetConnection\":\"" + connHex + "\",\"profile\":\"rw\",\"os\":\"macos\"}]},\"expectedRevision\":1}",
            "{\"policy\":{\"targets\":[{\"targetId\":\"default\",\"targetConnection\":\"not-hex\",\"profile\":\"rw\",\"os\":\"linux\"}]},\"expectedRevision\":1}",
            "{\"policy\":{\"targets\":[{\"targetId\":\"default\",\"commands\":{}}]},\"expectedRevision\":1}",
            "{\"policy\":{\"targets\":[{\"targetId\":\"default\",\"commands\":[123]}]},\"expectedRevision\":1}",
            "{\"policy\":{\"targets\":[{\"targetId\":\"default\",\"commands\":[\"\"]}]},\"expectedRevision\":1}",
            "{\"policy\":{\"targets\":[{\"targetId\":\"default\",\"commands\":[\"ls\",\"ls\"]}]},\"expectedRevision\":1}",
            "{\"policy\":{\"targets\":[{\"targetId\":\"default\",\"automaticUploads\":\"yes\"}]},\"expectedRevision\":1}",
            "{\"policy\":{\"targets\":[{\"targetId\":\"default\",\"sourceExecutionContract\":123}]},\"expectedRevision\":1}",
            "{\"policy\":{\"targets\":[{\"targetId\":\"default\",\"sourceExecutionContract\":\"ruby-v1\"}]},\"expectedRevision\":1}",
            "{\"policy\":{\"targets\":[{\"targetId\":\"default\"},{\"targetId\":\"default\"}]},\"expectedRevision\":1}"
        )) {
            mvc.perform(post("/api/command-policy/review").principal(ownerPrincipal).header(org.springframework.http.HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON).content(badReview))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));
        }

        // Maintenance lifecycle + invalid X-Maintenance-Compare-Required header
        mvc.perform(get("/api/maintenance/capabilities")).andExpect(status().isOk());
        mvc.perform(get("/api/maintenance/status")).andExpect(status().isOk());
        mvc.perform(post("/api/maintenance/reserve").header("X-Maintenance-Owner", "op-1")).andExpect(status().isOk());
        mvc.perform(post("/api/maintenance/preservation/capture").header("X-Maintenance-Owner", "op-1")).andExpect(status().isOk());
        mvc.perform(get("/api/maintenance/preservation/compare").header("X-Maintenance-Owner", "op-1").header("X-Maintenance-Preservation-Contract", "durable-v1")).andExpect(status().isOk());
        mvc.perform(post("/api/maintenance/release").header("X-Maintenance-Owner", "op-1").header("X-Maintenance-Compare-Required", "0"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));
        mvc.perform(post("/api/maintenance/release").header("X-Maintenance-Owner", "op-1").header("X-Maintenance-Compare-Required", "1").header("X-Maintenance-Preservation-Contract", "durable-v1"))
            .andExpect(status().isOk());

        // Automation metrics: unfiltered, empty target, and per-target across all states
        reportRunningCounts.set(true);
        mvc.perform(get("/api/automation-metrics")).andExpect(status().isOk()).andExpect(jsonPath("$.pending").value(1));
        mvc.perform(get("/api/automation-metrics?target=")).andExpect(status().isOk());
        mvc.perform(get("/api/automation-metrics?target=default")).andExpect(status().isOk())
            .andExpect(jsonPath("$.pending").value(1))
            .andExpect(jsonPath("$.queued").value(1))
            .andExpect(jsonPath("$.running").value(3))
            .andExpect(jsonPath("$.completed").value(1))
            .andExpect(jsonPath("$.failed").value(1))
            .andExpect(jsonPath("$.denied").value(1))
            .andExpect(jsonPath("$.unknown").value(1));
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0396")
    @Test
    @DisplayName("Covers FileTransferAdminController, StagedFileAdminController, and DownloadCapabilityController branches")
    void exercisesFileTransferStagedAndDownloadControllers() throws Exception {
        ResolvedTarget defTarget = resolvedLinuxTarget();
        ConfiguredTargets ct = () -> List.of(defTarget.target());
        TargetSource source = id -> "default".equals(id.value()) ? new TargetLookup.Found(defTarget) : new TargetLookup.NotRegistered(id);
        CurrentTargets currentTargets = new CurrentTargets(source);
        TargetPlatformRegistry platforms = new TargetPlatformRegistry(List.of(platform(TargetOs.LINUX), platform(TargetOs.WINDOWS)));
        InMemoryMaintenanceStore maintStore = new InMemoryMaintenanceStore();
        InMemoryJournal journal = new InMemoryJournal();
        InMemoryArtifactRegistry registry = new InMemoryArtifactRegistry();
        InMemoryArtifactPayloadStore payloads = new InMemoryArtifactPayloadStore();
        OperationIdGenerator idGen = new OperationIdGenerator(new SecureRandom());
        OperationIntake intake = newIntake(journal, maintStore, currentTargets, platforms, idGen);

        AtomicBoolean refuseDirectBegin = new AtomicBoolean();
        AtomicBoolean throwCloseVerified = new AtomicBoolean();
        AtomicBoolean returnUnassignedDownload = new AtomicBoolean();
        AtomicBoolean returnNullArtifactAfterVerify = new AtomicBoolean();
        AtomicInteger verifiedCloseCalls = new AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger verifiedDownloadLookupCalls = new java.util.concurrent.atomic.AtomicInteger();
        AtomicReference<DirectTransferService.TransferStatusView> overrideStatus = new AtomicReference<>();

        DirectTransferService directTransfer = new DirectTransferService(
            registry, payloads, maintStore, currentTargets, platforms,
            StagingTimes.defaults(), DIGESTER, idGen, CLOCK, (spec, id) -> intake.submit(spec, id).id(), journal
        ) {
            @Override
            public DirectBegin beginUpload(
                OwnerId owner, RequestKey operationKey, TargetId targetId, TargetRevision expectedRevision,
                RemotePath remotePath, FileName fileName, long sizeBytes, Digest expectedSha256,
                OverwriteMode overwrite, Elevation elevation, UploadProtocol protocol
            ) {
                if (refuseDirectBegin.get()) {
                    return new DirectBegin.Refused(ArtifactRefusal.of(new ArtifactReservation.DiskSpaceInsufficient(100L, 10L, 10L)));
                }
                return super.beginUpload(owner, operationKey, targetId, expectedRevision, remotePath, fileName, sizeBytes, expectedSha256, overwrite, elevation, protocol);
            }

            @Override
            public TransferStatusView status(ArtifactId id, OwnerId ownerFilter) {
                TransferStatusView custom = overrideStatus.getAndSet(null);
                if (custom != null) {
                    return custom;
                }
                return super.status(id, ownerFilter);
            }

            @Override
            public VerifiedDownload requireVerifiedDownload(OperationId operationId, OwnerId ownerFilter, java.util.function.BiPredicate<ArtifactRecord, Digest> beforeOpen) {
                verifiedDownloadLookupCalls.incrementAndGet();
                VerifiedDownload v = buildVerified(operationId);
                beforeOpen.test(v.artifact(), v.sha256());
                if (returnNullArtifactAfterVerify.get()) {
                    return new VerifiedDownload(null, v.sha256(), v.payload());
                }
                return v;
            }

            @Override
            public VerifiedDownload requireVerifiedDownload(OperationId operationId, OwnerId ownerFilter) {
                return buildVerified(operationId);
            }

            @Override
            public VerifiedDownload requireVerifiedDownload(OperationId operationId) {
                return buildVerified(operationId);
            }

            private VerifiedDownload buildVerified(OperationId opId) {
                byte[] bytes = "dl-body".getBytes(StandardCharsets.UTF_8);
                Digest sha = DIGESTER.digest(bytes);
                ArtifactDestination dest = returnUnassignedDownload.get()
                    ? new ArtifactDestination.Unassigned()
                    : new ArtifactDestination.Assigned(new PosixRemotePath("/tmp/dl.bin"), defTarget.target().id(), defTarget.revision(), BindingKind.BOUND);
                ArtifactSpec spec = new ArtifactSpec(ArtifactDirection.DOWNLOAD, new FileName("dl.bin"), bytes.length,
                    new ArtifactOrigin.Transfer(), dest, OverwriteMode.REPLACE, Elevation.NONE, UploadProtocol.UNSPECIFIED,
                    ArtifactRetention.RELEASABLE, Duration.ofMinutes(5), sha);
                ArtifactRecord rec = new ArtifactRecord(new ArtifactId("a".repeat(48)), spec, ArtifactState.READY,
                    bytes.length, 1, new ContentDigest.Sealed(sha), new ArtifactSubmission.SubmittedAs(opId),
                    new ArtifactProvenance.NoProvenance(), new ConsumeState.NotConsumed(), 1L, NOW, NOW.plusSeconds(300));
                ReadableByteChannel ch = new ReadableByteChannel() {
                    private final ByteArrayInputStream in = new ByteArrayInputStream(bytes);
                    private boolean open = true;

                    @Override
                    public int read(ByteBuffer dst) throws IOException {
                        byte[] buf = new byte[dst.remaining()];
                        int n = in.read(buf);
                        if (n > 0) {
                            dst.put(buf, 0, n);
                        }
                        return n;
                    }

                    @Override
                    public boolean isOpen() {
                        return open;
                    }

                    @Override
                    public void close() throws IOException {
                        open = false;
                        verifiedCloseCalls.incrementAndGet();
                        if (throwCloseVerified.get()) {
                            throw new IOException("close boom");
                        }
                    }
                };
                return new VerifiedDownload(rec, sha, new PayloadRead(ch, bytes.length));
            }
        };

        AtomicBoolean refuseStagedBegin = new AtomicBoolean();
        StagedFileService stagedFiles = new StagedFileService(
            registry, payloads, new ArtifactImporter(registry, payloads, DIGESTER, CLOCK),
            maintStore, (spec, id) -> intake.submit(spec, id).id(), journal, StagingTimes.defaults(),
            new ArtifactUuidGenerator(new SecureRandom()), idGen, DIGESTER, CLOCK
        ) {
            @Override
            public StagedBegin begin(OwnerId owner, String operationKey, FileName fileName, long sizeBytes, Digest expectedSha256) {
                if (refuseStagedBegin.get()) {
                    return new StagedBegin.Refused(ArtifactRefusal.of(new ArtifactReservation.DiskSpaceInsufficient(100L, 10L, 10L)));
                }
                return super.begin(owner, operationKey, fileName, sizeBytes, expectedSha256);
            }
        };

        WebSecuritySettings sec = new WebSecuritySettings(
            AdminAuthMode.TOKEN, null, SecretValue.of(ADMIN_TOKEN), "https://admin.opermand.test",
            "", "", null, "", SecretValue.of("ticket-signing-secret-1234"), "", "", false
        );
        UiTicketSigner ticketSigner = new UiTicketSigner(sec, CLOCK);
        OperationViewPresenter presenter = new OperationViewPresenter(ct, source, (_, _) -> new PathPolicyDecision.NotApplicable(), registry, new EmptyOutputManifestStore(), new EmptyOutputPayloadStore(), journal, CLOCK, emptyProvider(), emptyProvider());
        AdminRequestHelper helper = new AdminRequestHelper(JSON, new DeviceTokenService(new InMemoryDeviceStore(), _ -> { }, DIGESTER, CLOCK, new java.security.SecureRandom()), new BrowserSessionAdapter(CLOCK), sec, ct, source);

        DownloadCapabilityController downloadController = new DownloadCapabilityController(directTransfer, ticketSigner);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(
                new FileTransferAdminController(directTransfer, intake, DIGESTER, ticketSigner, presenter, helper),
                new StagedFileAdminController(stagedFiles, presenter, helper),
                downloadController
            )
            .setControllerAdvice(new AdminExceptionHandler(new ResultPresenter(new HttpStatusTable())))
            .build();

        TestingAuthenticationToken ownerAuth = new TestingAuthenticationToken(new AdminPrincipal.OwnerToken(), null, "ROLE_OWNER");
        ownerAuth.setAuthenticated(true);

        byte[] data = "upload-bytes".getBytes(StandardCharsets.UTF_8);
        String shaHex = DIGESTER.digest(data).hex();
        String b64 = Base64.getEncoder().encodeToString(data);

        // FileTransferAdminController: begin refusal, validation errors, valid begin/status/chunk/finish/download/link
        refuseDirectBegin.set(true);
        mvc.perform(post("/api/files/uploads").principal(ownerAuth).header("Authorization", "Bearer " + ADMIN_TOKEN)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"fileName\":\"a.txt\",\"size\":" + data.length + ",\"sha256\":\"" + shaHex + "\",\"remotePath\":\"/tmp/a.txt\",\"target\":null,\"overwrite\":null,\"elevate\":true}"))
            .andExpect(status().isInsufficientStorage())
            .andExpect(jsonPath("$.code").value("ARTIFACT_STORAGE_FULL"));
        refuseDirectBegin.set(false);

        for (Map.Entry<String, String> badUpload : List.of(
            Map.entry("{\"fileName\":123,\"size\":1,\"sha256\":\"" + shaHex + "\",\"remotePath\":\"/tmp/a.txt\"}", "INVALID_OPERATION_INPUT"),
            Map.entry("{\"fileName\":\"a.txt\",\"size\":-1,\"sha256\":\"" + shaHex + "\",\"remotePath\":\"/tmp/a.txt\"}", "INVALID_FILE_SIZE"),
            Map.entry("{\"fileName\":\"a.txt\",\"size\":\"bad\",\"sha256\":\"" + shaHex + "\",\"remotePath\":\"/tmp/a.txt\"}", "INVALID_FILE_SIZE"),
            Map.entry("{\"fileName\":\"a.txt\",\"size\":1,\"sha256\":\"" + shaHex + "\",\"remotePath\":\"/tmp/a.txt\",\"target\":123}", "INVALID_OPERATION_INPUT"),
            Map.entry("{\"fileName\":\"a.txt\",\"size\":1,\"sha256\":\"" + shaHex + "\",\"remotePath\":\"/tmp/a.txt\",\"overwrite\":\"yes\"}", "INVALID_FILE_FLAG"),
            Map.entry("{\"fileName\":\"../bad\",\"size\":1,\"sha256\":\"" + shaHex + "\",\"remotePath\":\"/tmp/a.txt\"}", "INVALID_FILE_NAME"),
            Map.entry("{\"fileName\":\"a.txt\",\"size\":1,\"sha256\":\"bad-sha\",\"remotePath\":\"/tmp/a.txt\"}", "INVALID_FILE_HASH"),
            Map.entry("{\"fileName\":\"a.txt\",\"size\":18446744073709551617,\"sha256\":\"" + shaHex + "\",\"remotePath\":\"/tmp/a.txt\"}", "INVALID_FILE_SIZE"),
            Map.entry("{\"fileName\":\"a.txt\",\"size\":-18446744073709551617,\"sha256\":\"" + shaHex + "\",\"remotePath\":\"/tmp/a.txt\"}", "INVALID_FILE_SIZE")
        )) {
            mvc.perform(post("/api/files/uploads").principal(ownerAuth).header("Authorization", "Bearer " + ADMIN_TOKEN)
                .contentType(MediaType.APPLICATION_JSON).content(badUpload.getKey()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(badUpload.getValue()));
        }

        String begunJson = mvc.perform(post("/api/files/uploads").principal(ownerAuth).header("Authorization", "Bearer " + ADMIN_TOKEN)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"fileName\":\"a.txt\",\"size\":" + data.length + ",\"sha256\":\"" + shaHex + "\",\"remotePath\":\"/tmp/a.txt\",\"overwrite\":true,\"elevate\":true}"))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String transferId = JSON.readTree(begunJson).path("transferId").asString();

        // Status variants: normal staging, submitted operation, expired + unassigned + pending digest
        mvc.perform(get("/api/files/uploads/" + transferId).principal(ownerAuth)).andExpect(status().isOk());
        Operation dummyOp = operationInState("1".repeat(48), "status_op_key_000001", defTarget, OperationKind.COMMAND,
            new CommandInput(new CommandText("ls"), new Utf8Text(""), new Utf8Text("")), OperationState.COMPLETED);
        ArtifactRecord rawRec = registry.find(new ArtifactId(transferId)).orElseThrow();
        overrideStatus.set(new DirectTransferService.TransferStatusView(rawRec, dummyOp, false));
        mvc.perform(get("/api/files/uploads/" + transferId).principal(ownerAuth)).andExpect(status().isOk()).andExpect(jsonPath("$.job.id").value("1".repeat(48)));

        ArtifactSpec unassignedSpec = new ArtifactSpec(ArtifactDirection.UPLOAD, new FileName("u.bin"), 4L,
            new ArtifactOrigin.Transfer(), new ArtifactDestination.Unassigned(), OverwriteMode.FAIL_IF_EXISTS, Elevation.NONE,
            UploadProtocol.UNSPECIFIED, ArtifactRetention.RELEASABLE, Duration.ofMinutes(5), null);
        ArtifactRecord unassignedRec = new ArtifactRecord(new ArtifactId(transferId), unassignedSpec, ArtifactState.STAGING, 0L, 0,
            new ContentDigest.Pending(), new ArtifactSubmission.NotSubmitted(), new ArtifactProvenance.NoProvenance(),
            new ConsumeState.NotConsumed(), 1L, NOW, NOW.plusSeconds(60));
        overrideStatus.set(new DirectTransferService.TransferStatusView(unassignedRec, null, true));
        mvc.perform(get("/api/files/uploads/" + transferId).principal(ownerAuth)).andExpect(status().isOk())
            .andExpect(jsonPath("$.transfer.state").value("expired"));

        // Upload chunks: invalid sequence, bad base64 (empty, non-mod4, invalid chars, non-canonical, oversized >MAX_CHUNK_BYTES), valid chunk, finish
        String oversizedB64 = Base64.getEncoder().encodeToString(new byte[ChunkDigest.MAX_CHUNK_BYTES + 1]);
        for (String badChunk : List.of(
            "{\"data\":\"" + b64 + "\"}",
            "{\"sequence\":\"bad\",\"data\":\"" + b64 + "\"}",
            "{\"sequence\":-1,\"data\":\"" + b64 + "\"}",
            "{\"sequence\":999999999999,\"data\":\"" + b64 + "\"}",
            "{\"sequence\":4294967297,\"data\":\"" + b64 + "\"}",
            "{\"sequence\":18446744073709551617,\"data\":\"" + b64 + "\"}",
            "{\"sequence\":-18446744073709551617,\"data\":\"" + b64 + "\"}",
            "{\"sequence\":0,\"data\":\"\"}",
            "{\"sequence\":0,\"data\":\"abc\"}",
            "{\"sequence\":0,\"data\":\"!!!!\"}",
            "{\"sequence\":0,\"data\":\"AB==\"}",
            "{\"sequence\":0,\"data\":\"" + oversizedB64 + "\"}"
        )) {
            mvc.perform(post("/api/files/uploads/" + transferId + "/chunks").principal(ownerAuth).header("Authorization", "Bearer " + ADMIN_TOKEN)
                .contentType(MediaType.APPLICATION_JSON).content(badChunk))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_ARTIFACT_CHUNK"));
        }
        mvc.perform(post("/api/files/uploads/" + transferId + "/chunks").principal(ownerAuth).header("Authorization", "Bearer " + ADMIN_TOKEN)
            .contentType(MediaType.APPLICATION_JSON).content("{\"sequence\":0,\"data\":\"" + b64 + "\"}"))
            .andExpect(status().isOk());
        mvc.perform(post("/api/files/uploads/" + transferId + "/finish").principal(ownerAuth).header("Authorization", "Bearer " + ADMIN_TOKEN)
            .contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isOk());

        // Request download + createDownloadLink (valid, unassigned, IOException on close)
        mvc.perform(post("/api/files/downloads").principal(ownerAuth).header("Authorization", "Bearer " + ADMIN_TOKEN)
            .contentType(MediaType.APPLICATION_JSON).content("{\"remotePath\":\"/tmp/dl.bin\",\"elevate\":true}"))
            .andExpect(status().isOk());

        String dlOpId = "2".repeat(48);
        String dlLinkJson = mvc.perform(post("/api/" + dlOpId + "/download").principal(ownerAuth))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String dlUrl = JSON.readTree(dlLinkJson).path("downloadUrl").asString();

        // DownloadCapabilityController: valid HEAD, valid GET, invalid ticket (403), unassigned (409), close IOException
        mvc.perform(head(dlUrl)).andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"));
        mvc.perform(get(dlUrl)).andExpect(status().isOk());
        mvc.perform(get(dlUrl)).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));

        returnUnassignedDownload.set(true);
        mvc.perform(post("/api/" + dlOpId + "/download").principal(ownerAuth)).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ARTIFACT_NOT_READY"));
        mvc.perform(head(dlUrl)).andExpect(status().isForbidden());
        int lookupsBeforePrecheck = verifiedDownloadLookupCalls.get();
        String dlPath = "/downloads/" + dlOpId + "/" + "a".repeat(32);
        mvc.perform(get(dlPath)).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mvc.perform(head(dlPath)).andExpect(status().isForbidden());
        mvc.perform(get(dlPath + "?ticket=1." + "A".repeat(43))).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mvc.perform(get(dlPath + "?ticket=999999999999999999." + "A".repeat(43))).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mvc.perform(head(dlPath + "?ticket=-999999999999999999." + "A".repeat(43))).andExpect(status().isForbidden());
        assertThat(verifiedDownloadLookupCalls.get())
            .as("Missing, expired, and overflow download tickets must be rejected before any store/DB lookup")
            .isEqualTo(lookupsBeforePrecheck);
        String syntacticallyValidTicket = ticketSigner.signDownloadTicket(
            "a".repeat(48), "0".repeat(64), "a".repeat(32), defTarget.target().id().value(), defTarget.revision().hex(), NOW.plusSeconds(300)
        );
        assertThatThrownBy(() -> downloadController.downloadHead("not-a-valid-op-id", "a".repeat(32), syntacticallyValidTicket))
            .isInstanceOf(io.github.jaeseongs95.opermand.web.presentation.AdminApiException.class)
            .hasCauseInstanceOf(IllegalArgumentException.class)
            .satisfies(ex -> {
                io.github.jaeseongs95.opermand.web.presentation.AdminApiException apiEx =
                    (io.github.jaeseongs95.opermand.web.presentation.AdminApiException) ex;
                assertThat(apiEx.status()).isEqualTo(HttpStatus.FORBIDDEN);
                assertThat(apiEx.code()).isEqualTo("FORBIDDEN");
            });
        returnUnassignedDownload.set(false);

        throwCloseVerified.set(true);
        mvc.perform(post("/api/" + dlOpId + "/download").principal(ownerAuth))
            .andExpect(status().is5xxServerError())
            .andExpect(jsonPath("$.code").value("ARTIFACT_READ_UNAVAILABLE"));
        mvc.perform(head(dlUrl)).andExpect(status().isForbidden());
        throwCloseVerified.set(false);

        // Pre-return failure in downloadGet() always closes the verified download stream and attaches any close IOException as suppressed
        byte[] dlBodyBytes = "dl-body".getBytes(StandardCharsets.UTF_8);
        String dlBodySha = DIGESTER.digest(dlBodyBytes).hex();
        String nonceClean = "b".repeat(32);
        String cleanFailTicket = ticketSigner.signDownloadTicket(
            "a".repeat(48), dlBodySha, nonceClean, defTarget.target().id().value(), defTarget.revision().hex(), NOW.plusSeconds(300)
        );
        returnNullArtifactAfterVerify.set(true);
        int closesBeforeFailure = verifiedCloseCalls.get();
        assertThatThrownBy(() -> downloadController.downloadGet(dlOpId, nonceClean, cleanFailTicket))
            .isInstanceOf(NullPointerException.class);
        assertThat(verifiedCloseCalls.get()).isEqualTo(closesBeforeFailure + 1);

        String nonceCloseErr = "c".repeat(32);
        String closeErrTicket = ticketSigner.signDownloadTicket(
            "a".repeat(48), dlBodySha, nonceCloseErr, defTarget.target().id().value(), defTarget.revision().hex(), NOW.plusSeconds(300)
        );
        throwCloseVerified.set(true);
        assertThatThrownBy(() -> downloadController.downloadGet(dlOpId, nonceCloseErr, closeErrTicket))
            .isInstanceOf(NullPointerException.class)
            .satisfies(ex -> {
                assertThat(ex.getSuppressed()).hasSize(1);
                assertThat(ex.getSuppressed()[0]).isInstanceOf(IOException.class);
            });
        assertThat(verifiedCloseCalls.get()).isEqualTo(closesBeforeFailure + 2);
        throwCloseVerified.set(false);
        returnNullArtifactAfterVerify.set(false);

        // StagedFileAdminController: begin refusal, validation errors, valid begin/stat/putChunk errors/complete
        refuseStagedBegin.set(true);
        mvc.perform(post("/api/artifacts").principal(ownerAuth).header("Authorization", "Bearer " + ADMIN_TOKEN)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"operationKey\":\"staged_op_key_000001\",\"fileName\":\"s.bin\",\"size\":" + data.length + ",\"sha256\":\"" + shaHex + "\"}"))
            .andExpect(status().isInsufficientStorage())
            .andExpect(jsonPath("$.code").value("ARTIFACT_STORAGE_FULL"));
        refuseStagedBegin.set(false);

        for (Map.Entry<String, String> badArt : List.of(
            Map.entry("{\"operationKey\":123,\"fileName\":\"s.bin\",\"size\":1,\"sha256\":\"" + shaHex + "\"}", "INVALID_ARTIFACT_FIELDS"),
            Map.entry("{\"operationKey\":\"staged_op_key_000001\",\"fileName\":\"s.bin\",\"size\":-1,\"sha256\":\"" + shaHex + "\"}", "INVALID_FILE_SIZE"),
            Map.entry("{\"operationKey\":\"staged_op_key_000001\",\"fileName\":\"s.bin\",\"size\":\"x\",\"sha256\":\"" + shaHex + "\"}", "INVALID_FILE_SIZE"),
            Map.entry("{\"operationKey\":\"staged_op_key_000001\",\"fileName\":\"../bad\",\"size\":1,\"sha256\":\"" + shaHex + "\"}", "INVALID_FILE_NAME"),
            Map.entry("{\"operationKey\":\"staged_op_key_000001\",\"fileName\":\"s.bin\",\"size\":1,\"sha256\":\"bad\"}", "INVALID_FILE_HASH"),
            Map.entry("{\"operationKey\":\"staged_op_key_000001\",\"fileName\":\"s.bin\",\"size\":18446744073709551617,\"sha256\":\"" + shaHex + "\"}", "INVALID_FILE_SIZE"),
            Map.entry("{\"operationKey\":\"staged_op_key_000001\",\"fileName\":\"s.bin\",\"size\":-18446744073709551617,\"sha256\":\"" + shaHex + "\"}", "INVALID_FILE_SIZE")
        )) {
            mvc.perform(post("/api/artifacts").principal(ownerAuth).header("Authorization", "Bearer " + ADMIN_TOKEN)
                .contentType(MediaType.APPLICATION_JSON).content(badArt.getKey()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(badArt.getValue()));
        }

        String stagedResp = mvc.perform(post("/api/artifacts").principal(ownerAuth).header("Authorization", "Bearer " + ADMIN_TOKEN)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"operationKey\":\"staged_op_key_000002\",\"fileName\":\"s.bin\",\"size\":" + data.length + ",\"sha256\":\"" + shaHex + "\"}"))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String uuid = JSON.readTree(stagedResp).path("uuid").asString();

        mvc.perform(get("/api/artifacts/" + uuid).principal(ownerAuth)).andExpect(status().isOk());
        // putChunk: seq overflow, bad sha header, empty bytes, valid chunk, complete
        mvc.perform(put("/api/artifacts/" + uuid + "/chunks/999999999999999999999999").principal(ownerAuth).header("Authorization", "Bearer " + ADMIN_TOKEN)
            .contentType(MediaType.APPLICATION_OCTET_STREAM).header("X-Chunk-Sha256", shaHex).content(data))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_ARTIFACT_CHUNK"));
        mvc.perform(put("/api/artifacts/" + uuid + "/chunks/99999999999").principal(ownerAuth).header("Authorization", "Bearer " + ADMIN_TOKEN)
            .contentType(MediaType.APPLICATION_OCTET_STREAM).header("X-Chunk-Sha256", shaHex).content(data))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_ARTIFACT_CHUNK"));
        mvc.perform(put("/api/artifacts/" + uuid + "/chunks/0").principal(ownerAuth).header("Authorization", "Bearer " + ADMIN_TOKEN)
            .contentType(MediaType.APPLICATION_OCTET_STREAM).header("X-Chunk-Sha256", "not-hex").content(data))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_ARTIFACT_CHUNK"));
        mvc.perform(put("/api/artifacts/" + uuid + "/chunks/0").principal(ownerAuth).header("Authorization", "Bearer " + ADMIN_TOKEN)
            .contentType(MediaType.APPLICATION_OCTET_STREAM).header("X-Chunk-Sha256", shaHex).content(new byte[0]))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_ARTIFACT_CHUNK"));
        mvc.perform(put("/api/artifacts/" + uuid + "/chunks/0").principal(ownerAuth).header("Authorization", "Bearer " + ADMIN_TOKEN)
            .contentType(MediaType.APPLICATION_OCTET_STREAM).header("X-Chunk-Sha256", shaHex).content(data))
            .andExpect(status().isOk());
        mvc.perform(post("/api/artifacts/" + uuid + "/complete").principal(ownerAuth).header("Authorization", "Bearer " + ADMIN_TOKEN)
            .contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isOk());
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0397")
    @Test
    @DisplayName("Covers Operation, Reconciliation, Output, DeviceToken, and History admin controllers")
    void exercisesOperationReconciliationOutputDeviceAndHistoryControllers() throws Exception {
        ResolvedTarget defTarget = resolvedLinuxTarget();
        ConfiguredTargets ct = () -> List.of(defTarget.target());
        TargetSource source = id -> "default".equals(id.value()) ? new TargetLookup.Found(defTarget) : new TargetLookup.NotRegistered(id);
        CurrentTargets currentTargets = new CurrentTargets(source);
        TargetPlatformRegistry platforms = new TargetPlatformRegistry(List.of(platform(TargetOs.LINUX), platform(TargetOs.WINDOWS)));
        InMemoryMaintenanceStore maintStore = new InMemoryMaintenanceStore();
        InMemoryJournal journal = new InMemoryJournal();
        InMemoryOutputManifestStore outputManifests = new InMemoryOutputManifestStore();
        InMemoryOutputPayloadStore outputPayloads = new InMemoryOutputPayloadStore();
        OperationIdGenerator idGen = new OperationIdGenerator(new SecureRandom());
        OperationIntake intake = newIntake(journal, maintStore, currentTargets, platforms, idGen);

        OperationId opCmdId = new OperationId("1".repeat(48));
        OperationId opSrcId = new OperationId("2".repeat(48));
        OperationId opUpId = new OperationId("3".repeat(48));
        OperationId opDlId = new OperationId("4".repeat(48));
        OperationId opUnkId = new OperationId("5".repeat(48));

        Operation opCmd = operationInState(opCmdId.value(), "op_cmd_key_000000001", defTarget, OperationKind.COMMAND,
            new CommandInput(new CommandText("echo needle-cmd"), new Utf8Text(""), new Utf8Text("")), OperationState.PENDING);
        Operation opSrc = operationInState(opSrcId.value(), "op_src_key_000000001", defTarget, OperationKind.SOURCE,
            new SourceInput(new CommandText("python3 -"), SHA, SHA, 8, new Utf8Text("[]"), new Utf8Text("/tmp"), Elevation.NONE, defTarget.revision().value(), new Utf8Text(""), new Utf8Text("")),
            OperationState.COMPLETED);
        Operation opUp = operationInState(opUpId.value(), "op_up_key_0000000001", defTarget, OperationKind.UPLOAD,
            new UploadInput(new ArtifactId("a".repeat(48)), new PosixRemotePath("/srv/up-path.bin"), new FileName("up-file.bin"), 4L, SHA, OverwriteMode.REPLACE, Elevation.NONE, FileBinding.of("default", defTarget.revision().hex()), UploadProtocol.MCP_JSON_V1),
            OperationState.COMPLETED);
        Operation opDl = operationInState(opDlId.value(), "op_dl_key_0000000001", defTarget, OperationKind.DOWNLOAD,
            new DownloadInput(new PosixRemotePath("/srv/dl-path.bin"), Elevation.NONE, FileBinding.of("default", defTarget.revision().hex()), new Utf8Text(""), new Utf8Text("")),
            OperationState.COMPLETED);
        Operation opUnk = operationInState(opUnkId.value(), "op_unk_key_000000001", defTarget, OperationKind.COMMAND,
            new CommandInput(new CommandText("sleep 5"), new Utf8Text(""), new Utf8Text("")), OperationState.UNKNOWN);

        journal.put(opCmd);
        journal.put(opSrc);
        journal.put(opUp);
        journal.put(opDl);
        journal.put(opUnk);

        byte[] outBytes = "hello-output".getBytes(StandardCharsets.UTF_8);
        OutputId outId = new OutputId("9".repeat(48));
        FormatSpan outSpan = new FormatSpan(0L, outBytes.length, DIGESTER.digest(outBytes), List.of(DIGESTER.digest(outBytes)));
        outputManifests.byOperation.put(opCmdId, new OutputManifest(outId, new OutputBinding(opCmdId, new OutputTarget.Bound(defTarget.target().id(), defTarget.revision())),
            OutputState.READY, NOW.plusSeconds(600), outBytes.length, outBytes.length, new OutputFormats(Map.of(OutputFormat.TEXT, outSpan)), new StreamInfo.NoStream(), 1L));
        outputPayloads.byOutput.put(outId, outBytes);

        SourcePlanRegistry sourcePlans = new SourcePlanRegistry(10);
        sourcePlans.register(opSrcId, new SourceText("print(42)"));

        AtomicReference<Throwable> nextObserveFail = new AtomicReference<>();
        AtomicReference<java.util.function.Supplier<CompletionStage<io.github.jaeseongs95.opermand.app.event.WaitResult>>> nextAwaitAny = new AtomicReference<>();
        SimpleAsyncTaskScheduler scheduler = trackedScheduler();
        OperationWrites writes = new OperationWrites(journal, new OperationEvents(_ -> { }), new TerminalNotifier(null) {
            @Override
            public void ended(Operation op) {
            }
        }, new ExpiryTimers(scheduler, null));
        OperationsService opsService = new OperationsService(
            journal, currentTargets, new ChangeWaiters(scheduler, ConcurrencyLimits.defaults(), CLOCK),
            new RunningExecutions(), writes, new OutcomeAudit(new AuditGate(_ -> { }), journal, CLOCK), CLOCK
        ) {
            @Override
            public CompletionStage<Observation> observe(OperationId id, Duration wait, CancelToken cancel) {
                Throwable fail = nextObserveFail.getAndSet(null);
                if (fail != null) {
                    return CompletableFuture.failedFuture(fail);
                }
                return CompletableFuture.completedFuture(new Observation(journal.find(id).orElseThrow(), false));
            }

            @Override
            public CompletionStage<io.github.jaeseongs95.opermand.app.event.WaitResult> awaitAny(
                Map<OperationId, Long> waitVersions,
                Duration wait,
                CancelToken cancel
            ) {
                var custom = nextAwaitAny.getAndSet(null);
                if (custom != null) {
                    return custom.get();
                }
                return super.awaitAny(waitVersions, wait, cancel);
            }
        };

        AtomicReference<ReconcileOutcome> nextReconcile = new AtomicReference<>();
        OwnerReconciliation reconciliation = new OwnerReconciliation() {
            @Override
            public ReconciliationBacklog backlog() {
                return new ReconciliationBacklog(1, 10);
            }

            @Override
            public List<Operation> awaiting(TargetFilter target, int limit) {
                return List.of(opUnk, opCmd);
            }

            @Override
            public ReconcileOutcome reconcile(OperationId id, ReconciliationEvidence evidence) {
                ReconcileOutcome custom = nextReconcile.getAndSet(null);
                return Objects.requireNonNullElseGet(
                    custom,
                    () -> new ReconcileOutcome.Reconciled(opSrc, new ReconciliationBacklog(0, 10))
                );
            }
        };

        InMemoryDeviceStore deviceStore = new InMemoryDeviceStore();
        DeviceTokenService deviceService = new DeviceTokenService(deviceStore, _ -> { }, DIGESTER, CLOCK, new java.security.SecureRandom());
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
                return List.of(opCmd);
            }
        };

        List<Operation> historyList = List.of(opCmd, opSrc, opUp, opDl);
        HistoryService historyService = newFixedHistoryService(historyList, journal, source);

        WebSecuritySettings sec = new WebSecuritySettings(
            AdminAuthMode.TOKEN, null, SecretValue.of(ADMIN_TOKEN), "https://admin.opermand.test",
            "", "", null, "", SecretValue.of("ticket-signing-secret-1234"), "", "", false
        );
        OperationViewPresenter presenter = new OperationViewPresenter(ct, source, (_, _) -> new PathPolicyDecision.NotApplicable(), new InMemoryArtifactRegistry(), outputManifests, outputPayloads, journal, CLOCK, emptyProvider(), emptyProvider());
        AdminRequestHelper helper = new AdminRequestHelper(JSON, deviceService, new BrowserSessionAdapter(CLOCK), sec, ct, source);

        OperationAdminController opController = new OperationAdminController(queueView, journal, opsService, intake, sourcePlans, presenter, helper);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(
                opController,
                new ReconciliationAdminController(reconciliation, presenter, helper, CLOCK),
                new OutputAdminController(presenter, helper),
                new DeviceTokenAdminController(deviceService, helper),
                new HistoryAdminController(historyService, presenter, helper)
            )
            .setControllerAdvice(new AdminExceptionHandler(new ResultPresenter(new HttpStatusTable())))
            .build();

        // Multithreaded principal watch slot contention: never exceeds MAX_CONCURRENT_WATCH_BATCHES_PER_PRINCIPAL (8) and leaves map empty when idle.
        String contendedPrincipal = "owner:contended-watch";
        int threads = 24;
        int iterations = 400;
        java.util.concurrent.CyclicBarrier startBarrier = new java.util.concurrent.CyclicBarrier(threads);
        AtomicInteger liveSlots = new AtomicInteger();
        AtomicInteger peakSlots = new AtomicInteger();
        AtomicInteger successfulAcquires = new AtomicInteger();
        java.util.concurrent.ConcurrentLinkedQueue<Throwable> workerErrors = new java.util.concurrent.ConcurrentLinkedQueue<>();
        AtomicInteger completedLoops = new AtomicInteger();
        List<Thread> workers = new ArrayList<>(threads);
        for (int t = 0; t < threads; t++) {
            Thread worker = new Thread(() -> {
                try {
                    startBarrier.await(5, java.util.concurrent.TimeUnit.SECONDS);
                    for (int iter = 0; iter < iterations; iter++) {
                        if (opController.tryAcquirePrincipalSlot(contendedPrincipal)) {
                            int now = liveSlots.incrementAndGet();
                            peakSlots.accumulateAndGet(now, Math::max);
                            successfulAcquires.incrementAndGet();
                            Thread.yield();
                            liveSlots.decrementAndGet();
                            opController.releasePrincipalSlot(contendedPrincipal);
                        }
                        completedLoops.incrementAndGet();
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    workerErrors.add(ex);
                } catch (Throwable ex) {
                    workerErrors.add(ex);
                }
            });
            workers.add(worker);
            worker.start();
        }
        for (Thread w : workers) {
            w.join(15_000L);
            assertThat(w.isAlive()).isFalse();
        }
        assertThat(workerErrors).isEmpty();
        assertThat(completedLoops.get()).isEqualTo(threads * iterations);
        assertThat(successfulAcquires.get()).isGreaterThan(0);
        assertThat(peakSlots.get()).isLessThanOrEqualTo(OperationAdminController.MAX_CONCURRENT_WATCH_BATCHES_PER_PRINCIPAL);
        assertThat(liveSlots.get()).isZero();
        assertThat(opController.activePrincipalWatchCount(contendedPrincipal)).isZero();
        assertThat(opController.trackedWatchPrincipalCount()).isZero();
        // Extra release on idle principal is a safe no-op and never produces negative counts.
        opController.releasePrincipalSlot(contendedPrincipal);
        assertThat(opController.activePrincipalWatchCount(contendedPrincipal)).isZero();
        assertThat(opController.trackedWatchPrincipalCount()).isZero();

        TestingAuthenticationToken ownerAuth = new TestingAuthenticationToken(new AdminPrincipal.OwnerToken(), null, "ROLE_OWNER");
        ownerAuth.setAuthenticated(true);

        // OperationAdminController
        mvc.perform(get("/api/pending?target=")).andExpect(status().isOk());
        mvc.perform(get("/api/requests?target=default")).andExpect(status().isOk());
        mvc.perform(get("/api/operations/by-key?operationKey=short").principal(ownerAuth))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_OBSERVER"));
        performAsync(mvc, get("/api/operations/by-key?operationKey=op_cmd_key_000000001&waitMs=1").principal(ownerAuth)
            .header("Authorization", "Bearer " + ADMIN_TOKEN)).andExpect(status().isOk());
        mvc.perform(get("/api/" + opCmdId.value() + "?observe=0").principal(ownerAuth))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_OBSERVER"));

        nextObserveFail.set(new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND));
        performAsync(mvc, get("/api/" + opCmdId.value() + "?observe=1").principal(ownerAuth))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.code").value("OPERATION_NOT_FOUND"));
        nextObserveFail.set(new IllegalStateException("non-portal"));
        performAsync(mvc, get("/api/" + opCmdId.value() + "?observe=1").principal(ownerAuth))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("OPERATION_OBSERVATION_FAILED"));
        nextObserveFail.set(null);

        // OperationAdminController POST /api/operations/watch validation, capacity, and immediate response contracts
        mvc.perform(post("/api/operations/watch?extra=1").principal(ownerAuth).contentType(MediaType.APPLICATION_JSON)
            .content("{\"items\":[{\"id\":\"" + opCmdId.value() + "\"}],\"waitMs\":0}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_OBSERVER"));
        for (String badWatchBody : List.of(
            "{}",
            "{\"items\":[],\"waitMs\":0}",
            "{\"items\":[null],\"waitMs\":0}",
            "{\"items\":[{}],\"waitMs\":0}",
            "{\"items\":[{\"id\":\"" + opCmdId.value() + "\",\"operationKey\":\"op_cmd_key_000000001\"}],\"waitMs\":0}",
            "{\"items\":[{\"id\":\"not-48-hex\"}],\"waitMs\":0}",
            "{\"items\":[{\"operationKey\":\"short\"}],\"waitMs\":0}",
            "{\"items\":[{\"id\":\"" + opCmdId.value() + "\",\"afterVersion\":-1}],\"waitMs\":0}",
            "{\"items\":[{\"id\":\"" + opCmdId.value() + "\"}],\"waitMs\":-1}",
            "{\"items\":[{\"id\":\"" + opCmdId.value() + "\"}],\"waitMs\":999999}"
        )) {
            mvc.perform(post("/api/operations/watch").principal(ownerAuth).contentType(MediaType.APPLICATION_JSON).content(badWatchBody))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_OPERATION_OBSERVER"));
        }
        // Batch exceeding MAX_WATCH_BATCH_ITEMS (64) rejected with 400; omitted waitMs defaults to 0
        StringBuilder tooManyItems = new StringBuilder("{\"items\":[");
        for (int i = 0; i < 65; i++) {
            if (i > 0) {
                tooManyItems.append(',');
            }
            tooManyItems.append("{\"id\":\"").append(String.format("%048x", i + 1)).append("\"}");
        }
        tooManyItems.append("],\"waitMs\":0}");
        mvc.perform(post("/api/operations/watch").principal(ownerAuth).contentType(MediaType.APPLICATION_JSON).content(tooManyItems.toString()))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_OBSERVER"));
        performAsync(mvc, post("/api/operations/watch").principal(ownerAuth).contentType(MediaType.APPLICATION_JSON)
            .content("{\"items\":[{\"id\":\"" + opCmdId.value() + "\"}]}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.timedOut").value(false));

        // Watch batch where operation updates between initial read and awaitAny registration completes immediately via recheck!
        long beforeRecheckVer = opCmd.version();
        nextAwaitAny.set(() -> {
            journal.put(Operation.restore(new OperationSnapshot(
                opCmdId, new RequestKey("op_cmd_key_000000001"), new OwnerId("owner"), defTarget.target().id(), defTarget.revision(),
                OperationKind.COMMAND, new CommandInput(new CommandText("echo hi"), new Utf8Text(""), new Utf8Text("")),
                SHA, NOW, new Deadline.None(), new ConflictKey.None(), OperationState.RUNNING, beforeRecheckVer + 1L, NOW,
                ApprovalMode.OWNER, new DecisionRecord.NoDecision(), new Settlement.Unsettled(),
                RecoveryReason.NONE, new CancellationRequest.NotRequested(), defTarget.target().writeProfile(),
                AuditState.NONE, null
            )));
            return new CompletableFuture<>();
        });
        performAsync(mvc, post("/api/operations/watch").principal(ownerAuth).contentType(MediaType.APPLICATION_JSON)
            .header("Authorization", "Bearer " + ADMIN_TOKEN)
            .content("{\"items\":[{\"id\":\"" + opCmdId.value() + "\",\"afterVersion\":" + beforeRecheckVer + "}],\"waitMs\":500}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.timedOut").value(false))
            .andExpect(jsonPath("$.data.items[0].status").value("CHANGED"));
        // Restore original opCmd in journal for subsequent tests
        journal.put(opCmd);
        assertThat(opController.trackedWatchPrincipalCount()).isZero();
        // Immediate watch batch with NOT_FOUND and CHANGED items returns Cache-Control: no-store
        performAsync(mvc, post("/api/operations/watch").principal(ownerAuth).contentType(MediaType.APPLICATION_JSON)
            .content("{\"items\":[{\"id\":\"" + opCmdId.value() + "\",\"afterVersion\":0},{\"id\":\"" + "9".repeat(48) + "\",\"afterVersion\":0},{\"operationKey\":\"op_missing_key_000001\",\"afterVersion\":0}],\"waitMs\":0}"))
            .andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
            .andExpect(jsonPath("$.data.items[0].status").value("CHANGED"))
            .andExpect(jsonPath("$.data.items[1].status").value("NOT_FOUND"))
            .andExpect(jsonPath("$.data.items[2].status").value("NOT_FOUND"));

        // Async long-poll watchBatch: TimedOut, Changed, PortalException error, non-portal error, and device isolation
        long cmdVer = opCmd.version();
        nextAwaitAny.set(() -> CompletableFuture.completedFuture(new io.github.jaeseongs95.opermand.app.event.WaitResult.TimedOut()));
        performAsync(mvc, post("/api/operations/watch").principal(ownerAuth).contentType(MediaType.APPLICATION_JSON)
            .header("Authorization", "Bearer " + ADMIN_TOKEN)
            .content("{\"items\":[{\"id\":\"" + opCmdId.value() + "\",\"afterVersion\":" + cmdVer + "}],\"waitMs\":500}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.timedOut").value(true))
            .andExpect(jsonPath("$.data.items[0].status").value("UNCHANGED"));
        assertThat(opController.trackedWatchPrincipalCount()).isZero();

        nextAwaitAny.set(() -> CompletableFuture.completedFuture(new io.github.jaeseongs95.opermand.app.event.WaitResult.Changed(cmdVer + 1L)));
        performAsync(mvc, post("/api/operations/watch").principal(ownerAuth).contentType(MediaType.APPLICATION_JSON)
            .header("Authorization", "Bearer " + ADMIN_TOKEN)
            .content("{\"items\":[{\"id\":\"" + opCmdId.value() + "\",\"afterVersion\":" + cmdVer + "}],\"waitMs\":500}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.timedOut").value(false));
        assertThat(opController.trackedWatchPrincipalCount()).isZero();

        nextAwaitAny.set(() -> CompletableFuture.failedFuture(new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND)));
        performAsync(mvc, post("/api/operations/watch").principal(ownerAuth).contentType(MediaType.APPLICATION_JSON)
            .header("Authorization", "Bearer " + ADMIN_TOKEN)
            .content("{\"items\":[{\"id\":\"" + opCmdId.value() + "\",\"afterVersion\":" + cmdVer + "}],\"waitMs\":500}"))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.code").value("OPERATION_NOT_FOUND"));
        assertThat(opController.trackedWatchPrincipalCount()).isZero();

        nextAwaitAny.set(() -> CompletableFuture.failedFuture(new IllegalStateException("unexpected-watch-failure")));
        performAsync(mvc, post("/api/operations/watch").principal(ownerAuth).contentType(MediaType.APPLICATION_JSON)
            .header("Authorization", "Bearer " + ADMIN_TOKEN)
            .content("{\"items\":[{\"id\":\"" + opCmdId.value() + "\",\"afterVersion\":" + cmdVer + "}],\"waitMs\":500}"))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("OPERATION_OBSERVATION_FAILED"));
        assertThat(opController.trackedWatchPrincipalCount()).isZero();

        // Device token principal cannot observe another device's private operation (returns NOT_FOUND)
        Operation otherDeviceOp = Operation.restore(new OperationSnapshot(
            new OperationId("5".repeat(48)), new RequestKey("op_other_dev_key_001"), new OwnerId("device:other-dev-id"),
            defTarget.target().id(), defTarget.revision(), OperationKind.COMMAND,
            new CommandInput(new CommandText("echo private"), new Utf8Text(""), new Utf8Text("")),
            SHA, NOW, new Deadline.None(), new ConflictKey.None(), OperationState.PENDING, 1L, NOW,
            ApprovalMode.NOT_DECIDED, new DecisionRecord.NoDecision(), new Settlement.Unsettled(),
            RecoveryReason.NONE, new CancellationRequest.NotRequested(), defTarget.target().writeProfile(),
            AuditState.NONE, null
        ));
        journal.put(otherDeviceOp);
        TestingAuthenticationToken deviceAuth = new TestingAuthenticationToken(
            new AdminPrincipal.Device(new DeviceTokenId("a".repeat(22)), "My Laptop"), null, "ROLE_DEVICE"
        );
        deviceAuth.setAuthenticated(true);
        performAsync(mvc, post("/api/operations/watch").principal(deviceAuth).contentType(MediaType.APPLICATION_JSON)
            .content("{\"items\":[{\"id\":\"" + otherDeviceOp.id().value() + "\",\"afterVersion\":0},{\"operationKey\":\"op_other_dev_key_001\",\"afterVersion\":0}],\"waitMs\":0}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.items[0].status").value("NOT_FOUND"))
            .andExpect(jsonPath("$.data.items[1].status").value("NOT_FOUND"));
        assertThat(opController.trackedWatchPrincipalCount()).isZero();

        // Capacity exhaustion (8 held slots) refuses 9th concurrent watch with 503 OPERATION_OBSERVER_CAPACITY
        for (int s = 0; s < OperationAdminController.MAX_CONCURRENT_WATCH_BATCHES_PER_PRINCIPAL; s++) {
            assertThat(opController.tryAcquirePrincipalSlot("owner:" + ownerAuth.getName())).isTrue();
        }
        try {
            mvc.perform(post("/api/operations/watch").principal(ownerAuth).contentType(MediaType.APPLICATION_JSON)
                .content("{\"items\":[{\"id\":\"" + opCmdId.value() + "\"}],\"waitMs\":0}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("OPERATION_OBSERVER_CAPACITY"));
        } finally {
            for (int s = 0; s < OperationAdminController.MAX_CONCURRENT_WATCH_BATCHES_PER_PRINCIPAL; s++) {
                opController.releasePrincipalSlot("owner:" + ownerAuth.getName());
            }
        }
        assertThat(opController.trackedWatchPrincipalCount()).isZero();

        // /api/{id}/source on missing ID returns 404
        mvc.perform(get("/api/" + "9".repeat(48) + "/source").principal(ownerAuth))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.code").value("OPERATION_NOT_FOUND"));

        mvc.perform(get("/api/" + opSrcId.value() + "/source")).andExpect(status().isOk()).andExpect(jsonPath("$.sourceAvailable").value(true));
        sourcePlans.remove(opSrcId);
        mvc.perform(get("/api/" + opSrcId.value() + "/source")).andExpect(status().isOk()).andExpect(jsonPath("$.sourceAvailable").value(false));
        mvc.perform(get("/api/" + opCmdId.value() + "/source"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));

        // Approve with non-async Prefer, without Prefer (200), and with respond-async (202)
        mvc.perform(post("/api/" + opCmdId.value() + "/approve").header("Prefer", "wait=5")).andExpect(status().isOk());
        Operation opPending2 = operationInState("6".repeat(48), "op_pend2_key_0000001", defTarget, OperationKind.COMMAND,
            new CommandInput(new CommandText("echo 2"), new Utf8Text(""), new Utf8Text("")), OperationState.PENDING);
        journal.put(opPending2);
        mvc.perform(post("/api/" + opPending2.id().value() + "/approve").header("Prefer", "wait=1, respond-async"))
            .andExpect(status().isAccepted()).andExpect(header().string("Preference-Applied", "respond-async"));

        // ReconciliationAdminController
        mvc.perform(get("/api/operations/reconciliation")).andExpect(status().isOk());
        mvc.perform(post("/api/operations/" + opUnkId.value() + "/reconcile").principal(ownerAuth).header("Authorization", "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON).content("{\"outcome\":123}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));
        mvc.perform(post("/api/operations/" + opUnkId.value() + "/reconcile").principal(ownerAuth).header("Authorization", "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON).content("{\"outcome\":\"bogus\"}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));
        for (String outcome : List.of("completed", "failed", "never_ran")) {
            assertThat(io.github.jaeseongs95.opermand.web.presentation.ReconciliationOutcomeWire.fromWire(outcome))
                .isPresent()
                .get()
                .extracting(io.github.jaeseongs95.opermand.web.presentation.ReconciliationOutcomeWire::wire)
                .isEqualTo(outcome);
            mvc.perform(post("/api/operations/" + opUnkId.value() + "/reconcile").principal(ownerAuth).header("Authorization", "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON)
                .content("{\"outcome\":\"" + outcome + "\"}")).andExpect(status().isOk());
        }
        assertThat(io.github.jaeseongs95.opermand.web.presentation.ReconciliationOutcomeWire.fromWire(null)).isEmpty();
        assertThat(io.github.jaeseongs95.opermand.web.presentation.ReconciliationOutcomeWire.fromWire("")).isEmpty();
        assertThat(io.github.jaeseongs95.opermand.web.presentation.ReconciliationOutcomeWire.fromWire("COMPLETED")).isEmpty();
        assertThat(io.github.jaeseongs95.opermand.web.presentation.ReconciliationOutcomeWire.fromWire(" completed ")).isEmpty();
        assertThat(io.github.jaeseongs95.opermand.web.presentation.ReconciliationOutcomeWire.fromEvidence(
            new ReconciliationEvidence.Completed(new io.github.jaeseongs95.opermand.domain.operation.CompletionEvidence.OwnerConfirmed(NOW))
        )).isEqualTo(io.github.jaeseongs95.opermand.web.presentation.ReconciliationOutcomeWire.COMPLETED);
        assertThat(io.github.jaeseongs95.opermand.web.presentation.ReconciliationOutcomeWire.fromEvidence(
            new ReconciliationEvidence.Failed()
        )).isEqualTo(io.github.jaeseongs95.opermand.web.presentation.ReconciliationOutcomeWire.FAILED);
        assertThat(io.github.jaeseongs95.opermand.web.presentation.ReconciliationOutcomeWire.fromEvidence(
            new ReconciliationEvidence.NeverRan()
        )).isEqualTo(io.github.jaeseongs95.opermand.web.presentation.ReconciliationOutcomeWire.NEVER_RAN);
        nextReconcile.set(new ReconcileOutcome.NotFound(opUnkId));
        mvc.perform(post("/api/operations/" + opUnkId.value() + "/reconcile").principal(ownerAuth).header("Authorization", "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON).content("{\"outcome\":\"failed\"}"))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.code").value("OPERATION_NOT_FOUND"));
        nextReconcile.set(new ReconcileOutcome.NotWaiting(opSrc));
        mvc.perform(post("/api/operations/" + opUnkId.value() + "/reconcile").principal(ownerAuth).header("Authorization", "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON).content("{\"outcome\":\"failed\"}"))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_TRANSITION"));
        nextReconcile.set(new ReconcileOutcome.Conflicted(opSrc));
        mvc.perform(post("/api/operations/" + opUnkId.value() + "/reconcile").principal(ownerAuth).header("Authorization", "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON).content("{\"outcome\":\"failed\"}"))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("OPERATION_VERSION_CONFLICT"));

        // OutputAdminController
        mvc.perform(get("/api/outputs/" + opCmdId.value())).andExpect(status().isOk());
        mvc.perform(get("/api/outputs/" + opCmdId.value() + "?format=text&offset=0&limit=10")).andExpect(status().isOk());
        mvc.perform(get("/api/outputs/" + opCmdId.value() + "?format=json")).andExpect(status().isOk());
        mvc.perform(get("/api/outputs/" + opCmdId.value() + "?format=xml")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("ARTIFACT_INVALID_RANGE"));
        mvc.perform(get("/api/outputs/" + opCmdId.value() + "?format=JSON")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("ARTIFACT_INVALID_RANGE"));
        mvc.perform(get("/api/outputs/" + opCmdId.value() + "?format=")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("ARTIFACT_INVALID_RANGE"));
        mvc.perform(get("/api/outputs/" + opCmdId.value() + "?offset=abc")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("ARTIFACT_INVALID_RANGE"));
        mvc.perform(get("/api/outputs/" + opCmdId.value() + "?offset=-1")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("ARTIFACT_INVALID_RANGE"));
        mvc.perform(get("/api/outputs/" + opCmdId.value() + "?limit=abc")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("ARTIFACT_INVALID_RANGE"));
        mvc.perform(get("/api/outputs/" + opCmdId.value() + "?limit=0")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("ARTIFACT_INVALID_RANGE"));

        // DeviceTokenAdminController
        TestingAuthenticationToken staleDeviceOwnerSession = new TestingAuthenticationToken(new AdminPrincipal.OwnerSession("stale-owner"), null, "ROLE_OWNER");
        staleDeviceOwnerSession.setAuthenticated(true);
        mvc.perform(post("/api/devices").principal(staleDeviceOwnerSession).contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"laptop\"}"))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("OWNER_REAUTH_REQUIRED"));
        mvc.perform(post("/api/devices/" + "A".repeat(22) + "/revoke").principal(staleDeviceOwnerSession))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("OWNER_REAUTH_REQUIRED"));

        mvc.perform(post("/api/devices").principal(ownerAuth).header("Authorization", "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON).content("{\"name\":123}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));
        mvc.perform(post("/api/devices").principal(ownerAuth).header("Authorization", "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"   \"}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));
        mvc.perform(post("/api/devices").principal(ownerAuth).header("Authorization", "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"" + "x".repeat(200) + "\"}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));
        String issuedResp = mvc.perform(post("/api/devices").principal(ownerAuth).header("Authorization", "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"laptop\"}"))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String devId = JSON.readTree(issuedResp).path("id").asString();
        mvc.perform(get("/api/devices")).andExpect(status().isOk()).andExpect(jsonPath("$.devices.length()").value(1));
        mvc.perform(post("/api/devices/" + devId + "/revoke").principal(ownerAuth)).andExpect(status().isOk());
        mvc.perform(post("/api/devices/" + "A".repeat(22) + "/revoke").principal(ownerAuth))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.code").value("OPERATION_NOT_FOUND"));

        // HistoryAdminController search, range, filter, cursor, and empty param branches
        mvc.perform(get("/api/history?target=&from=&to=&state=&cursor=&q=")).andExpect(status().isOk());
        mvc.perform(get("/api/history?state=COMPLETED&q=up-file.bin")).andExpect(status().isOk()).andExpect(jsonPath("$.entries.length()").value(1));
        mvc.perform(get("/api/history?q=dl-path.bin")).andExpect(status().isOk()).andExpect(jsonPath("$.entries.length()").value(1));
        mvc.perform(get("/api/history?q=op_src_key_000000001")).andExpect(status().isOk()).andExpect(jsonPath("$.entries.length()").value(1));
        mvc.perform(get("/api/history?q=default")).andExpect(status().isOk()).andExpect(jsonPath("$.entries.length()").value(4));
        mvc.perform(get("/api/history?q=unmatched-needle")).andExpect(status().isOk()).andExpect(jsonPath("$.entries.length()").value(0));

        // HistoryAdminController multipage filtered scan skips empty newer pages so older matching entries appear on page 1
        for (int i = 0; i < 25; i++) {
            String hex = String.format("%048x", 0x9000 + i);
            Instant ts = NOW.plusSeconds(100L + i);
            Operation noise = Operation.restore(new OperationSnapshot(
                new OperationId(hex),
                new RequestKey("noise_op_key_" + String.format("%06d", i)),
                new OwnerId("owner"),
                defTarget.target().id(),
                defTarget.revision(),
                OperationKind.COMMAND,
                new CommandInput(new CommandText("echo noise"), new Utf8Text(""), new Utf8Text("")),
                SHA,
                ts,
                new Deadline.None(),
                new ConflictKey.None(),
                OperationState.COMPLETED,
                2L,
                ts,
                ApprovalMode.NOT_DECIDED,
                new DecisionRecord.NoDecision(),
                new Settlement.Settled(new RecordedResult.Executed(ExecutionOutcome.exited(0, List.of())), OutcomeCertainty.EXITED, Reconciliation.NOT_REQUIRED, ts),
                RecoveryReason.NONE,
                new CancellationRequest.NotRequested(),
                defTarget.target().writeProfile(),
                AuditState.NONE,
                null
            ));
            journal.put(noise);
        }
        mvc.perform(get("/api/history?state=COMPLETED&q=up-file.bin"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.entries.length()").value(1));
        mvc.perform(get("/api/history?target=default&from=" + (NOW.toEpochMilli() + 1000L))).andExpect(status().isOk()).andExpect(jsonPath("$.entries.length()").value(0));
        mvc.perform(get("/api/history?to=" + (NOW.toEpochMilli() - 1000L))).andExpect(status().isOk()).andExpect(jsonPath("$.entries.length()").value(0));
        mvc.perform(get("/api/history?cursor=" + NOW.toEpochMilli() + ":" + opCmdId.value())).andExpect(status().isOk());
        mvc.perform(get("/api/history?from=200&to=100")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("HISTORY_INVALID_RANGE"));
        mvc.perform(get("/api/history?from=-1")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("HISTORY_INVALID_RANGE"));
        mvc.perform(get("/api/history?from=notnum")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("HISTORY_INVALID_RANGE"));
        mvc.perform(get("/api/history?target=BAD!")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("HISTORY_INVALID_FILTER"));
        mvc.perform(get("/api/history?state=UNKNOWN_STATE")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("HISTORY_INVALID_FILTER"));
        mvc.perform(get("/api/history?cursor=bad-cursor")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("HISTORY_INVALID_CURSOR"));
        mvc.perform(get("/api/history?q=" + "a".repeat(257))).andExpect(status().is(413)).andExpect(jsonPath("$.code").value("HISTORY_SEARCH_TOO_LARGE"));

        // OperationAdminController: GET /api/{id}, POST /api/{id}/deny, approve without Prefer, and device-scoped observe/get
        mvc.perform(get("/api/" + opSrcId.value()).principal(ownerAuth)).andExpect(status().isOk());
        Operation opPending3 = operationInState("7".repeat(48), "op_pend3_key_0000001", defTarget, OperationKind.COMMAND,
            new CommandInput(new CommandText("echo 3"), new Utf8Text(""), new Utf8Text("")), OperationState.PENDING);
        journal.put(opPending3);
        mvc.perform(post("/api/" + opPending3.id().value() + "/approve")).andExpect(status().isOk());
        Operation opPending4 = operationInState("8".repeat(48), "op_pend4_key_0000001", defTarget, OperationKind.COMMAND,
            new CommandInput(new CommandText("echo 4"), new Utf8Text(""), new Utf8Text("")), OperationState.PENDING);
        journal.put(opPending4);
        mvc.perform(post("/api/" + opPending4.id().value() + "/deny")).andExpect(status().isOk());

        var issuedDev = deviceService.issue("ops-cli", "owner");
        TestingAuthenticationToken devAuth = new TestingAuthenticationToken(new AdminPrincipal.Device(issuedDev.id(), "ops-cli"), null, "ROLE_DEVICE");
        devAuth.setAuthenticated(true);
        // Device can observe owner/MCP operation metadata via observe=1 (no command/output payload),
        // but CANNOT read full AdminOperationView (without observe=1) containing raw command text.
        performAsync(mvc, get("/api/" + opSrcId.value() + "?observe=1").principal(devAuth)).andExpect(status().isOk());
        mvc.perform(get("/api/" + opSrcId.value()).principal(devAuth)).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("OPERATION_NOT_FOUND"));
        Operation mcpScopedOp = Operation.restore(new OperationSnapshot(
            new OperationId("b".repeat(48)), new RequestKey("op_mcp_agent_0000001"), new OwnerId("mcp:agent-1"),
            defTarget.target().id(), defTarget.revision(), OperationKind.COMMAND,
            new CommandInput(new CommandText("echo mcp"), new Utf8Text(""), new Utf8Text("")), SHA, NOW,
            new Deadline.None(), new ConflictKey.None(), OperationState.COMPLETED, 1L, NOW, ApprovalMode.OWNER,
            new DecisionRecord.NoDecision(), new Settlement.Settled(new RecordedResult.Executed(ExecutionOutcome.exited(0, List.of())), OutcomeCertainty.EXITED, Reconciliation.NOT_REQUIRED, NOW),
            RecoveryReason.NONE, new CancellationRequest.NotRequested(), defTarget.target().writeProfile(), AuditState.NONE, null
        ));
        journal.put(mcpScopedOp);
        performAsync(mvc, get("/api/" + mcpScopedOp.id().value() + "?observe=1").principal(devAuth)).andExpect(status().isOk());
        performAsync(mvc, get("/api/operations/by-key?operationKey=op_mcp_agent_0000001").principal(devAuth)).andExpect(status().isOk());
        mvc.perform(get("/api/" + mcpScopedOp.id().value()).principal(devAuth)).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("OPERATION_NOT_FOUND"));
        // Device can observe OAuth 2.1 MCP operation metadata via observe=1/by-key/watch, but CANNOT read full AdminOperationView
        Operation oauthScopedOp = Operation.restore(new OperationSnapshot(
            new OperationId("c".repeat(48)), new RequestKey("op_oauth_agent_00001"), new OwnerId("oauth:remote-agent"),
            defTarget.target().id(), defTarget.revision(), OperationKind.COMMAND,
            new CommandInput(new CommandText("echo oauth"), new Utf8Text(""), new Utf8Text("")), SHA, NOW,
            new Deadline.None(), new ConflictKey.None(), OperationState.COMPLETED, 1L, NOW, ApprovalMode.OWNER,
            new DecisionRecord.NoDecision(), new Settlement.Settled(new RecordedResult.Executed(ExecutionOutcome.exited(0, List.of())), OutcomeCertainty.EXITED, Reconciliation.NOT_REQUIRED, NOW),
            RecoveryReason.NONE, new CancellationRequest.NotRequested(), defTarget.target().writeProfile(), AuditState.NONE, null
        ));
        journal.put(oauthScopedOp);
        performAsync(mvc, get("/api/" + oauthScopedOp.id().value() + "?observe=1").principal(devAuth)).andExpect(status().isOk());
        performAsync(mvc, get("/api/operations/by-key?operationKey=op_oauth_agent_00001").principal(devAuth)).andExpect(status().isOk());
        mvc.perform(get("/api/" + oauthScopedOp.id().value()).principal(devAuth)).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("OPERATION_NOT_FOUND"));
        // Device CANNOT observe another device's operation
        var otherDev = deviceService.issue("other-cli", "owner");
        Operation otherDevOp = Operation.restore(new OperationSnapshot(
            new OperationId("a".repeat(48)), new RequestKey("op_other_dev_0000001"), new OwnerId("device:" + otherDev.id().value()),
            defTarget.target().id(), defTarget.revision(), OperationKind.COMMAND,
            new CommandInput(new CommandText("echo other"), new Utf8Text(""), new Utf8Text("")), SHA, NOW,
            new Deadline.None(), new ConflictKey.None(), OperationState.COMPLETED, 1L, NOW, ApprovalMode.OWNER,
            new DecisionRecord.NoDecision(), new Settlement.Settled(new RecordedResult.Executed(ExecutionOutcome.exited(0, List.of())), OutcomeCertainty.EXITED, Reconciliation.NOT_REQUIRED, NOW),
            RecoveryReason.NONE, new CancellationRequest.NotRequested(), defTarget.target().writeProfile(), AuditState.NONE, null
        ));
        journal.put(otherDevOp);
        mvc.perform(get("/api/" + otherDevOp.id().value() + "?observe=1").principal(devAuth)).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("OPERATION_NOT_FOUND"));
        mvc.perform(get("/api/operations/by-key?operationKey=op_other_dev_0000001").principal(devAuth)).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("OPERATION_NOT_FOUND"));
        mvc.perform(get("/api/" + otherDevOp.id().value()).principal(devAuth)).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("OPERATION_NOT_FOUND"));
        // Device CAN access its own operation
        Operation devOp = Operation.restore(new OperationSnapshot(
            new OperationId("9".repeat(48)), new RequestKey("op_dev_own_000000001"), new OwnerId("device:" + issuedDev.id().value()),
            defTarget.target().id(), defTarget.revision(), OperationKind.COMMAND,
            new CommandInput(new CommandText("echo dev"), new Utf8Text(""), new Utf8Text("")), SHA, NOW,
            new Deadline.None(), new ConflictKey.None(), OperationState.COMPLETED, 1L, NOW, ApprovalMode.OWNER,
            new DecisionRecord.NoDecision(), new Settlement.Settled(new RecordedResult.Executed(ExecutionOutcome.exited(0, List.of())), OutcomeCertainty.EXITED, Reconciliation.NOT_REQUIRED, NOW),
            RecoveryReason.NONE, new CancellationRequest.NotRequested(), defTarget.target().writeProfile(), AuditState.NONE, null
        ));
        journal.put(devOp);
        performAsync(mvc, get("/api/" + devOp.id().value() + "?observe=1").principal(devAuth)).andExpect(status().isOk());
        mvc.perform(get("/api/" + devOp.id().value()).principal(devAuth)).andExpect(status().isOk());

        // POST /api/operations/watch: capability-scoped batch watch (owner/MCP/OAuth visible, other-device isolated as NOT_FOUND, no-store)
        String watchBody = "{\"items\":["
            + "{\"id\":\"" + opSrcId.value() + "\",\"afterVersion\":0},"
            + "{\"operationKey\":\"op_mcp_agent_0000001\",\"afterVersion\":0},"
            + "{\"operationKey\":\"op_oauth_agent_00001\",\"afterVersion\":0},"
            + "{\"id\":\"" + otherDevOp.id().value() + "\",\"afterVersion\":0},"
            + "{\"id\":\"" + "f".repeat(48) + "\",\"afterVersion\":0}"
            + "],\"waitMs\":0}";
        performAsync(mvc, post("/api/operations/watch").principal(devAuth)
            .contentType(MediaType.APPLICATION_JSON).content(watchBody))
            .andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
            .andExpect(jsonPath("$.ok").value(true))
            .andExpect(jsonPath("$.data.timedOut").value(false))
            .andExpect(jsonPath("$.data.items.length()").value(5))
            .andExpect(jsonPath("$.data.items[0].status").value("CHANGED"))
            .andExpect(jsonPath("$.data.items[1].status").value("CHANGED"))
            .andExpect(jsonPath("$.data.items[2].status").value("CHANGED"))
            .andExpect(jsonPath("$.data.items[3].status").value("NOT_FOUND"))
            .andExpect(jsonPath("$.data.items[4].status").value("NOT_FOUND"));
        // Invalid watch batches rejected with exact error codes
        mvc.perform(post("/api/operations/watch").principal(devAuth).contentType(MediaType.APPLICATION_JSON)
            .content("{\"items\":[],\"waitMs\":0}")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_OPERATION_OBSERVER"));
        mvc.perform(post("/api/operations/watch").principal(devAuth).contentType(MediaType.APPLICATION_JSON)
            .content("{\"items\":[{\"id\":\"bad\"}],\"waitMs\":0}")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_OPERATION_OBSERVER"));
        mvc.perform(post("/api/operations/watch").principal(devAuth).contentType(MediaType.APPLICATION_JSON)
            .content("{\"items\":[{\"id\":\"" + opSrcId.value() + "\",\"afterVersion\":-1}],\"waitMs\":0}")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_OPERATION_OBSERVER"));
        mvc.perform(post("/api/operations/watch").principal(devAuth).contentType(MediaType.TEXT_PLAIN)
            .content("{\"items\":[]}")).andExpect(status().isUnsupportedMediaType()).andExpect(jsonPath("$.code").value("JSON_REQUIRED"));
        mvc.perform(post("/api/operations/watch").principal(devAuth).contentType(MediaType.APPLICATION_JSON)
            .header("Content-Encoding", "gzip").content("{\"items\":[]}")).andExpect(status().isUnsupportedMediaType()).andExpect(jsonPath("$.code").value("JSON_REQUIRED"));
        String hugeWatchBody = "{\"items\":[{\"operationKey\":\"" + "k".repeat(17_000) + "\"}]}";
        mvc.perform(post("/api/operations/watch").principal(devAuth).contentType(MediaType.APPLICATION_JSON)
            .content(hugeWatchBody)).andExpect(status().isContentTooLarge()).andExpect(jsonPath("$.code").value("OPERATION_TOO_LARGE"));
        mvc.perform(post("/api/operations/watch").principal(devAuth).contentType(MediaType.APPLICATION_JSON)
            .content("{\"items\":[{\"id\":\"" + opSrcId.value() + "\"}],\"waitMs\":70000}")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_OPERATION_OBSERVER"));
        mvc.perform(post("/api/operations/watch").principal(devAuth).contentType(MediaType.APPLICATION_JSON)
            .content("{\"items\":[{\"id\":\"" + opSrcId.value() + "\"}],\"waitMs\":18446744073709551617}")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_OPERATION_OBSERVER"));
        mvc.perform(post("/api/operations/watch").principal(devAuth).contentType(MediaType.APPLICATION_JSON)
            .content("{\"items\":[{\"id\":\"" + opSrcId.value() + "\",\"afterVersion\":18446744073709551617}],\"waitMs\":0}")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_OPERATION_OBSERVER"));
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0398")
    @Test
    @DisplayName("AdminSystemController handles self-update capability/tag boundaries, maintenance release without compare header, and policy target fallback combinations")
    void adminSystemControllerVersionUpdateAndPolicyFallbackBoundaries() throws Exception {
        ResolvedTarget defTarget = resolvedLinuxTarget();
        ConfiguredTargets ct = () -> List.of(defTarget.target());
        TargetSource source = id -> "default".equals(id.value()) ? new TargetLookup.Found(defTarget) : new TargetLookup.NotRegistered(id);

        InMemoryMaintenanceStore maintStore = new InMemoryMaintenanceStore();
        CapacityService capacityService = newCapacityService(maintStore, ct);
        AtomicReference<PolicySnapshot> policyRef = new AtomicReference<>(new PolicySnapshot(0L, CommandPolicyDocument.empty()));
        CommandPolicyService policyService = newInMemoryPolicyService(policyRef, maintStore);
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
        MaintenanceService maintenanceService = new MaintenanceService(maintStore, queueView, CLOCK);
        AdminRequestHelper helper = newHelper(ct, source, new InMemoryDeviceStore());

        ReleaseCheckPort releasePort = _ -> new ReleaseCheckPort.ReleaseStatusView(
            "4.3.5", "4.4.0", true, ReleaseCheckStatus.UPDATE_AVAILABLE, ReleaseCheckPort.DEFAULT_RELEASE_URL, null, NOW.toEpochMilli()
        );
        AtomicReference<String> lastRequestedTag = new AtomicReference<>("UNSET");
        ReleaseUpdatePort updatePort = new ReleaseUpdatePort() {
            @Override
            public SelfUpdateCapability capability() {
                return new SelfUpdateCapability(true, "READY");
            }

            @Override
            public SelfUpdateResult triggerUpdate(String expectedTag) {
                lastRequestedTag.set(expectedTag);
                return new SelfUpdateResult("SCHEDULED", "4.3.5", expectedTag != null ? expectedTag : "4.4.0", "Updating", true);
            }
        };
        ObjectProvider<ReleaseUpdatePort> updateProvider = new ObjectProvider<>() {
            @Override
            public ReleaseUpdatePort getIfAvailable() {
                return updatePort;
            }
        };

        MockMvc mvc = MockMvcBuilders.standaloneSetup(
                new AdminSystemController(releasePort, updateProvider, capacityService, policyService, maintenanceService, queueView, helper)
            )
            .setControllerAdvice(new AdminExceptionHandler(new ResultPresenter(new HttpStatusTable())))
            .build();

        TestingAuthenticationToken ownerPrincipal = new TestingAuthenticationToken(
            new AdminPrincipal.OwnerToken(), null, List.of(new SimpleGrantedAuthority("ROLE_OWNER"))
        );
        ownerPrincipal.setAuthenticated(true);

        // Version includes self-update capability when ReleaseUpdatePort is present
        mvc.perform(get("/api/version"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.selfUpdateSupported").value(true))
            .andExpect(jsonPath("$.selfUpdateReason").value("READY"));

        // Self-update rejects non-boolean acknowledged and >64 char expectedTag, accepts omitted/null/trimmed tag
        mvc.perform(post("/api/version/update").principal(ownerPrincipal).header(org.springframework.http.HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON)
                .content("{\"acknowledged\":\"yes\"}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));
        mvc.perform(post("/api/version/update").principal(ownerPrincipal).header(org.springframework.http.HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON)
                .content("{\"acknowledged\":true,\"expectedTag\":\"v" + "1".repeat(64) + "\"}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));

        mvc.perform(post("/api/version/update").principal(ownerPrincipal).header(org.springframework.http.HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON)
                .content("{\"acknowledged\":true}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.restartScheduled").value(true));
        assertThat(lastRequestedTag.get()).isNull();

        mvc.perform(post("/api/version/update").principal(ownerPrincipal).header(org.springframework.http.HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON)
                .content("{\"acknowledged\":true,\"expectedTag\":null}"))
            .andExpect(status().isOk());
        assertThat(lastRequestedTag.get()).isNull();

        mvc.perform(post("/api/version/update").principal(ownerPrincipal).header(org.springframework.http.HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON)
                .content("{\"acknowledged\":true,\"expectedTag\":\" v4.4.0 \"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.toVersion").value("v4.4.0"));
        assertThat(lastRequestedTag.get()).isEqualTo("v4.4.0");

        // Capacity accepts omitted targets & omitted per-target overrides, rejects target object missing targetId
        mvc.perform(get("/api/capacity")).andExpect(status().isOk());
        mvc.perform(post("/api/capacity").principal(ownerPrincipal).header(org.springframework.http.HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":1,\"queueCapacity\":50,\"maxConcurrency\":4}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.version").value(2));
        mvc.perform(post("/api/capacity").principal(ownerPrincipal).header(org.springframework.http.HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":2,\"queueCapacity\":50,\"maxConcurrency\":4,\"targets\":[{\"targetId\":\"default\"}]}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.version").value(3));
        mvc.perform(post("/api/capacity").principal(ownerPrincipal).header(org.springframework.http.HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":3,\"queueCapacity\":50,\"maxConcurrency\":4,\"targets\":[{}]}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_CAPACITY_TARGET"));

        // Policy review accepts empty policy object and omitted/null explicit connection fields, while rejecting non-string or partial explicit overrides
        String connHex = defTarget.connection().hex();
        mvc.perform(post("/api/command-policy/review").principal(ownerPrincipal).header(org.springframework.http.HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON)
                .content("{\"policy\":{},\"expectedRevision\":0}"))
            .andExpect(status().isOk());
        mvc.perform(post("/api/command-policy/review").principal(ownerPrincipal).header(org.springframework.http.HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON)
                .content("{\"policy\":{\"targets\":[{\"targetId\":\"default\",\"targetConnection\":null,\"profile\":null,\"os\":null,\"commands\":null,\"sourceExecutionContract\":null}]},\"expectedRevision\":0}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.policy.targets[0].targetId").value("default"));
        for (String invalidOrPartialRule : List.of(
            "{\"targetId\":\"default\",\"targetConnection\":123,\"commands\":null,\"sourceExecutionContract\":null}",
            "{\"targetId\":\"default\",\"targetConnection\":\"" + connHex + "\"}",
            "{\"targetId\":\"default\",\"targetConnection\":\"" + connHex + "\",\"profile\":123}",
            "{\"targetId\":\"default\",\"targetConnection\":\"" + connHex + "\",\"profile\":\"rw\"}",
            "{\"targetId\":\"default\",\"targetConnection\":\"" + connHex + "\",\"profile\":\"rw\",\"os\":123}",
            "{\"targetId\":\"default\",\"os\":\"linux\"}"
        )) {
            mvc.perform(post("/api/command-policy/review").principal(ownerPrincipal).header(org.springframework.http.HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"policy\":{\"targets\":[" + invalidOrPartialRule + "]},\"expectedRevision\":0}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));
        }
        mvc.perform(post("/api/command-policy/review").principal(ownerPrincipal).header(org.springframework.http.HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON)
                .content("{\"policy\":{\"targets\":[{}]},\"expectedRevision\":0}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));
        mvc.perform(post("/api/command-policy/review").principal(ownerPrincipal).header(org.springframework.http.HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON)
                .content("{\"policy\":{\"targets\":[{\"targetId\":\"default\",\"commands\":[null]}]},\"expectedRevision\":0}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));
        mvc.perform(post("/api/command-policy/review").principal(ownerPrincipal).header(org.springframework.http.HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON)
                .content("{\"policy\":{\"targets\":[]},\"expectedRevision\":18446744073709551617}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));
        mvc.perform(post("/api/command-policy/review").principal(ownerPrincipal).header(org.springframework.http.HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN).contentType(MediaType.APPLICATION_JSON)
                .content("{\"policy\":{\"targets\":[{\"targetId\":\"default\",\"sourceExecutionContract\":\"unknown-contract\"}]},\"expectedRevision\":0}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));

        // Maintenance release without X-Maintenance-Compare-Required header succeeds with compareRequired=false
        mvc.perform(post("/api/maintenance/reserve").header("X-Maintenance-Owner", "op-2")).andExpect(status().isOk());
        mvc.perform(post("/api/maintenance/release").header("X-Maintenance-Owner", "op-2")).andExpect(status().isOk());
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0399")
    @Test
    @DisplayName("OperationAdminController enforces watch/observe async timeout/error cleanup, revision conflicts, post-wait reauth, and input schema edges")
    void operationAdminControllerWatchAndObserveBoundaries() throws Exception {
        ResolvedTarget defTarget = resolvedLinuxTarget();
        ConfiguredTargets ct = () -> List.of(defTarget.target());
        TargetSource source = id -> "default".equals(id.value()) ? new TargetLookup.Found(defTarget) : new TargetLookup.NotRegistered(id);
        CurrentTargets currentTargets = new CurrentTargets(source);
        TargetPlatformRegistry platforms = new TargetPlatformRegistry(List.of(platform(TargetOs.LINUX), platform(TargetOs.WINDOWS)));
        InMemoryMaintenanceStore maintStore = new InMemoryMaintenanceStore();
        InMemoryJournal journal = new InMemoryJournal();
        OperationIdGenerator idGen = new OperationIdGenerator(new SecureRandom());
        OperationIntake intake = newIntake(journal, maintStore, currentTargets, platforms, idGen);

        OperationId opPendingId = new OperationId("1".repeat(48));
        OperationId opDoneId = new OperationId("2".repeat(48));
        OperationId opStaleRevId = new OperationId("3".repeat(48));
        CommandInput echoHiInput = new CommandInput(new CommandText("echo hi"), new Utf8Text(""), new Utf8Text(""));
        Operation opPending = operationInState(opPendingId.value(), "watch_pend_key_00001", defTarget, OperationKind.COMMAND,
            echoHiInput, OperationState.PENDING);
        Operation opDone = operationInState(opDoneId.value(), "watch_done_key_00001", defTarget, OperationKind.COMMAND,
            new CommandInput(new CommandText("echo done"), new Utf8Text(""), new Utf8Text("")), OperationState.COMPLETED);
        Operation opStaleRev = Operation.restore(new OperationSnapshot(
            opStaleRevId, new RequestKey("watch_stale_key_0001"), new OwnerId("owner"), defTarget.target().id(),
            TargetRevision.of("b".repeat(64)), OperationKind.COMMAND,
            new CommandInput(new CommandText("echo stale"), new Utf8Text(""), new Utf8Text("")),
            SHA, NOW, new Deadline.None(), new ConflictKey.None(), OperationState.PENDING, 1L, NOW,
            ApprovalMode.NOT_DECIDED, new DecisionRecord.NoDecision(), new Settlement.Unsettled(),
            RecoveryReason.NONE, new CancellationRequest.NotRequested(), defTarget.target().writeProfile(),
            AuditState.NONE, null
        ));
        journal.put(opPending);
        journal.put(opDone);
        journal.put(opStaleRev);

        AtomicReference<java.util.function.Supplier<CompletionStage<Observation>>> nextObserve = new AtomicReference<>();
        AtomicReference<java.util.function.Function<CancelToken, CompletionStage<WaitResult>>> nextAwaitAny = new AtomicReference<>();
        SimpleAsyncTaskScheduler scheduler = trackedScheduler();
        OperationWrites writes = new OperationWrites(journal, new OperationEvents(_ -> { }), new TerminalNotifier(null) {
            @Override
            public void ended(Operation op) {
            }
        }, new ExpiryTimers(scheduler, null));
        OperationsService opsService = new OperationsService(
            journal, currentTargets, new ChangeWaiters(scheduler, ConcurrencyLimits.defaults(), CLOCK),
            new RunningExecutions(), writes, new OutcomeAudit(new AuditGate(_ -> { }), journal, CLOCK), CLOCK
        ) {
            @Override
            public CompletionStage<Observation> observe(OperationId id, Duration wait, CancelToken cancel) {
                var custom = nextObserve.getAndSet(null);
                if (custom != null) {
                    return custom.get();
                }
                return CompletableFuture.completedFuture(new Observation(journal.find(id).orElseThrow(), false));
            }

            @Override
            public CompletionStage<WaitResult> awaitAny(Map<OperationId, Long> waitVersions, Duration wait, CancelToken cancel) {
                var custom = nextAwaitAny.getAndSet(null);
                if (custom != null) {
                    return custom.apply(cancel);
                }
                return super.awaitAny(waitVersions, wait, cancel);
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
                return List.of(opPending);
            }
        };
        DeviceTokenService deviceService = new DeviceTokenService(new InMemoryDeviceStore(), _ -> { }, DIGESTER, CLOCK, new java.security.SecureRandom());
        WebSecuritySettings sec = new WebSecuritySettings(
            AdminAuthMode.TOKEN, null, SecretValue.of(ADMIN_TOKEN), "https://admin.opermand.test",
            "", "", null, "", null, "", "", false
        );
        OperationViewPresenter presenter = new OperationViewPresenter(
            ct, source, (_, _) -> new PathPolicyDecision.NotApplicable(), new InMemoryArtifactRegistry(),
            new EmptyOutputManifestStore(), new EmptyOutputPayloadStore(), journal, CLOCK, emptyProvider(), emptyProvider()
        );
        AdminRequestHelper helper = new AdminRequestHelper(JSON, deviceService, new BrowserSessionAdapter(CLOCK), sec, ct, source);
        OperationAdminController controller = new OperationAdminController(
            queueView, journal, opsService, intake, new SourcePlanRegistry(10), presenter, helper
        );
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller)
            .setControllerAdvice(new AdminExceptionHandler(new ResultPresenter(new HttpStatusTable())))
            .build();

        TestingAuthenticationToken ownerAuth = new TestingAuthenticationToken(new AdminPrincipal.OwnerToken(), null, "ROLE_OWNER");
        ownerAuth.setAuthenticated(true);

        // Missing operationKey param on /api/operations/by-key -> 400
        mvc.perform(get("/api/operations/by-key").principal(ownerAuth))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_OBSERVER"));

        // Watch JSON schema validation errors (non-array items, non-integral waitMs/afterVersion, non-object item, non-string id/key)
        for (String badWatch : List.of(
            "{\"items\":\"not-an-array\"}",
            "{\"items\":[{\"id\":\"" + opPendingId.value() + "\"}],\"waitMs\":\"500\"}",
            "{\"items\":[{\"id\":\"" + opPendingId.value() + "\"}],\"waitMs\":1.5}",
            "{\"items\":[\"not-an-object\"]}",
            "{\"items\":[{\"id\":\"" + opPendingId.value() + "\",\"afterVersion\":\"1\"}]}",
            "{\"items\":[{\"id\":123}]}",
            "{\"items\":[{\"operationKey\":123}]}"
        )) {
            mvc.perform(post("/api/operations/watch").principal(ownerAuth).contentType(MediaType.APPLICATION_JSON).content(badWatch))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_OPERATION_OBSERVER"));
        }

        // Valid watch edge fields: null waitMs, null afterVersion, null id, blank id/operationKey, nameless principal fallback
        performAsync(mvc, post("/api/operations/watch").principal(new NamelessOwnerAuth()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"items\":["
                    + "{\"id\":\"" + opPendingId.value() + "\",\"operationKey\":\"   \",\"afterVersion\":null},"
                    + "{\"id\":null,\"operationKey\":\"watch_pend_key_00001\"},"
                    + "{\"id\":\"   \",\"operationKey\":\"watch_done_key_00001\"}"
                    + "],\"waitMs\":null}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.items[0].status").value("CHANGED"))
            .andExpect(jsonPath("$.data.items[1].status").value("CHANGED"))
            .andExpect(jsonPath("$.data.items[2].status").value("CHANGED"));

        // waitMs > 0 returns immediately when initial.anyChanged() is true
        performAsync(mvc, post("/api/operations/watch").principal(ownerAuth).contentType(MediaType.APPLICATION_JSON)
                .content("{\"items\":[{\"id\":\"" + opPendingId.value() + "\",\"afterVersion\":0}],\"waitMs\":500}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.timedOut").value(false))
            .andExpect(jsonPath("$.data.items[0].status").value("CHANGED"));

        // waitMs > 0 returns immediately when waitMap is empty (terminal UNCHANGED + stale TARGET_REVISION_CONFLICT)
        performAsync(mvc, post("/api/operations/watch").principal(ownerAuth).contentType(MediaType.APPLICATION_JSON)
                .content("{\"items\":["
                    + "{\"id\":\"" + opDoneId.value() + "\",\"afterVersion\":" + opDone.version() + "},"
                    + "{\"id\":\"" + opStaleRevId.value() + "\",\"afterVersion\":0}"
                    + "],\"waitMs\":500}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.timedOut").value(false))
            .andExpect(jsonPath("$.data.items[0].status").value("UNCHANGED"))
            .andExpect(jsonPath("$.data.items[1].status").value("TARGET_REVISION_CONFLICT"));

        // Async servlet timeout cancels CancelSource, releases principal watch slot, and ignores late OPERATION_OBSERVER_ABORTED
        CompletableFuture<WaitResult> timeoutPending = new CompletableFuture<>();
        AtomicReference<CancelToken> timeoutCancel = new AtomicReference<>();
        nextAwaitAny.set(cancel -> {
            timeoutCancel.set(cancel);
            return timeoutPending;
        });
        MvcResult timeoutAsync = mvc.perform(post("/api/operations/watch").principal(ownerAuth)
                .header("Authorization", "Bearer " + ADMIN_TOKEN)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"items\":[{\"id\":\"" + opPendingId.value() + "\",\"afterVersion\":" + opPending.version() + "}],\"waitMs\":500}"))
            .andReturn();
        assertThat(timeoutAsync.getRequest().isAsyncStarted()).isTrue();
        assertThat(controller.activePrincipalWatchCount("owner:" + ownerAuth.getName())).isEqualTo(1);
        MockAsyncContext timeoutCtx = (MockAsyncContext) timeoutAsync.getRequest().getAsyncContext();
        assertThat(timeoutCtx).isNotNull();
        for (AsyncListener listener : timeoutCtx.getListeners()) {
            listener.onTimeout(new AsyncEvent(timeoutCtx));
        }
        assertThat(timeoutCancel.get().requested()).isTrue();
        assertThat(controller.trackedWatchPrincipalCount()).isZero();
        timeoutPending.completeExceptionally(new RequestRefusedException(OperationErrorCode.OPERATION_OBSERVER_ABORTED));
        assertThat(controller.trackedWatchPrincipalCount()).isZero();

        // Async servlet error cancels CancelSource and releases principal watch slot
        CompletableFuture<WaitResult> errorPending = new CompletableFuture<>();
        AtomicReference<CancelToken> errorCancel = new AtomicReference<>();
        nextAwaitAny.set(cancel -> {
            errorCancel.set(cancel);
            return errorPending;
        });
        MvcResult errorAsync = mvc.perform(post("/api/operations/watch").principal(ownerAuth)
                .header("Authorization", "Bearer " + ADMIN_TOKEN)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"items\":[{\"id\":\"" + opPendingId.value() + "\",\"afterVersion\":" + opPending.version() + "}],\"waitMs\":500}"))
            .andReturn();
        assertThat(errorAsync.getRequest().isAsyncStarted()).isTrue();
        MockAsyncContext errorCtx = (MockAsyncContext) errorAsync.getRequest().getAsyncContext();
        assertThat(errorCtx).isNotNull();
        for (AsyncListener listener : errorCtx.getListeners()) {
            listener.onError(new AsyncEvent(errorCtx, new IOException("client reset")));
        }
        assertThat(errorCancel.get().requested()).isTrue();
        assertThat(controller.trackedWatchPrincipalCount()).isZero();

        // Non-expired OPERATION_OBSERVER_ABORTED wrapped in CompletionException propagates 409; null-cause CompletionException maps to 409
        nextAwaitAny.set(_ -> CompletableFuture.<Void>completedFuture(null).thenApply(_ -> {
            throw new RequestRefusedException(OperationErrorCode.OPERATION_OBSERVER_ABORTED);
        }));
        performAsync(mvc, post("/api/operations/watch").principal(ownerAuth)
                .header("Authorization", "Bearer " + ADMIN_TOKEN)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"items\":[{\"id\":\"" + opPendingId.value() + "\",\"afterVersion\":" + opPending.version() + "}],\"waitMs\":500}"))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("OPERATION_OBSERVER_ABORTED"));

        nextAwaitAny.set(_ -> CompletableFuture.failedFuture(new CompletionException("no-cause", null)));
        performAsync(mvc, post("/api/operations/watch").principal(ownerAuth)
                .header("Authorization", "Bearer " + ADMIN_TOKEN)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"items\":[{\"id\":\"" + opPendingId.value() + "\",\"afterVersion\":" + opPending.version() + "}],\"waitMs\":500}"))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("OPERATION_OBSERVATION_FAILED"));

        // WaitResult.TimedOut when operation updated right at timeout boundary reports timedOut=false and CHANGED
        long baseVer = opPending.version();
        CompletableFuture<WaitResult> timedOutWithUpdate = new CompletableFuture<>();
        nextAwaitAny.set(_ -> timedOutWithUpdate);
        MvcResult timedOutAsync = mvc.perform(post("/api/operations/watch").principal(ownerAuth)
                .header("Authorization", "Bearer " + ADMIN_TOKEN)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"items\":[{\"id\":\"" + opPendingId.value() + "\",\"afterVersion\":" + baseVer + "}],\"waitMs\":500}"))
            .andReturn();
        assertThat(timedOutAsync.getRequest().isAsyncStarted()).isTrue();
        journal.put(Operation.restore(new OperationSnapshot(
            opPendingId, new RequestKey("watch_pend_key_00001"), new OwnerId("owner"), defTarget.target().id(), defTarget.revision(),
            OperationKind.COMMAND, echoHiInput,
            SHA, NOW, new Deadline.None(), new ConflictKey.None(), OperationState.RUNNING, baseVer + 1L, NOW,
            ApprovalMode.OWNER, new DecisionRecord.NoDecision(), new Settlement.Unsettled(),
            RecoveryReason.NONE, new CancellationRequest.NotRequested(), defTarget.target().writeProfile(),
            AuditState.NONE, null
        )));
        timedOutWithUpdate.complete(new WaitResult.TimedOut());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch(timedOutAsync))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.timedOut").value(false))
            .andExpect(jsonPath("$.data.items[0].status").value("CHANGED"));
        journal.put(opPending);

        // Post-wait principal re-verification failure on watchBatch & observeById returns 401 OWNER_REAUTH_REQUIRED and releases slot
        nextAwaitAny.set(_ -> CompletableFuture.completedFuture(new WaitResult.TimedOut()));
        performAsync(mvc, post("/api/operations/watch").principal(ownerAuth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"items\":[{\"id\":\"" + opPendingId.value() + "\",\"afterVersion\":" + baseVer + "}],\"waitMs\":500}"))
            .andExpect(status().isUnauthorized())
            .andExpect(jsonPath("$.code").value("OWNER_REAUTH_REQUIRED"));
        assertThat(controller.trackedWatchPrincipalCount()).isZero();

        performAsync(mvc, get("/api/" + opPendingId.value() + "?observe=1&waitMs=1").principal(ownerAuth))
            .andExpect(status().isUnauthorized())
            .andExpect(jsonPath("$.code").value("OWNER_REAUTH_REQUIRED"));

        // observeById unwraps CompletionException with PortalException cause and handles null-cause CompletionException
        nextObserve.set(() -> CompletableFuture.<Void>completedFuture(null).thenApply(_ -> {
            throw new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND);
        }));
        performAsync(mvc, get("/api/" + opPendingId.value() + "?observe=1").principal(ownerAuth))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.code").value("OPERATION_NOT_FOUND"));
        nextObserve.set(() -> CompletableFuture.failedFuture(new CompletionException("no-cause", null)));
        performAsync(mvc, get("/api/" + opPendingId.value() + "?observe=1").principal(ownerAuth))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("OPERATION_OBSERVATION_FAILED"));

        // Direct unit verification: watchBatch & observeById preserve original cause on OPERATION_OBSERVATION_FAILED AdminApiException
        byte[] watchPayload = ("{\"items\":[{\"id\":\"" + opPendingId.value() + "\",\"afterVersion\":" + baseVer + "}],\"waitMs\":500}").getBytes(StandardCharsets.UTF_8);
        IllegalStateException watchCause = new IllegalStateException("watch-boom-cause");
        nextAwaitAny.set(_ -> CompletableFuture.failedFuture(new CompletionException(watchCause)));
        MockHttpServletRequest directWatchReq = new MockHttpServletRequest("POST", "/api/operations/watch");
        directWatchReq.setContentType("application/json");
        directWatchReq.setContent(watchPayload);
        var directWatchDeferred = controller.watchBatch(directWatchReq, ownerAuth);
        assertThat(directWatchDeferred.getResult())
            .isInstanceOfSatisfying(io.github.jaeseongs95.opermand.web.presentation.AdminApiException.class, ex -> {
                assertThat(ex.code()).isEqualTo("OPERATION_OBSERVATION_FAILED");
                assertThat(ex.getCause()).isSameAs(watchCause);
            });

        IllegalStateException observeCause = new IllegalStateException("observe-boom-cause");
        nextObserve.set(() -> CompletableFuture.failedFuture(new CompletionException(observeCause)));
        MockHttpServletRequest directObserveReq = new MockHttpServletRequest("GET", "/api/" + opPendingId.value());
        directObserveReq.addParameter("observe", "1");
        var directObserveDeferred = controller.observeById(opPendingId.value(), directObserveReq, ownerAuth);
        assertThat(directObserveDeferred.getResult())
            .isInstanceOfSatisfying(io.github.jaeseongs95.opermand.web.presentation.AdminApiException.class, ex -> {
                assertThat(ex.code()).isEqualTo("OPERATION_OBSERVATION_FAILED");
                assertThat(ex.getCause()).isSameAs(observeCause);
            });

        // Synchronous RuntimeException during watchBatch releases principal watch slot
        nextAwaitAny.set(_ -> {
            throw new IllegalStateException("sync-await-failure");
        });
        MockHttpServletRequest syncBoomReq = new MockHttpServletRequest("POST", "/api/operations/watch");
        syncBoomReq.setContentType("application/json");
        syncBoomReq.setContent(watchPayload);
        assertThatThrownBy(() -> controller.watchBatch(syncBoomReq, ownerAuth))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("sync-await-failure");
        assertThat(controller.trackedWatchPrincipalCount()).isZero();

        // Blank Prefer header is treated as synchronous 200 OK
        MockHttpServletRequest blankPreferReq = new MockHttpServletRequest("POST", "/api/" + opPendingId.value() + "/approve");
        blankPreferReq.addHeader("Prefer", "   ");
        var response = controller.approve(opPendingId.value(), blankPreferReq, ownerAuth);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0400")
    @Test
    @DisplayName("HistoryAdminController advances across multiple filtered pages, computes exact resume cursors, and enforces MAX_FILTER_SCAN_PAGES")
    void exercisesHistoryAdminControllerPaginationResumeAndScanCap() throws Exception {
        ResolvedTarget defTarget = resolvedLinuxTarget();
        ConfiguredTargets ct = () -> List.of(defTarget.target());
        TargetSource source = id -> "default".equals(id.value()) ? new TargetLookup.Found(defTarget) : new TargetLookup.NotRegistered(id);
        InMemoryJournal journal = new InMemoryJournal();
        AtomicReference<List<Operation>> dataset = new AtomicReference<>(List.of());

        HistoryService historyService = newPagingHistoryService(dataset, source);
        OperationViewPresenter presenter = new OperationViewPresenter(
            ct, source, (_, _) -> new PathPolicyDecision.NotApplicable(),
            new InMemoryArtifactRegistry(), new EmptyOutputManifestStore(), new EmptyOutputPayloadStore(),
            journal, CLOCK, emptyProvider(), emptyProvider()
        );
        AdminRequestHelper helper = newHelper(ct, source, new InMemoryDeviceStore());
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new HistoryAdminController(historyService, presenter, helper))
            .setControllerAdvice(new AdminExceptionHandler(new ResultPresenter(new HttpStatusTable())))
            .build();

        // Case 1: Multi-page filtered scan (10 matches + 10 noise on page 1, 15 matches on page 2)
        // Advances past page 1 and fills PAGE_SIZE mid-page 2 (consumed < result.entries().size()) with resume cursor.
        List<Operation> mixed = new ArrayList<>();
        for (int i = 0; i < 35; i++) {
            String cmd = (i < 10 || i >= 20) ? "echo needle-" + i : "echo noise-" + i;
            mixed.add(completedHistoryOp(0x1000 + i, NOW.minusSeconds(i), defTarget, cmd));
        }
        dataset.set(mixed);
        String multiPageBody = mvc.perform(get("/api/history?q=needle"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.entries.length()").value(HistoryService.PAGE_SIZE))
            .andReturn().getResponse().getContentAsString();
        Operation twentiethMatch = mixed.get(29);
        assertThat(JSON.readTree(multiPageBody).path("nextCursor").asString(null))
            .isEqualTo(twentiethMatch.createdAt().toEpochMilli() + ":" + twentiethMatch.id().value());

        // Case 2: Unfiltered page 1 consumes all entries of a full page with more pages following (consumed == size, next is After).
        String fullWithMoreBody = mvc.perform(get("/api/history"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.entries.length()").value(HistoryService.PAGE_SIZE))
            .andReturn().getResponse().getContentAsString();
        Operation page1Last = mixed.get(19);
        assertThat(JSON.readTree(fullWithMoreBody).path("nextCursor").asString(null))
            .isEqualTo(page1Last.createdAt().toEpochMilli() + ":" + page1Last.id().value());

        // Case 3: Exactly PAGE_SIZE entries total with End cursor -> returns PAGE_SIZE entries and null nextCursor.
        dataset.set(mixed.subList(0, HistoryService.PAGE_SIZE));
        String exactEndBody = mvc.perform(get("/api/history"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.entries.length()").value(HistoryService.PAGE_SIZE))
            .andReturn().getResponse().getContentAsString();
        assertThat(JSON.readTree(exactEndBody).path("nextCursor").asString(null)).isNull();

        // Case 4: Exhausting MAX_FILTER_SCAN_PAGES (50 pages = 1000 entries) stops bounded scan and returns continuation cursor.
        List<Operation> manyNoise = new ArrayList<>(1020);
        for (int i = 0; i < 1020; i++) {
            manyNoise.add(completedHistoryOp(0x4000 + i, NOW.minusSeconds(i), defTarget, "echo noise-" + i));
        }
        dataset.set(manyNoise);
        String cappedBody = mvc.perform(get("/api/history?q=never-matches"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.entries.length()").value(0))
            .andReturn().getResponse().getContentAsString();
        Operation scannedLast = manyNoise.get(999);
        String continuation = scannedLast.createdAt().toEpochMilli() + ":" + scannedLast.id().value();
        assertThat(JSON.readTree(cappedBody).path("nextCursor").asString(null)).isEqualTo(continuation);

        // Following the continuation cursor scans the final page and reaches End (null nextCursor).
        String finalBody = mvc.perform(get("/api/history?q=never-matches&cursor=" + continuation))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.entries.length()").value(0))
            .andReturn().getResponse().getContentAsString();
        assertThat(JSON.readTree(finalBody).path("nextCursor").asString(null)).isNull();
    }

    private static Operation completedHistoryOp(int seq, Instant createdAt, ResolvedTarget target, String command) {
        return Operation.restore(new OperationSnapshot(
            new OperationId(String.format("%048x", seq)),
            new RequestKey("hist_page_key_" + String.format("%08d", seq)),
            new OwnerId("owner"),
            target.target().id(),
            target.revision(),
            OperationKind.COMMAND,
            new CommandInput(new CommandText(command), new Utf8Text(""), new Utf8Text("")),
            SHA,
            createdAt,
            new Deadline.None(),
            new ConflictKey.None(),
            OperationState.COMPLETED,
            2L,
            createdAt,
            ApprovalMode.OWNER,
            new DecisionRecord.NoDecision(),
            new Settlement.Settled(new RecordedResult.Executed(ExecutionOutcome.exited(0, List.of())), OutcomeCertainty.EXITED, Reconciliation.NOT_REQUIRED, createdAt),
            RecoveryReason.NONE,
            new CancellationRequest.NotRequested(),
            target.target().writeProfile(),
            AuditState.NONE,
            null
        ));
    }

    private static org.springframework.test.web.servlet.ResultActions performAsync(
        MockMvc mvc,
        org.springframework.test.web.servlet.RequestBuilder request
    ) throws Exception {
        org.springframework.test.web.servlet.MvcResult initial = mvc.perform(request).andReturn();
        if (initial.getRequest().isAsyncStarted()) {
            return mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch(initial));
        }
        return new org.springframework.test.web.servlet.ResultActions() {
            @Override
            public org.springframework.test.web.servlet.ResultActions andExpect(org.springframework.test.web.servlet.ResultMatcher matcher) throws Exception {
                matcher.match(initial);
                return this;
            }

            @Override
            public org.springframework.test.web.servlet.ResultActions andDo(org.springframework.test.web.servlet.ResultHandler handler) throws Exception {
                handler.handle(initial);
                return this;
            }

            @Override
            public org.springframework.test.web.servlet.MvcResult andReturn() {
                return initial;
            }
        };
    }

    private static AdminRequestHelper newHelper(ConfiguredTargets ct, TargetSource source, DeviceTokenStore deviceStore) {
        WebSecuritySettings sec = new WebSecuritySettings(
            AdminAuthMode.TOKEN, null, SecretValue.of(ADMIN_TOKEN), "https://admin.opermand.test",
            "", "", null, "", null, "", "", false
        );
        return new AdminRequestHelper(JSON, new DeviceTokenService(deviceStore, _ -> { }, DIGESTER, CLOCK, new java.security.SecureRandom()), new BrowserSessionAdapter(CLOCK), sec, ct, source);
    }

    private OperationIntake newIntake(
        OperationJournal journal,
        MaintenanceStore maintStore,
        CurrentTargets currentTargets,
        TargetPlatformRegistry platforms,
        OperationIdGenerator idGen
    ) {
        OperationQueueView qv = new OperationQueueView() {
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
        CommandPolicyStore ps = new CommandPolicyStore() {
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
                return new PolicySnapshot(expectedRevision + 1L, next);
            }
        };
        AuditGate auditGate = new AuditGate(_ -> { });
        SimpleAsyncTaskScheduler scheduler = trackedScheduler();
        OperationWrites writes = new OperationWrites(journal, new OperationEvents(_ -> { }), new TerminalNotifier(null) {
            @Override
            public void ended(Operation op) {
            }
        }, new ExpiryTimers(scheduler, null));
        return new OperationIntake(
            journal, qv, new MaintenanceView(maintStore) {
                @Override
                public MaintenanceState state() {
                    return new MaintenanceState.Open();
                }
            }, currentTargets, new ApprovalPolicy(new Capacity(100)),
            new ApprovalJudge(ps, platforms, new RuleApprovalPolicy()), idGen, new OperationScheduler(),
            ConcurrencyLimits.defaults(), new AdmissionGate(), auditGate, new OutcomeAudit(auditGate, journal, CLOCK),
            writes, IntakeRateLimiter.unlimited(CLOCK), CLOCK
        );
    }

    private static Operation operationInState(
        String idHex,
        String key,
        ResolvedTarget target,
        OperationKind kind,
        OperationInput input,
        OperationState state
    ) {
        Settlement settlement = switch (state) {
            case PENDING, QUEUED, STARTING, RUNNING, TERMINATING -> new Settlement.Unsettled();
            case UNKNOWN -> new Settlement.Settled(new RecordedResult.NoResult(), OutcomeCertainty.UNKNOWN, Reconciliation.REQUIRED, NOW);
            case COMPLETED -> new Settlement.Settled(new RecordedResult.Executed(ExecutionOutcome.exited(0, List.of())), OutcomeCertainty.EXITED, Reconciliation.NOT_REQUIRED, NOW);
            case FAILED, CANCELLED, EXPIRED, DENIED -> new Settlement.Settled(new RecordedResult.NoResult(), OutcomeCertainty.EXITED, Reconciliation.NOT_REQUIRED, NOW);
        };
        ApprovalMode mode = (state == OperationState.PENDING || state == OperationState.DENIED || state == OperationState.EXPIRED)
            ? ApprovalMode.NOT_DECIDED : ApprovalMode.OWNER;
        CancellationRequest cancel = state == OperationState.TERMINATING
            ? new CancellationRequest.RequestedAt(NOW) : new CancellationRequest.NotRequested();
        return Operation.restore(new OperationSnapshot(
            new OperationId(idHex), new RequestKey(key), new OwnerId("owner"), target.target().id(), target.revision(),
            kind, input, SHA, NOW, new Deadline.None(), new ConflictKey.None(), state, 1L, NOW, mode,
            new DecisionRecord.NoDecision(), settlement, RecoveryReason.NONE, cancel,
            target.target().writeProfile(), AuditState.NONE, null
        ));
    }

    private static CommandPolicyService newInMemoryPolicyService(
        AtomicReference<PolicySnapshot> policyRef,
        InMemoryMaintenanceStore maintStore
    ) {
        CommandPolicyStore policyStore = new CommandPolicyStore() {
            @Override
            public PolicySnapshot current() {
                return policyRef.get();
            }

            @Override
            public TargetPolicy targetPolicy(TargetId targetId) {
                return TargetPolicy.none();
            }

            @Override
            public PolicySnapshot replace(CommandPolicyDocument next, long expectedRevision) {
                PolicySnapshot updated = new PolicySnapshot(expectedRevision + 1L, next);
                policyRef.set(updated);
                return updated;
            }
        };
        return new CommandPolicyService(policyStore, maintStore, DIGESTER);
    }

    private static CapacityService newCapacityService(MaintenanceStore maintStore, ConfiguredTargets ct) {
        AtomicReference<CapacityState> capRow = new AtomicReference<>();
        RuntimeCapacityStore capStore = new RuntimeCapacityStore() {
            @Override
            public Optional<CapacityState> read() {
                return Optional.ofNullable(capRow.get());
            }

            @Override
            public CapacityState initialize(CapacityState initial) {
                capRow.compareAndSet(null, initial);
                return capRow.get();
            }

            @Override
            public CapacityState compareAndSet(long expectedVersion, CapacityState next) {
                CapacityState saved = new CapacityState(expectedVersion + 1L, next.queueCapacity(), next.maxConcurrency(), next.targets());
                capRow.set(saved);
                return saved;
            }
        };
        return new CapacityService(capStore, maintStore, ct, () -> 4);
    }

    private static HistoryService newFixedHistoryService(List<Operation> historyList, OperationJournal journal, TargetSource source) {
        HistoryQuery historyQuery = new HistoryQuery() {
            @Override
            public HistoryPage page(HistoryFilter filter, HistoryCursor after, int pageSize) {
                return new HistoryPage(historyList, new HistoryCursor.End());
            }

            @Override
            public Optional<Operation> publicMetadata(OperationId id) {
                return journal.find(id);
            }
        };
        return new HistoryService(historyQuery, source);
    }

    private static HistoryService newPagingHistoryService(AtomicReference<List<Operation>> dataset, TargetSource source) {
        HistoryQuery pagingQuery = new HistoryQuery() {
            @Override
            public HistoryPage page(HistoryFilter filter, HistoryCursor after, int pageSize) {
                List<Operation> all = dataset.get();
                int start = 0;
                if (after instanceof HistoryCursor.After cursor) {
                    start = all.size();
                    for (int i = 0; i < all.size(); i++) {
                        if (all.get(i).id().equals(cursor.id())) {
                            start = i + 1;
                            break;
                        }
                    }
                }
                int end = Math.min(all.size(), start + pageSize);
                List<Operation> slice = start < end ? all.subList(start, end) : List.of();
                HistoryCursor next = end < all.size()
                    ? new HistoryCursor.After(slice.getLast().createdAt(), slice.getLast().id())
                    : new HistoryCursor.End();
                return new HistoryPage(slice, next);
            }

            @Override
            public Optional<Operation> publicMetadata(OperationId id) {
                return dataset.get().stream().filter(o -> o.id().equals(id)).findFirst();
            }
        };
        return new HistoryService(pagingQuery, source);
    }

    private static ResolvedTarget resolvedLinuxTarget() {
        ConnectionProfile ro = new ConnectionProfile("127.0.0.1", 22, "ops",
            Setting.given("SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"),
            Setting.unset(), AuthMethod.KEY, Setting.given("key-ref"), Setting.given("/home/ops"), AccessMode.READ_ONLY, TtyMode.NO_TTY);
        ConnectionProfile rw = new ConnectionProfile("127.0.0.1", 22, "ops",
            Setting.given("SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"),
            Setting.unset(), AuthMethod.KEY, Setting.given("key-ref"), Setting.given("/home/ops"), AccessMode.READ_WRITE, TtyMode.NO_TTY);
        Target target = new Target(
            new TargetId("default"), new TargetDisplayName("default"), new ProfileAlias("ro"), new ProfileAlias("rw"), new ProfileAlias("rev1"),
            Toggle.ON, TargetOs.LINUX, WindowsRuntime.none(),
            new CapacityOverride.Inherited(), new CapacityOverride.Inherited(), new DesktopSettings.NoDesktop()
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
            public boolean deniesName(TargetRule rule, CommandText command) {
                return false;
            }

            @Override
            public PreparedCommand prepareCommand(CommandText command, WorkingDirectory workdir) {
                return new PreparedCommand(command.value(), StdinBytes.none(), CommandKind.COMMAND);
            }

            @Override
            public PreparedCommand prepareSource(SourceText source, SourceArguments arguments, WorkingDirectory workingDirectory, SourceRuntime runtime, Elevation elevation) {
                return new PreparedCommand("python3 -", new StdinBytes(source.value().getBytes(StandardCharsets.UTF_8)), CommandKind.SOURCE);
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

    private static <T> ObjectProvider<T> emptyProvider() {
        return new ObjectProvider<>() {
            @Override
            public T getIfAvailable() {
                return null;
            }
        };
    }

    private static final class InMemoryMaintenanceStore implements MaintenanceStore {
        private Reservation current;

        @Override
        public boolean occupied() {
            return current != null;
        }

        @Override
        public Optional<Instant> reservedAt() {
            return Optional.ofNullable(current).map(Reservation::reservedAt);
        }

        @Override
        public Optional<Reservation> reservation() {
            return Optional.ofNullable(current);
        }

        @Override
        public void reserve(Instant at) {
            reserve(at, null);
        }

        @Override
        public void reserve(Instant at, String ownerId) {
            this.current = new Reservation(at, ownerId, null, null);
        }

        @Override
        public void saveBaseline(String ownerId, Instant capturedAt, String countsJson) {
            if (current == null || (current.ownerId() != null && !current.ownerId().equals(ownerId))) {
                throw new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED);
            }
            this.current = new Reservation(current.reservedAt(), current.ownerId(), capturedAt, countsJson);
        }

        @Override
        public void release() {
            this.current = null;
        }

        @Override
        public void release(String ownerId) {
            if (current == null || (current.ownerId() != null && !current.ownerId().equals(ownerId))) {
                throw new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED);
            }
            this.current = null;
        }
    }

    private static final class InMemoryDeviceStore implements DeviceTokenStore {
        private final Map<DeviceTokenId, DeviceToken> tokens = new LinkedHashMap<>();

        @Override
        public void insert(DeviceToken token) {
            tokens.put(token.id(), token);
        }

        @Override
        public Optional<DeviceToken> findById(DeviceTokenId id) {
            return Optional.ofNullable(tokens.get(id));
        }

        @Override
        public List<DeviceTokenSummary> listAll() {
            return tokens.values().stream()
                .map(t -> new DeviceTokenSummary(t.id(), t.name(), t.createdAt(), t.revokedAt()))
                .toList();
        }

        @Override
        public boolean appendRevocationIfAbsent(DeviceTokenId id, Instant revokedAt, String revokedBy) {
            DeviceToken existing = tokens.get(id);
            if (existing == null || existing.revokedAt() != null) {
                return false;
            }
            tokens.put(id, new DeviceToken(existing.id(), existing.name(), existing.secretSha256(), existing.createdAt(), existing.createdBy(), revokedAt, revokedBy));
            return true;
        }
    }

    private static final class InMemoryJournal implements OperationJournal {
        private final Map<OperationId, Operation> byId = new ConcurrentHashMap<>();
        private final AtomicInteger seq = new AtomicInteger(100);

        void put(Operation op) {
            byId.put(op.id(), op);
        }

        @Override
        public JournalInsert accept(NewOperation spec, Admission admission) {
            return accept(spec, admission, new OperationId(String.format("%048x", seq.incrementAndGet())), NOW, () -> { });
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
            return byId.values().stream().filter(o -> o.requestKey().equals(key)).findFirst();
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

    private static final class InMemoryArtifactRegistry implements ArtifactRegistry {
        private final AtomicInteger seq = new AtomicInteger(1);
        private final Map<ArtifactId, ArtifactRecord> records = new ConcurrentHashMap<>();
        private final Map<ArtifactId, List<ChunkDigest>> chunkLists = new ConcurrentHashMap<>();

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

    private static final class EmptyOutputManifestStore implements OutputManifestStore {
        @Override
        public OutputLookup find(OutputId id, Instant now) {
            throw new UnsupportedOperationException();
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

    private static final class EmptyOutputPayloadStore implements OutputPayloadStore {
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
            return new PayloadRead(Channels.newChannel(new ByteArrayInputStream(new byte[0])), 0L);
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
    }

    private static final class NamelessOwnerAuth implements Authentication {

        @Serial
        private static final long serialVersionUID = 1L;

        @Override
        public @NonNull Collection<? extends GrantedAuthority> getAuthorities() {
            return List.of(new SimpleGrantedAuthority("ROLE_OWNER"));
        }

        @Override
        public Object getCredentials() {
            return null;
        }

        @Override
        public Object getDetails() {
            return null;
        }

        @Override
        public Object getPrincipal() {
            return new AdminPrincipal.OwnerToken();
        }

        @Override
        public boolean isAuthenticated() {
            return true;
        }

        @Override
        public void setAuthenticated(boolean isAuthenticated) {
            throw new UnsupportedOperationException();
        }

        @Override
        public String getName() {
            return null;
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1181")
    @Test
    @DisplayName("capacity, command-policy/review, and reconcile reject mid-body session invalidation and query strings")
    void capacityPolicyReviewAndReconcileRejectMidBodyRevocationAndQueries() throws Exception {
        ResolvedTarget defTarget = resolvedLinuxTarget();
        ConfiguredTargets ct = () -> List.of(defTarget.target());
        TargetSource source = id -> id.equals(defTarget.target().id()) ? new TargetLookup.Found(defTarget) : new TargetLookup.NotRegistered(id);
        InMemoryMaintenanceStore maintStore = new InMemoryMaintenanceStore();
        AtomicInteger capUpdates = new AtomicInteger();
        AtomicInteger reconcileCalls = new AtomicInteger();
        AtomicReference<CapacityState> capRow = new AtomicReference<>(new CapacityState(1L, new Capacity(100), new Capacity(8), List.of()));
        CapacityService capService = new CapacityService(new RuntimeCapacityStore() {
            @Override public Optional<CapacityState> read() { return Optional.ofNullable(capRow.get()); }
            @Override public CapacityState initialize(CapacityState initial) {
                capRow.compareAndSet(null, initial);
                return capRow.get();
            }
            @Override public CapacityState compareAndSet(long expectedVersion, CapacityState next) {
                capUpdates.incrementAndGet();
                CapacityState saved = new CapacityState(expectedVersion + 1L, next.queueCapacity(), next.maxConcurrency(), next.targets());
                capRow.set(saved);
                return saved;
            }
        }, maintStore, ct, () -> 4);
        AtomicReference<PolicySnapshot> policyRef = new AtomicReference<>(new PolicySnapshot(0L, CommandPolicyDocument.empty()));
        CommandPolicyService policyService = newInMemoryPolicyService(policyRef, maintStore);
        OperationQueueView emptyQueue = new OperationQueueView() {
            @Override public StateCounts counts() { return StateCounts.none(); }
            @Override public SchedulingView schedulingView(ConcurrencyLimits limits, Instant now, int limit) {
                return new SchedulingView(List.of(), 0, Map.of(), 0, Map.of(), Set.of(), limits, now);
            }
            @Override public List<Operation> inStates(Set<OperationState> states, TargetFilter filter, int limit) {
                return List.of();
            }
        };
        MaintenanceService maintService = new MaintenanceService(maintStore, emptyQueue, CLOCK);
        OwnerReconciliation recon = new OwnerReconciliation() {
            @Override public ReconciliationBacklog backlog() { return new ReconciliationBacklog(0, 10); }
            @Override public List<Operation> awaiting(TargetFilter target, int limit) { return List.of(); }
            @Override public ReconcileOutcome reconcile(OperationId id, ReconciliationEvidence evidence) {
                reconcileCalls.incrementAndGet();
                return new ReconcileOutcome.NotFound(id);
            }
        };
        InMemoryJournal journal = new InMemoryJournal();
        OperationViewPresenter presenter = new OperationViewPresenter(
            ct, source, (_, _) -> new PathPolicyDecision.NotApplicable(),
            new InMemoryArtifactRegistry(), new InMemoryOutputManifestStore(), new InMemoryOutputPayloadStore(),
            journal, CLOCK, emptyProvider(), emptyProvider()
        );
        AdminRequestHelper helper = newHelper(ct, source, new InMemoryDeviceStore());
        ReleaseCheckPort releasePort = _ -> new ReleaseCheckPort.ReleaseStatusView("3.0.1", "3.0.1", false, ReleaseCheckStatus.UP_TO_DATE, ReleaseCheckPort.DEFAULT_RELEASE_URL, null, NOW.toEpochMilli());
        MockMvc mvc = MockMvcBuilders.standaloneSetup(
                new AdminSystemController(releasePort, capService, policyService, maintService, emptyQueue, helper),
                new ReconciliationAdminController(recon, presenter, helper, CLOCK)
            )
            .setControllerAdvice(new AdminExceptionHandler(new ResultPresenter(new HttpStatusTable())))
            .build();

        BrowserSessionAdapter sessionAdapter = new BrowserSessionAdapter(CLOCK);
        TestingAuthenticationToken ownerAuth = new TestingAuthenticationToken(new AdminPrincipal.OwnerSession("race-admin"), null, "ROLE_OWNER");
        ownerAuth.setAuthenticated(true);
        org.springframework.mock.web.MockHttpSession validSession = new org.springframework.mock.web.MockHttpSession();
        sessionAdapter.markAuthenticated(validSession, NOW);
        String unkId = "a".repeat(48);

        // Query strings rejected across GET/POST endpoints
        mvc.perform(get("/api/operations/reconciliation?q=1"))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));
        for (String[] qp : List.of(
            new String[] {"/api/capacity?q=1", "{\"version\":1,\"queueCapacity\":50,\"maxConcurrency\":4}"},
            new String[] {"/api/command-policy/review?q=1", "{\"policy\":{},\"expectedRevision\":0}"},
            new String[] {"/api/command-policy?q=1", "{\"policy\":{},\"expectedRevision\":0,\"reviewToken\":\"t\",\"acknowledged\":true}"},
            new String[] {"/api/operations/" + unkId + "/reconcile?q=1", "{\"outcome\":\"failed\"}"}
        )) {
            mvc.perform(post(qp[0]).principal(ownerAuth).session(validSession)
                    .contentType(MediaType.APPLICATION_JSON).content(qp[1]))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));
        }

        // Mid-body session invalidation rejected across capacity, command-policy/review, and reconcile
        for (String[] ep : List.of(
            new String[] {"/api/capacity", "{\"version\":1,\"queueCapacity\":50,\"maxConcurrency\":4}"},
            new String[] {"/api/command-policy/review", "{\"policy\":{},\"expectedRevision\":0}"},
            new String[] {"/api/operations/" + unkId + "/reconcile", "{\"outcome\":\"failed\"}"}
        )) {
            org.springframework.mock.web.MockHttpSession raceSession = new org.springframework.mock.web.MockHttpSession();
            sessionAdapter.markAuthenticated(raceSession, NOW);
            mvc.perform(post(ep[0]).principal(ownerAuth).session(raceSession)
                    .contentType(MediaType.APPLICATION_JSON).content(ep[1])
                    .with(req -> {
                        MockHttpServletRequest wrapped = new MockHttpServletRequest(req.getServletContext(), req.getMethod(), req.getRequestURI()) {
                            private boolean invalidated;
                            @Override
                            public jakarta.servlet.ServletInputStream getInputStream() {
                                if (!invalidated) {
                                    invalidated = true;
                                    raceSession.invalidate();
                                }
                                return super.getInputStream();
                            }
                        };
                        wrapped.setSession(raceSession);
                        wrapped.setUserPrincipal(req.getUserPrincipal());
                        wrapped.setContentType(req.getContentType());
                        wrapped.setContent(ep[1].getBytes(StandardCharsets.UTF_8));
                        wrapped.setServletPath(req.getServletPath());
                        return wrapped;
                    }))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("OWNER_REAUTH_REQUIRED"));
        }
        assertThat(capUpdates.get()).isZero();
        assertThat(reconcileCalls.get()).isZero();
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1186")
    @Test
    @DisplayName("DeviceTokenAdminController rejects mid-body revocation on POST /api/devices and query strings on devices/approve/deny")
    void deviceIssuanceRejectsMidBodyRevocationAndQueryStringsRejected() throws Exception {
        ResolvedTarget defTarget = resolvedLinuxTarget();
        ConfiguredTargets ct = () -> List.of(defTarget.target());
        TargetSource source = id -> id.equals(defTarget.target().id()) ? new TargetLookup.Found(defTarget) : new TargetLookup.NotRegistered(id);
        CurrentTargets currentTargets = new CurrentTargets(source);
        TargetPlatformRegistry platforms = new TargetPlatformRegistry(List.of(platform(TargetOs.LINUX), platform(TargetOs.WINDOWS)));
        InMemoryMaintenanceStore maintStore = new InMemoryMaintenanceStore();
        InMemoryDeviceStore deviceStore = new InMemoryDeviceStore();
        DeviceTokenService deviceService = new DeviceTokenService(deviceStore, _ -> { }, DIGESTER, CLOCK, new SecureRandom());
        AdminRequestHelper helper = newHelper(ct, source, deviceStore);
        InMemoryJournal journal = new InMemoryJournal();
        OperationIntake intake = newIntake(journal, maintStore, currentTargets, platforms, new OperationIdGenerator(new SecureRandom()));
        SimpleAsyncTaskScheduler scheduler = trackedScheduler();
        OperationWrites writes = new OperationWrites(journal, new OperationEvents(_ -> { }), new TerminalNotifier(null) {
            @Override
            public void ended(Operation op) {
            }
        }, new ExpiryTimers(scheduler, null));
        OperationsService opsService = new OperationsService(
            journal, currentTargets, new ChangeWaiters(scheduler, ConcurrencyLimits.defaults(), CLOCK),
            new RunningExecutions(), writes, new OutcomeAudit(new AuditGate(_ -> { }), journal, CLOCK), CLOCK
        );
        OperationQueueView emptyQueue = new OperationQueueView() {
            @Override public StateCounts counts() { return StateCounts.none(); }
            @Override public SchedulingView schedulingView(ConcurrencyLimits limits, Instant now, int limit) {
                return new SchedulingView(List.of(), 0, Map.of(), 0, Map.of(), Set.of(), limits, now);
            }
            @Override public List<Operation> inStates(Set<OperationState> states, TargetFilter filter, int limit) {
                return List.of();
            }
        };
        OperationViewPresenter presenter = new OperationViewPresenter(
            ct, source, (_, _) -> new PathPolicyDecision.NotApplicable(),
            new InMemoryArtifactRegistry(), new InMemoryOutputManifestStore(), new InMemoryOutputPayloadStore(),
            journal, CLOCK, emptyProvider(), emptyProvider()
        );
        OperationAdminController opCtrl = new OperationAdminController(emptyQueue, journal, opsService, intake, new SourcePlanRegistry(10), presenter, helper);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new DeviceTokenAdminController(deviceService, helper), opCtrl)
            .setControllerAdvice(new AdminExceptionHandler(new ResultPresenter(new HttpStatusTable())))
            .build();

        BrowserSessionAdapter sessionAdapter = new BrowserSessionAdapter(CLOCK);
        TestingAuthenticationToken ownerAuth = new TestingAuthenticationToken(new AdminPrincipal.OwnerSession("race-dev"), null, "ROLE_OWNER");
        ownerAuth.setAuthenticated(true);
        org.springframework.mock.web.MockHttpSession validSession = new org.springframework.mock.web.MockHttpSession();
        sessionAdapter.markAuthenticated(validSession, NOW);
        String opId = "b".repeat(48);
        String devId = "A".repeat(22);

        // Query strings rejected on issueDevice, revokeDevice, approve, deny
        for (String[] qp : List.of(
            new String[] {"/api/devices?q=1", "{\"name\":\"laptop\"}"},
            new String[] {"/api/devices/" + devId + "/revoke?q=1", "{}"},
            new String[] {"/api/" + opId + "/approve?q=1", "{}"},
            new String[] {"/api/" + opId + "/deny?q=1", "{}"}
        )) {
            mvc.perform(post(qp[0]).principal(ownerAuth).session(validSession)
                    .contentType(MediaType.APPLICATION_JSON).content(qp[1]))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));
        }

        // Mid-body session invalidation on POST /api/devices fails closed without issuing a token
        org.springframework.mock.web.MockHttpSession raceSession = new org.springframework.mock.web.MockHttpSession();
        sessionAdapter.markAuthenticated(raceSession, NOW);
        String body = "{\"name\":\"laptop\"}";
        mvc.perform(post("/api/devices").principal(ownerAuth).session(raceSession)
                .contentType(MediaType.APPLICATION_JSON).content(body)
                .with(req -> {
                    MockHttpServletRequest wrapped = new MockHttpServletRequest(req.getServletContext(), req.getMethod(), req.getRequestURI()) {
                        private boolean invalidated;
                        @Override
                        public jakarta.servlet.ServletInputStream getInputStream() {
                            if (!invalidated) {
                                invalidated = true;
                                raceSession.invalidate();
                            }
                            return super.getInputStream();
                        }
                    };
                    wrapped.setSession(raceSession);
                    wrapped.setUserPrincipal(req.getUserPrincipal());
                    wrapped.setContentType(req.getContentType());
                    wrapped.setContent(body.getBytes(StandardCharsets.UTF_8));
                    wrapped.setServletPath(req.getServletPath());
                    return wrapped;
                }))
            .andExpect(status().isUnauthorized())
            .andExpect(jsonPath("$.code").value("OWNER_REAUTH_REQUIRED"));
        assertThat(deviceStore.listAll()).isEmpty();
    }
}
