package io.github.jaeseongs95.opermand.web.mcp.tool;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactRefusal;
import io.github.jaeseongs95.opermand.app.artifact.StagedActionKind;
import io.github.jaeseongs95.opermand.app.file.DirectTransferService;
import io.github.jaeseongs95.opermand.app.file.StagedFileService;
import io.github.jaeseongs95.opermand.app.file.StagedFileView;
import io.github.jaeseongs95.opermand.app.file.StagedPlacement;
import io.github.jaeseongs95.opermand.app.file.StagedPlacementRequest;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.app.operation.CurrentTargets;
import io.github.jaeseongs95.opermand.domain.contract.Envelope;
import io.github.jaeseongs95.opermand.domain.contract.FilesActionWire;
import io.github.jaeseongs95.opermand.domain.contract.FilesData;
import io.github.jaeseongs95.opermand.domain.contract.OperationData;
import io.github.jaeseongs95.opermand.domain.contract.StagedFile;
import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.ArtifactUuid;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.Elevation;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OverwriteMode;
import io.github.jaeseongs95.opermand.domain.path.RemotePath;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.web.mcp.McpEnvelopeFormatter;
import io.github.jaeseongs95.opermand.web.mcp.McpTool;
import io.github.jaeseongs95.opermand.web.presentation.ArtifactRefusedException;
import io.github.jaeseongs95.opermand.web.presentation.OperationViewPresenter;

/** MCP tool implementation for {@code files}. */
public final class FilesMcpTool implements McpTool {

    private static final Set<String> FILES_STAT_REMOVE = Set.of("action", "uuid", "operationKey");
    private static final Set<String> FILES_PLACE = Set.of(
        "action", "uuid", "operationKey", "target", "expectedTargetRevision", "remotePath", "overwrite", "elevate"
    );

    private final McpEnvelopeFormatter formatter;
    private final OperationViewPresenter presenter;
    private final McpToolSupport support;
    private final CurrentTargets currentTargets;
    private final OperationJournal journal;
    private final StagedFileService stagedFiles;
    private final DirectTransferService directTransfers;

    public FilesMcpTool(
        McpEnvelopeFormatter formatter,
        OperationViewPresenter presenter,
        McpToolSupport support,
        CurrentTargets currentTargets,
        OperationJournal journal,
        StagedFileService stagedFiles,
        DirectTransferService directTransfers
    ) {
        this.formatter = Objects.requireNonNull(formatter, "formatter");
        this.presenter = Objects.requireNonNull(presenter, "presenter");
        this.support = Objects.requireNonNull(support, "support");
        this.currentTargets = Objects.requireNonNull(currentTargets, "currentTargets");
        this.journal = Objects.requireNonNull(journal, "journal");
        this.stagedFiles = Objects.requireNonNull(stagedFiles, "stagedFiles");
        this.directTransfers = Objects.requireNonNull(directTransfers, "directTransfers");
    }

    @Override
    public String toolName() {
        return "files";
    }

    @Override
    public List<Class<?>> responseContractTypes() {
        return List.of(Envelope.class, FilesData.class, StagedFile.class, OperationData.class);
    }

    @Override
    public CallToolResult execute(CallToolRequest request) {
        return formatter.executePublic(() -> {
            OwnerId callerOwner = support.resolveCallerOwner();
            Map<String, Object> args = support.safeArgs(request);
            String actionRaw = support.requireString(args, "action", RequestErrorCode.FILE_ACTION_INPUT_REQUIRED);
            ArtifactUuid uuid = support.parseUuid(support.requireString(args, "uuid", RequestErrorCode.FILE_ACTION_INPUT_REQUIRED));
            String opKeyRaw = support.requireString(args, "operationKey", RequestErrorCode.FILE_ACTION_INPUT_REQUIRED);
            support.parseKey(opKeyRaw, ArtifactErrorCode.INVALID_OPERATION_KEY);
            FilesActionWire action = parseAction(actionRaw);

            return switch (action) {
                case STAT -> {
                    requireAllowedKeys(args, FILES_STAT_REMOVE);
                    StagedFileView view = stagedFiles.stat(callerOwner, uuid, opKeyRaw);
                    yield presenter.presentFilesData(FilesActionWire.STAT, uuid.text(), view, null);
                }
                case REMOVE -> {
                    requireAllowedKeys(args, FILES_STAT_REMOVE);
                    stagedFiles.remove(callerOwner, uuid, opKeyRaw);
                    StagedFileView after = stagedFiles.stat(callerOwner, uuid);
                    yield presenter.presentFilesData(FilesActionWire.REMOVE, uuid.text(), after, null);
                }
                case COPY -> placeStagedFile(callerOwner, uuid, opKeyRaw, args, StagedActionKind.COPY, FilesActionWire.COPY);
                case MOVE -> placeStagedFile(callerOwner, uuid, opKeyRaw, args, StagedActionKind.MOVE, FilesActionWire.MOVE);
            };
        });
    }

    private FilesData placeStagedFile(
        OwnerId callerOwner,
        ArtifactUuid uuid,
        String opKeyRaw,
        Map<String, Object> args,
        StagedActionKind kind,
        FilesActionWire wireAction
    ) {
        requireAllowedKeys(args, FILES_PLACE);
        if (!support.hasNonNull(args, "target") || !support.hasNonNull(args, "expectedTargetRevision") || !support.hasNonNull(args, "remotePath")) {
            throw new RequestRefusedException(RequestErrorCode.FILE_ACTION_INPUT_REQUIRED);
        }
        TargetId targetId = support.parseTargetId(support.requireString(args, "target", RequestErrorCode.FILE_ACTION_INPUT_REQUIRED));
        TargetRevision expectedRev = support.parseRevision(support.requireString(args, "expectedTargetRevision", RequestErrorCode.FILE_ACTION_INPUT_REQUIRED));
        ResolvedTarget resolved = currentTargets.requireAt(targetId, expectedRev);
        RemotePath remotePath = directTransfers.parseRemotePath(resolved, support.requireString(args, "remotePath", RequestErrorCode.FILE_ACTION_INPUT_REQUIRED));
        OverwriteMode overwrite = support.optBoolean(args, "overwrite", true) ? OverwriteMode.REPLACE : OverwriteMode.FAIL_IF_EXISTS;
        Elevation elevation = support.optBoolean(args, "elevate", false) ? Elevation.SUDO : Elevation.NONE;

        StagedPlacement placement = stagedFiles.place(new StagedPlacementRequest(
            callerOwner, uuid, kind, opKeyRaw, resolved, expectedRev, remotePath, overwrite, elevation));
        OperationId operationId = switch (placement) {
            case StagedPlacement.Refused(ArtifactRefusal refusal) -> throw new ArtifactRefusedException(refusal);
            case StagedPlacement.Placed placed -> placed.operation();
        };
        StagedFileView view = stagedFiles.stat(callerOwner, uuid);
        Operation op = journal.find(operationId).orElse(null);
        return presenter.presentFilesData(wireAction, uuid.text(), view, op);
    }

    private static FilesActionWire parseAction(String raw) {
        for (FilesActionWire candidate : FilesActionWire.values()) {
            if (candidate.wire().equals(raw)) {
                return candidate;
            }
        }
        throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
    }

    private static void requireAllowedKeys(Map<String, Object> args, Set<String> allowed) {
        for (String key : args.keySet()) {
            if (!allowed.contains(key)) {
                throw new RequestRefusedException(RequestErrorCode.FILE_ACTION_INPUT_CONFLICT);
            }
        }
    }
}
