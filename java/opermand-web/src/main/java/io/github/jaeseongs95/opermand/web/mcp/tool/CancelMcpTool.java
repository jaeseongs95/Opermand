package io.github.jaeseongs95.opermand.web.mcp.tool;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

import io.github.jaeseongs95.opermand.app.operation.OperationsService;
import io.github.jaeseongs95.opermand.domain.contract.Envelope;
import io.github.jaeseongs95.opermand.domain.contract.OperationData;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.web.mcp.McpEnvelopeFormatter;
import io.github.jaeseongs95.opermand.web.mcp.McpTool;
import io.github.jaeseongs95.opermand.web.presentation.OperationViewPresenter;

/** MCP tool implementation for {@code cancel}. */
public final class CancelMcpTool implements McpTool {

    private final McpEnvelopeFormatter formatter;
    private final OperationViewPresenter presenter;
    private final McpToolSupport support;
    private final OperationsService operations;

    public CancelMcpTool(
        McpEnvelopeFormatter formatter,
        OperationViewPresenter presenter,
        McpToolSupport support,
        OperationsService operations
    ) {
        this.formatter = Objects.requireNonNull(formatter, "formatter");
        this.presenter = Objects.requireNonNull(presenter, "presenter");
        this.support = Objects.requireNonNull(support, "support");
        this.operations = Objects.requireNonNull(operations, "operations");
    }

    @Override
    public String toolName() {
        return "cancel";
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
            OperationId id = support.parseOpId(support.requireString(args, "id", RequestErrorCode.OPERATION_LOOKUP_REQUIRED));
            Operation cancelled = operations.cancel(id, callerOwner);
            return presenter.presentOperation(cancelled, false, null);
        });
    }
}
