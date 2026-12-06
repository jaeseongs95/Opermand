package io.github.jaeseongs95.opermand.web.mcp.tool;

import java.util.List;
import java.util.Objects;

import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

import io.github.jaeseongs95.opermand.domain.contract.Envelope;
import io.github.jaeseongs95.opermand.domain.contract.TargetsData;
import io.github.jaeseongs95.opermand.web.mcp.McpEnvelopeFormatter;
import io.github.jaeseongs95.opermand.web.mcp.McpTool;
import io.github.jaeseongs95.opermand.web.presentation.OperationViewPresenter;

/** MCP tool implementation for {@code targets}. */
public final class TargetsMcpTool implements McpTool {

    private final McpEnvelopeFormatter formatter;
    private final OperationViewPresenter presenter;

    public TargetsMcpTool(McpEnvelopeFormatter formatter, OperationViewPresenter presenter) {
        this.formatter = Objects.requireNonNull(formatter, "formatter");
        this.presenter = Objects.requireNonNull(presenter, "presenter");
    }

    @Override
    public String toolName() {
        return "targets";
    }

    @Override
    public List<Class<?>> responseContractTypes() {
        return List.of(Envelope.class, TargetsData.class);
    }

    @Override
    public CallToolResult execute(CallToolRequest request) {
        return formatter.executePublic(presenter::presentTargets);
    }
}
