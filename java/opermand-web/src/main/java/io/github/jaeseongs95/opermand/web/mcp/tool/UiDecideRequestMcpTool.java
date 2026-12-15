package io.github.jaeseongs95.opermand.web.mcp.tool;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.app.operation.OperationIntake;
import io.github.jaeseongs95.opermand.domain.contract.OperationData;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.operation.ApprovalMode;
import io.github.jaeseongs95.opermand.domain.operation.DecisionAction;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OperationInput;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.web.mcp.McpEnvelopeFormatter;
import io.github.jaeseongs95.opermand.web.mcp.McpEnvelopeFormatter.UiResult;
import io.github.jaeseongs95.opermand.web.mcp.McpTool;
import io.github.jaeseongs95.opermand.web.security.CardTicketScope;
import io.github.jaeseongs95.opermand.web.security.UiTicketSigner;

/** MCP tool implementation for {@code ui-decide-request}. */
public final class UiDecideRequestMcpTool implements McpTool {

    private final McpEnvelopeFormatter formatter;
    private final McpToolSupport support;
    private final UiApprovalJobPresenter jobPresenter;
    private final OperationIntake intake;
    private final OperationJournal journal;
    private final UiTicketSigner ticketSigner;

    public UiDecideRequestMcpTool(
        McpEnvelopeFormatter formatter,
        McpToolSupport support,
        UiApprovalJobPresenter jobPresenter,
        OperationIntake intake,
        OperationJournal journal,
        UiTicketSigner ticketSigner
    ) {
        this.formatter = Objects.requireNonNull(formatter, "formatter");
        this.support = Objects.requireNonNull(support, "support");
        this.jobPresenter = Objects.requireNonNull(jobPresenter, "jobPresenter");
        this.intake = Objects.requireNonNull(intake, "intake");
        this.journal = Objects.requireNonNull(journal, "journal");
        this.ticketSigner = Objects.requireNonNull(ticketSigner, "ticketSigner");
    }

    @Override
    public String toolName() {
        return "ui-decide-request";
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
            OperationId opId = new OperationId(support.requireString(args, "id", RequestErrorCode.INVALID_OPERATION_INPUT));
            String action = support.requireString(args, "action", RequestErrorCode.INVALID_OPERATION_INPUT);
            String ticket = support.requireString(args, "ticket", RequestErrorCode.INVALID_OPERATION_INPUT);
            if (!ticketSigner.verifyCardTicket(ticket, CardTicketScope.APPROVAL_DECIDE, opId.value())) {
                throw new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED);
            }
            Operation current = journal.find(opId)
                .orElseThrow(() -> new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND));
            if (!callerOwner.equals(current.owner())) {
                throw new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND);
            }
            if (current.state() != OperationState.PENDING) {
                throw new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED);
            }
            DecisionAction decision = DecisionAction.fromWire(action)
                .orElseThrow(() -> new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT));
            Operation result = switch (decision) {
                case APPROVE -> intake.approve(opId);
                case DENY -> intake.deny(opId);
            };
            return new UiResult(jobPresenter.presentJob(result), Map.of("sshApproval", jobPresenter.baseCardMeta(opId.value(), null, true)));
        });
    }
}
