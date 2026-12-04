package io.github.jaeseongs95.opermand.web.mcp.tool;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseRecord;
import io.github.jaeseongs95.opermand.domain.contract.Envelope;
import io.github.jaeseongs95.opermand.domain.contract.SessionData;
import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.web.desktop.DesktopMcpPort;
import io.github.jaeseongs95.opermand.web.mcp.McpEnvelopeFormatter;
import io.github.jaeseongs95.opermand.web.mcp.McpTool;
import io.github.jaeseongs95.opermand.web.presentation.OperationViewPresenter;

/** MCP tool implementation for {@code desktop-status}. */
public final class DesktopStatusMcpTool implements McpTool {

    private final McpEnvelopeFormatter formatter;
    private final OperationViewPresenter presenter;
    private final McpToolSupport support;
    private final DesktopLeaseFallback fallback;
    private final DesktopMcpPort desktopMcpPort;

    public DesktopStatusMcpTool(
        McpEnvelopeFormatter formatter,
        OperationViewPresenter presenter,
        McpToolSupport support,
        DesktopLeaseFallback fallback,
        DesktopMcpPort desktopMcpPort
    ) {
        this.formatter = Objects.requireNonNull(formatter, "formatter");
        this.presenter = Objects.requireNonNull(presenter, "presenter");
        this.support = Objects.requireNonNull(support, "support");
        this.fallback = Objects.requireNonNull(fallback, "fallback");
        this.desktopMcpPort = desktopMcpPort;
    }

    @Override
    public String toolName() {
        return "desktop-status";
    }

    @Override
    public List<Class<?>> responseContractTypes() {
        return List.of(Envelope.class, SessionData.class);
    }

    @Override
    public List<Class<?>> additionalContractSources() {
        return List.of(DesktopLeaseFallback.class);
    }

    @Override
    public CallToolResult execute(CallToolRequest request) {
        return formatter.executePublic(() -> {
            OwnerId callerOwner = support.resolveCallerOwner();
            Map<String, Object> args = support.safeArgs(request);
            String sessionId = support.requireString(args, "sessionId", DesktopErrorCode.DESKTOP_NOT_FOUND);
            long epoch = support.optLong(args, "epoch", -1L);
            if (desktopMcpPort != null) {
                return desktopMcpPort.status(callerOwner, sessionId, epoch);
            }
            DesktopLeaseRecord lease = fallback.requireActive(sessionId, epoch, callerOwner);
            return presenter.presentDesktopSession(lease);
        });
    }
}
