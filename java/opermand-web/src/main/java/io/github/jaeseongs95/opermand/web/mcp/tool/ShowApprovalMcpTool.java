package io.github.jaeseongs95.opermand.web.mcp.tool;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.domain.contract.OperationData;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.operation.ApprovalMode;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OperationInput;
import io.github.jaeseongs95.opermand.web.mcp.McpEnvelopeFormatter;
import io.github.jaeseongs95.opermand.web.mcp.McpEnvelopeFormatter.UiResult;
import io.github.jaeseongs95.opermand.web.mcp.McpTool;
import io.github.jaeseongs95.opermand.web.security.CardTicketScope;
import io.github.jaeseongs95.opermand.web.security.UiTicketSigner;

/** MCP tool implementation for {@code show-approval}. */
public final class ShowApprovalMcpTool implements McpTool {

    private final McpEnvelopeFormatter formatter;
    private final McpToolSupport support;
    private final UiApprovalJobPresenter jobPresenter;
    private final OperationJournal journal;
    private final UiTicketSigner ticketSigner;

    public ShowApprovalMcpTool(
        McpEnvelopeFormatter formatter,
        McpToolSupport support,
        UiApprovalJobPresenter jobPresenter,
        OperationJournal journal,
        UiTicketSigner ticketSigner
    ) {
        this.formatter = Objects.requireNonNull(formatter, "formatter");
        this.support = Objects.requireNonNull(support, "support");
        this.jobPresenter = Objects.requireNonNull(jobPresenter, "jobPresenter");
        this.journal = Objects.requireNonNull(journal, "journal");
        this.ticketSigner = Objects.requireNonNull(ticketSigner, "ticketSigner");
    }

    @Override
    public String toolName() {
        return "show-approval";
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
            Map<String, Object> args = support.safeArgs(request);
            OwnerId callerOwner = support.resolveCallerOwner();
            OperationId opId = new OperationId(support.requireString(args, "id", RequestErrorCode.INVALID_OPERATION_INPUT));
            Operation op = journal.find(opId)
                .orElseThrow(() -> new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND));
            if (!callerOwner.equals(op.owner())) {
                throw new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND);
            }
            boolean enabled = jobPresenter.isUiInteractiveEnabled();
            CardTicketScope scope = enabled ? jobPresenter.ticketScopeForApproval(op) : null;
            String ticket = scope != null ? ticketSigner.signCardTicket(scope, op.id().value(), UiApprovalJobPresenter.CARD_TICKET_TTL) : null;
            Map<String, Object> cardMeta = jobPresenter.baseCardMeta(op.id().value(), ticket, enabled);
            if (ticket != null) {
                cardMeta.put(jobPresenter.ticketFieldForScope(scope), ticket);
            }
            return new UiResult(jobPresenter.presentJob(op), Map.of("sshApproval", cardMeta));
        });
    }
}
