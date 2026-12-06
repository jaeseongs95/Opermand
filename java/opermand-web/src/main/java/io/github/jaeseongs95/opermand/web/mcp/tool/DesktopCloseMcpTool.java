package io.github.jaeseongs95.opermand.web.mcp.tool;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseRecord;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseService;
import io.github.jaeseongs95.opermand.domain.contract.CloseData;
import io.github.jaeseongs95.opermand.domain.contract.Envelope;
import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.web.desktop.DesktopMcpPort;
import io.github.jaeseongs95.opermand.web.mcp.McpEnvelopeFormatter;
import io.github.jaeseongs95.opermand.web.mcp.McpTool;
import io.github.jaeseongs95.opermand.web.presentation.OperationViewPresenter;

/** MCP tool implementation for {@code desktop-close}. */
public final class DesktopCloseMcpTool implements McpTool {

    private final McpEnvelopeFormatter formatter;
    private final OperationViewPresenter presenter;
    private final McpToolSupport support;
    private final DesktopLeaseService desktopLeases;
    private final DesktopMcpPort desktopMcpPort;

    public DesktopCloseMcpTool(
        McpEnvelopeFormatter formatter,
        OperationViewPresenter presenter,
        McpToolSupport support,
        DesktopLeaseService desktopLeases,
        DesktopMcpPort desktopMcpPort
    ) {
        this.formatter = Objects.requireNonNull(formatter, "formatter");
        this.presenter = Objects.requireNonNull(presenter, "presenter");
        this.support = Objects.requireNonNull(support, "support");
        this.desktopLeases = Objects.requireNonNull(desktopLeases, "desktopLeases");
        this.desktopMcpPort = desktopMcpPort;
    }

    @Override
    public String toolName() {
        return "desktop-close";
    }

    @Override
    public List<Class<?>> responseContractTypes() {
        return List.of(Envelope.class, CloseData.class);
    }

    @Override
    public CallToolResult execute(CallToolRequest request) {
        return formatter.executePublic(() -> {
            OwnerId callerOwner = support.resolveCallerOwner();
            Map<String, Object> args = support.safeArgs(request);
            String sessionId = support.requireString(args, "sessionId", DesktopErrorCode.DESKTOP_NOT_FOUND);
            long epoch = support.optLong(args, "epoch", -1L);
            if (desktopMcpPort != null) {
                return desktopMcpPort.close(callerOwner, sessionId, epoch);
            }
            DesktopLeaseRecord closed = desktopLeases.close(sessionId, epoch, callerOwner);
            return presenter.presentDesktopClose(closed);
        });
    }
}
