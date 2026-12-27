package io.github.jaeseongs95.opermand.web.admin;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import io.github.jaeseongs95.opermand.app.device.DeviceTokenRevocationResult;
import io.github.jaeseongs95.opermand.app.device.DeviceTokenService;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenId;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenSummary;
import io.github.jaeseongs95.opermand.domain.device.IssuedDeviceToken;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.web.error.AdminApiErrorCode;
import io.github.jaeseongs95.opermand.web.presentation.AdminApiException;

/**
 * {@code GET /api/devices}, {@code POST /api/devices}, and {@code POST /api/devices/{id}/revoke}
 *.
 * Raw secrets appear only once in the {@code 201 Created} issuance response; listings never expose secrets or digests.
 */
@RestController
public class DeviceTokenAdminController {

    private static final int MAX_BODY_BYTES = 4096;

    private final DeviceTokenService deviceTokens;
    private final AdminRequestHelper helper;

    public DeviceTokenAdminController(DeviceTokenService deviceTokens, AdminRequestHelper helper) {
        this.deviceTokens = Objects.requireNonNull(deviceTokens, "deviceTokens");
        this.helper = Objects.requireNonNull(helper, "helper");
    }

    @GetMapping("/api/devices")
    public DeviceListResponse listDevices() {
        List<DeviceSummaryView> devices = deviceTokens.list().stream()
            .map(DeviceTokenAdminController::toSummaryView)
            .toList();
        return new DeviceListResponse(devices);
    }

    @PostMapping("/api/devices")
    public ResponseEntity<IssuedDeviceResponse> issueDevice(HttpServletRequest request, Authentication authentication) {
        helper.requireNoQueryString(request, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        helper.requireStepUp(request, authentication);
        helper.requireContentTypeAndEncoding(request, "application/json", false, AdminApiErrorCode.JSON_REQUIRED.wireCode());
        JsonNode body = helper.readJsonObject(
            request,
            MAX_BODY_BYTES,
            OperationErrorCode.OPERATION_TOO_LARGE.name(),
            AdminApiErrorCode.INVALID_JSON.wireCode()
        );
        helper.reverifyPrincipal(request, authentication, AdminApiErrorCode.OWNER_REAUTH_REQUIRED.wireCode());
        helper.requireExactOrAllowedKeys(body, Set.of("name"), Set.of(), RequestErrorCode.INVALID_OPERATION_INPUT.name());
        JsonNode nameNode = body.get("name");
        if (nameNode == null || !nameNode.isString() || nameNode.asString().isBlank()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
        String actor = helper.requirePrincipal(authentication).getName();
        IssuedDeviceToken issued;
        try {
            issued = deviceTokens.issue(nameNode.asString(), actor);
        } catch (IllegalArgumentException ex) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name(), ex);
        }
        IssuedDeviceResponse response = new IssuedDeviceResponse(
            issued.id().value(),
            issued.name(),
            issued.createdAt().toEpochMilli(),
            issued.token()
        );
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    @PostMapping("/api/devices/{id:[A-Za-z0-9_-]{22}}/revoke")
    public RevokedDeviceResponse revokeDevice(HttpServletRequest request, @PathVariable("id") String id, Authentication authentication) {
        helper.requireNoQueryString(request, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        helper.requireStepUp(request, authentication);
        String actor = helper.requirePrincipal(authentication).getName();
        DeviceTokenRevocationResult result = deviceTokens.revoke(new DeviceTokenId(id), actor);
        return switch (result) {
            case DeviceTokenRevocationResult.Revoked revoked -> new RevokedDeviceResponse(
                revoked.id().value(),
                revoked.revokedAt().toEpochMilli()
            );
            case DeviceTokenRevocationResult.NotFound ignored -> throw new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND);
        };
    }

    private static DeviceSummaryView toSummaryView(DeviceTokenSummary summary) {
        Instant revokedAt = summary.revokedAt();
        return new DeviceSummaryView(
            summary.id().value(),
            summary.name(),
            summary.createdAt().toEpochMilli(),
            revokedAt != null ? revokedAt.toEpochMilli() : null
        );
    }

    public record DeviceSummaryView(String id, String name, long createdAt, Long revokedAt) {
    }

    public record DeviceListResponse(List<DeviceSummaryView> devices) {
    }

    public record IssuedDeviceResponse(String id, String name, long createdAt, String token) {
    }

    public record RevokedDeviceResponse(String id, long revokedAt) {
    }
}
