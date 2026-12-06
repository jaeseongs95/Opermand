package io.github.jaeseongs95.opermand.web.mcp.tool;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

import io.github.jaeseongs95.opermand.app.artifact.ChunkDigest;
import io.github.jaeseongs95.opermand.app.file.DirectTransferService;
import io.github.jaeseongs95.opermand.domain.contract.ArtifactPage;
import io.github.jaeseongs95.opermand.domain.contract.Envelope;
import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.web.mcp.McpEnvelopeFormatter;
import io.github.jaeseongs95.opermand.web.mcp.McpTool;

/** MCP tool implementation for {@code artifact-read}. */
public final class ArtifactReadMcpTool implements McpTool {

    private final McpEnvelopeFormatter formatter;
    private final McpToolSupport support;
    private final DirectTransferService directTransfers;

    public ArtifactReadMcpTool(
        McpEnvelopeFormatter formatter,
        McpToolSupport support,
        DirectTransferService directTransfers
    ) {
        this.formatter = Objects.requireNonNull(formatter, "formatter");
        this.support = Objects.requireNonNull(support, "support");
        this.directTransfers = Objects.requireNonNull(directTransfers, "directTransfers");
    }

    @Override
    public String toolName() {
        return "artifact-read";
    }

    @Override
    public List<Class<?>> responseContractTypes() {
        return List.of(Envelope.class, ArtifactPage.class);
    }

    @Override
    public CallToolResult execute(CallToolRequest request) {
        return formatter.executePublic(() -> {
            OwnerId callerOwner = support.resolveCallerOwner();
            Map<String, Object> args = support.safeArgs(request);
            OperationId id = support.parseOpId(support.requireString(args, "id", RequestErrorCode.OPERATION_LOOKUP_REQUIRED));
            long offsetBytes = support.optLong(args, "offsetBytes", 0L);
            if (offsetBytes < 0L) {
                throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_INVALID_RANGE);
            }
            int maxBytes = support.optIntInRange(args, "maxBytes", 65536, 1, ChunkDigest.MAX_CHUNK_BYTES, ArtifactErrorCode.ARTIFACT_INVALID_RANGE);
            return directTransfers.readDownloadPage(id, offsetBytes, maxBytes, callerOwner);
        });
    }
}
