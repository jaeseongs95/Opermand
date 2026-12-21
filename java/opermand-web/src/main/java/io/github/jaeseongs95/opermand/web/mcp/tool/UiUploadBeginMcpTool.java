package io.github.jaeseongs95.opermand.web.mcp.tool;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactRecord;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRefusal;
import io.github.jaeseongs95.opermand.app.capacity.ConfiguredTargets;
import io.github.jaeseongs95.opermand.app.file.DirectTransferService;
import io.github.jaeseongs95.opermand.app.operation.CurrentTargets;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.file.FileName;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.Elevation;
import io.github.jaeseongs95.opermand.domain.operation.OverwriteMode;
import io.github.jaeseongs95.opermand.domain.operation.UploadInput;
import io.github.jaeseongs95.opermand.domain.operation.UploadProtocol;
import io.github.jaeseongs95.opermand.domain.path.RemotePath;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.web.mcp.McpEnvelopeFormatter;
import io.github.jaeseongs95.opermand.web.mcp.McpEnvelopeFormatter.UiResult;
import io.github.jaeseongs95.opermand.web.mcp.McpTool;
import io.github.jaeseongs95.opermand.web.presentation.ArtifactRefusedException;
import io.github.jaeseongs95.opermand.web.security.CardTicketScope;
import io.github.jaeseongs95.opermand.web.security.UiTicketSigner;

/** MCP tool implementation for {@code ui-upload-begin}. */
public final class UiUploadBeginMcpTool implements McpTool {

    private final McpEnvelopeFormatter formatter;
    private final McpToolSupport support;
    private final UiApprovalJobPresenter jobPresenter;
    private final ConfiguredTargets configuredTargets;
    private final CurrentTargets currentTargets;
    private final DirectTransferService directTransfers;
    private final UiTicketSigner ticketSigner;

    public UiUploadBeginMcpTool(
        McpEnvelopeFormatter formatter,
        McpToolSupport support,
        UiApprovalJobPresenter jobPresenter,
        ConfiguredTargets configuredTargets,
        CurrentTargets currentTargets,
        DirectTransferService directTransfers,
        UiTicketSigner ticketSigner
    ) {
        this.formatter = Objects.requireNonNull(formatter, "formatter");
        this.support = Objects.requireNonNull(support, "support");
        this.jobPresenter = Objects.requireNonNull(jobPresenter, "jobPresenter");
        this.configuredTargets = Objects.requireNonNull(configuredTargets, "configuredTargets");
        this.currentTargets = Objects.requireNonNull(currentTargets, "currentTargets");
        this.directTransfers = Objects.requireNonNull(directTransfers, "directTransfers");
        this.ticketSigner = Objects.requireNonNull(ticketSigner, "ticketSigner");
    }

    @Override
    public String toolName() {
        return "ui-upload-begin";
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
            jobPresenter.requireUiInteractiveEnabled();
            OwnerId callerOwner = support.resolveCallerOwner();
            Map<String, Object> args = support.safeArgs(request);
            Object transferObj = args.get("transfer");
            if (!(transferObj instanceof Map<?, ?> rawTransfer)) {
                throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
            }
            Map<String, Object> transfer = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : rawTransfer.entrySet()) {
                if (entry.getKey() instanceof String key) {
                    transfer.put(key, entry.getValue());
                }
            }
            String ticket = support.requireString(args, "ticket", RequestErrorCode.INVALID_OPERATION_INPUT);
            UiApprovalJobPresenter.TransferParams params = UiApprovalJobPresenter.readTransferParams(support, transfer);
            String remotePathRaw = params.remotePath();
            boolean elevate = params.elevate();
            boolean overwrite = params.overwrite();
            String targetName = params.targetName();
            String subject = jobPresenter.transferSubject(TransferDirection.UPLOAD, remotePathRaw, elevate, overwrite, targetName);
            if (!ticketSigner.verifyCardTicket(ticket, CardTicketScope.TRANSFER, subject)) {
                throw new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED);
            }
            String fileNameRaw = support.requireString(args, "fileName", RequestErrorCode.INVALID_OPERATION_INPUT);
            long size = support.requireUiExactLong(args, "size", 0L, UploadInput.MAX_BYTES);
            String sha256Hex = support.requireString(args, "sha256", RequestErrorCode.INVALID_OPERATION_INPUT);

            TargetId targetId = resolveTargetId(targetName);
            ResolvedTarget resolved = currentTargets.require(targetId);
            RemotePath remotePath = directTransfers.parseRemotePath(resolved, remotePathRaw);
            DirectTransferService.DirectBegin begun = directTransfers.beginUpload(
                callerOwner,
                null,
                resolved.target().id(),
                resolved.revision(),
                remotePath,
                new FileName(fileNameRaw),
                size,
                new Digest(sha256Hex),
                overwrite ? OverwriteMode.REPLACE : OverwriteMode.FAIL_IF_EXISTS,
                elevate ? Elevation.SUDO : Elevation.NONE,
                UploadProtocol.MCP_JSON_V1
            );
            ArtifactRecord created = switch (begun) {
                case DirectTransferService.DirectBegin.Refused(ArtifactRefusal refusal) -> throw new ArtifactRefusedException(refusal);
                case DirectTransferService.DirectBegin.Begun(ArtifactRecord artifact) -> artifact;
            };
            String uploadTicket = ticketSigner.signCardTicket(CardTicketScope.UPLOAD, created.id().value(), UiApprovalJobPresenter.CARD_TICKET_TTL);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("transferId", created.id().value());
            payload.put("received", 0);
            return new UiResult(payload, Map.of("sshApproval", Map.of(CardTicketScope.UPLOAD.cardMetaField(), uploadTicket)));
        });
    }

    private TargetId resolveTargetId(String targetName) {
        if (targetName != null) {
            return new TargetId(targetName);
        }
        List<Target> entries = configuredTargets.entries();
        if (entries.size() == 1) {
            return entries.getFirst().id();
        }
        return entries.stream()
            .filter(t -> "default".equals(t.id().value()))
            .findFirst()
            .map(Target::id)
            .orElseThrow(() -> new RequestRefusedException(RequestErrorCode.TARGET_UNAVAILABLE));
    }
}
