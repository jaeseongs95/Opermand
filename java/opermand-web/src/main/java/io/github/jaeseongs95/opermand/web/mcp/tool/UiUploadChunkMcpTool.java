package io.github.jaeseongs95.opermand.web.mcp.tool;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactRecord;
import io.github.jaeseongs95.opermand.app.file.DirectTransferService;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.operation.UploadProtocol;
import io.github.jaeseongs95.opermand.web.codec.ArtifactChunkCodec;
import io.github.jaeseongs95.opermand.web.mcp.McpEnvelopeFormatter;
import io.github.jaeseongs95.opermand.web.mcp.McpEnvelopeFormatter.UiResult;
import io.github.jaeseongs95.opermand.web.mcp.McpTool;
import io.github.jaeseongs95.opermand.web.security.CardTicketScope;
import io.github.jaeseongs95.opermand.web.security.UiTicketSigner;

/** MCP tool implementation for {@code ui-upload-chunk}. */
public final class UiUploadChunkMcpTool implements McpTool {

    private final McpEnvelopeFormatter formatter;
    private final ArtifactChunkCodec chunkCodec;
    private final McpToolSupport support;
    private final UiApprovalJobPresenter jobPresenter;
    private final DirectTransferService directTransfers;
    private final UiTicketSigner ticketSigner;

    public UiUploadChunkMcpTool(
        McpEnvelopeFormatter formatter,
        ArtifactChunkCodec chunkCodec,
        McpToolSupport support,
        UiApprovalJobPresenter jobPresenter,
        DirectTransferService directTransfers,
        UiTicketSigner ticketSigner
    ) {
        this.formatter = Objects.requireNonNull(formatter, "formatter");
        this.chunkCodec = Objects.requireNonNull(chunkCodec, "chunkCodec");
        this.support = Objects.requireNonNull(support, "support");
        this.jobPresenter = Objects.requireNonNull(jobPresenter, "jobPresenter");
        this.directTransfers = Objects.requireNonNull(directTransfers, "directTransfers");
        this.ticketSigner = Objects.requireNonNull(ticketSigner, "ticketSigner");
    }

    @Override
    public String toolName() {
        return "ui-upload-chunk";
    }

    @Override
    public List<Class<?>> responseContractTypes() {
        return List.of();
    }

    @Override
    public List<Class<?>> additionalContractSources() {
        return List.of(UiApprovalJobPresenter.class, ArtifactChunkCodec.class);
    }

    @Override
    public CallToolResult execute(CallToolRequest request) {
        return formatter.executeUi(() -> {
            jobPresenter.requireUiInteractiveEnabled();
            OwnerId callerOwner = support.resolveCallerOwner();
            Map<String, Object> args = support.safeArgs(request);
            ArtifactId id = new ArtifactId(support.requireString(args, "id", RequestErrorCode.INVALID_OPERATION_INPUT));
            String ticket = support.requireString(args, "ticket", RequestErrorCode.INVALID_OPERATION_INPUT);
            if (!ticketSigner.verifyCardTicket(ticket, CardTicketScope.UPLOAD, id.value())) {
                throw new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED);
            }
            int sequence = support.requireUiExactInt(args, "sequence", 0, Integer.MAX_VALUE);
            byte[] decoded = chunkCodec.decodeCanonicalChunk(support.requireString(args, "data", RequestErrorCode.INVALID_OPERATION_INPUT));
            ArtifactRecord updated = directTransfers.appendChunk(id, sequence, decoded, null, UploadProtocol.MCP_JSON_V1, callerOwner);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("sequence", sequence);
            payload.put("received", updated.receivedBytes());
            return new UiResult(payload, Map.of());
        });
    }
}
