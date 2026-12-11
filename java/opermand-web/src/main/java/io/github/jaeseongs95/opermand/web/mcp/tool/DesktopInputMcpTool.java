package io.github.jaeseongs95.opermand.web.mcp.tool;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

import io.github.jaeseongs95.opermand.domain.contract.Envelope;
import io.github.jaeseongs95.opermand.domain.contract.InputReceipt;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopAction;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopActions;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopInputAction;
import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.web.desktop.DesktopMcpPort;
import io.github.jaeseongs95.opermand.web.mcp.McpEnvelopeFormatter;
import io.github.jaeseongs95.opermand.web.mcp.McpTool;

/** MCP tool implementation for {@code desktop-input}. */
public final class DesktopInputMcpTool implements McpTool {

    private final McpEnvelopeFormatter formatter;
    private final McpToolSupport support;
    private final DesktopLeaseFallback fallback;
    private final DesktopMcpPort desktopMcpPort;

    public DesktopInputMcpTool(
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
        return "desktop-input";
    }

    @Override
    public List<Class<?>> responseContractTypes() {
        return List.of(Envelope.class, InputReceipt.class);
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
            String requestKey = support.requireString(args, "requestKey", RequestErrorCode.INVALID_OPERATION_INPUT);
            if (desktopMcpPort != null) {
                String frameId = support.requireString(args, "frameId", DesktopErrorCode.DESKTOP_INVALID_INPUT);
                long geometryRevision = support.requirePositiveLong(args, "geometryRevision", DesktopErrorCode.DESKTOP_INVALID_INPUT);
                long sequence = support.requirePositiveLong(args, "sequence", DesktopErrorCode.DESKTOP_INVALID_INPUT);
                DesktopActions actions = parseDesktopActions(args.get("actions"));
                return desktopMcpPort.input(callerOwner, sessionId, epoch, frameId, geometryRevision, sequence, requestKey, actions);
            }
            fallback.requireActive(sessionId, epoch, callerOwner);
            throw new RequestRefusedException(DesktopErrorCode.DESKTOP_INPUT_UNSUPPORTED);
        });
    }

    private DesktopActions parseDesktopActions(Object rawActions) {
        if (!(rawActions instanceof List<?> items) || items.isEmpty()) {
            throw new RequestRefusedException(DesktopErrorCode.DESKTOP_INVALID_INPUT);
        }
        List<DesktopAction> parsed = new ArrayList<>(items.size());
        for (Object item : items) {
            if (!(item instanceof Map<?, ?> actionMap)) {
                throw new RequestRefusedException(DesktopErrorCode.DESKTOP_INVALID_INPUT);
            }
            parsed.add(parseDesktopAction(actionMap));
        }
        try {
            return new DesktopActions(parsed);
        } catch (IllegalArgumentException ex) {
            throw new RequestRefusedException(DesktopErrorCode.DESKTOP_INVALID_INPUT, ex);
        }
    }

    private DesktopAction parseDesktopAction(Map<?, ?> actionMap) {
        Object rawType = actionMap.get("type");
        if (!(rawType instanceof String type)) {
            throw new RequestRefusedException(DesktopErrorCode.DESKTOP_INVALID_INPUT);
        }
        DesktopInputAction action = DesktopInputAction.fromWire(type)
            .orElseThrow(() -> new RequestRefusedException(DesktopErrorCode.DESKTOP_INVALID_INPUT));
        try {
            return switch (action) {
                case KEY -> {
                    if (actionMap.size() != 3) {
                        throw new RequestRefusedException(DesktopErrorCode.DESKTOP_INVALID_INPUT);
                    }
                    int keysym = support.requireIntField(actionMap, "keysym", DesktopErrorCode.DESKTOP_INVALID_INPUT);
                    boolean down = support.requireBooleanField(actionMap, "down", DesktopErrorCode.DESKTOP_INVALID_INPUT);
                    yield new DesktopAction.KeyAction(keysym, down);
                }
                case POINTER -> {
                    if (actionMap.size() != 4) {
                        throw new RequestRefusedException(DesktopErrorCode.DESKTOP_INVALID_INPUT);
                    }
                    int x = support.requireIntField(actionMap, "x", DesktopErrorCode.DESKTOP_INVALID_INPUT);
                    int y = support.requireIntField(actionMap, "y", DesktopErrorCode.DESKTOP_INVALID_INPUT);
                    int buttons = support.requireIntField(actionMap, "buttons", DesktopErrorCode.DESKTOP_INVALID_INPUT);
                    yield new DesktopAction.PointerAction(x, y, buttons);
                }
                case TEXT -> {
                    if (actionMap.size() != 2) {
                        throw new RequestRefusedException(DesktopErrorCode.DESKTOP_INVALID_INPUT);
                    }
                    Object rawText = actionMap.get("text");
                    if (!(rawText instanceof String text) || text.isEmpty()) {
                        throw new RequestRefusedException(DesktopErrorCode.DESKTOP_INVALID_INPUT);
                    }
                    yield new DesktopAction.TextAction(text);
                }
            };
        } catch (IllegalArgumentException ex) {
            throw new RequestRefusedException(DesktopErrorCode.DESKTOP_INVALID_INPUT, ex);
        }
    }
}
