package io.github.jaeseongs95.opermand.web.mcp.tool;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

import io.github.jaeseongs95.opermand.app.file.DirectTransferService;
import io.github.jaeseongs95.opermand.domain.contract.OperationData;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.operation.ApprovalMode;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OperationInput;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.web.mcp.McpEnvelopeFormatter;
import io.github.jaeseongs95.opermand.web.mcp.McpEnvelopeFormatter.UiResult;
import io.github.jaeseongs95.opermand.web.mcp.McpTool;
import io.github.jaeseongs95.opermand.web.security.CardTicketScope;
import io.github.jaeseongs95.opermand.web.security.UiTicketSigner;

/** MCP tool implementation for {@code ui-upload-finish}. */
public final class UiUploadFinishMcpTool implements McpTool {

    private final McpEnvelopeFormatter formatter;
    private final McpToolSupport support;
    private final UiApprovalJobPresenter jobPresenter;
    private final DirectTransferService directTransfers;
    private final UiTicketSigner ticketSigner;

    public UiUploadFinishMcpTool(
        McpEnvelopeFormatter formatter,
        McpToolSupport support,
        UiApprovalJobPresenter jobPresenter,
        DirectTransferService directTransfers,
        UiTicketSigner ticketSigner
    ) {
        this.formatter = Objects.requireNonNull(formatter, "formatter");
        this.support = Objects.requireNonNull(support, "support");
        this.jobPresenter = Objects.requireNonNull(jobPresenter, "jobPresenter");
        this.directTransfers = Objects.requireNonNull(directTransfers, "directTransfers");
        this.ticketSigner = Objects.requireNonNull(ticketSigner, "ticketSigner");
    }

    @Override
    public String toolName() {
        return "ui-upload-finish";
    }

    @Override
    public List<Class<?>> responseContractTypes() {
        return List.of(OperationData.class, ApprovalMode.class, OperationInput.class);
    }

    @Override
    public List<Class<?>> additionalContractSources() {
        return List.of(UiApprovalJobPresenter.class);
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
            Operation op = directTransfers.finishUpload(id, callerOwner, true);
            String opTicket = op.state() == OperationState.PENDING
                ? ticketSigner.signCardTicket(CardTicketScope.APPROVAL_DECIDE, op.id().value(), UiApprovalJobPresenter.CARD_TICKET_TTL)
                : null;
            Map<String, Object> cardMeta = jobPresenter.baseCardMeta(op.id().value(), opTicket, true);
            if (opTicket != null) {
                cardMeta.put(CardTicketScope.APPROVAL_DECIDE.cardMetaField(), opTicket);
            }
            return new UiResult(jobPresenter.presentJob(op), Map.of("sshApproval", cardMeta));
        });
    }
}
