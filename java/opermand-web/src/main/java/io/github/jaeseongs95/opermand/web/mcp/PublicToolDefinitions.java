package io.github.jaeseongs95.opermand.web.mcp;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.regex.Pattern;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactRecord;
import io.github.jaeseongs95.opermand.app.artifact.ChunkDigest;
import io.github.jaeseongs95.opermand.app.artifact.StagedActionKind;
import io.github.jaeseongs95.opermand.app.capacity.ConfiguredTargets;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseBackend;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseRecord;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseService;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseState;
import io.github.jaeseongs95.opermand.app.execution.SourcePlanRegistry;
import io.github.jaeseongs95.opermand.app.remote.PreparedCommand;
import io.github.jaeseongs95.opermand.app.file.DirectTransferService;
import io.github.jaeseongs95.opermand.app.file.StagedFileService;
import io.github.jaeseongs95.opermand.app.file.StagedFileView;
import io.github.jaeseongs95.opermand.app.file.StagedPlacement;
import io.github.jaeseongs95.opermand.app.file.StagedPlacementRequest;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.app.operation.CurrentTargets;
import io.github.jaeseongs95.opermand.app.operation.Observation;
import io.github.jaeseongs95.opermand.app.operation.OperationIntake;
import io.github.jaeseongs95.opermand.app.operation.OperationsService;
import io.github.jaeseongs95.opermand.app.operation.OwnerReconciliation;
import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.app.remote.SourceArguments;
import io.github.jaeseongs95.opermand.app.remote.WorkingDirectory;
import io.github.jaeseongs95.opermand.app.target.TargetPlatform;
import io.github.jaeseongs95.opermand.app.target.TargetPlatformRegistry;
import io.github.jaeseongs95.opermand.domain.contract.BeginData;
import io.github.jaeseongs95.opermand.domain.contract.ChunkData;
import io.github.jaeseongs95.opermand.domain.contract.Envelope;
import io.github.jaeseongs95.opermand.domain.contract.FilesActionWire;
import io.github.jaeseongs95.opermand.domain.contract.OutputPage;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopAction;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopActions;
import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionAttempt;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.file.FileBinding;
import io.github.jaeseongs95.opermand.domain.file.FileName;
import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
import io.github.jaeseongs95.opermand.domain.id.ArtifactUuid;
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
import io.github.jaeseongs95.opermand.domain.operation.OverwriteMode;
import io.github.jaeseongs95.opermand.domain.operation.SourceInput;
import io.github.jaeseongs95.opermand.domain.operation.UploadProtocol;
import io.github.jaeseongs95.opermand.domain.path.RemotePath;
import io.github.jaeseongs95.opermand.domain.target.DesktopSettings;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.domain.target.SourceRuntime;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.domain.target.WindowsDirectory;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.domain.text.SourceText;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.web.desktop.DesktopMcpPort;
import io.github.jaeseongs95.opermand.web.presentation.ArtifactRefusedException;
import io.github.jaeseongs95.opermand.web.presentation.OperationViewPresenter;
import io.github.jaeseongs95.opermand.web.security.AdminPrincipal;

/**
 * Registers the 15 public Contract 3.0 MCP tools ({@code targets}, {@code submit}, {@code observe}, {@code cancel},
 * {@code files}, {@code artifact-*}, {@code desktop-*}) and enforces all {@code portalRules},, and.
 */
@Component
public class PublicToolDefinitions {

    private static final OwnerId MCP_OWNER = new OwnerId("owner");
    private static final Pattern OPERATION_KEY_PATTERN = Pattern.compile("^[A-Za-z0-9_.:-]{16,128}$");

    private static final Set<String> SUBMIT_COMMON = Set.of("kind", "operationKey", "target", "expectedTargetRevision");
    private static final Set<String> SUBMIT_COMMAND = Set.of("command", "context", "displayContext");
    private static final Set<String> SUBMIT_SOURCE = Set.of("source", "argv", "cwd", "elevate", "context", "displayContext");
    private static final Set<String> SUBMIT_DOWNLOAD = Set.of("remotePath", "elevate", "context", "displayContext");

    private static final Set<String> FILES_STAT_REMOVE = Set.of("action", "uuid", "operationKey");
    private static final Set<String> FILES_PLACE = Set.of("action", "uuid", "operationKey", "target", "expectedTargetRevision",
        "remotePath", "overwrite", "elevate");

    private final McpToolCatalog catalog;
    private final McpEnvelopeFormatter formatter;
    private final OperationViewPresenter presenter;
    private final ArtifactChunkCodec chunkCodec;
    private final JsonMapper jsonMapper;
    private final ConfiguredTargets configuredTargets;
    private final CurrentTargets currentTargets;
    private final TargetPlatformRegistry platforms;
    private final OperationIntake intake;
    private final OperationsService operations;
    private final OperationJournal journal;
    private final OwnerReconciliation reconciliation;
    private final SourcePlanRegistry sourcePlans;
    private final StagedFileService stagedFiles;
    private final DirectTransferService directTransfers;
    private final DesktopLeaseService desktopLeases;
    private final DesktopLeaseBackend configuredDesktopBackend;
    private final DesktopMcpPort desktopMcpPort;
    private final OperationIdGenerator operationIds;
    private final Digester digester;

    public PublicToolDefinitions(
        McpToolCatalog catalog,
        McpEnvelopeFormatter formatter,
        OperationViewPresenter presenter,
        ArtifactChunkCodec chunkCodec,
        JsonMapper jsonMapper,
        ConfiguredTargets configuredTargets,
        CurrentTargets currentTargets,
        TargetPlatformRegistry platforms,
        OperationIntake intake,
        OperationsService operations,
        OperationJournal journal,
        OwnerReconciliation reconciliation,
        SourcePlanRegistry sourcePlans,
        StagedFileService stagedFiles,
        DirectTransferService directTransfers,
        DesktopLeaseService desktopLeases,
        OperationIdGenerator operationIds,
        Digester digester,
        ObjectProvider<DesktopLeaseBackend> desktopBackendProvider
    ) {
        this(
            catalog,
            formatter,
            presenter,
            chunkCodec,
            jsonMapper,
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
            operationIds,
            digester,
            desktopBackendProvider,
            (DesktopMcpPort) null
        );
    }

    @Autowired
    public PublicToolDefinitions(
        McpToolCatalog catalog,
        McpEnvelopeFormatter formatter,
        OperationViewPresenter presenter,
        ArtifactChunkCodec chunkCodec,
        JsonMapper jsonMapper,
        ConfiguredTargets configuredTargets,
        CurrentTargets currentTargets,
        TargetPlatformRegistry platforms,
        OperationIntake intake,
        OperationsService operations,
        OperationJournal journal,
        OwnerReconciliation reconciliation,
        SourcePlanRegistry sourcePlans,
        StagedFileService stagedFiles,
        DirectTransferService directTransfers,
        DesktopLeaseService desktopLeases,
        OperationIdGenerator operationIds,
        Digester digester,
        ObjectProvider<DesktopLeaseBackend> desktopBackendProvider,
        ObjectProvider<DesktopMcpPort> desktopMcpPortProvider
    ) {
        this(
            catalog,
            formatter,
            presenter,
            chunkCodec,
            jsonMapper,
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
            operationIds,
            digester,
            desktopBackendProvider,
            desktopMcpPortProvider != null ? desktopMcpPortProvider.getIfAvailable() : null
        );
    }

    private PublicToolDefinitions(
        McpToolCatalog catalog,
        McpEnvelopeFormatter formatter,
        OperationViewPresenter presenter,
        ArtifactChunkCodec chunkCodec,
        JsonMapper jsonMapper,
        ConfiguredTargets configuredTargets,
        CurrentTargets currentTargets,
        TargetPlatformRegistry platforms,
        OperationIntake intake,
        OperationsService operations,
        OperationJournal journal,
        OwnerReconciliation reconciliation,
        SourcePlanRegistry sourcePlans,
        StagedFileService stagedFiles,
        DirectTransferService directTransfers,
        DesktopLeaseService desktopLeases,
        OperationIdGenerator operationIds,
        Digester digester,
        ObjectProvider<DesktopLeaseBackend> desktopBackendProvider,
        DesktopMcpPort desktopMcpPort
    ) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.formatter = Objects.requireNonNull(formatter, "formatter");
        this.presenter = Objects.requireNonNull(presenter, "presenter");
        this.chunkCodec = Objects.requireNonNull(chunkCodec, "chunkCodec");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper");
        this.configuredTargets = Objects.requireNonNull(configuredTargets, "configuredTargets");
        this.currentTargets = Objects.requireNonNull(currentTargets, "currentTargets");
        this.platforms = Objects.requireNonNull(platforms, "platforms");
        this.intake = Objects.requireNonNull(intake, "intake");
        this.operations = Objects.requireNonNull(operations, "operations");
        this.journal = Objects.requireNonNull(journal, "journal");
        this.reconciliation = Objects.requireNonNull(reconciliation, "reconciliation");
        this.sourcePlans = Objects.requireNonNull(sourcePlans, "sourcePlans");
        this.stagedFiles = Objects.requireNonNull(stagedFiles, "stagedFiles");
        this.directTransfers = Objects.requireNonNull(directTransfers, "directTransfers");
        this.desktopLeases = Objects.requireNonNull(desktopLeases, "desktopLeases");
        this.operationIds = Objects.requireNonNull(operationIds, "operationIds");
        this.digester = Objects.requireNonNull(digester, "digester");
        this.configuredDesktopBackend = desktopBackendProvider.getIfAvailable();
        this.desktopMcpPort = desktopMcpPort;
    }

    /** Returns all 15 public {@link SyncToolSpecification} instances. */
    public List<SyncToolSpecification> specifications(McpJsonMapper mcpJson) {
        return List.of(
            tool(mcpJson, "targets", this::handleTargets),
            tool(mcpJson, "submit", this::handleSubmit),
            tool(mcpJson, "observe", this::handleObserve),
            tool(mcpJson, "cancel", this::handleCancel),
            tool(mcpJson, "files", this::handleFiles),
            tool(mcpJson, "artifact-begin", this::handleArtifactBegin),
            tool(mcpJson, "artifact-chunk", this::handleArtifactChunk),
            tool(mcpJson, "artifact-status", this::handleArtifactStatus),
            tool(mcpJson, "artifact-finish", this::handleArtifactFinish),
            tool(mcpJson, "artifact-read", this::handleArtifactRead),
            tool(mcpJson, "desktop-open", this::handleDesktopOpen),
            tool(mcpJson, "desktop-status", this::handleDesktopStatus),
            tool(mcpJson, "desktop-observe", this::handleDesktopObserve),
            tool(mcpJson, "desktop-input", this::handleDesktopInput),
            tool(mcpJson, "desktop-close", this::handleDesktopClose)
        );
    }

    private SyncToolSpecification tool(McpJsonMapper mcpJson, String name, ToolCall call) {
        return SyncToolSpecification.builder()
            .tool(catalog.toolSpec(name, mcpJson))
            .callHandler((exchange, request) -> call.handle(request))
            .build();
    }

    private CallToolResult handleTargets(CallToolRequest request) {
        return formatter.executePublic(presenter::presentTargets);
    }

    private CallToolResult handleSubmit(CallToolRequest request) {
        return formatter.executePublic(() -> {
            Map<String, Object> args = safeArgs(request);
            String kind = requireString(args, "kind", RequestErrorCode.OPERATION_INPUT_REQUIRED);
            RequestKey opKey = parseKey(requireString(args, "operationKey", RequestErrorCode.OPERATION_INPUT_REQUIRED), OperationErrorCode.INVALID_OPERATION_REQUEST_KEY);

            validateSubmitFields(kind, args);

            TargetId targetId = resolveSubmitTarget(args);
            String revHex = requireString(args, "expectedTargetRevision", RequestErrorCode.OPERATION_INPUT_REQUIRED);
            TargetRevision expectedRev = parseRevision(revHex);
            ResolvedTarget target = currentTargets.requireAt(targetId, expectedRev);

            String callerCtx = optString(args, "context", "");
            String displayCtx = optString(args, "displayContext", "");
            TargetPlatform platform = platforms.platformOf(target.target().os());

            OperationInput input;
            SourceText registeredSource = null;
            if ("command".equals(kind)) {
                CommandText command = parseCommandText(requireString(args, "command", RequestErrorCode.OPERATION_INPUT_REQUIRED));
                input = new CommandInput(command, parseUtf8Text(callerCtx), parseUtf8Text(displayCtx));
            } else if ("source".equals(kind)) {
                Setting<SourceRuntime> runtimeSetting = target.target().sourceRuntime();
                if (!(runtimeSetting instanceof Setting.Given<SourceRuntime> givenRuntime)) {
                    throw new RequestRefusedException(RequestErrorCode.TARGET_CAPABILITY_UNSUPPORTED);
                }
                SourceText src = parseSourceText(requireString(args, "source", RequestErrorCode.OPERATION_INPUT_REQUIRED));
                String cwdStr = requireString(args, "cwd", RequestErrorCode.OPERATION_INPUT_REQUIRED);
                List<String> argvList = parseStringList(args.get("argv"));
                Elevation elevation = optBoolean(args, "elevate", false) ? Elevation.SUDO : Elevation.NONE;
                WorkingDirectory workdir = parseWorkingDirectory(platform, target.target().os(), cwdStr);
                PreparedCommand prepared = platform.prepareSource(src, new SourceArguments(argvList), workdir, givenRuntime.value(), elevation);
                Digest sourceSha = digester.digestUtf8(src.value());
                Digest planDigest = digester.digestUtf8(prepared.commandLine() + "\0" + sourceSha.hex());
                String argvJson = jsonMapper.writeValueAsString(argvList);
                input = new SourceInput(new CommandText(prepared.commandLine()), planDigest, sourceSha, src.value().getBytes(StandardCharsets.UTF_8).length,
                    parseUtf8Text(argvJson), parseUtf8Text(cwdStr), elevation, target.revision().value(), parseUtf8Text(callerCtx), parseUtf8Text(displayCtx));
                registeredSource = src;
            } else if ("download".equals(kind)) {
                String remotePathStr = requireString(args, "remotePath", RequestErrorCode.OPERATION_INPUT_REQUIRED);
                RemotePath remotePath = parseRemotePath(platform, remotePathStr);
                Elevation elevation = optBoolean(args, "elevate", false) ? Elevation.SUDO : Elevation.NONE;
                input = new DownloadInput(remotePath, elevation, new FileBinding.Bound(
                    new io.github.jaeseongs95.opermand.domain.file.FileTargetBinding(target.target().id(), target.revision())),
                    parseUtf8Text(callerCtx), parseUtf8Text(displayCtx));
            } else {
                throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
            }

            OwnerId callerOwner = resolveCallerOwner();
            NewOperation newOp = NewOperation.of(digester, opKey, callerOwner, target.target().id(), target.revision(),
                target.target().writeProfile(), input, new ConflictKey.None(), new Deadline.None());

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

    private void validateSubmitFields(String kind, Map<String, Object> args) {
        Set<String> kindAllowed = switch (kind) {
            case "command" -> SUBMIT_COMMAND;
            case "source" -> SUBMIT_SOURCE;
            case "download" -> SUBMIT_DOWNLOAD;
            default -> throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
        };
        for (String key : args.keySet()) {
            if (!SUBMIT_COMMON.contains(key) && !kindAllowed.contains(key)) {
                throw new RequestRefusedException(RequestErrorCode.OPERATION_INPUT_CONFLICT);
            }
        }
        switch (kind) {
            case "command" -> {
                if (!hasNonNull(args, "command")) {
                    throw new RequestRefusedException(RequestErrorCode.OPERATION_INPUT_REQUIRED);
                }
            }
            case "source" -> {
                if (!hasNonNull(args, "source") || !hasNonNull(args, "cwd")) {
                    throw new RequestRefusedException(RequestErrorCode.OPERATION_INPUT_REQUIRED);
                }
            }
            case "download" -> {
                if (!hasNonNull(args, "remotePath")) {
                    throw new RequestRefusedException(RequestErrorCode.OPERATION_INPUT_REQUIRED);
                }
            }
            default -> throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
        }
    }

    private TargetId resolveSubmitTarget(Map<String, Object> args) {
        if (hasNonNull(args, "target")) {
            return parseTargetId(requireString(args, "target", RequestErrorCode.OPERATION_INPUT_REQUIRED));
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

    private CallToolResult handleObserve(CallToolRequest request) {
        return formatter.executePublic(() -> {
            Map<String, Object> args = safeArgs(request);
            boolean hasId = hasNonNull(args, "id");
            boolean hasKey = hasNonNull(args, "operationKey");
            if (hasId == hasKey) {
                throw new RequestRefusedException(RequestErrorCode.OPERATION_LOOKUP_REQUIRED);
            }
            boolean includeOutput = optBoolean(args, "includeOutput", false);
            long cursor = optLong(args, "cursor", 0L);
            if (cursor < 0L) {
                throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
            }
            int maxBytes = optIntInRange(args, "maxBytes", 4096, 4, OperationViewPresenter.OUTPUT_PAGE_BYTES, RequestErrorCode.INVALID_OPERATION_INPUT);
            if (!includeOutput && (cursor != 0L || maxBytes != 4096)) {
                throw new RequestRefusedException(RequestErrorCode.OUTPUT_READ_NOT_REQUESTED);
            }
            long waitMs = optLong(args, "waitMs", 0L);
            if (waitMs < 0L || waitMs > OperationViewPresenter.MAX_WAIT_MS) {
                throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
            }

            OwnerId callerOwner = resolveCallerOwner();
            Operation targetOp;
            if (hasId) {
                targetOp = journal.find(parseOpId(requireString(args, "id", RequestErrorCode.OPERATION_LOOKUP_REQUIRED)))
                    .orElseThrow(() -> new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND));
            } else {
                targetOp = journal.findByRequestKey(parseKey(requireString(args, "operationKey", RequestErrorCode.OPERATION_LOOKUP_REQUIRED), OperationErrorCode.INVALID_OPERATION_REQUEST_KEY))
                    .orElseThrow(() -> new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND));
            }
            if (!targetOp.owner().equals(callerOwner)) {
                throw new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND);
            }

            Observation observation;
            try {
                observation = operations.observe(targetOp.id(), Duration.ofMillis(waitMs), new CancelSource(), callerOwner).toCompletableFuture().join();
            } catch (CompletionException ce) {
                if (ce.getCause() instanceof RuntimeException re) {
                    throw re;
                }
                throw ce;
            }
            OutputPage page = includeOutput ? presenter.readObserveOutputPage(observation.operation(), cursor, maxBytes) : null;
            return presenter.presentOperation(observation.operation(), observation.waitTimedOut(), page);
        });
    }

    private CallToolResult handleCancel(CallToolRequest request) {
        return formatter.executePublic(() -> {
            OwnerId callerOwner = resolveCallerOwner();
            Map<String, Object> args = safeArgs(request);
            OperationId id = parseOpId(requireString(args, "id", RequestErrorCode.OPERATION_LOOKUP_REQUIRED));
            Operation cancelled = operations.cancel(id, callerOwner);
            return presenter.presentOperation(cancelled, false, null);
        });
    }

    private CallToolResult handleFiles(CallToolRequest request) {
        return formatter.executePublic(() -> {
            OwnerId callerOwner = resolveCallerOwner();
            Map<String, Object> args = safeArgs(request);
            String action = requireString(args, "action", RequestErrorCode.FILE_ACTION_INPUT_REQUIRED);
            ArtifactUuid uuid = parseUuid(requireString(args, "uuid", RequestErrorCode.FILE_ACTION_INPUT_REQUIRED));
            String opKeyRaw = requireString(args, "operationKey", RequestErrorCode.FILE_ACTION_INPUT_REQUIRED);
            parseKey(opKeyRaw, ArtifactErrorCode.INVALID_OPERATION_KEY);

            if ("stat".equals(action) || "remove".equals(action)) {
                for (String key : args.keySet()) {
                    if (!FILES_STAT_REMOVE.contains(key)) {
                        throw new RequestRefusedException(RequestErrorCode.FILE_ACTION_INPUT_CONFLICT);
                    }
                }
                if ("stat".equals(action)) {
                    StagedFileView view = stagedFiles.stat(callerOwner, uuid, opKeyRaw);
                    return presenter.presentFilesData(FilesActionWire.STAT, uuid.text(), view, null);
                }
                stagedFiles.remove(callerOwner, uuid, opKeyRaw);
                StagedFileView after = stagedFiles.stat(callerOwner, uuid);
                return presenter.presentFilesData(FilesActionWire.REMOVE, uuid.text(), after, null);
            }
            if (!"copy".equals(action) && !"move".equals(action)) {
                throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
            }
            for (String key : args.keySet()) {
                if (!FILES_PLACE.contains(key)) {
                    throw new RequestRefusedException(RequestErrorCode.FILE_ACTION_INPUT_CONFLICT);
                }
            }
            if (!hasNonNull(args, "target") || !hasNonNull(args, "expectedTargetRevision") || !hasNonNull(args, "remotePath")) {
                throw new RequestRefusedException(RequestErrorCode.FILE_ACTION_INPUT_REQUIRED);
            }
            TargetId targetId = parseTargetId(requireString(args, "target", RequestErrorCode.FILE_ACTION_INPUT_REQUIRED));
            TargetRevision expectedRev = parseRevision(requireString(args, "expectedTargetRevision", RequestErrorCode.FILE_ACTION_INPUT_REQUIRED));
            ResolvedTarget resolved = currentTargets.requireAt(targetId, expectedRev);
            RemotePath remotePath = directTransfers.parseRemotePath(resolved, requireString(args, "remotePath", RequestErrorCode.FILE_ACTION_INPUT_REQUIRED));
            OverwriteMode overwrite = optBoolean(args, "overwrite", true) ? OverwriteMode.REPLACE : OverwriteMode.FAIL_IF_EXISTS;
            Elevation elevation = optBoolean(args, "elevate", false) ? Elevation.SUDO : Elevation.NONE;
            StagedActionKind kind = "move".equals(action) ? StagedActionKind.MOVE : StagedActionKind.COPY;
            FilesActionWire wireAction = "move".equals(action) ? FilesActionWire.MOVE : FilesActionWire.COPY;

            StagedPlacement placement = stagedFiles.place(new StagedPlacementRequest(
                callerOwner, uuid, kind, opKeyRaw, resolved, expectedRev, remotePath, overwrite, elevation));
            if (placement instanceof StagedPlacement.Refused refused) {
                throw new ArtifactRefusedException(refused.refusal());
            }
            StagedPlacement.Placed placed = (StagedPlacement.Placed) placement;
            StagedFileView view = stagedFiles.stat(callerOwner, uuid);
            Operation op = journal.find(placed.operation()).orElse(null);
            return presenter.presentFilesData(wireAction, uuid.text(), view, op);
        });
    }

    private CallToolResult handleArtifactBegin(CallToolRequest request) {
        return formatter.executePublic(() -> {
            OwnerId callerOwner = resolveCallerOwner();
            Map<String, Object> args = safeArgs(request);
            RequestKey opKey = parseKey(requireString(args, "operationKey", ArtifactErrorCode.INVALID_OPERATION_KEY), ArtifactErrorCode.INVALID_OPERATION_KEY);
            TargetId targetId = parseTargetId(requireString(args, "target", RequestErrorCode.INVALID_OPERATION_INPUT));
            TargetRevision expectedRev = parseRevision(requireString(args, "expectedTargetRevision", RequestErrorCode.INVALID_OPERATION_INPUT));
            FileName fileName = parseFileName(requireString(args, "fileName", ArtifactErrorCode.ARTIFACT_INVALID_FILENAME));
            long size = optLong(args, "size", -1L);
            if (size < 0) {
                throw new RequestRefusedException(ArtifactErrorCode.INVALID_FILE_SIZE);
            }
            Digest sha256 = parseDigest(requireString(args, "sha256", ArtifactErrorCode.ARTIFACT_INVALID_HASH), ArtifactErrorCode.ARTIFACT_INVALID_HASH);
            ResolvedTarget target = currentTargets.requireAt(targetId, expectedRev);
            RemotePath remotePath = directTransfers.parseRemotePath(target, requireString(args, "remotePath", ArtifactErrorCode.INVALID_REMOTE_PATH));
            OverwriteMode overwrite = optBoolean(args, "overwrite", false) ? OverwriteMode.REPLACE : OverwriteMode.FAIL_IF_EXISTS;
            Elevation elevation = optBoolean(args, "elevate", false) ? Elevation.SUDO : Elevation.NONE;

            DirectTransferService.DirectBegin begun = directTransfers.beginUpload(
                callerOwner, opKey, targetId, expectedRev, remotePath, fileName, size, sha256, overwrite, elevation, UploadProtocol.MCP_JSON_V1);
            if (begun instanceof DirectTransferService.DirectBegin.Refused refused) {
                throw new ArtifactRefusedException(refused.refusal());
            }
            ArtifactRecord created = ((DirectTransferService.DirectBegin.Begun) begun).artifact();
            return BeginData.of(presenter.presentTransferData(created));
        });
    }

    private CallToolResult handleArtifactChunk(CallToolRequest request) {
        return formatter.executePublic(() -> {
            OwnerId callerOwner = resolveCallerOwner();
            Map<String, Object> args = safeArgs(request);
            ArtifactId id = parseArtifactId(requireString(args, "id", ArtifactErrorCode.ARTIFACT_NOT_FOUND));
            int sequence = optIntInRange(args, "sequence", -1, 0, Integer.MAX_VALUE, ArtifactErrorCode.ARTIFACT_SEQUENCE_OR_SIZE);
            String data = requireString(args, "data", ArtifactErrorCode.ARTIFACT_INVALID_CHUNK);
            byte[] decoded = chunkCodec.decodeCanonicalChunk(data);
            ArtifactRecord updated = directTransfers.appendChunk(id, sequence, decoded, null, UploadProtocol.MCP_JSON_V1, callerOwner);
            return new ChunkData(sequence, updated.receivedBytes());
        });
    }

    private CallToolResult handleArtifactStatus(CallToolRequest request) {
        return formatter.executePublic(() -> {
            OwnerId callerOwner = resolveCallerOwner();
            Map<String, Object> args = safeArgs(request);
            ArtifactId id = parseArtifactId(requireString(args, "id", ArtifactErrorCode.ARTIFACT_NOT_FOUND));
            return presenter.presentTransferStatus(directTransfers.status(id, callerOwner));
        });
    }

    private CallToolResult handleArtifactFinish(CallToolRequest request) {
        return formatter.executePublic(() -> {
            OwnerId callerOwner = resolveCallerOwner();
            Map<String, Object> args = safeArgs(request);
            ArtifactId id = parseArtifactId(requireString(args, "id", ArtifactErrorCode.ARTIFACT_NOT_FOUND));
            Operation op = directTransfers.finishUpload(id, callerOwner, true);
            return presenter.presentOperation(op, false, null);
        });
    }

    private CallToolResult handleArtifactRead(CallToolRequest request) {
        return formatter.executePublic(() -> {
            OwnerId callerOwner = resolveCallerOwner();
            Map<String, Object> args = safeArgs(request);
            OperationId id = parseOpId(requireString(args, "id", RequestErrorCode.OPERATION_LOOKUP_REQUIRED));
            long offsetBytes = optLong(args, "offsetBytes", 0L);
            if (offsetBytes < 0L) {
                throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_INVALID_RANGE);
            }
            int maxBytes = optIntInRange(args, "maxBytes", 65536, 1, ChunkDigest.MAX_CHUNK_BYTES, ArtifactErrorCode.ARTIFACT_INVALID_RANGE);
            return directTransfers.readDownloadPage(id, offsetBytes, maxBytes, callerOwner);
        });
    }

    private CallToolResult handleDesktopOpen(CallToolRequest request) {
        return formatter.executePublic(() -> {
            OwnerId callerOwner = resolveCallerOwner();
            Map<String, Object> args = safeArgs(request);
            if (args.containsKey("requestKey")) {
                throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
            }
            TargetId targetId = parseTargetId(requireString(args, "target", RequestErrorCode.INVALID_OPERATION_INPUT));
            TargetRevision expectedRev = parseRevision(requireString(args, "expectedTargetRevision", RequestErrorCode.INVALID_OPERATION_INPUT));
            RequestKey opKey = parseKey(requireString(args, "operationKey", ArtifactErrorCode.INVALID_OPERATION_KEY), OperationErrorCode.INVALID_OPERATION_REQUEST_KEY);

            if (desktopMcpPort != null) {
                return desktopMcpPort.open(callerOwner, targetId, expectedRev, opKey);
            }
            ResolvedTarget resolved = currentTargets.requireAt(targetId, expectedRev);
            DesktopLeaseBackend backend = resolveDesktopBackend(resolved.target());
            DesktopLeaseRecord lease = desktopLeases.open(opKey, callerOwner, targetId, expectedRev, backend);
            return presenter.presentDesktopSession(lease);
        });
    }

    private CallToolResult handleDesktopStatus(CallToolRequest request) {
        return formatter.executePublic(() -> {
            OwnerId callerOwner = resolveCallerOwner();
            Map<String, Object> args = safeArgs(request);
            String sessionId = requireString(args, "sessionId", DesktopErrorCode.DESKTOP_NOT_FOUND);
            long epoch = optLong(args, "epoch", -1L);
            if (desktopMcpPort != null) {
                return desktopMcpPort.status(callerOwner, sessionId, epoch);
            }
            DesktopLeaseRecord lease = requireActiveFallbackLease(sessionId, epoch, callerOwner);
            return presenter.presentDesktopSession(lease);
        });
    }

    private CallToolResult handleDesktopObserve(CallToolRequest request) {
        try {
            OwnerId callerOwner = resolveCallerOwner();
            Map<String, Object> args = safeArgs(request);
            String sessionId = requireString(args, "sessionId", DesktopErrorCode.DESKTOP_NOT_FOUND);
            long epoch = optLong(args, "epoch", -1L);
            if (desktopMcpPort != null) {
                DesktopMcpPort.ObservedFrame observed = desktopMcpPort.observe(callerOwner, sessionId, epoch);
                return formatter.formatWithPngImage(Envelope.success(observed.frame()), observed.pngBytes());
            }
            requireActiveFallbackLease(sessionId, epoch, callerOwner);
            throw new RequestRefusedException(DesktopErrorCode.DESKTOP_CAPTURE_UNAVAILABLE);
        } catch (RuntimeException ex) {
            return formatter.formatFailure(ex);
        }
    }

    private CallToolResult handleDesktopInput(CallToolRequest request) {
        return formatter.executePublic(() -> {
            OwnerId callerOwner = resolveCallerOwner();
            Map<String, Object> args = safeArgs(request);
            String sessionId = requireString(args, "sessionId", DesktopErrorCode.DESKTOP_NOT_FOUND);
            long epoch = optLong(args, "epoch", -1L);
            String requestKey = requireString(args, "requestKey", RequestErrorCode.INVALID_OPERATION_INPUT);
            if (desktopMcpPort != null) {
                String frameId = requireString(args, "frameId", DesktopErrorCode.DESKTOP_INVALID_INPUT);
                long geometryRevision = requirePositiveLong(args, "geometryRevision", DesktopErrorCode.DESKTOP_INVALID_INPUT);
                long sequence = requirePositiveLong(args, "sequence", DesktopErrorCode.DESKTOP_INVALID_INPUT);
                DesktopActions actions = parseDesktopActions(args.get("actions"));
                return desktopMcpPort.input(callerOwner, sessionId, epoch, frameId, geometryRevision, sequence, requestKey, actions);
            }
            requireActiveFallbackLease(sessionId, epoch, callerOwner);
            throw new RequestRefusedException(DesktopErrorCode.DESKTOP_INPUT_UNSUPPORTED);
        });
    }

    private CallToolResult handleDesktopClose(CallToolRequest request) {
        return formatter.executePublic(() -> {
            OwnerId callerOwner = resolveCallerOwner();
            Map<String, Object> args = safeArgs(request);
            String sessionId = requireString(args, "sessionId", DesktopErrorCode.DESKTOP_NOT_FOUND);
            long epoch = optLong(args, "epoch", -1L);
            if (desktopMcpPort != null) {
                return desktopMcpPort.close(callerOwner, sessionId, epoch);
            }
            DesktopLeaseRecord closed = desktopLeases.close(sessionId, epoch, callerOwner);
            return presenter.presentDesktopClose(closed);
        });
    }

    private static OwnerId resolveCallerOwner() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated()) {
            Object principal = auth.getPrincipal();
            if (principal instanceof OwnerId ownerId) {
                return ownerId;
            }
            if (principal instanceof AdminPrincipal adminPrincipal) {
                return new OwnerId(adminPrincipal.ownerIdentity());
            }
        }
        return MCP_OWNER;
    }

    private DesktopLeaseRecord requireActiveFallbackLease(String sessionId, long epoch, OwnerId callerOwner) {
        DesktopLeaseRecord lease = desktopLeases.findOwned(sessionId, callerOwner)
            .orElseThrow(() -> new RequestRefusedException(DesktopErrorCode.DESKTOP_NOT_FOUND));
        if (epoch != lease.epoch() || lease.state() == DesktopLeaseState.CLOSED) {
            throw new RequestRefusedException(DesktopErrorCode.DESKTOP_STALE_LEASE);
        }
        if (lease.state() == DesktopLeaseState.EXPIRED) {
            throw new RequestRefusedException(DesktopErrorCode.DESKTOP_EXPIRED);
        }
        return lease;
    }

    private static DesktopActions parseDesktopActions(Object rawActions) {
        if (!(rawActions instanceof List<?> items) || items.isEmpty()) {
            throw new RequestRefusedException(DesktopErrorCode.DESKTOP_INVALID_INPUT);
        }
        List<DesktopAction> parsed = new ArrayList<>(items.size());
        for (Object item : items) {
            if (!(item instanceof Map<?, ?> actionMap)) {
                throw new RequestRefusedException(DesktopErrorCode.DESKTOP_INVALID_INPUT);
            }
            parsed.add(parseDesktopAction(actionMap));
        }
        try {
            return new DesktopActions(parsed);
        } catch (IllegalArgumentException ex) {
            throw new RequestRefusedException(DesktopErrorCode.DESKTOP_INVALID_INPUT, ex);
        }
    }

    private static DesktopAction parseDesktopAction(Map<?, ?> actionMap) {
        Object rawType = actionMap.get("type");
        if (!(rawType instanceof String type)) {
            throw new RequestRefusedException(DesktopErrorCode.DESKTOP_INVALID_INPUT);
        }
        try {
            return switch (type) {
                case "key" -> {
                    if (actionMap.size() != 3) {
                        throw new RequestRefusedException(DesktopErrorCode.DESKTOP_INVALID_INPUT);
                    }
                    int keysym = requireIntField(actionMap, "keysym", DesktopErrorCode.DESKTOP_INVALID_INPUT);
                    boolean down = requireBooleanField(actionMap, "down", DesktopErrorCode.DESKTOP_INVALID_INPUT);
                    yield new DesktopAction.KeyAction(keysym, down);
                }
                case "pointer" -> {
                    if (actionMap.size() != 4) {
                        throw new RequestRefusedException(DesktopErrorCode.DESKTOP_INVALID_INPUT);
                    }
                    int x = requireIntField(actionMap, "x", DesktopErrorCode.DESKTOP_INVALID_INPUT);
                    int y = requireIntField(actionMap, "y", DesktopErrorCode.DESKTOP_INVALID_INPUT);
                    int buttons = requireIntField(actionMap, "buttons", DesktopErrorCode.DESKTOP_INVALID_INPUT);
                    yield new DesktopAction.PointerAction(x, y, buttons);
                }
                case "text" -> {
                    if (actionMap.size() != 2) {
                        throw new RequestRefusedException(DesktopErrorCode.DESKTOP_INVALID_INPUT);
                    }
                    Object rawText = actionMap.get("text");
                    if (!(rawText instanceof String text) || text.isEmpty()) {
                        throw new RequestRefusedException(DesktopErrorCode.DESKTOP_INVALID_INPUT);
                    }
                    yield new DesktopAction.TextAction(text);
                }
                default -> throw new RequestRefusedException(DesktopErrorCode.DESKTOP_INVALID_INPUT);
            };
        } catch (IllegalArgumentException ex) {
            throw new RequestRefusedException(DesktopErrorCode.DESKTOP_INVALID_INPUT, ex);
        }
    }

    private static long requirePositiveLong(Map<String, Object> args, String key, io.github.jaeseongs95.opermand.domain.error.ErrorCode onError) {
        if (args.get(key) == null) {
            throw new RequestRefusedException(onError);
        }
        long val = optLong(args, key, -1L, onError);
        if (val < 1L) {
            throw new RequestRefusedException(onError);
        }
        return val;
    }

    private static int requireIntField(Map<?, ?> map, String key, io.github.jaeseongs95.opermand.domain.error.ErrorCode onError) {
        Object val = map.get(key);
        if (val == null) {
            throw new RequestRefusedException(onError);
        }
        long number = parseExactLong(val, onError);
        if (number < Integer.MIN_VALUE || number > Integer.MAX_VALUE) {
            throw new RequestRefusedException(onError);
        }
        return (int) number;
    }

    private static boolean requireBooleanField(Map<?, ?> map, String key, io.github.jaeseongs95.opermand.domain.error.ErrorCode onError) {
        Object val = map.get(key);
        if (!(val instanceof Boolean b)) {
            throw new RequestRefusedException(onError);
        }
        return b;
    }

    private DesktopLeaseBackend resolveDesktopBackend(Target target) {
        return switch (target.desktop()) {
            case DesktopSettings.NoDesktop ignored -> {
                if (configuredDesktopBackend != null) {
                    yield configuredDesktopBackend;
                }
                throw new RequestRefusedException(DesktopErrorCode.DESKTOP_NOT_CONFIGURED);
            }
            case DesktopSettings.AttachedRfb ignored -> DesktopLeaseBackend.RFB;
            case DesktopSettings.ManagedXvnc ignored -> DesktopLeaseBackend.XVNC;
            case DesktopSettings.Rdp ignored -> DesktopLeaseBackend.RDP;
        };
    }

    private static Map<String, Object> safeArgs(CallToolRequest request) {
        return request != null && request.arguments() != null ? request.arguments() : Map.of();
    }

    private static boolean hasNonNull(Map<String, Object> args, String key) {
        return args.get(key) != null;
    }

    private static String requireString(Map<String, Object> args, String key, io.github.jaeseongs95.opermand.domain.error.ErrorCode code) {
        Object val = args.get(key);
        if (!(val instanceof String s) || s.isEmpty()) {
            throw new RequestRefusedException(code);
        }
        return s;
    }

    private static String optString(Map<String, Object> args, String key, String fallback) {
        Object val = args.get(key);
        if (val == null) {
            return fallback;
        }
        if (!(val instanceof String s)) {
            throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
        }
        return s;
    }

    private static boolean optBoolean(Map<String, Object> args, String key, boolean fallback) {
        Object val = args.get(key);
        if (val == null) {
            return fallback;
        }
        if (!(val instanceof Boolean b)) {
            throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
        }
        return b;
    }

    private static long optLong(Map<String, Object> args, String key, long fallback) {
        return optLong(args, key, fallback, RequestErrorCode.INVALID_OPERATION_INPUT);
    }

    private static long optLong(Map<String, Object> args, String key, long fallback, io.github.jaeseongs95.opermand.domain.error.ErrorCode onError) {
        Object val = args.get(key);
        if (val == null) {
            return fallback;
        }
        return parseExactLong(val, onError);
    }

    private static long parseExactLong(Object val, io.github.jaeseongs95.opermand.domain.error.ErrorCode onError) {
        return switch (val) {
            case Byte b -> b.longValue();
            case Short s -> s.longValue();
            case Integer i -> i.longValue();
            case Long l -> l;
            case java.math.BigInteger bi -> exactBigIntLong(bi, onError);
            case java.math.BigDecimal bd -> exactBigDecimalLong(bd, onError);
            case Double d -> exactDoubleLong(d, onError);
            case Float f -> exactDoubleLong(f.doubleValue(), onError);
            default -> throw new RequestRefusedException(onError);
        };
    }

    private static int optIntInRange(
        Map<String, Object> args,
        String key,
        int fallback,
        int min,
        int max,
        io.github.jaeseongs95.opermand.domain.error.ErrorCode onError
    ) {
        if (args.get(key) == null) {
            return fallback;
        }
        long val = optLong(args, key, fallback, onError);
        if (val < min || val > max) {
            throw new RequestRefusedException(onError);
        }
        return (int) val;
    }

    private static long exactBigIntLong(java.math.BigInteger bi, io.github.jaeseongs95.opermand.domain.error.ErrorCode onError) {
        try {
            return bi.longValueExact();
        } catch (ArithmeticException ex) {
            throw new RequestRefusedException(onError, ex);
        }
    }

    private static long exactBigDecimalLong(java.math.BigDecimal bd, io.github.jaeseongs95.opermand.domain.error.ErrorCode onError) {
        try {
            return bd.longValueExact();
        } catch (ArithmeticException ex) {
            throw new RequestRefusedException(onError, ex);
        }
    }

    private static long exactDoubleLong(double d, io.github.jaeseongs95.opermand.domain.error.ErrorCode onError) {
        if (!Double.isFinite(d) || Math.rint(d) != d || d < Long.MIN_VALUE || d >= 0x1p63) {
            throw new RequestRefusedException(onError);
        }
        return (long) d;
    }

    private static List<String> parseStringList(Object val) {
        if (val == null) {
            return List.of();
        }
        if (!(val instanceof List<?> raw)) {
            throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
        }
        List<String> list = new ArrayList<>(raw.size());
        for (Object item : raw) {
            if (!(item instanceof String s)) {
                throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
            }
            list.add(s);
        }
        return list;
    }

    private static RequestKey parseKey(String raw, io.github.jaeseongs95.opermand.domain.error.ErrorCode onError) {
        if (!OPERATION_KEY_PATTERN.matcher(raw).matches()) {
            throw new RequestRefusedException(onError);
        }
        try {
            return new RequestKey(raw);
        } catch (IllegalArgumentException ex) {
            throw new RequestRefusedException(onError, ex);
        }
    }

    private static TargetId parseTargetId(String raw) {
        try {
            return new TargetId(raw);
        } catch (IllegalArgumentException ex) {
            throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT, ex);
        }
    }

    private static TargetRevision parseRevision(String raw) {
        try {
            return TargetRevision.of(raw);
        } catch (IllegalArgumentException ex) {
            throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT, ex);
        }
    }

    private static OperationId parseOpId(String raw) {
        try {
            return new OperationId(raw);
        } catch (IllegalArgumentException ex) {
            throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT, ex);
        }
    }

    private static ArtifactId parseArtifactId(String raw) {
        try {
            return new ArtifactId(raw);
        } catch (IllegalArgumentException ex) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_NOT_FOUND, ex);
        }
    }

    private static ArtifactUuid parseUuid(String raw) {
        try {
            return ArtifactUuid.parse(raw);
        } catch (IllegalArgumentException ex) {
            throw new RequestRefusedException(ArtifactErrorCode.INVALID_OPERATION_KEY, ex);
        }
    }

    private static FileName parseFileName(String raw) {
        try {
            return new FileName(raw);
        } catch (IllegalArgumentException ex) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_INVALID_FILENAME, ex);
        }
    }

    private static Digest parseDigest(String raw, io.github.jaeseongs95.opermand.domain.error.ErrorCode code) {
        try {
            return new Digest(raw);
        } catch (IllegalArgumentException ex) {
            throw new RequestRefusedException(code, ex);
        }
    }

    private static CommandText parseCommandText(String raw) {
        try {
            return new CommandText(raw);
        } catch (IllegalArgumentException ex) {
            throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT, ex);
        }
    }

    private static SourceText parseSourceText(String raw) {
        try {
            return new SourceText(raw);
        } catch (IllegalArgumentException ex) {
            throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT, ex);
        }
    }

    private static Utf8Text parseUtf8Text(String raw) {
        try {
            return new Utf8Text(raw);
        } catch (IllegalArgumentException ex) {
            throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT, ex);
        }
    }

    private static RemotePath parseRemotePath(TargetPlatform platform, String raw) {
        try {
            return platform.pathSyntax().path(raw);
        } catch (IllegalArgumentException ex) {
            throw new RequestRefusedException(ArtifactErrorCode.INVALID_REMOTE_PATH, ex);
        }
    }

    private static WorkingDirectory parseWorkingDirectory(TargetPlatform platform, TargetOs os, String cwdStr) {
        try {
            if (os == TargetOs.WINDOWS && cwdStr.length() == 3 && Character.isLetter(cwdStr.charAt(0)) && cwdStr.charAt(1) == ':'
                && (cwdStr.charAt(2) == '\\' || cwdStr.charAt(2) == '/')) {
                return new WorkingDirectory.DriveRoot(new WindowsDirectory(cwdStr));
            }
            return new WorkingDirectory.At(platform.pathSyntax().path(cwdStr));
        } catch (IllegalArgumentException ex) {
            throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT, ex);
        }
    }

    @FunctionalInterface
    private interface ToolCall {
        CallToolResult handle(CallToolRequest request);
    }
}
