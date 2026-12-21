package io.github.jaeseongs95.opermand.web.mcp.tool;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactRecord;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRefusal;
import io.github.jaeseongs95.opermand.app.file.DirectTransferService;
import io.github.jaeseongs95.opermand.app.operation.CurrentTargets;
import io.github.jaeseongs95.opermand.domain.contract.BeginData;
import io.github.jaeseongs95.opermand.domain.contract.Envelope;
import io.github.jaeseongs95.opermand.domain.contract.TransferData;
import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.file.FileName;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.Elevation;
import io.github.jaeseongs95.opermand.domain.operation.OverwriteMode;
import io.github.jaeseongs95.opermand.domain.operation.UploadProtocol;
import io.github.jaeseongs95.opermand.domain.path.RemotePath;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.web.mcp.McpEnvelopeFormatter;
import io.github.jaeseongs95.opermand.web.mcp.McpTool;
import io.github.jaeseongs95.opermand.web.presentation.ArtifactRefusedException;
import io.github.jaeseongs95.opermand.web.presentation.OperationViewPresenter;

/** MCP tool implementation for {@code artifact-begin}. */
public final class ArtifactBeginMcpTool implements McpTool {

    private final McpEnvelopeFormatter formatter;
    private final OperationViewPresenter presenter;
    private final McpToolSupport support;
    private final CurrentTargets currentTargets;
    private final DirectTransferService directTransfers;

    public ArtifactBeginMcpTool(
        McpEnvelopeFormatter formatter,
        OperationViewPresenter presenter,
        McpToolSupport support,
        CurrentTargets currentTargets,
        DirectTransferService directTransfers
    ) {
        this.formatter = Objects.requireNonNull(formatter, "formatter");
        this.presenter = Objects.requireNonNull(presenter, "presenter");
        this.support = Objects.requireNonNull(support, "support");
        this.currentTargets = Objects.requireNonNull(currentTargets, "currentTargets");
        this.directTransfers = Objects.requireNonNull(directTransfers, "directTransfers");
    }

    @Override
    public String toolName() {
        return "artifact-begin";
    }

    @Override
    public List<Class<?>> responseContractTypes() {
        return List.of(Envelope.class, BeginData.class, TransferData.class);
    }

    @Override
    public CallToolResult execute(CallToolRequest request) {
        return formatter.executePublic(() -> {
            OwnerId callerOwner = support.resolveCallerOwner();
            Map<String, Object> args = support.safeArgs(request);
            RequestKey opKey = support.parseKey(
                support.requireString(args, "operationKey", ArtifactErrorCode.INVALID_OPERATION_KEY),
                ArtifactErrorCode.INVALID_OPERATION_KEY
            );
            TargetId targetId = support.parseTargetId(support.requireString(args, "target", RequestErrorCode.INVALID_OPERATION_INPUT));
            TargetRevision expectedRev = support.parseRevision(support.requireString(args, "expectedTargetRevision", RequestErrorCode.INVALID_OPERATION_INPUT));
            FileName fileName = support.parseFileName(support.requireString(args, "fileName", ArtifactErrorCode.ARTIFACT_INVALID_FILENAME));
            long size = support.optLong(args, "size", -1L);
            if (size < 0) {
                throw new RequestRefusedException(ArtifactErrorCode.INVALID_FILE_SIZE);
            }
            Digest sha256 = support.parseDigest(
                support.requireString(args, "sha256", ArtifactErrorCode.ARTIFACT_INVALID_HASH),
                ArtifactErrorCode.ARTIFACT_INVALID_HASH
            );
            ResolvedTarget target = currentTargets.requireAt(targetId, expectedRev);
            RemotePath remotePath = directTransfers.parseRemotePath(target, support.requireString(args, "remotePath", ArtifactErrorCode.INVALID_REMOTE_PATH));
            OverwriteMode overwrite = support.optBoolean(args, "overwrite", false) ? OverwriteMode.REPLACE : OverwriteMode.FAIL_IF_EXISTS;
            Elevation elevation = support.optBoolean(args, "elevate", false) ? Elevation.SUDO : Elevation.NONE;

            DirectTransferService.DirectBegin begun = directTransfers.beginUpload(
                callerOwner, opKey, targetId, expectedRev, remotePath, fileName, size, sha256, overwrite, elevation, UploadProtocol.MCP_JSON_V1);
            ArtifactRecord created = switch (begun) {
                case DirectTransferService.DirectBegin.Refused(ArtifactRefusal refusal) -> throw new ArtifactRefusedException(refusal);
                case DirectTransferService.DirectBegin.Begun(ArtifactRecord artifact) -> artifact;
            };
            return BeginData.of(presenter.presentTransferData(created));
        });
    }
}
