package io.github.jaeseongs95.opermand.web.mcp;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactRecord;
import io.github.jaeseongs95.opermand.app.capacity.ConfiguredTargets;
import io.github.jaeseongs95.opermand.app.file.DirectTransferService;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.app.maintenance.MaintenanceStore;
import io.github.jaeseongs95.opermand.app.operation.CurrentTargets;
import io.github.jaeseongs95.opermand.app.operation.OperationIntake;
import io.github.jaeseongs95.opermand.app.output.OutputFormat;
import io.github.jaeseongs95.opermand.domain.contract.OutputPage;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.file.FileName;
import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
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
import io.github.jaeseongs95.opermand.domain.operation.UploadProtocol;
import io.github.jaeseongs95.opermand.domain.path.RemotePath;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.web.mcp.McpEnvelopeFormatter.UiResult;
import io.github.jaeseongs95.opermand.web.presentation.ArtifactRefusedException;
import io.github.jaeseongs95.opermand.web.presentation.OperationViewPresenter;
import io.github.jaeseongs95.opermand.web.security.AdminPrincipal;
import io.github.jaeseongs95.opermand.web.security.BearerTokenAuthenticationProvider;
import io.github.jaeseongs95.opermand.web.security.UiTicketSigner;
import io.github.jaeseongs95.opermand.web.security.WebSecuritySettings;

/**
 * Registers the 3 {@code show-*} MCP Apps card views ({@code show-approval}, {@code show-file-transfer}, {@code show-ui-probe})
 * and 6 {@code appOnly} {@code ui-*} interactive tools ({@code ui-decide-request}, {@code ui-upload-begin/chunk/finish},
 * {@code ui-download-link}, {@code ui-read-command-output}) strictly matching their JSON schemas in {@code mcp/tools/*.json}.
 */
@Component
public class UiToolDefinitions {

    private static final OwnerId UI_OWNER = new OwnerId("owner");
    private static final Duration CARD_TICKET_TTL = Duration.ofMinutes(15);
    private static final String SCOPE_DECIDE = "approval:decide";
    private static final String SCOPE_DOWNLOAD = "approval:download";
    private static final String SCOPE_OUTPUT = "approval:output";

    private final McpToolCatalog catalog;
    private final McpEnvelopeFormatter formatter;
    private final OperationViewPresenter presenter;
    private final ArtifactChunkCodec chunkCodec;
    private final OperationIntake intake;
    private final OperationJournal journal;
    private final ConfiguredTargets configuredTargets;
    private final CurrentTargets currentTargets;
    private final DirectTransferService directTransfers;
    private final UiTicketSigner ticketSigner;
    private final WebSecuritySettings securitySettings;
    private final MaintenanceStore maintenanceStore;

    @Autowired
    public UiToolDefinitions(
        McpToolCatalog catalog,
        McpEnvelopeFormatter formatter,
        OperationViewPresenter presenter,
        ArtifactChunkCodec chunkCodec,
        OperationIntake intake,
        OperationJournal journal,
        ConfiguredTargets configuredTargets,
        CurrentTargets currentTargets,
        DirectTransferService directTransfers,
        UiTicketSigner ticketSigner,
        ObjectProvider<WebSecuritySettings> securitySettings,
        ObjectProvider<MaintenanceStore> maintenanceStore
    ) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.formatter = Objects.requireNonNull(formatter, "formatter");
        this.presenter = Objects.requireNonNull(presenter, "presenter");
        this.chunkCodec = Objects.requireNonNull(chunkCodec, "chunkCodec");
        this.intake = Objects.requireNonNull(intake, "intake");
        this.journal = Objects.requireNonNull(journal, "journal");
        this.configuredTargets = Objects.requireNonNull(configuredTargets, "configuredTargets");
        this.currentTargets = Objects.requireNonNull(currentTargets, "currentTargets");
        this.directTransfers = Objects.requireNonNull(directTransfers, "directTransfers");
        this.ticketSigner = Objects.requireNonNull(ticketSigner, "ticketSigner");
        this.securitySettings = securitySettings.getIfAvailable();
        this.maintenanceStore = maintenanceStore.getIfAvailable();
    }

    /** Returns all 9 {@code show-*} and {@code ui-*} {@link SyncToolSpecification} instances. */
    public List<SyncToolSpecification> specifications(McpJsonMapper mcpJson) {
        return List.of(
            tool(mcpJson, "show-approval", this::handleShowApproval),
            tool(mcpJson, "show-file-transfer", this::handleShowFileTransfer),
            tool(mcpJson, "show-ui-probe", this::handleShowUiProbe),
            tool(mcpJson, "ui-decide-request", this::handleUiDecideRequest),
            tool(mcpJson, "ui-upload-begin", this::handleUiUploadBegin),
            tool(mcpJson, "ui-upload-chunk", this::handleUiUploadChunk),
            tool(mcpJson, "ui-upload-finish", this::handleUiUploadFinish),
            tool(mcpJson, "ui-download-link", this::handleUiDownloadLink),
            tool(mcpJson, "ui-read-command-output", this::handleUiReadCommandOutput)
        );
    }

    private SyncToolSpecification tool(McpJsonMapper mcpJson, String name, UiCall call) {
        return SyncToolSpecification.builder()
            .tool(catalog.toolSpec(name, mcpJson))
            .callHandler((exchange, request) -> call.handle(request))
            .build();
    }

    private CallToolResult handleShowApproval(CallToolRequest request) {
        return formatter.executeUi(() -> {
            Map<String, Object> args = safeArgs(request);
            OwnerId callerOwner = resolveCallerOwner();
            OperationId opId = new OperationId(requireString(args, "id"));
            Operation op = journal.find(opId)
                .orElseThrow(() -> new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND));
            if (!callerOwner.equals(op.owner())) {
                throw new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND);
            }
            boolean enabled = isUiInteractiveEnabled();
            String scope = enabled ? ticketScopeForApproval(op) : null;
            String ticket = scope != null ? ticketSigner.signCardTicket(scope, op.id().value(), CARD_TICKET_TTL) : null;
            Map<String, Object> cardMeta = baseCardMeta(op.id().value(), ticket, enabled);
            if (ticket != null) {
                cardMeta.put(ticketFieldForScope(scope), ticket);
            }
            return new UiResult(presentJob(op), Map.of("sshApproval", cardMeta));
        });
    }

    private CallToolResult handleShowFileTransfer(CallToolRequest request) {
        return formatter.executeUi(() -> {
            Map<String, Object> args = safeArgs(request);
            String direction = requireString(args, "direction");
            if (!"upload".equals(direction) && !"download".equals(direction)) {
                throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
            }
            String remotePath = requireString(args, "remotePath");
            boolean elevate = Boolean.TRUE.equals(args.get("elevate"));
            boolean overwrite = Boolean.TRUE.equals(args.get("overwrite"));
            String targetName = args.get("target") instanceof String s && !s.isBlank() ? s : null;
            if (targetName != null) {
                ResolvedTarget resolved = currentTargets.require(new TargetId(targetName));
                directTransfers.parseRemotePath(resolved, remotePath);
            }
            boolean enabled = isUiInteractiveEnabled();
            String subject = transferSubject(direction, remotePath, elevate, overwrite, targetName);
            String ticket = enabled ? ticketSigner.signCardTicket("transfer", subject, CARD_TICKET_TTL) : null;
            Map<String, Object> transfer = new LinkedHashMap<>();
            if (targetName != null) {
                transfer.put("target", targetName);
            }
            transfer.put("direction", direction);
            transfer.put("remotePath", remotePath);
            transfer.put("elevate", elevate);
            transfer.put("overwrite", overwrite);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("transfer", transfer);
            payload.put("uiEnabled", enabled);
            payload.put("maxBytes", UploadInput.MAX_BYTES);
            Map<String, Object> cardMeta = baseCardMeta(subject, ticket, enabled);
            if (ticket != null) {
                cardMeta.put("bootstrapTicket", ticket);
            }
            cardMeta.put("maxBytes", UploadInput.MAX_BYTES);
            return new UiResult(payload, Map.of("sshApproval", cardMeta));
        });
    }

    private CallToolResult handleShowUiProbe(CallToolRequest request) {
        return formatter.executeUi(() -> {
            boolean enabled = isUiInteractiveEnabled();
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("probe", "SSH_UI_PUBLIC_PROBE");
            payload.put("uiEnabled", enabled);
            Map<String, Object> metaDetails = new LinkedHashMap<>();
            metaDetails.put("bridgeDisplayName", securitySettings != null ? securitySettings.bridgeDisplayName() : "");
            metaDetails.put("targetDisplayName", securitySettings != null ? securitySettings.targetDisplayName() : "");
            metaDetails.put("privateMarker", "SSH_UI_PRIVATE_PROBE_NOT_FOR_MODEL");
            metaDetails.put("uiEnabled", enabled);
            metaDetails.put("namespace", "opermand");
            metaDetails.put("webUrl", securitySettings != null ? securitySettings.adminOrigin() : "");
            return new UiResult(payload, Map.of("sshApproval", metaDetails));
        });
    }

    private CallToolResult handleUiDecideRequest(CallToolRequest request) {
        return formatter.executeUi(() -> {
            requireUiInteractiveEnabled();
            OwnerId callerOwner = resolveCallerOwner();
            Map<String, Object> args = safeArgs(request);
            OperationId opId = new OperationId(requireString(args, "id"));
            String action = requireString(args, "action");
            String ticket = requireString(args, "ticket");
            if (!ticketSigner.verifyCardTicket(ticket, SCOPE_DECIDE, opId.value())) {
                throw new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED);
            }
            Operation current = journal.find(opId)
                .orElseThrow(() -> new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND));
            if (!callerOwner.equals(current.owner())) {
                throw new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND);
            }
            if (current.state() != OperationState.PENDING) {
                throw new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED);
            }
            Operation result = switch (action) {
                case "approve" -> intake.approve(opId);
                case "deny" -> intake.deny(opId);
                default -> throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
            };
            return new UiResult(presentJob(result), Map.of("sshApproval", baseCardMeta(opId.value(), null, true)));
        });
    }

    private CallToolResult handleUiUploadBegin(CallToolRequest request) {
        return formatter.executeUi(() -> {
            requireUiInteractiveEnabled();
            OwnerId callerOwner = resolveCallerOwner();
            Map<String, Object> args = safeArgs(request);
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
            String ticket = requireString(args, "ticket");
            String remotePathRaw = requireString(transfer, "remotePath");
            boolean elevate = Boolean.TRUE.equals(transfer.get("elevate"));
            boolean overwrite = Boolean.TRUE.equals(transfer.get("overwrite"));
            String targetName = transfer.get("target") instanceof String s && !s.isBlank() ? s : null;
            String subject = transferSubject("upload", remotePathRaw, elevate, overwrite, targetName);
            if (!ticketSigner.verifyCardTicket(ticket, "transfer", subject)) {
                throw new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED);
            }
            String fileNameRaw = requireString(args, "fileName");
            long size = requireExactLong(args, "size", 0L, UploadInput.MAX_BYTES);
            String sha256Hex = requireString(args, "sha256");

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
            if (begun instanceof DirectTransferService.DirectBegin.Refused refused) {
                throw new ArtifactRefusedException(refused.refusal());
            }
            ArtifactRecord created = ((DirectTransferService.DirectBegin.Begun) begun).artifact();
            String uploadTicket = ticketSigner.signCardTicket("upload", created.id().value(), CARD_TICKET_TTL);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("transferId", created.id().value());
            payload.put("received", 0);
            return new UiResult(payload, Map.of("sshApproval", Map.of("uploadTicket", uploadTicket)));
        });
    }

    private CallToolResult handleUiUploadChunk(CallToolRequest request) {
        return formatter.executeUi(() -> {
            requireUiInteractiveEnabled();
            OwnerId callerOwner = resolveCallerOwner();
            Map<String, Object> args = safeArgs(request);
            ArtifactId id = new ArtifactId(requireString(args, "id"));
            String ticket = requireString(args, "ticket");
            if (!ticketSigner.verifyCardTicket(ticket, "upload", id.value())) {
                throw new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED);
            }
            int sequence = requireExactInt(args, "sequence", 0, Integer.MAX_VALUE);
            byte[] decoded = chunkCodec.decodeCanonicalChunk(requireString(args, "data"));
            ArtifactRecord updated = directTransfers.appendChunk(id, sequence, decoded, null, UploadProtocol.MCP_JSON_V1, callerOwner);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("sequence", sequence);
            payload.put("received", updated.receivedBytes());
            return new UiResult(payload, Map.of());
        });
    }

    private CallToolResult handleUiUploadFinish(CallToolRequest request) {
        return formatter.executeUi(() -> {
            requireUiInteractiveEnabled();
            OwnerId callerOwner = resolveCallerOwner();
            Map<String, Object> args = safeArgs(request);
            ArtifactId id = new ArtifactId(requireString(args, "id"));
            String ticket = requireString(args, "ticket");
            if (!ticketSigner.verifyCardTicket(ticket, "upload", id.value())) {
                throw new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED);
            }
            Operation op = directTransfers.finishUpload(id, callerOwner, true);
            String opTicket = op.state() == OperationState.PENDING
                ? ticketSigner.signCardTicket(SCOPE_DECIDE, op.id().value(), CARD_TICKET_TTL)
                : null;
            Map<String, Object> cardMeta = baseCardMeta(op.id().value(), opTicket, true);
            if (opTicket != null) {
                cardMeta.put("decisionTicket", opTicket);
            }
            return new UiResult(presentJob(op), Map.of("sshApproval", cardMeta));
        });
    }

    private CallToolResult handleUiDownloadLink(CallToolRequest request) {
        return formatter.executeUi(() -> {
            requireUiInteractiveEnabled();
            OwnerId callerOwner = resolveCallerOwner();
            Map<String, Object> args = safeArgs(request);
            OperationId opId = new OperationId(requireString(args, "id"));
            String ticket = requireString(args, "ticket");
            if (!ticketSigner.verifyCardTicket(ticket, SCOPE_DOWNLOAD, opId.value())) {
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
            String nonce = sha256.hex().substring(0, 32);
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
            String origin = securitySettings != null && !securitySettings.adminOrigin().isBlank()
                ? securitySettings.adminOrigin() : "https://127.0.0.1:39125";
            String downloadUrl = origin + "/downloads/" + opId.value() + "/" + nonce + "?ticket=" + dlTicket;
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("ready", true);
            payload.put("fileName", rec.spec().fileName().value());
            return new UiResult(payload, Map.of("sshApproval", Map.of("downloadUrl", downloadUrl, "fileName", rec.spec().fileName().value())));
        });
    }

    private CallToolResult handleUiReadCommandOutput(CallToolRequest request) {
        return formatter.executeUi(() -> {
            requireUiInteractiveEnabled();
            OwnerId callerOwner = resolveCallerOwner();
            Map<String, Object> args = safeArgs(request);
            OperationId opId = new OperationId(requireString(args, "id"));
            String outputId = requireString(args, "outputId");
            String ticket = requireString(args, "ticket");
            if (!ticketSigner.verifyCardTicket(ticket, SCOPE_OUTPUT, opId.value())) {
                throw new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED);
            }
            Operation op = journal.find(opId).orElseThrow(() -> new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND));
            if (!callerOwner.equals(op.owner())) {
                throw new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND);
            }
            var presented = presenter.presentOperation(op, false, null);
            if (presented == null || presented.output() == null || !outputId.equals(presented.output().id())) {
                throw new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED);
            }
            long offsetBytes = optionalExactLong(args, "offsetBytes", 0L, Long.MAX_VALUE, 0L);
            int maxBytes = optionalExactInt(args, "maxBytes", 4, OperationViewPresenter.OUTPUT_PAGE_BYTES, OperationViewPresenter.OUTPUT_PAGE_BYTES);
            OutputFormat format = "json".equals(args.get("format")) ? OutputFormat.JSON : OutputFormat.TEXT;
            OutputPage page = presenter.readAdminOutputPage(op.id(), offsetBytes, maxBytes, format);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("outputId", outputId);
            payload.put("bytes", page.bytes());
            payload.put("nextOffset", page.nextCursor());
            payload.put("eof", page.eof());
            return new UiResult(payload, Map.of("sshOutput", Map.of("text", page.text())));
        });
    }

    private Map<String, Object> presentJob(Operation op) {
        Map<String, Object> job = new LinkedHashMap<>();
        job.put("id", op.id().value());
        Map<String, Object> operationDetail = new LinkedHashMap<>();
        String kind;
        String commandText = "";
        switch (op.input()) {
            case CommandInput cmd -> {
                kind = "command";
                commandText = cmd.command().value();
                operationDetail.put("kind", "command");
                operationDetail.put("command", commandText);
            }
            case SourceInput src -> {
                kind = "command";
                commandText = src.launcher().value();
                operationDetail.put("kind", "command");
                operationDetail.put("command", commandText);
            }
            case UploadInput up -> {
                kind = "upload";
                operationDetail.put("kind", "upload");
                operationDetail.put("artifactId", up.artifactId().value());
                operationDetail.put("remotePath", up.remotePath().value());
                operationDetail.put("fileName", up.fileName().value());
                operationDetail.put("size", up.sizeBytes());
                operationDetail.put("sha256", up.sha256().hex());
                operationDetail.put("overwrite", up.overwrite() == OverwriteMode.REPLACE);
                operationDetail.put("elevate", up.elevation() == Elevation.SUDO);
            }
            case DownloadInput dl -> {
                kind = "download";
                operationDetail.put("kind", "download");
                operationDetail.put("remotePath", dl.remotePath().value());
                operationDetail.put("elevate", dl.elevation() == Elevation.SUDO);
            }
            default -> {
                kind = "command";
                operationDetail.put("kind", "command");
                operationDetail.put("command", "");
            }
        }
        job.put("kind", kind);
        job.put("operation", operationDetail);
        job.put("command", commandText);
        job.put("profile", op.profile().value());
        job.put("commandClass", kind);
        job.put("target", op.targetId().value());
        job.put("state", op.state().wire());
        if (op.approvalMode() != io.github.jaeseongs95.opermand.domain.operation.ApprovalMode.NOT_DECIDED) {
            job.put("approvalMode", op.approvalMode().wire());
        }
        job.put("createdAt", op.createdAt().toEpochMilli());
        long expiresAt = op.expiry() instanceof Deadline.At at
            ? at.instant().toEpochMilli()
            : op.createdAt().plus(Duration.ofMinutes(15)).toEpochMilli();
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

    private static String transferSubject(String direction, String remotePath, boolean elevate, boolean overwrite, String target) {
        return direction + ":" + (target == null ? "" : target) + ":" + remotePath + ":" + elevate + ":" + overwrite;
    }

    private boolean isUiInteractiveEnabled() {
        return callerIsHumanOwner()
            && securitySettings != null
            && securitySettings.uiEnabled()
            && (maintenanceStore == null || !maintenanceStore.occupied());
    }

    private static boolean callerIsHumanOwner() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated()) {
            return false;
        }
        return auth.getAuthorities().stream()
            .anyMatch(a -> BearerTokenAuthenticationProvider.ROLE_OWNER.equals(a.getAuthority()));
    }

    private static OwnerId resolveCallerOwner() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated()) {
            Object principal = auth.getPrincipal();
            if (principal instanceof OwnerId ownerId) {
                return ownerId;
            }
            if (principal instanceof AdminPrincipal adminPrincipal) {
                return new OwnerId(adminPrincipal.ownerIdentity());
            }
        }
        return UI_OWNER;
    }

    private static long requireExactLong(Map<String, Object> args, String key, long min, long max) {
        Object raw = args.get(key);
        long value = switch (raw) {
            case Integer i -> i.longValue();
            case Long l -> l;
            case Short s -> s.longValue();
            case Byte b -> b.longValue();
            case BigInteger bi -> {
                if (bi.compareTo(BigInteger.valueOf(min)) < 0 || bi.compareTo(BigInteger.valueOf(max)) > 0) {
                    throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
                }
                yield bi.longValueExact();
            }
            default -> throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
        };
        if (value < min || value > max) {
            throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
        }
        return value;
    }

    private static int requireExactInt(Map<String, Object> args, String key, int min, int max) {
        long val = requireExactLong(args, key, min, max);
        return (int) val;
    }

    private static long optionalExactLong(Map<String, Object> args, String key, long min, long max, long fallback) {
        if (!args.containsKey(key) || args.get(key) == null) {
            return fallback;
        }
        return requireExactLong(args, key, min, max);
    }

    private static int optionalExactInt(Map<String, Object> args, String key, int min, int max, int fallback) {
        if (!args.containsKey(key) || args.get(key) == null) {
            return fallback;
        }
        return requireExactInt(args, key, min, max);
    }

    private void requireUiInteractiveEnabled() {
        if (!isUiInteractiveEnabled()) {
            throw new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED);
        }
    }

    private static String ticketScopeForApproval(Operation op) {
        if (op.state() == OperationState.PENDING) {
            return SCOPE_DECIDE;
        }
        if (op.kind() == OperationKind.DOWNLOAD && op.state() == OperationState.COMPLETED) {
            return SCOPE_DOWNLOAD;
        }
        if (op.kind() == OperationKind.COMMAND || op.kind() == OperationKind.SOURCE) {
            return SCOPE_OUTPUT;
        }
        return null;
    }

    private static String ticketFieldForScope(String scope) {
        return switch (scope) {
            case SCOPE_DECIDE -> "decisionTicket";
            case SCOPE_DOWNLOAD -> "downloadTicket";
            default -> "outputTicket";
        };
    }

    private Map<String, Object> baseCardMeta(String subject, String ticket, boolean uiEnabled) {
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

    private static Map<String, Object> safeArgs(CallToolRequest request) {
        return request != null && request.arguments() != null ? request.arguments() : Map.of();
    }

    private static String requireString(Map<String, Object> args, String key) {
        Object val = args.get(key);
        if (!(val instanceof String s) || s.isEmpty()) {
            throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
        }
        return s;
    }

    @FunctionalInterface
    private interface UiCall {
        CallToolResult handle(CallToolRequest request);
    }
}
