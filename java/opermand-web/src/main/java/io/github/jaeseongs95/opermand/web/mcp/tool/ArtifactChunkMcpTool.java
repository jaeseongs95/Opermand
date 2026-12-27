package io.github.jaeseongs95.opermand.web.mcp.tool;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactRecord;
import io.github.jaeseongs95.opermand.app.file.DirectTransferService;
import io.github.jaeseongs95.opermand.domain.contract.ChunkData;
import io.github.jaeseongs95.opermand.domain.contract.Envelope;
import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.operation.UploadProtocol;
import io.github.jaeseongs95.opermand.web.codec.ArtifactChunkCodec;
import io.github.jaeseongs95.opermand.web.mcp.McpEnvelopeFormatter;
import io.github.jaeseongs95.opermand.web.mcp.McpTool;

/** MCP tool implementation for {@code artifact-chunk}. */
public final class ArtifactChunkMcpTool implements McpTool {

    private final McpEnvelopeFormatter formatter;
    private final ArtifactChunkCodec chunkCodec;
    private final McpToolSupport support;
    private final DirectTransferService directTransfers;

    public ArtifactChunkMcpTool(
        McpEnvelopeFormatter formatter,
        ArtifactChunkCodec chunkCodec,
        McpToolSupport support,
        DirectTransferService directTransfers
    ) {
        this.formatter = Objects.requireNonNull(formatter, "formatter");
        this.chunkCodec = Objects.requireNonNull(chunkCodec, "chunkCodec");
        this.support = Objects.requireNonNull(support, "support");
        this.directTransfers = Objects.requireNonNull(directTransfers, "directTransfers");
    }

    @Override
    public String toolName() {
        return "artifact-chunk";
    }

    @Override
    public List<Class<?>> responseContractTypes() {
        return List.of(Envelope.class, ChunkData.class);
    }

    @Override
    public List<Class<?>> additionalContractSources() {
        return List.of(ArtifactChunkCodec.class);
    }

    @Override
    public CallToolResult execute(CallToolRequest request) {
        return formatter.executePublic(() -> {
            OwnerId callerOwner = support.resolveCallerOwner();
            Map<String, Object> args = support.safeArgs(request);
            ArtifactId id = support.parseArtifactId(support.requireString(args, "id", ArtifactErrorCode.ARTIFACT_NOT_FOUND));
            if (!support.hasNonNull(args, "sequence")) {
                throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_SEQUENCE_OR_SIZE);
            }
            int sequence = support.optIntInRange(args, "sequence", -1, 0, Integer.MAX_VALUE, ArtifactErrorCode.ARTIFACT_SEQUENCE_OR_SIZE);
            String data = support.requireString(args, "data", ArtifactErrorCode.ARTIFACT_INVALID_CHUNK);
            byte[] decoded = chunkCodec.decodeCanonicalChunk(data);
            ArtifactRecord updated = directTransfers.appendChunk(id, sequence, decoded, null, UploadProtocol.MCP_JSON_V1, callerOwner);
            return new ChunkData(sequence, updated.receivedBytes());
        });
    }
}
