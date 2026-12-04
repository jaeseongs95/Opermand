package io.github.jaeseongs95.opermand.web.mcp.tool;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseBackend;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseRecord;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseService;
import io.github.jaeseongs95.opermand.app.operation.CurrentTargets;
import io.github.jaeseongs95.opermand.domain.contract.Envelope;
import io.github.jaeseongs95.opermand.domain.contract.SessionData;
import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.target.DesktopSettings;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.web.desktop.DesktopMcpPort;
import io.github.jaeseongs95.opermand.web.mcp.McpEnvelopeFormatter;
import io.github.jaeseongs95.opermand.web.mcp.McpTool;
import io.github.jaeseongs95.opermand.web.presentation.OperationViewPresenter;

/** MCP tool implementation for {@code desktop-open}. */
public final class DesktopOpenMcpTool implements McpTool {

    private final McpEnvelopeFormatter formatter;
    private final OperationViewPresenter presenter;
    private final McpToolSupport support;
    private final CurrentTargets currentTargets;
    private final DesktopLeaseService desktopLeases;
    private final DesktopLeaseBackend configuredDesktopBackend;
    private final DesktopMcpPort desktopMcpPort;

    public DesktopOpenMcpTool(
        McpEnvelopeFormatter formatter,
        OperationViewPresenter presenter,
        McpToolSupport support,
        CurrentTargets currentTargets,
        DesktopLeaseService desktopLeases,
        DesktopLeaseBackend configuredDesktopBackend,
        DesktopMcpPort desktopMcpPort
    ) {
        this.formatter = Objects.requireNonNull(formatter, "formatter");
        this.presenter = Objects.requireNonNull(presenter, "presenter");
        this.support = Objects.requireNonNull(support, "support");
        this.currentTargets = Objects.requireNonNull(currentTargets, "currentTargets");
        this.desktopLeases = Objects.requireNonNull(desktopLeases, "desktopLeases");
        this.configuredDesktopBackend = configuredDesktopBackend;
        this.desktopMcpPort = desktopMcpPort;
    }

    @Override
    public String toolName() {
        return "desktop-open";
    }

    @Override
    public List<Class<?>> responseContractTypes() {
        return List.of(Envelope.class, SessionData.class);
    }

    @Override
    public CallToolResult execute(CallToolRequest request) {
        return formatter.executePublic(() -> {
            OwnerId callerOwner = support.resolveCallerOwner();
            Map<String, Object> args = support.safeArgs(request);
            if (args.containsKey("requestKey")) {
                throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
            }
            TargetId targetId = support.parseTargetId(support.requireString(args, "target", RequestErrorCode.INVALID_OPERATION_INPUT));
            TargetRevision expectedRev = support.parseRevision(support.requireString(args, "expectedTargetRevision", RequestErrorCode.INVALID_OPERATION_INPUT));
            RequestKey opKey = support.parseKey(
                support.requireString(args, "operationKey", ArtifactErrorCode.INVALID_OPERATION_KEY),
                OperationErrorCode.INVALID_OPERATION_REQUEST_KEY
            );

            if (desktopMcpPort != null) {
                return desktopMcpPort.open(callerOwner, targetId, expectedRev, opKey);
            }
            ResolvedTarget resolved = currentTargets.requireAt(targetId, expectedRev);
            DesktopLeaseBackend backend = resolveDesktopBackend(resolved.target());
            DesktopLeaseRecord lease = desktopLeases.open(opKey, callerOwner, targetId, expectedRev, backend);
            return presenter.presentDesktopSession(lease);
        });
    }

    private DesktopLeaseBackend resolveDesktopBackend(Target target) {
        return switch (target.desktop()) {
            case DesktopSettings.NoDesktop ignored -> {
                if (configuredDesktopBackend != null) {
                    yield configuredDesktopBackend;
                }
                throw new RequestRefusedException(DesktopErrorCode.DESKTOP_NOT_CONFIGURED);
            }
            case DesktopSettings.AttachedRfb ignored -> DesktopLeaseBackend.RFB;
            case DesktopSettings.ManagedXvnc ignored -> DesktopLeaseBackend.XVNC;
            case DesktopSettings.Rdp ignored -> DesktopLeaseBackend.RDP;
        };
    }
}
