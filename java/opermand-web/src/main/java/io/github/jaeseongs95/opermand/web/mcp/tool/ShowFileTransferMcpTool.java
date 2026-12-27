package io.github.jaeseongs95.opermand.web.mcp.tool;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

import io.github.jaeseongs95.opermand.app.file.DirectTransferService;
import io.github.jaeseongs95.opermand.app.operation.CurrentTargets;
import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.UploadInput;
import io.github.jaeseongs95.opermand.domain.path.PosixRemotePath;
import io.github.jaeseongs95.opermand.domain.path.WindowsRemotePath;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.web.mcp.McpEnvelopeFormatter;
import io.github.jaeseongs95.opermand.web.mcp.McpEnvelopeFormatter.UiResult;
import io.github.jaeseongs95.opermand.web.mcp.McpTool;
import io.github.jaeseongs95.opermand.web.security.CardTicketScope;
import io.github.jaeseongs95.opermand.web.security.UiTicketSigner;

/** MCP tool implementation for {@code show-file-transfer}. */
public final class ShowFileTransferMcpTool implements McpTool {

    private final McpEnvelopeFormatter formatter;
    private final McpToolSupport support;
    private final UiApprovalJobPresenter jobPresenter;
    private final CurrentTargets currentTargets;
    private final DirectTransferService directTransfers;
    private final UiTicketSigner ticketSigner;

    public ShowFileTransferMcpTool(
        McpEnvelopeFormatter formatter,
        McpToolSupport support,
        UiApprovalJobPresenter jobPresenter,
        CurrentTargets currentTargets,
        DirectTransferService directTransfers,
        UiTicketSigner ticketSigner
    ) {
        this.formatter = Objects.requireNonNull(formatter, "formatter");
        this.support = Objects.requireNonNull(support, "support");
        this.jobPresenter = Objects.requireNonNull(jobPresenter, "jobPresenter");
        this.currentTargets = Objects.requireNonNull(currentTargets, "currentTargets");
        this.directTransfers = Objects.requireNonNull(directTransfers, "directTransfers");
        this.ticketSigner = Objects.requireNonNull(ticketSigner, "ticketSigner");
    }

    @Override
    public String toolName() {
        return "show-file-transfer";
    }

    @Override
    public List<Class<?>> responseContractTypes() {
        return List.of();
    }

    @Override
    public List<Class<?>> additionalContractSources() {
        return List.of(UiApprovalJobPresenter.class);
    }

    @Override
    public CallToolResult execute(CallToolRequest request) {
        return formatter.executeUi(() -> {
            support.resolveCallerOwner();
            Map<String, Object> args = support.safeArgs(request);
            TransferDirection direction = TransferDirection.fromWireValue(
                support.requireString(args, "direction", RequestErrorCode.INVALID_OPERATION_INPUT)
            ).orElseThrow(() -> new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT));
            UiApprovalJobPresenter.TransferParams params = UiApprovalJobPresenter.readTransferParams(support, args);
            String remotePath = params.remotePath();
            boolean elevate = params.elevate();
            boolean overwrite = params.overwrite();
            String targetName = params.targetName();
            if (targetName != null) {
                ResolvedTarget resolved = currentTargets.require(new TargetId(targetName));
                directTransfers.parseRemotePath(resolved, remotePath);
            } else {
                validateRemotePathSyntax(remotePath);
            }
            boolean enabled = jobPresenter.isUiInteractiveEnabled();
            String subject = jobPresenter.transferSubject(direction, remotePath, elevate, overwrite, targetName);
            String ticket = enabled ? ticketSigner.signCardTicket(CardTicketScope.TRANSFER, subject, UiApprovalJobPresenter.CARD_TICKET_TTL) : null;
            Map<String, Object> transfer = new LinkedHashMap<>();
            if (targetName != null) {
                transfer.put("target", targetName);
            }
            transfer.put("direction", direction.wireValue());
            transfer.put("remotePath", remotePath);
            transfer.put("elevate", elevate);
            transfer.put("overwrite", overwrite);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("transfer", transfer);
            payload.put("uiEnabled", enabled);
            payload.put("maxBytes", UploadInput.MAX_BYTES);
            Map<String, Object> cardMeta = jobPresenter.baseCardMeta(subject, ticket, enabled);
            if (ticket != null) {
                cardMeta.put(CardTicketScope.TRANSFER.cardMetaField(), ticket);
            }
            cardMeta.put("maxBytes", UploadInput.MAX_BYTES);
            return new UiResult(payload, Map.of("sshApproval", cardMeta));
        });
    }

    private static void validateRemotePathSyntax(String rawPath) {
        try {
            new PosixRemotePath(rawPath);
            return;
        } catch (IllegalArgumentException posixFailure) {
            try {
                new WindowsRemotePath(rawPath);
            } catch (IllegalArgumentException windowsFailure) {
                windowsFailure.addSuppressed(posixFailure);
                throw new RequestRefusedException(ArtifactErrorCode.INVALID_REMOTE_PATH, windowsFailure);
            }
        }
    }
}
