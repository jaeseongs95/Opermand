package io.github.jaeseongs95.opermand.web.admin;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.agentcli.CodexCliProvider;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactBudget;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRecord;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRegistry;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactReservation;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactSpec;
import io.github.jaeseongs95.opermand.app.artifact.ChunkDigest;
import io.github.jaeseongs95.opermand.app.artifact.ConsumeReason;
import io.github.jaeseongs95.opermand.app.artifact.ReleaseReason;
import io.github.jaeseongs95.opermand.app.artifact.StagedAction;
import io.github.jaeseongs95.opermand.app.artifact.StagedActionState;
import io.github.jaeseongs95.opermand.app.artifact.UnpinReason;
import io.github.jaeseongs95.opermand.app.capacity.ConfiguredTargets;
import io.github.jaeseongs95.opermand.app.cli.AgentCliBinding;
import io.github.jaeseongs95.opermand.app.cli.AgentCliHistoryPage;
import io.github.jaeseongs95.opermand.app.cli.AgentCliInstallRecord;
import io.github.jaeseongs95.opermand.app.cli.AgentCliRequestStore;
import io.github.jaeseongs95.opermand.app.cli.CliVersion;
import io.github.jaeseongs95.opermand.app.cli.RemoteState;
import io.github.jaeseongs95.opermand.app.cli.RemoteStatus;
import io.github.jaeseongs95.opermand.app.device.DeviceTokenService;
import io.github.jaeseongs95.opermand.app.device.DeviceTokenStore;
import io.github.jaeseongs95.opermand.app.journal.HistoryCursor;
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
import io.github.jaeseongs95.opermand.app.output.RetainedBytes;
import io.github.jaeseongs95.opermand.app.output.StreamFrame;
import io.github.jaeseongs95.opermand.app.output.StreamInfo;
import io.github.jaeseongs95.opermand.app.storage.DiskCheck;
import io.github.jaeseongs95.opermand.app.storage.DiskSpace;
import io.github.jaeseongs95.opermand.app.storage.PayloadRead;
import io.github.jaeseongs95.opermand.app.target.TargetSource;
import io.github.jaeseongs95.opermand.domain.agentcli.AgentCliAction;
import io.github.jaeseongs95.opermand.domain.agentcli.AgentCliCatalog;
import io.github.jaeseongs95.opermand.domain.agentcli.AgentCliProvider;
import io.github.jaeseongs95.opermand.domain.agentcli.AgentCliProviderId;
import io.github.jaeseongs95.opermand.domain.agentcli.AgentRelease;
import io.github.jaeseongs95.opermand.domain.device.DeviceToken;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenId;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenSummary;
import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
import io.github.jaeseongs95.opermand.domain.id.ArtifactUuid;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.Admission;
import io.github.jaeseongs95.opermand.domain.operation.AgentCliInput;
import io.github.jaeseongs95.opermand.domain.operation.ApprovalMode;
import io.github.jaeseongs95.opermand.domain.operation.AuditState;
import io.github.jaeseongs95.opermand.domain.operation.CancellationRequest;
import io.github.jaeseongs95.opermand.domain.operation.CommandInput;
import io.github.jaeseongs95.opermand.domain.operation.ConflictKey;
import io.github.jaeseongs95.opermand.domain.operation.Deadline;
import io.github.jaeseongs95.opermand.domain.operation.DecisionRecord;
import io.github.jaeseongs95.opermand.domain.operation.NewOperation;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OperationEvent;
import io.github.jaeseongs95.opermand.domain.operation.OperationKind;
import io.github.jaeseongs95.opermand.domain.operation.OperationSnapshot;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.operation.OutcomeCertainty;
import io.github.jaeseongs95.opermand.domain.operation.Reconciliation;
import io.github.jaeseongs95.opermand.domain.operation.RecordedResult;
import io.github.jaeseongs95.opermand.domain.operation.RecoveryReason;
import io.github.jaeseongs95.opermand.domain.operation.Settlement;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.AuthMethod;
import io.github.jaeseongs95.opermand.domain.target.CapacityOverride;
import io.github.jaeseongs95.opermand.domain.target.ConnectionProfile;
import io.github.jaeseongs95.opermand.domain.target.DesktopSettings;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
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
import io.github.jaeseongs95.opermand.web.presentation.AdminExceptionHandler;
import io.github.jaeseongs95.opermand.web.presentation.HttpStatusTable;
import io.github.jaeseongs95.opermand.web.presentation.OperationViewPresenter;
import io.github.jaeseongs95.opermand.web.presentation.ResultPresenter;
import io.github.jaeseongs95.opermand.web.security.AdminAuthMode;
import io.github.jaeseongs95.opermand.web.security.BrowserSessionAdapter;
import io.github.jaeseongs95.opermand.web.security.WebSecuritySettings;

/** Unit tests covering all endpoints and error paths of {@link AgentCliAdminController}. */
class AgentCliAdminControllerTest {

    private static final Instant NOW = Instant.parse("2026-11-30T10:00:00Z");
    private static final Digest SHA = new Digest("a".repeat(64));
    private static final TargetRevision REV = TargetRevision.of("b".repeat(64));
    private static final AgentCliProviderId CODEX = AgentCliProviderId.parse("codex");
    private static final OperationId OP_1 = new OperationId("1".repeat(48));
    private static final OperationId OP_2 = new OperationId("2".repeat(48));
    private static final OperationId OP_3 = new OperationId("3".repeat(48));
    private static final OperationId OP_4 = new OperationId("4".repeat(48));
    private static final OperationId OP_CMD = new OperationId("5".repeat(48));

    @Test
    @DisplayName("AgentCliAdminController serves overview, history, lookup, request detail, and action validation")
    void agentCliEndpointsAndValidation() throws Exception {
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        Target defTarget = new Target(
            new TargetId("default"), new TargetDisplayName("Default"), new ProfileAlias("read"), new ProfileAlias("write"),
            new ProfileAlias("rev1"), Toggle.ON, TargetOs.LINUX, WindowsRuntime.none(), new CapacityOverride.Inherited(), new CapacityOverride.Inherited(), new DesktopSettings.NoDesktop()
        );
        ConnectionProfile reader = new ConnectionProfile("127.0.0.1", 22, "u", Setting.given("SHA256:test"), Setting.unset(), AuthMethod.KEY, Setting.given("k"), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY);
        ConnectionProfile writer = new ConnectionProfile("127.0.0.1", 22, "u", Setting.given("SHA256:test"), Setting.unset(), AuthMethod.KEY, Setting.given("k"), Setting.unset(), AccessMode.READ_WRITE, TtyMode.NO_TTY);
        ResolvedTarget resolvedDef = ResolvedTarget.of(defTarget, reader, writer, new Sha256Digester());
        ConfiguredTargets ct = () -> List.of(defTarget);
        TargetSource source = id -> "default".equals(id.value())
            ? new TargetLookup.Found(resolvedDef)
            : new TargetLookup.NotRegistered(id);

        AgentCliProvider codexProvider = new CodexCliProvider();
        AgentCliCatalog catalog = new AgentCliCatalog(List.of(codexProvider));
        AgentRelease release = new AgentRelease(CODEX, "@openai/codex", "1.0.0",
            "https://registry.npmjs.org/@openai/codex/-/codex-1.0.0.tgz", "sha512-AAAAAAAAAAAAAAAAAAAAAAAA", SHA);

        Operation op1 = cliOperation(OP_1, "cli_key_000000000001", release);
        Operation op2 = cliOperation(OP_2, "cli_key_000000000002", release);
        Operation op3 = cliOperation(OP_3, "cli_key_000000000003", release);
        Operation op4 = cliOperation(OP_4, "cli_key_000000000004", release);
        Operation cmdOp = Operation.restore(new OperationSnapshot(
            OP_CMD, new RequestKey("cmd_key_000000000001"), new OwnerId("owner"), new TargetId("default"), REV,
            OperationKind.COMMAND, new CommandInput(new CommandText("ls"), new Utf8Text(""), new Utf8Text("")), SHA,
            NOW, new Deadline.None(), new ConflictKey.None(), OperationState.COMPLETED, 1L, NOW, ApprovalMode.OWNER,
            new DecisionRecord.NoDecision(), new Settlement.Settled(new RecordedResult.NoResult(), OutcomeCertainty.EXITED, Reconciliation.NOT_REQUIRED, NOW), RecoveryReason.NONE, new CancellationRequest.NotRequested(),
            new ProfileAlias("write"), AuditState.NONE, null
        ));

        Map<OperationId, Operation> ops = new LinkedHashMap<>();
        ops.put(OP_1, op1);
        ops.put(OP_2, op2);
        ops.put(OP_3, op3);
        ops.put(OP_4, op4);
        ops.put(OP_CMD, cmdOp);

        CliVersion ver = new CliVersion("1.0.0");
        AgentCliInstallRecord r1 = new AgentCliInstallRecord(OP_1, CODEX, AgentCliAction.INSTALL, release, SHA, "sha256:" + "a".repeat(64), NOW.plusSeconds(60), new RemoteStatus.NotReported());
        AgentCliInstallRecord r2 = new AgentCliInstallRecord(OP_2, CODEX, AgentCliAction.UPDATE, release, SHA, "sha256:" + "a".repeat(64), NOW.plusSeconds(60), new RemoteStatus.NotFound());
        AgentCliInstallRecord r3 = new AgentCliInstallRecord(OP_3, CODEX, AgentCliAction.INSTALL, release, SHA, "sha256:" + "a".repeat(64), NOW.plusSeconds(60), new RemoteStatus.Known(RemoteState.COMPLETED, ver, 0));
        AgentCliInstallRecord r4 = new AgentCliInstallRecord(OP_4, CODEX, AgentCliAction.INSTALL, release, SHA, "sha256:" + "a".repeat(64), NOW.plusSeconds(60), new RemoteStatus.Failed(ver, 1));
        Map<OperationId, AgentCliInstallRecord> installs = Map.of(OP_1, r1, OP_2, r2, OP_3, r3, OP_4, r4);

        OperationJournal journal = new OperationJournal() {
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
                return ops.values().stream().filter(o -> o.requestKey().equals(key)).findFirst();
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
        };

        AgentCliRequestStore store = new AgentCliRequestStore() {
            @Override
            public void insert(AgentCliInstallRecord record) {
            }

            @Override
            public Optional<AgentCliInstallRecord> findByOperation(OperationId id) {
                return Optional.ofNullable(installs.get(id));
            }

            @Override
            public RemoteStatus recordRemote(OperationId operationId, RemoteStatus status) {
                return status;
            }

            @Override
            public AgentCliHistoryPage history(AgentCliBinding binding, HistoryCursor cursor) {
                if (cursor instanceof HistoryCursor.After) {
                    return new AgentCliHistoryPage(List.of(new AgentCliHistoryPage.Entry(op4, r4)), new HistoryCursor.End());
                }
                return new AgentCliHistoryPage(
                    List.of(new AgentCliHistoryPage.Entry(op1, r1), new AgentCliHistoryPage.Entry(op2, r2), new AgentCliHistoryPage.Entry(op3, r3)),
                    new HistoryCursor.After(NOW, OP_3)
                );
            }
        };

        OperationViewPresenter presenter = new OperationViewPresenter(ct, source, (tid, op) -> new io.github.jaeseongs95.opermand.app.remote.PathPolicyDecision.NotApplicable(),
            new StubArtifacts(), new StubOutputs(), new StubPayloads(), journal, clock, emptyProvider(), emptyProvider());
        WebSecuritySettings sec = new WebSecuritySettings(AdminAuthMode.TOKEN, null, null, "https://admin.opermand.test", "", "", null, "", null, "", "", false);
        AdminRequestHelper helper = new AdminRequestHelper(JsonMapper.builder().build(),
            new DeviceTokenService(new EmptyDeviceStore(), e -> { }, new Sha256Digester(), clock),
            new BrowserSessionAdapter(clock), sec, ct, source);

        MockMvc mvc = MockMvcBuilders.standaloneSetup(new AgentCliAdminController(catalog, store, journal, ct, presenter, helper))
            .setControllerAdvice(new AdminExceptionHandler(new ResultPresenter(new HttpStatusTable())))
            .build();

        mvc.perform(get("/api/agent-cli"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.providers[0].id").value("codex"))
            .andExpect(jsonPath("$.targets[0]").value("default"));

        mvc.perform(get("/api/agent-cli/history?targetId=default&provider=codex"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.entries.length()").value(3))
            .andExpect(jsonPath("$.nextBeforeId").value(OP_3.value()));

        mvc.perform(get("/api/agent-cli/history?targetId=default&provider=codex&before=1700000000000&beforeId=" + OP_3.value()))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.entries[0].install.remoteState").value("failed"));

        mvc.perform(get("/api/agent-cli/history?targetId=default"))
            .andExpect(status().isBadRequest());
        mvc.perform(get("/api/agent-cli/history?targetId=default&provider=unknown"))
            .andExpect(status().isBadRequest());
        mvc.perform(get("/api/agent-cli/history?targetId=default&provider=codex&before=abc&beforeId=" + OP_3.value()))
            .andExpect(status().isBadRequest());

        mvc.perform(get("/api/agent-cli/lookup?key=cli_key_000000000001&targetId=default&provider=codex"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.found").value(true));
        mvc.perform(get("/api/agent-cli/lookup?key=missing_key_00000001&targetId=default&provider=codex"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.found").value(false));
        mvc.perform(get("/api/agent-cli/lookup?key=cmd_key_000000000001&targetId=default&provider=codex"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.found").value(false));
        mvc.perform(get("/api/agent-cli/lookup?key=short"))
            .andExpect(status().isBadRequest());
        mvc.perform(get("/api/agent-cli/lookup?key=&targetId=default&provider=codex"))
            .andExpect(status().isBadRequest());

        mvc.perform(get("/api/agent-cli/requests/" + OP_1.value()))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.install.remoteState").value("not_reported"));
        mvc.perform(get("/api/agent-cli/requests/" + "f".repeat(48)))
            .andExpect(status().isNotFound());

        mvc.perform(post("/api/agent-cli/preview").contentType(MediaType.APPLICATION_JSON).content("{\"targetId\":\"default\"}"))
            .andExpect(status().isBadRequest());
        mvc.perform(post("/api/agent-cli/preview").contentType(MediaType.APPLICATION_JSON).content("{\"targetId\":\"default\",\"provider\":\"codex\"}"))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("TARGET_CAPABILITY_UNSUPPORTED"));
    }

    private static Operation cliOperation(OperationId id, String key, AgentRelease release) {
        return Operation.restore(new OperationSnapshot(
            id, new RequestKey(key), new OwnerId("owner"), new TargetId("default"), REV,
            OperationKind.AGENT_CLI, new AgentCliInput(SHA), SHA,
            NOW, new Deadline.None(), new ConflictKey.None(), OperationState.COMPLETED, 1L, NOW, ApprovalMode.OWNER,
            new DecisionRecord.NoDecision(), new Settlement.Settled(new RecordedResult.NoResult(), OutcomeCertainty.EXITED, Reconciliation.NOT_REQUIRED, NOW), RecoveryReason.NONE, new CancellationRequest.NotRequested(),
            new ProfileAlias("write"), AuditState.NONE, null
        ));
    }

    private static <T> ObjectProvider<T> emptyProvider() {
        return new ObjectProvider<>() {
            @Override
            public T getObject() {
                throw new IllegalStateException("absent");
            }

            @Override
            public T getObject(Object... args) {
                throw new IllegalStateException("absent");
            }

            @Override
            public T getIfAvailable() {
                return null;
            }

            @Override
            public T getIfUnique() {
                return null;
            }
        };
    }

    private static final class EmptyDeviceStore implements DeviceTokenStore {
        @Override
        public void insert(DeviceToken token) {
        }

        @Override
        public Optional<DeviceToken> findById(DeviceTokenId id) {
            return Optional.empty();
        }

        @Override
        public List<DeviceTokenSummary> listAll() {
            return List.of();
        }

        @Override
        public boolean appendRevocationIfAbsent(DeviceTokenId id, Instant revokedAt, String revokedBy) {
            return false;
        }
    }

    private static final class StubArtifacts implements ArtifactRegistry {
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

    private static final class StubOutputs implements OutputManifestStore {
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

    private static final class StubPayloads implements OutputPayloadStore {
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
            throw new UnsupportedOperationException();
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
}
