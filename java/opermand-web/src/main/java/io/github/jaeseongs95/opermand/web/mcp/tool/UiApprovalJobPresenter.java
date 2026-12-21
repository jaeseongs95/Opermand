package io.github.jaeseongs95.opermand.web.mcp.tool;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import io.github.jaeseongs95.opermand.app.maintenance.MaintenanceStore;
import io.github.jaeseongs95.opermand.domain.contract.OperationKindWire;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.operation.ApprovalMode;
import io.github.jaeseongs95.opermand.domain.operation.CommandInput;
import io.github.jaeseongs95.opermand.domain.operation.Deadline;
import io.github.jaeseongs95.opermand.domain.operation.DownloadInput;
import io.github.jaeseongs95.opermand.domain.operation.Elevation;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OperationKind;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.operation.OverwriteMode;
import io.github.jaeseongs95.opermand.domain.operation.Settlement;
import io.github.jaeseongs95.opermand.domain.operation.SourceInput;
import io.github.jaeseongs95.opermand.domain.operation.UploadInput;
import io.github.jaeseongs95.opermand.web.presentation.OperationViewPresenter;
import io.github.jaeseongs95.opermand.web.security.BearerTokenAuthenticationProvider;
import io.github.jaeseongs95.opermand.web.security.CardTicketScope;
import io.github.jaeseongs95.opermand.web.security.UiTicketSigner;
import io.github.jaeseongs95.opermand.web.security.WebSecuritySettings;

/**
 * Shared MCP Apps card job presenter, interactive-UI gate, and ticket metadata helper
 * used by {@code show-*} and {@code ui-*} MCP tool implementations.
 */
public final class UiApprovalJobPresenter {

    public static final Duration CARD_TICKET_TTL = Duration.ofMinutes(15);

    private final OperationViewPresenter presenter;
    private final WebSecuritySettings securitySettings;
    private final MaintenanceStore maintenanceStore;

    public UiApprovalJobPresenter(
        OperationViewPresenter presenter,
        WebSecuritySettings securitySettings,
        MaintenanceStore maintenanceStore
    ) {
        this.presenter = Objects.requireNonNull(presenter, "presenter");
        this.securitySettings = securitySettings;
        this.maintenanceStore = maintenanceStore;
    }

    public boolean isUiInteractiveEnabled() {
        return callerIsHumanOwner()
            && securitySettings != null
            && securitySettings.uiEnabled()
            && (maintenanceStore == null || !maintenanceStore.occupied());
    }

    public void requireUiInteractiveEnabled() {
        if (!isUiInteractiveEnabled()) {
            throw new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED);
        }
    }

    public String transferSubject(TransferDirection direction, String remotePath, boolean elevate, boolean overwrite, String target) {
        Objects.requireNonNull(direction, "direction");
        return direction.wireValue() + ":" + (target == null ? "" : target) + ":" + remotePath + ":" + elevate + ":" + overwrite;
    }

    static TransferParams readTransferParams(McpToolSupport support, Map<String, Object> source) {
        String remotePath = support.requireString(source, "remotePath", RequestErrorCode.INVALID_OPERATION_INPUT);
        boolean elevate = support.optBoolean(source, "elevate", false);
        boolean overwrite = support.optBoolean(source, "overwrite", false);
        String rawTarget = support.optString(source, "target", null);
        String targetName = rawTarget != null && !rawTarget.isBlank() ? rawTarget : null;
        return new TransferParams(remotePath, elevate, overwrite, targetName);
    }

    static VerifiedUploadTicket verifyUploadCall(
        UiApprovalJobPresenter jobPresenter,
        McpToolSupport support,
        UiTicketSigner ticketSigner,
        Map<String, Object> args
    ) {
        jobPresenter.requireUiInteractiveEnabled();
        OwnerId callerOwner = support.resolveCallerOwner();
        ArtifactId id = new ArtifactId(support.requireString(args, "id", RequestErrorCode.INVALID_OPERATION_INPUT));
        String ticket = support.requireString(args, "ticket", RequestErrorCode.INVALID_OPERATION_INPUT);
        if (!ticketSigner.verifyCardTicket(ticket, CardTicketScope.UPLOAD, id.value())) {
            throw new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED);
        }
        return new VerifiedUploadTicket(callerOwner, id);
    }

    record TransferParams(String remotePath, boolean elevate, boolean overwrite, String targetName) {
    }

    record VerifiedUploadTicket(OwnerId callerOwner, ArtifactId artifactId) {
    }

    public CardTicketScope ticketScopeForApproval(Operation op) {
        if (op.state() == OperationState.PENDING) {
            return CardTicketScope.APPROVAL_DECIDE;
        }
        if (op.kind() == OperationKind.DOWNLOAD && op.state() == OperationState.COMPLETED) {
            return CardTicketScope.APPROVAL_DOWNLOAD;
        }
        if (op.kind() == OperationKind.COMMAND || op.kind() == OperationKind.SOURCE) {
            return CardTicketScope.APPROVAL_OUTPUT;
        }
        return null;
    }

    public String ticketFieldForScope(CardTicketScope scope) {
        Objects.requireNonNull(scope, "scope");
        return scope.cardMetaField();
    }

    public Map<String, Object> baseCardMeta(String subject, String ticket, boolean uiEnabled) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("bridgeDisplayName", securitySettings != null ? securitySettings.bridgeDisplayName() : "");
        meta.put("targetDisplayName", securitySettings != null ? securitySettings.targetDisplayName() : "");
        meta.put("subject", subject);
        if (ticket != null) {
            meta.put("ticket", ticket);
        }
        meta.put("uiEnabled", uiEnabled);
        return meta;
    }

    public String bridgeDisplayName() {
        return securitySettings != null ? securitySettings.bridgeDisplayName() : "";
    }

    public String targetDisplayName() {
        return securitySettings != null ? securitySettings.targetDisplayName() : "";
    }

    public String adminOriginOrEmpty() {
        return securitySettings != null ? securitySettings.adminOrigin() : "";
    }

    public String adminOriginOrDefault() {
        return securitySettings != null && !securitySettings.adminOrigin().isBlank()
            ? securitySettings.adminOrigin()
            : "https://127.0.0.1:39125";
    }

    public Map<String, Object> presentJob(Operation op) {
        Map<String, Object> job = new LinkedHashMap<>();
        job.put("id", op.id().value());
        Map<String, Object> operationDetail = new LinkedHashMap<>();
        String commandText = "";
        String kind = switch (op.input()) {
            case CommandInput cmd -> {
                commandText = cmd.command().value();
                String wire = OperationKindWire.COMMAND.wire();
                operationDetail.put("kind", wire);
                operationDetail.put("command", commandText);
                yield wire;
            }
            case SourceInput src -> {
                commandText = src.launcher().value();
                String wire = OperationKindWire.COMMAND.wire();
                operationDetail.put("kind", wire);
                operationDetail.put("command", commandText);
                yield wire;
            }
            case UploadInput up -> {
                String wire = OperationKindWire.UPLOAD.wire();
                operationDetail.put("kind", wire);
                operationDetail.put("artifactId", up.artifactId().value());
                operationDetail.put("remotePath", up.remotePath().value());
                operationDetail.put("fileName", up.fileName().value());
                operationDetail.put("size", up.sizeBytes());
                operationDetail.put("sha256", up.sha256().hex());
                operationDetail.put("overwrite", up.overwrite() == OverwriteMode.REPLACE);
                operationDetail.put("elevate", up.elevation() == Elevation.SUDO);
                yield wire;
            }
            case DownloadInput dl -> {
                String wire = OperationKindWire.DOWNLOAD.wire();
                operationDetail.put("kind", wire);
                operationDetail.put("remotePath", dl.remotePath().value());
                operationDetail.put("elevate", dl.elevation() == Elevation.SUDO);
                yield wire;
            }
        };
        job.put("kind", kind);
        job.put("operation", operationDetail);
        job.put("command", commandText);
        job.put("profile", op.profile().value());
        job.put("commandClass", kind);
        job.put("target", op.targetId().value());
        job.put("state", op.state().wire());
        if (op.approvalMode() != ApprovalMode.NOT_DECIDED) {
            job.put("approvalMode", op.approvalMode().wire());
        }
        job.put("createdAt", op.createdAt().toEpochMilli());
        long expiresAt = op.expiry() instanceof Deadline.At(Instant instant)
            ? instant.toEpochMilli()
            : op.createdAt().plus(CARD_TICKET_TTL).toEpochMilli();
        job.put("expiresAt", expiresAt);
        if (op.settlement() instanceof Settlement.Settled settled) {
            job.put("finishedAt", settled.finishedAt().toEpochMilli());
        }
        if (op.kind() == OperationKind.COMMAND || op.kind() == OperationKind.SOURCE) {
            var presented = presenter.presentOperation(op, false, null);
            if (presented != null && presented.output() != null && presented.output().id() != null) {
                Map<String, Object> outRef = new LinkedHashMap<>();
                outRef.put("id", presented.output().id());
                outRef.put("state", presented.output().state().wire());
                if (presented.output().bytes() != null) {
                    outRef.put("bytes", presented.output().bytes());
                }
                Map<String, Object> structured = new LinkedHashMap<>();
                structured.put("output", outRef);
                Map<String, Object> res = new LinkedHashMap<>();
                res.put("content", List.of());
                res.put("structuredContent", structured);
                job.put("result", res);
            }
        }
        return job;
    }

    private static boolean callerIsHumanOwner() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated()) {
            return false;
        }
        return auth.getAuthorities().stream()
            .anyMatch(a -> BearerTokenAuthenticationProvider.ROLE_OWNER.equals(a.getAuthority()));
    }
}
