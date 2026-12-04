package io.github.jaeseongs95.opermand.web.mcp.tool;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

import io.github.jaeseongs95.opermand.app.file.DirectTransferService;
import io.github.jaeseongs95.opermand.domain.contract.Envelope;
import io.github.jaeseongs95.opermand.domain.contract.OperationData;
import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.web.mcp.McpEnvelopeFormatter;
import io.github.jaeseongs95.opermand.web.mcp.McpTool;
import io.github.jaeseongs95.opermand.web.presentation.OperationViewPresenter;

/** MCP tool implementation for {@code artifact-finish}. */
public final class ArtifactFinishMcpTool implements McpTool {

    private final McpEnvelopeFormatter formatter;
    private final OperationViewPresenter presenter;
    private final McpToolSupport support;
    private final DirectTransferService directTransfers;

    public ArtifactFinishMcpTool(
        McpEnvelopeFormatter formatter,
        OperationViewPresenter presenter,
        McpToolSupport support,
        DirectTransferService directTransfers
    ) {
        this.formatter = Objects.requireNonNull(formatter, "formatter");
        this.presenter = Objects.requireNonNull(presenter, "presenter");
        this.support = Objects.requireNonNull(support, "support");
        this.directTransfers = Objects.requireNonNull(directTransfers, "directTransfers");
    }

    @Override
    public String toolName() {
        return "artifact-finish";
    }

    @Override
    public List<Class<?>> responseContractTypes() {
        return List.of(Envelope.class, OperationData.class);
    }

    @Override
    public CallToolResult execute(CallToolRequest request) {
        return formatter.executePublic(() -> {
            OwnerId callerOwner = support.resolveCallerOwner();
            Map<String, Object> args = support.safeArgs(request);
            ArtifactId id = support.parseArtifactId(support.requireString(args, "id", ArtifactErrorCode.ARTIFACT_NOT_FOUND));
            Operation op = directTransfers.finishUpload(id, callerOwner, true);
            return presenter.presentOperation(op, false, null);
        });
    }
}
