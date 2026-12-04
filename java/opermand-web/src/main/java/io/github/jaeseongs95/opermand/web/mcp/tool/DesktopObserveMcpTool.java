package io.github.jaeseongs95.opermand.web.mcp.tool;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

import io.github.jaeseongs95.opermand.domain.contract.Envelope;
import io.github.jaeseongs95.opermand.domain.contract.FrameData;
import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.web.desktop.DesktopMcpPort;
import io.github.jaeseongs95.opermand.web.mcp.McpEnvelopeFormatter;
import io.github.jaeseongs95.opermand.web.mcp.McpTool;

/** MCP tool implementation for {@code desktop-observe}. */
public final class DesktopObserveMcpTool implements McpTool {

    private final McpEnvelopeFormatter formatter;
    private final McpToolSupport support;
    private final DesktopLeaseFallback fallback;
    private final DesktopMcpPort desktopMcpPort;

    public DesktopObserveMcpTool(
        McpEnvelopeFormatter formatter,
        McpToolSupport support,
        DesktopLeaseFallback fallback,
        DesktopMcpPort desktopMcpPort
    ) {
        this.formatter = Objects.requireNonNull(formatter, "formatter");
        this.support = Objects.requireNonNull(support, "support");
        this.fallback = Objects.requireNonNull(fallback, "fallback");
        this.desktopMcpPort = desktopMcpPort;
    }

    @Override
    public String toolName() {
        return "desktop-observe";
    }

    @Override
    public List<Class<?>> responseContractTypes() {
        return List.of(Envelope.class, FrameData.class);
    }

    @Override
    public List<Class<?>> additionalContractSources() {
        return List.of(DesktopLeaseFallback.class);
    }

    @Override
    public CallToolResult execute(CallToolRequest request) {
        try {
            OwnerId callerOwner = support.resolveCallerOwner();
            Map<String, Object> args = support.safeArgs(request);
            String sessionId = support.requireString(args, "sessionId", DesktopErrorCode.DESKTOP_NOT_FOUND);
            long epoch = support.optLong(args, "epoch", -1L);
            if (desktopMcpPort != null) {
                DesktopMcpPort.ObservedFrame observed = desktopMcpPort.observe(callerOwner, sessionId, epoch);
                return formatter.formatWithPngImage(Envelope.success(observed.frame()), observed.pngBytes());
            }
            fallback.requireActive(sessionId, epoch, callerOwner);
            throw new RequestRefusedException(DesktopErrorCode.DESKTOP_CAPTURE_UNAVAILABLE);
        } catch (RuntimeException ex) {
            return formatter.formatFailure(ex);
        }
    }
}
