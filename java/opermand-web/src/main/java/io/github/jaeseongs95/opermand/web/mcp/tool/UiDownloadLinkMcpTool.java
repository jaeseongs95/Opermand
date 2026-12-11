package io.github.jaeseongs95.opermand.web.mcp.tool;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactRecord;
import io.github.jaeseongs95.opermand.app.file.DirectTransferService;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.web.mcp.McpEnvelopeFormatter;
import io.github.jaeseongs95.opermand.web.mcp.McpEnvelopeFormatter.UiResult;
import io.github.jaeseongs95.opermand.web.mcp.McpTool;
import io.github.jaeseongs95.opermand.web.security.CardTicketScope;
import io.github.jaeseongs95.opermand.web.security.UiTicketSigner;

/** MCP tool implementation for {@code ui-download-link}. */
public final class UiDownloadLinkMcpTool implements McpTool {

    private final McpEnvelopeFormatter formatter;
    private final McpToolSupport support;
    private final UiApprovalJobPresenter jobPresenter;
    private final OperationJournal journal;
    private final DirectTransferService directTransfers;
    private final UiTicketSigner ticketSigner;
    private final SecureRandom secureRandom = new SecureRandom();

    public UiDownloadLinkMcpTool(
        McpEnvelopeFormatter formatter,
        McpToolSupport support,
        UiApprovalJobPresenter jobPresenter,
        OperationJournal journal,
        DirectTransferService directTransfers,
        UiTicketSigner ticketSigner
    ) {
        this.formatter = Objects.requireNonNull(formatter, "formatter");
        this.support = Objects.requireNonNull(support, "support");
        this.jobPresenter = Objects.requireNonNull(jobPresenter, "jobPresenter");
        this.journal = Objects.requireNonNull(journal, "journal");
        this.directTransfers = Objects.requireNonNull(directTransfers, "directTransfers");
        this.ticketSigner = Objects.requireNonNull(ticketSigner, "ticketSigner");
    }

    @Override
    public String toolName() {
        return "ui-download-link";
    }

    @Override
    public List<Class<?>> responseContractTypes() {
        return List.of();
    }

    @Override
    public List<Class<?>> additionalContractSources() {
        return List.of(UiApprovalJobPresenter.class, UiTicketSigner.class);
    }

    @Override
    public CallToolResult execute(CallToolRequest request) {
        return formatter.executeUi(() -> {
            jobPresenter.requireUiInteractiveEnabled();
            OwnerId callerOwner = support.resolveCallerOwner();
            Map<String, Object> args = support.safeArgs(request);
            OperationId opId = new OperationId(support.requireString(args, "id", RequestErrorCode.INVALID_OPERATION_INPUT));
            String ticket = support.requireString(args, "ticket", RequestErrorCode.INVALID_OPERATION_INPUT);
            if (!ticketSigner.verifyCardTicket(ticket, CardTicketScope.APPROVAL_DOWNLOAD, opId.value())) {
                throw new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED);
            }
            ArtifactRecord rec;
            Digest sha256;
            try (DirectTransferService.VerifiedDownload verified = directTransfers.requireVerifiedDownload(opId, callerOwner)) {
                rec = verified.artifact();
                sha256 = verified.sha256();
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            }
            byte[] nonceBytes = new byte[16];
            secureRandom.nextBytes(nonceBytes);
            String nonce = HexFormat.of().formatHex(nonceBytes);
            Operation op = journal.find(opId).orElseThrow(() -> new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND));
            if (!callerOwner.equals(op.owner())) {
                throw new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND);
            }
            String dlTicket = ticketSigner.signDownloadTicket(
                rec.id().value(),
                sha256.hex(),
                nonce,
                op.targetId().value(),
                op.targetRevision().hex(),
                rec.expiresAt()
            );
            String origin = jobPresenter.adminOriginOrDefault();
            String downloadUrl = origin + "/downloads/" + opId.value() + "/" + nonce + "?ticket=" + dlTicket;
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("ready", true);
            payload.put("fileName", rec.spec().fileName().value());
            return new UiResult(payload, Map.of("sshApproval", Map.of("downloadUrl", downloadUrl, "fileName", rec.spec().fileName().value())));
        });
    }
}
