package io.github.jaeseongs95.opermand.web.admin;

import java.io.IOException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactDestination;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRecord;
import io.github.jaeseongs95.opermand.app.artifact.BindingKind;
import io.github.jaeseongs95.opermand.app.artifact.ChunkDigest;
import io.github.jaeseongs95.opermand.app.artifact.ContentDigest;
import io.github.jaeseongs95.opermand.app.file.DirectTransferService;
import io.github.jaeseongs95.opermand.app.operation.OperationIntake;
import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.file.FileBinding;
import io.github.jaeseongs95.opermand.domain.file.FileName;
import io.github.jaeseongs95.opermand.domain.file.FileTargetBinding;
import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.operation.ConflictKey;
import io.github.jaeseongs95.opermand.domain.operation.Deadline;
import io.github.jaeseongs95.opermand.domain.operation.DownloadInput;
import io.github.jaeseongs95.opermand.domain.operation.Elevation;
import io.github.jaeseongs95.opermand.domain.operation.NewOperation;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OverwriteMode;
import io.github.jaeseongs95.opermand.domain.operation.UploadProtocol;
import io.github.jaeseongs95.opermand.domain.path.RemotePath;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.web.error.AdminApiErrorCode;
import io.github.jaeseongs95.opermand.web.presentation.AdminApiException;
import io.github.jaeseongs95.opermand.web.presentation.AdminOperationView;
import io.github.jaeseongs95.opermand.web.presentation.ArtifactRefusedException;
import io.github.jaeseongs95.opermand.web.presentation.OperationViewPresenter;
import io.github.jaeseongs95.opermand.web.security.UiTicketSigner;
import io.github.jaeseongs95.opermand.web.security.WebLayerErrorCode;

/**
 * Direct target-bound upload, download request, and one-time download link endpoints
 * ({@code auth30: owner-or-device}, {@code /api/files/uploads*}, {@code /api/files/downloads}, {@code /api/{id}/download}).
 */
@RestController
public class FileTransferAdminController {

    private static final int MAX_CONTROL_BODY_BYTES = 8192;
    private static final int MAX_BASE64_LENGTH = 349_528;
    private static final int MAX_CHUNK_BODY_BYTES = MAX_BASE64_LENGTH + 512;
    private static final HexFormat HEX = HexFormat.of();

    private final DirectTransferService directTransfer;
    private final OperationIntake intake;
    private final Digester digester;
    private final UiTicketSigner ticketSigner;
    private final OperationViewPresenter presenter;
    private final AdminRequestHelper helper;
    private final SecureRandom secureRandom = new SecureRandom();

    public FileTransferAdminController(
        DirectTransferService directTransfer,
        OperationIntake intake,
        Digester digester,
        UiTicketSigner ticketSigner,
        OperationViewPresenter presenter,
        AdminRequestHelper helper
    ) {
        this.directTransfer = Objects.requireNonNull(directTransfer, "directTransfer");
        this.intake = Objects.requireNonNull(intake, "intake");
        this.digester = Objects.requireNonNull(digester, "digester");
        this.ticketSigner = Objects.requireNonNull(ticketSigner, "ticketSigner");
        this.presenter = Objects.requireNonNull(presenter, "presenter");
        this.helper = Objects.requireNonNull(helper, "helper");
    }

    @PostMapping("/api/files/uploads")
    public UploadBeginResponse beginUpload(HttpServletRequest request, Authentication authentication) {
        helper.requireNoQueryString(request, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        helper.requireContentTypeAndEncoding(request, "application/json", true, AdminApiErrorCode.JSON_REQUIRED.wireCode());
        JsonNode body = helper.readJsonObject(
            request,
            MAX_CONTROL_BODY_BYTES,
            ArtifactErrorCode.FILE_TOO_LARGE.name(),
            AdminApiErrorCode.INVALID_JSON.wireCode()
        );
        helper.reverifyPrincipal(request, authentication, WebLayerErrorCode.UNAUTHENTICATED.name());
        helper.requireExactOrAllowedKeys(
            body,
            Set.of("fileName", "size", "sha256", "remotePath"),
            Set.of("target", "overwrite", "elevate", "expectedTargetRevision"),
            RequestErrorCode.INVALID_OPERATION_INPUT.name()
        );
        String rawFileName = requireString(body, "fileName");
        long size = requireNonNegativeLong(body, "size");
        String rawSha = requireString(body, "sha256");
        String rawRemotePath = requireString(body, "remotePath");
        String rawTarget = optionalString(body, "target");
        String expectedRevision = optionalString(body, "expectedTargetRevision");
        boolean overwrite = optionalBoolean(body, "overwrite", false);
        boolean elevate = optionalBoolean(body, "elevate", false);

        ResolvedTarget target = helper.resolveTarget(rawTarget, expectedRevision);
        RemotePath remotePath = directTransfer.parseRemotePath(target, rawRemotePath);
        FileName fileName = parseFileName(rawFileName);
        Digest sha256 = parseSha256(rawSha);

        DirectTransferService.DirectBegin result = directTransfer.beginUpload(
            helper.ownerIdOf(authentication),
            null,
            target.target().id(),
            target.revision(),
            remotePath,
            fileName,
            size,
            sha256,
            overwrite ? OverwriteMode.REPLACE : OverwriteMode.FAIL_IF_EXISTS,
            elevate ? Elevation.SUDO : Elevation.NONE,
            UploadProtocol.UNSPECIFIED
        );
        if (result instanceof DirectTransferService.DirectBegin.Refused refused) {
            throw new ArtifactRefusedException(refused.refusal());
        }
        ArtifactRecord artifact = ((DirectTransferService.DirectBegin.Begun) result).artifact();
        boolean bound = artifact.spec().destination() instanceof ArtifactDestination.Assigned a && a.binding() == BindingKind.BOUND;
        return new UploadBeginResponse(
            artifact.id().value(),
            artifact.receivedBytes(),
            artifact.chunkCount(),
            bound ? target.target().id().value() : null,
            bound ? target.revision().hex() : null
        );
    }

    @GetMapping("/api/files/uploads/{id:[a-f0-9]{48}}")
    public UploadStatusResponse getUploadStatus(@PathVariable("id") String id, HttpServletRequest request, Authentication authentication) {
        helper.requireNoQueryString(request, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        DirectTransferService.TransferStatusView view = directTransfer.status(new ArtifactId(id), helper.deviceOwnerOrNull(authentication));
        if (view.operation() != null) {
            return new UploadStatusResponse(presenter.presentAdminOperationView(view.operation(), false, null), null);
        }
        ArtifactRecord r = view.artifact();
        ArtifactDestination.Assigned assigned = r.spec().destination() instanceof ArtifactDestination.Assigned a ? a : null;
        String sha = r.content() instanceof ContentDigest.Sealed s
            ? s.sha256().hex()
            : (r.spec().expectedSha256() != null ? r.spec().expectedSha256().hex() : null);
        String state = view.expired() ? "expired" : r.state().name().toLowerCase(java.util.Locale.ROOT);
        UploadTransferDetail detail = new UploadTransferDetail(
            r.id().value(),
            state,
            r.receivedBytes(),
            r.chunkCount(),
            r.expiresAt().toEpochMilli(),
            r.spec().fileName().value(),
            r.spec().sizeBytes(),
            sha,
            assigned != null ? assigned.path().value() : null,
            r.spec().overwrite() == OverwriteMode.REPLACE,
            r.spec().elevation() == Elevation.SUDO,
            assigned != null ? assigned.targetId().value() : null,
            assigned != null ? assigned.targetRevision().hex() : null,
            assigned != null && assigned.binding() == BindingKind.BOUND
        );
        return new UploadStatusResponse(null, detail);
    }

    @PostMapping("/api/files/uploads/{id:[a-f0-9]{48}}/chunks")
    public UploadChunkAckResponse appendUploadChunk(@PathVariable("id") String id, HttpServletRequest request, Authentication authentication) {
        helper.requireNoQueryString(request, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        helper.requireContentTypeAndEncoding(request, "application/json", true, AdminApiErrorCode.JSON_REQUIRED.wireCode());
        JsonNode body = helper.readJsonObject(
            request,
            MAX_CHUNK_BODY_BYTES,
            ArtifactErrorCode.FILE_TOO_LARGE.name(),
            AdminApiErrorCode.INVALID_JSON.wireCode()
        );
        helper.reverifyPrincipal(request, authentication, WebLayerErrorCode.UNAUTHENTICATED.name());
        helper.requireExactOrAllowedKeys(body, Set.of("sequence", "data"), Set.of(), ArtifactErrorCode.INVALID_ARTIFACT_CHUNK.name());
        JsonNode seqNode = body.get("sequence");
        if (seqNode == null || !seqNode.isIntegralNumber()) {
            throw new RequestRefusedException(ArtifactErrorCode.INVALID_ARTIFACT_CHUNK);
        }
        long seqLong = seqNode.longValue();
        if (seqLong < 0 || seqLong > Integer.MAX_VALUE) {
            throw new RequestRefusedException(ArtifactErrorCode.INVALID_ARTIFACT_CHUNK);
        }
        String b64 = requireString(body, "data");
        byte[] decoded = decodeCanonicalChunkBase64(b64);
        ArtifactRecord updated = directTransfer.appendChunk(
            new ArtifactId(id),
            (int) seqLong,
            decoded,
            null,
            UploadProtocol.UNSPECIFIED,
            helper.deviceOwnerOrNull(authentication)
        );
        return new UploadChunkAckResponse(updated.chunkCount(), updated.receivedBytes());
    }

    @PostMapping("/api/files/uploads/{id:[a-f0-9]{48}}/finish")
    public AdminOperationView finishUpload(@PathVariable("id") String id, HttpServletRequest request, Authentication authentication) {
        helper.requireNoQueryString(request, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        helper.requireContentTypeAndEncoding(request, "application/json", true, AdminApiErrorCode.JSON_REQUIRED.wireCode());
        JsonNode body = helper.readJsonObject(
            request,
            MAX_CONTROL_BODY_BYTES,
            ArtifactErrorCode.FILE_TOO_LARGE.name(),
            AdminApiErrorCode.INVALID_JSON.wireCode()
        );
        helper.reverifyPrincipal(request, authentication, WebLayerErrorCode.UNAUTHENTICATED.name());
        helper.requireExactOrAllowedKeys(body, Set.of(), Set.of(), RequestErrorCode.INVALID_OPERATION_INPUT.name());
        OwnerId owner = helper.ownerIdOf(authentication);
        boolean enforceOwner = helper.deviceOwnerOrNull(authentication) != null;
        Operation submitted = directTransfer.finishUpload(new ArtifactId(id), owner, enforceOwner);
        return presenter.presentAdminOperationView(submitted, false, null);
    }

    @PostMapping("/api/files/downloads")
    public AdminOperationView requestDownload(HttpServletRequest request, Authentication authentication) {
        helper.requireNoQueryString(request, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        helper.requireContentTypeAndEncoding(request, "application/json", true, AdminApiErrorCode.JSON_REQUIRED.wireCode());
        JsonNode body = helper.readJsonObject(
            request,
            MAX_CONTROL_BODY_BYTES,
            ArtifactErrorCode.FILE_TOO_LARGE.name(),
            AdminApiErrorCode.INVALID_JSON.wireCode()
        );
        helper.reverifyPrincipal(request, authentication, WebLayerErrorCode.UNAUTHENTICATED.name());
        helper.requireExactOrAllowedKeys(
            body,
            Set.of("remotePath"),
            Set.of("target", "elevate", "expectedTargetRevision"),
            RequestErrorCode.INVALID_OPERATION_INPUT.name()
        );
        String rawRemotePath = requireString(body, "remotePath");
        String rawTarget = optionalString(body, "target");
        String expectedRevision = optionalString(body, "expectedTargetRevision");
        boolean elevate = optionalBoolean(body, "elevate", false);

        ResolvedTarget target = helper.resolveTarget(rawTarget, expectedRevision);
        RemotePath remotePath = directTransfer.parseRemotePath(target, rawRemotePath);
        Elevation elevation = elevate ? Elevation.SUDO : Elevation.NONE;
        DownloadInput input = new DownloadInput(
            remotePath,
            elevation,
            new FileBinding.Bound(new FileTargetBinding(target.target().id(), target.revision())),
            new Utf8Text(""),
            new Utf8Text("")
        );
        OwnerId deviceOwner = helper.deviceOwnerOrNull(authentication);
        OwnerId owner = deviceOwner != null ? deviceOwner : new OwnerId("admin:owner");
        RequestKey key = new RequestKey("dl_" + UUID.randomUUID().toString().replace("-", ""));
        NewOperation spec = NewOperation.of(
            digester,
            key,
            owner,
            target.target().id(),
            target.revision(),
            target.target().writeProfile(),
            input,
            new ConflictKey.None(),
            new Deadline.None()
        );
        Operation submitted = intake.submit(spec);
        return presenter.presentAdminOperationView(submitted, false, null);
    }

    @PostMapping("/api/{id:[a-f0-9]{48}}/download")
    public DownloadLinkResponse createDownloadLink(@PathVariable("id") String id, Authentication authentication) {
        OperationId opId = new OperationId(id);
        ArtifactRecord artifact;
        Digest sha256;
        try (DirectTransferService.VerifiedDownload verified = directTransfer.requireVerifiedDownload(opId, helper.deviceOwnerOrNull(authentication))) {
            artifact = verified.artifact();
            sha256 = verified.sha256();
        } catch (IOException ex) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_READ_UNAVAILABLE, ex);
        }
        if (!(artifact.spec().destination() instanceof ArtifactDestination.Assigned assigned)) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_NOT_READY);
        }
        byte[] nonceBytes = new byte[16];
        secureRandom.nextBytes(nonceBytes);
        String nonce = HEX.formatHex(nonceBytes);
        String ticket = ticketSigner.signDownloadTicket(
            artifact.id().value(),
            sha256.hex(),
            nonce,
            assigned.targetId().value(),
            assigned.targetRevision().hex(),
            artifact.expiresAt()
        );
        return new DownloadLinkResponse("/downloads/" + id + "/" + nonce + "?ticket=" + ticket);
    }

    private static byte[] decodeCanonicalChunkBase64(String b64) {
        if (b64.isEmpty() || b64.length() > MAX_BASE64_LENGTH || (b64.length() % 4) != 0) {
            throw new RequestRefusedException(ArtifactErrorCode.INVALID_ARTIFACT_CHUNK);
        }
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(b64);
        } catch (IllegalArgumentException ex) {
            throw new RequestRefusedException(ArtifactErrorCode.INVALID_ARTIFACT_CHUNK, ex);
        }
        if (decoded.length < 1 || decoded.length > ChunkDigest.MAX_CHUNK_BYTES) {
            throw new RequestRefusedException(ArtifactErrorCode.INVALID_ARTIFACT_CHUNK);
        }
        if (!Base64.getEncoder().encodeToString(decoded).equals(b64)) {
            throw new RequestRefusedException(ArtifactErrorCode.INVALID_ARTIFACT_CHUNK);
        }
        return decoded;
    }

    private static FileName parseFileName(String raw) {
        try {
            return new FileName(raw);
        } catch (IllegalArgumentException ex) {
            throw new RequestRefusedException(ArtifactErrorCode.INVALID_FILE_NAME, ex);
        }
    }

    private static Digest parseSha256(String raw) {
        try {
            return new Digest(raw);
        } catch (IllegalArgumentException ex) {
            throw new RequestRefusedException(ArtifactErrorCode.INVALID_FILE_HASH, ex);
        }
    }

    private static String requireString(JsonNode obj, String field) {
        JsonNode node = obj.get(field);
        if (node == null || !node.isString()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
        return node.asString();
    }

    private static String optionalString(JsonNode obj, String field) {
        if (!obj.has(field)) {
            return null;
        }
        JsonNode node = obj.get(field);
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isString()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
        return node.asString();
    }

    private static boolean optionalBoolean(JsonNode obj, String field, boolean defaultValue) {
        if (!obj.has(field) || obj.get(field).isNull()) {
            return defaultValue;
        }
        JsonNode node = obj.get(field);
        if (!node.isBoolean()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, ArtifactErrorCode.INVALID_FILE_FLAG.name());
        }
        return node.booleanValue();
    }

    private static long requireNonNegativeLong(JsonNode obj, String field) {
        JsonNode node = obj.get(field);
        if (node == null || !node.isIntegralNumber() || node.longValue() < 0) {
            throw new RequestRefusedException(ArtifactErrorCode.INVALID_FILE_SIZE);
        }
        return node.longValue();
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record UploadBeginResponse(String transferId, long received, int sequence, String targetId, String targetRevision) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record UploadTransferDetail(
        String id,
        String state,
        long received,
        int sequence,
        long expiresAt,
        String fileName,
        long size,
        String sha256,
        String remotePath,
        boolean overwrite,
        boolean elevate,
        String targetId,
        String targetRevision,
        boolean fileTargetBound
    ) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record UploadStatusResponse(AdminOperationView job, UploadTransferDetail transfer) {
    }

    public record UploadChunkAckResponse(int sequence, long received) {
    }

    public record DownloadLinkResponse(String downloadUrl) {
    }
}
