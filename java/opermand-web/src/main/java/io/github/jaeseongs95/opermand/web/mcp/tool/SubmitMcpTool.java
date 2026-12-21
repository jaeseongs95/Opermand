package io.github.jaeseongs95.opermand.web.mcp.tool;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.capacity.ConfiguredTargets;
import io.github.jaeseongs95.opermand.app.execution.SourcePlanRegistry;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.app.operation.CurrentTargets;
import io.github.jaeseongs95.opermand.app.operation.OperationIntake;
import io.github.jaeseongs95.opermand.app.operation.OwnerReconciliation;
import io.github.jaeseongs95.opermand.app.remote.PreparedCommand;
import io.github.jaeseongs95.opermand.app.remote.SourceArguments;
import io.github.jaeseongs95.opermand.app.remote.WorkingDirectory;
import io.github.jaeseongs95.opermand.app.target.TargetPlatform;
import io.github.jaeseongs95.opermand.app.target.TargetPlatformRegistry;
import io.github.jaeseongs95.opermand.domain.contract.Envelope;
import io.github.jaeseongs95.opermand.domain.contract.OperationData;
import io.github.jaeseongs95.opermand.domain.error.ExecutionAttempt;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.file.FileBinding;
import io.github.jaeseongs95.opermand.domain.file.FileTargetBinding;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.OperationIdGenerator;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.CommandInput;
import io.github.jaeseongs95.opermand.domain.operation.ConflictKey;
import io.github.jaeseongs95.opermand.domain.operation.Deadline;
import io.github.jaeseongs95.opermand.domain.operation.DownloadInput;
import io.github.jaeseongs95.opermand.domain.operation.Elevation;
import io.github.jaeseongs95.opermand.domain.operation.NewOperation;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OperationInput;
import io.github.jaeseongs95.opermand.domain.operation.SourceInput;
import io.github.jaeseongs95.opermand.domain.path.RemotePath;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.domain.target.SourceRuntime;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.domain.text.SourceText;
import io.github.jaeseongs95.opermand.web.mcp.McpEnvelopeFormatter;
import io.github.jaeseongs95.opermand.web.mcp.McpTool;
import io.github.jaeseongs95.opermand.web.presentation.OperationViewPresenter;

/** MCP tool implementation for {@code submit}. */
public final class SubmitMcpTool implements McpTool {

    private static final Set<String> SUBMIT_COMMON = Set.of("kind", "operationKey", "target", "expectedTargetRevision");
    private static final Set<String> SUBMIT_COMMAND = Set.of("command", "context", "displayContext");
    private static final Set<String> SUBMIT_SOURCE = Set.of("source", "argv", "cwd", "elevate", "context", "displayContext");
    private static final Set<String> SUBMIT_DOWNLOAD = Set.of("remotePath", "elevate", "context", "displayContext");

    private final McpEnvelopeFormatter formatter;
    private final OperationViewPresenter presenter;
    private final McpToolSupport support;
    private final JsonMapper jsonMapper;
    private final ConfiguredTargets configuredTargets;
    private final CurrentTargets currentTargets;
    private final TargetPlatformRegistry platforms;
    private final OperationIntake intake;
    private final OperationJournal journal;
    private final OwnerReconciliation reconciliation;
    private final SourcePlanRegistry sourcePlans;
    private final OperationIdGenerator operationIds;
    private final Digester digester;

    public SubmitMcpTool(
        McpEnvelopeFormatter formatter,
        OperationViewPresenter presenter,
        McpToolSupport support,
        JsonMapper jsonMapper,
        ConfiguredTargets configuredTargets,
        CurrentTargets currentTargets,
        TargetPlatformRegistry platforms,
        OperationIntake intake,
        OperationJournal journal,
        OwnerReconciliation reconciliation,
        SourcePlanRegistry sourcePlans,
        OperationIdGenerator operationIds,
        Digester digester
    ) {
        this.formatter = Objects.requireNonNull(formatter, "formatter");
        this.presenter = Objects.requireNonNull(presenter, "presenter");
        this.support = Objects.requireNonNull(support, "support");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper");
        this.configuredTargets = Objects.requireNonNull(configuredTargets, "configuredTargets");
        this.currentTargets = Objects.requireNonNull(currentTargets, "currentTargets");
        this.platforms = Objects.requireNonNull(platforms, "platforms");
        this.intake = Objects.requireNonNull(intake, "intake");
        this.journal = Objects.requireNonNull(journal, "journal");
        this.reconciliation = Objects.requireNonNull(reconciliation, "reconciliation");
        this.sourcePlans = Objects.requireNonNull(sourcePlans, "sourcePlans");
        this.operationIds = Objects.requireNonNull(operationIds, "operationIds");
        this.digester = Objects.requireNonNull(digester, "digester");
    }

    @Override
    public String toolName() {
        return "submit";
    }

    @Override
    public List<Class<?>> responseContractTypes() {
        return List.of(Envelope.class, OperationData.class);
    }

    @Override
    public List<Class<?>> additionalContractSources() {
        return List.of(SubmitKind.class);
    }

    @Override
    public CallToolResult execute(CallToolRequest request) {
        return formatter.executePublic(() -> {
            Map<String, Object> args = support.safeArgs(request);
            String kindRaw = support.requireString(args, "kind", RequestErrorCode.OPERATION_INPUT_REQUIRED);
            RequestKey opKey = support.parseKey(
                support.requireString(args, "operationKey", RequestErrorCode.OPERATION_INPUT_REQUIRED),
                OperationErrorCode.INVALID_OPERATION_REQUEST_KEY
            );
            SubmitKind kind = SubmitKind.fromWireValue(kindRaw)
                .orElseThrow(() -> new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT));

            validateSubmitFields(kind, args);

            TargetId targetId = resolveSubmitTarget(args);
            String revHex = support.requireString(args, "expectedTargetRevision", RequestErrorCode.OPERATION_INPUT_REQUIRED);
            TargetRevision expectedRev = support.parseRevision(revHex);
            ResolvedTarget target = currentTargets.requireAt(targetId, expectedRev);

            String callerCtx = support.optString(args, "context", "");
            String displayCtx = support.optString(args, "displayContext", "");
            TargetPlatform platform = platforms.platformOf(target.target().os());

            PreparedSubmit preparedSubmit = switch (kind) {
                case COMMAND -> {
                    CommandText command = support.parseCommandText(support.requireString(args, "command", RequestErrorCode.OPERATION_INPUT_REQUIRED));
                    yield new PreparedSubmit(
                        new CommandInput(command, support.parseUtf8Text(callerCtx), support.parseUtf8Text(displayCtx)),
                        null
                    );
                }
                case SOURCE -> {
                    Setting<SourceRuntime> runtimeSetting = target.target().sourceRuntime();
                    if (!(runtimeSetting instanceof Setting.Given<SourceRuntime>(SourceRuntime sourceRuntime))) {
                        throw new RequestRefusedException(RequestErrorCode.TARGET_CAPABILITY_UNSUPPORTED);
                    }
                    SourceText src = support.parseSourceText(support.requireString(args, "source", RequestErrorCode.OPERATION_INPUT_REQUIRED));
                    String cwdStr = support.requireString(args, "cwd", RequestErrorCode.OPERATION_INPUT_REQUIRED);
                    List<String> argvList = support.parseStringList(args.get("argv"));
                    Elevation elevation = support.optBoolean(args, "elevate", false) ? Elevation.SUDO : Elevation.NONE;
                    WorkingDirectory workdir = support.parseWorkingDirectory(platform, target.target().os(), cwdStr);
                    PreparedCommand prepared = platform.prepareSource(src, new SourceArguments(argvList), workdir, sourceRuntime, elevation);
                    Digest sourceSha = digester.digestUtf8(src.value());
                    Digest planDigest = digester.digestUtf8(prepared.commandLine() + "\0" + sourceSha.hex());
                    String argvJson = jsonMapper.writeValueAsString(argvList);
                    yield new PreparedSubmit(
                        new SourceInput(
                            new CommandText(prepared.commandLine()),
                            planDigest,
                            sourceSha,
                            src.value().getBytes(StandardCharsets.UTF_8).length,
                            support.parseUtf8Text(argvJson),
                            support.parseUtf8Text(cwdStr),
                            elevation,
                            target.revision().value(),
                            support.parseUtf8Text(callerCtx),
                            support.parseUtf8Text(displayCtx)
                        ),
                        src
                    );
                }
                case DOWNLOAD -> {
                    String remotePathStr = support.requireString(args, "remotePath", RequestErrorCode.OPERATION_INPUT_REQUIRED);
                    RemotePath remotePath = support.parseRemotePath(platform, remotePathStr);
                    Elevation elevation = support.optBoolean(args, "elevate", false) ? Elevation.SUDO : Elevation.NONE;
                    yield new PreparedSubmit(
                        new DownloadInput(
                            remotePath,
                            elevation,
                            new FileBinding.Bound(new FileTargetBinding(target.target().id(), target.revision())),
                            support.parseUtf8Text(callerCtx),
                            support.parseUtf8Text(displayCtx)
                        ),
                        null
                    );
                }
            };
            OperationInput input = preparedSubmit.input();
            SourceText registeredSource = preparedSubmit.registeredSource();

            OwnerId callerOwner = support.resolveCallerOwner();
            NewOperation newOp = NewOperation.of(
                digester,
                opKey,
                callerOwner,
                target.target().id(),
                target.revision(),
                target.target().writeProfile(),
                input,
                new ConflictKey.None(),
                new Deadline.None()
            );

            Optional<Operation> existing = journal.findByRequestKey(opKey);
            if (existing.isPresent()) {
                Operation foundExisting = existing.orElseThrow();
                if (!foundExisting.owner().equals(callerOwner) || !foundExisting.hasContract(newOp.contractDigest())) {
                    throw new RequestRefusedException(RequestErrorCode.OPERATION_KEY_CONFLICT);
                }
                return presenter.presentOperation(foundExisting, false, null);
            }

            if (reconciliation.backlog().refusesNewWork()) {
                throw new RequestRefusedException(OperationErrorCode.OPERATION_RECONCILIATION_CAPACITY, true, ExecutionAttempt.NOT_ATTEMPTED);
            }

            if (registeredSource == null) {
                Operation stored = intake.submit(newOp);
                return presenter.presentOperation(stored, false, null);
            }
            OperationId candidateId = operationIds.next();
            sourcePlans.register(candidateId, registeredSource);
            try {
                Operation stored = intake.submit(newOp, candidateId);
                if (!stored.id().equals(candidateId)) {
                    sourcePlans.remove(candidateId);
                }
                return presenter.presentOperation(stored, false, null);
            } catch (RuntimeException ex) {
                sourcePlans.remove(candidateId);
                throw ex;
            }
        });
    }

    private void validateSubmitFields(SubmitKind kind, Map<String, Object> args) {
        Set<String> kindAllowed = switch (kind) {
            case COMMAND -> SUBMIT_COMMAND;
            case SOURCE -> SUBMIT_SOURCE;
            case DOWNLOAD -> SUBMIT_DOWNLOAD;
        };
        for (String key : args.keySet()) {
            if (!SUBMIT_COMMON.contains(key) && !kindAllowed.contains(key)) {
                throw new RequestRefusedException(RequestErrorCode.OPERATION_INPUT_CONFLICT);
            }
        }
        switch (kind) {
            case COMMAND -> {
                if (!support.hasNonNull(args, "command")) {
                    throw new RequestRefusedException(RequestErrorCode.OPERATION_INPUT_REQUIRED);
                }
            }
            case SOURCE -> {
                if (!support.hasNonNull(args, "source") || !support.hasNonNull(args, "cwd")) {
                    throw new RequestRefusedException(RequestErrorCode.OPERATION_INPUT_REQUIRED);
                }
            }
            case DOWNLOAD -> {
                if (!support.hasNonNull(args, "remotePath")) {
                    throw new RequestRefusedException(RequestErrorCode.OPERATION_INPUT_REQUIRED);
                }
            }
        }
    }

    private record PreparedSubmit(OperationInput input, SourceText registeredSource) {
    }

    private TargetId resolveSubmitTarget(Map<String, Object> args) {
        if (support.hasNonNull(args, "target")) {
            return support.parseTargetId(support.requireString(args, "target", RequestErrorCode.OPERATION_INPUT_REQUIRED));
        }
        List<Target> all = configuredTargets.entries();
        if (all.size() == 1) {
            return all.getFirst().id();
        }
        return all.stream()
            .filter(t -> "default".equals(t.id().value()))
            .findFirst()
            .map(Target::id)
            .orElseThrow(() -> new RequestRefusedException(RequestErrorCode.OPERATION_INPUT_REQUIRED));
    }
}
