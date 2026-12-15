package io.github.jaeseongs95.opermand.web.admin;

import java.util.Objects;
import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactRecord;
import io.github.jaeseongs95.opermand.app.artifact.ChunkDigest;
import io.github.jaeseongs95.opermand.app.file.StagedBegin;
import io.github.jaeseongs95.opermand.app.file.StagedFileService;
import io.github.jaeseongs95.opermand.app.file.StagedFileView;
import io.github.jaeseongs95.opermand.domain.contract.StagedFile;
import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.file.FileName;
import io.github.jaeseongs95.opermand.domain.id.ArtifactUuid;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.web.error.AdminApiErrorCode;
import io.github.jaeseongs95.opermand.web.presentation.AdminApiException;
import io.github.jaeseongs95.opermand.web.presentation.ArtifactRefusedException;
import io.github.jaeseongs95.opermand.web.presentation.OperationViewPresenter;

/**
 * Staged opaque artifact upload endpoints ({@code auth30: owner-or-device}, stage 4 design B-2a, decision L-1):
 * {@code POST /api/artifacts}, {@code GET /api/artifacts/{uuid}}, {@code PUT /api/artifacts/{uuid}/chunks/{seq}},
 * and {@code POST /api/artifacts/{uuid}/complete}.
 *
 * <p>Reads the full bounded request body BEFORE re-verifying the caller's principal so a device token revoked
 * mid-upload fails closed with 401 {@code ARTIFACT_AUTHORIZATION_CHANGED}.
 */
@RestController
public class StagedFileAdminController {

    private static final int MAX_CONTROL_BODY_BYTES = 8192;
    private static final String CHUNK_SHA_HEADER = "X-Chunk-Sha256";
    private static final String UUID_V4 = "[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}";

    private final StagedFileService stagedFiles;
    private final OperationViewPresenter presenter;
    private final AdminRequestHelper helper;

    public StagedFileAdminController(StagedFileService stagedFiles, OperationViewPresenter presenter, AdminRequestHelper helper) {
        this.stagedFiles = Objects.requireNonNull(stagedFiles, "stagedFiles");
        this.presenter = Objects.requireNonNull(presenter, "presenter");
        this.helper = Objects.requireNonNull(helper, "helper");
    }

    @PostMapping("/api/artifacts")
    public ArtifactUuidResponse createArtifact(HttpServletRequest request, Authentication authentication) {
        helper.requireNoQueryString(request, AdminApiErrorCode.INVALID_ARTIFACT_ROUTE.wireCode());
        helper.requireContentTypeAndEncoding(request, "application/json", true, AdminApiErrorCode.UNSUPPORTED_ARTIFACT_CONTENT_TYPE.wireCode());
        JsonNode body = helper.readJsonObject(
            request,
            MAX_CONTROL_BODY_BYTES,
            AdminApiErrorCode.ARTIFACT_REQUEST_TOO_LARGE.wireCode(),
            AdminApiErrorCode.INVALID_JSON.wireCode()
        );
        helper.reverifyPrincipal(request, authentication, AdminApiErrorCode.ARTIFACT_AUTHORIZATION_CHANGED.wireCode());
        helper.requireExactOrAllowedKeys(
            body,
            Set.of("operationKey", "fileName", "size", "sha256"),
            Set.of(),
            AdminApiErrorCode.INVALID_ARTIFACT_FIELDS.wireCode()
        );

        String operationKey = requireString(body, "operationKey");
        FileName fileName = parseFileName(requireString(body, "fileName"));
        long size = requireSize(body);
        Digest sha256 = parseSha256(requireString(body, "sha256"));
        OwnerId owner = helper.ownerIdOf(authentication);

        StagedBegin begun = stagedFiles.begin(owner, operationKey, fileName, size, sha256);
        if (begun instanceof StagedBegin.Refused refused) {
            throw new ArtifactRefusedException(refused.refusal());
        }
        return new ArtifactUuidResponse(((StagedBegin.Begun) begun).uuid().text());
    }

    @GetMapping("/api/artifacts/{uuid:" + UUID_V4 + "}")
    public StagedFile statArtifact(@PathVariable("uuid") String uuid, HttpServletRequest request, Authentication authentication) {
        helper.requireNoQueryString(request, AdminApiErrorCode.INVALID_ARTIFACT_ROUTE.wireCode());
        OwnerId owner = helper.ownerIdOf(authentication);
        StagedFileView view = stagedFiles.stat(owner, ArtifactUuid.parse(uuid));
        return presenter.presentStagedFile(view);
    }

    @PutMapping("/api/artifacts/{uuid:" + UUID_V4 + "}/chunks/{seq:0|[1-9][0-9]*}")
    public StagedChunkAckResponse putChunk(
        @PathVariable("uuid") String uuid,
        @PathVariable("seq") String rawSeq,
        HttpServletRequest request,
        Authentication authentication
    ) {
        helper.requireNoQueryString(request, AdminApiErrorCode.INVALID_ARTIFACT_ROUTE.wireCode());
        helper.requireContentTypeAndEncoding(
            request,
            "application/octet-stream",
            true,
            AdminApiErrorCode.UNSUPPORTED_ARTIFACT_CONTENT_TYPE.wireCode()
        );
        byte[] bytes = helper.readBoundedBytes(request, ChunkDigest.MAX_CHUNK_BYTES, AdminApiErrorCode.ARTIFACT_REQUEST_TOO_LARGE.wireCode());
        helper.reverifyPrincipal(request, authentication, AdminApiErrorCode.ARTIFACT_AUTHORIZATION_CHANGED.wireCode());

        int seq = parseSequence(rawSeq);
        String chunkShaHeader = request.getHeader(CHUNK_SHA_HEADER);
        if (chunkShaHeader == null || !AdminRequestHelper.HEX64_PATTERN.matcher(chunkShaHeader).matches()) {
            throw new RequestRefusedException(ArtifactErrorCode.INVALID_ARTIFACT_CHUNK);
        }
        if (bytes.length < 1 || bytes.length > ChunkDigest.MAX_CHUNK_BYTES) {
            throw new RequestRefusedException(ArtifactErrorCode.INVALID_ARTIFACT_CHUNK);
        }
        OwnerId owner = helper.ownerIdOf(authentication);
        ArtifactUuid artifactUuid = ArtifactUuid.parse(uuid);
        stagedFiles.append(owner, artifactUuid, seq, bytes, new Digest(chunkShaHeader));
        ArtifactRecord updated = stagedFiles.stat(owner, artifactUuid).artifact();
        return new StagedChunkAckResponse(uuid, updated.chunkCount(), updated.receivedBytes());
    }

    @PostMapping("/api/artifacts/{uuid:" + UUID_V4 + "}/complete")
    public ArtifactUuidResponse completeArtifact(@PathVariable("uuid") String uuid, HttpServletRequest request, Authentication authentication) {
        helper.requireNoQueryString(request, AdminApiErrorCode.INVALID_ARTIFACT_ROUTE.wireCode());
        helper.requireContentTypeAndEncoding(request, "application/json", true, AdminApiErrorCode.UNSUPPORTED_ARTIFACT_CONTENT_TYPE.wireCode());
        JsonNode body = helper.readJsonObject(
            request,
            MAX_CONTROL_BODY_BYTES,
            AdminApiErrorCode.ARTIFACT_REQUEST_TOO_LARGE.wireCode(),
            AdminApiErrorCode.INVALID_JSON.wireCode()
        );
        helper.reverifyPrincipal(request, authentication, AdminApiErrorCode.ARTIFACT_AUTHORIZATION_CHANGED.wireCode());
        helper.requireExactOrAllowedKeys(body, Set.of(), Set.of(), AdminApiErrorCode.INVALID_ARTIFACT_FIELDS.wireCode());

        OwnerId owner = helper.ownerIdOf(authentication);
        stagedFiles.complete(owner, ArtifactUuid.parse(uuid));
        return new ArtifactUuidResponse(uuid);
    }

    private static int parseSequence(String rawSeq) {
        try {
            long parsed = Long.parseLong(rawSeq);
            if (parsed < 0 || parsed > Integer.MAX_VALUE) {
                throw new RequestRefusedException(ArtifactErrorCode.INVALID_ARTIFACT_CHUNK);
            }
            return (int) parsed;
        } catch (NumberFormatException ex) {
            throw new RequestRefusedException(ArtifactErrorCode.INVALID_ARTIFACT_CHUNK, ex);
        }
    }

    private static String requireString(JsonNode obj, String field) {
        JsonNode node = obj.get(field);
        if (node == null || !node.isString()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, AdminApiErrorCode.INVALID_ARTIFACT_FIELDS.wireCode());
        }
        return node.asString();
    }

    private static long requireSize(JsonNode obj) {
        long size = AdminRequestHelper.exactLong(obj.get("size"))
            .orElseThrow(() -> new RequestRefusedException(ArtifactErrorCode.INVALID_FILE_SIZE));
        if (size < 0) {
            throw new RequestRefusedException(ArtifactErrorCode.INVALID_FILE_SIZE);
        }
        return size;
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

    public record ArtifactUuidResponse(String uuid) {
    }

    public record StagedChunkAckResponse(String uuid, int sequence, long received) {
    }
}
