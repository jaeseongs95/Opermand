package io.github.jaeseongs95.opermand.web.mcp.tool;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.app.output.OutputFormat;
import io.github.jaeseongs95.opermand.domain.contract.OutputPage;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.web.mcp.McpEnvelopeFormatter;
import io.github.jaeseongs95.opermand.web.mcp.McpEnvelopeFormatter.UiResult;
import io.github.jaeseongs95.opermand.web.mcp.McpTool;
import io.github.jaeseongs95.opermand.web.presentation.OperationViewPresenter;
import io.github.jaeseongs95.opermand.web.security.CardTicketScope;
import io.github.jaeseongs95.opermand.web.security.UiTicketSigner;

/** MCP tool implementation for {@code ui-read-command-output}. */
public final class UiReadCommandOutputMcpTool implements McpTool {

    private final McpEnvelopeFormatter formatter;
    private final OperationViewPresenter presenter;
    private final McpToolSupport support;
    private final UiApprovalJobPresenter jobPresenter;
    private final OperationJournal journal;
    private final UiTicketSigner ticketSigner;

    public UiReadCommandOutputMcpTool(
        McpEnvelopeFormatter formatter,
        OperationViewPresenter presenter,
        McpToolSupport support,
        UiApprovalJobPresenter jobPresenter,
        OperationJournal journal,
        UiTicketSigner ticketSigner
    ) {
        this.formatter = Objects.requireNonNull(formatter, "formatter");
        this.presenter = Objects.requireNonNull(presenter, "presenter");
        this.support = Objects.requireNonNull(support, "support");
        this.jobPresenter = Objects.requireNonNull(jobPresenter, "jobPresenter");
        this.journal = Objects.requireNonNull(journal, "journal");
        this.ticketSigner = Objects.requireNonNull(ticketSigner, "ticketSigner");
    }

    private static final int DEFAULT_MAX_BYTES = 4096;

    @Override
    public String toolName() {
        return "ui-read-command-output";
    }

    @Override
    public List<Class<?>> responseContractTypes() {
        return List.of(OutputPage.class);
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
            String outputId = support.requireString(args, "outputId", RequestErrorCode.INVALID_OPERATION_INPUT);
            String ticket = support.requireString(args, "ticket", RequestErrorCode.INVALID_OPERATION_INPUT);
            if (!ticketSigner.verifyCardTicket(ticket, CardTicketScope.APPROVAL_OUTPUT, opId.value())) {
                throw new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED);
            }
            Operation op = journal.find(opId).orElseThrow(() -> new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND));
            if (!callerOwner.equals(op.owner())) {
                throw new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND);
            }
            var presented = presenter.presentOperation(op, false, null);
            if (presented == null || presented.output() == null || !outputId.equals(presented.output().id())) {
                throw new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED);
            }
            long offsetBytes = support.optionalUiExactLong(args, "offsetBytes", 0L, Long.MAX_VALUE, 0L);
            int maxBytes = support.optionalUiExactInt(args, "maxBytes", 4, OperationViewPresenter.OUTPUT_PAGE_BYTES, DEFAULT_MAX_BYTES);
            String rawFormat = support.optString(args, "format", null);
            OutputFormat format = rawFormat == null
                ? OutputFormat.TEXT
                : OutputFormat.fromWire(rawFormat)
                    .orElseThrow(() -> new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT));
            OutputPage page = presenter.readAdminOutputPage(op.id(), offsetBytes, maxBytes, format);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("outputId", outputId);
            payload.put("bytes", page.bytes());
            payload.put("nextOffset", page.nextCursor());
            payload.put("eof", page.eof());
            return new UiResult(payload, Map.of("sshOutput", Map.of("text", page.text())));
        });
    }
}
