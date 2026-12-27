package io.github.jaeseongs95.opermand.web.admin.oauth;

import java.util.Map;
import java.util.Objects;
import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import io.github.jaeseongs95.opermand.app.oauth.OAuthControlService;
import io.github.jaeseongs95.opermand.app.oauth.OAuthControlService.ChangeResult;
import io.github.jaeseongs95.opermand.app.oauth.OAuthControlService.ControlRefusedException;
import io.github.jaeseongs95.opermand.app.oauth.OAuthControlService.ControlStatus;
import io.github.jaeseongs95.opermand.app.oauth.OAuthOperatingMode;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.web.admin.AdminRequestHelper;
import io.github.jaeseongs95.opermand.web.error.AdminApiErrorCode;
import io.github.jaeseongs95.opermand.web.presentation.AdminApiException;
import io.github.jaeseongs95.opermand.web.security.AdminPrincipal;

/**
 * Admin API for the OAuth operating state, its addresses, and the emergency and capacity actions.
 * Unlike the client, connection and key endpoints these work in every state, including OFF, because they are how
 * the owner turns OAuth on. Every endpoint requires an interactive browser owner session, and every change
 * requires step-up re-authentication and leaves an audit event.
 */
@RestController
public final class OAuthControlController {

    private static final int MAX_BODY_BYTES = 8_192;
    private static final String CONTENT_TYPE_JSON = "application/json";
    private static final String ERR_INVALID_INPUT = RequestErrorCode.INVALID_OPERATION_INPUT.name();
    private static final String ERR_JSON_REQUIRED = AdminApiErrorCode.JSON_REQUIRED.wireCode();
    private static final String ERR_TOO_LARGE = OperationErrorCode.OPERATION_TOO_LARGE.name();
    private static final String ERR_INVALID_JSON = AdminApiErrorCode.INVALID_JSON.wireCode();

    private static final String FIELD_MODE = "mode";
    private static final String FIELD_PUBLIC_URL = "publicUrl";
    private static final String FIELD_AUTHORIZATION_URL = "authorizationUrl";
    private static final String FIELD_ADMIN_MCP_RESOURCE_URL = "adminMcpResourceUrl";
    private static final String FIELD_REASON = "reason";
    private static final int MAX_URL_LENGTH = 1000;
    private static final Map<String, OAuthOperatingMode> WRITABLE_MODES = Map.of(
        OAuthOperatingMode.OFF.name(), OAuthOperatingMode.OFF,
        OAuthOperatingMode.PAUSED.name(), OAuthOperatingMode.PAUSED,
        OAuthOperatingMode.ON.name(), OAuthOperatingMode.ON
    );

    private final OAuthControlService controlService;
    private final AdminRequestHelper helper;

    public OAuthControlController(OAuthControlService controlService, AdminRequestHelper helper) {
        this.controlService = Objects.requireNonNull(controlService, "controlService");
        this.helper = Objects.requireNonNull(helper, "helper");
    }

    @GetMapping("/api/oauth/control")
    public ControlView getControl(HttpServletRequest request, Authentication authentication) {
        helper.requireBrowserOwnerSession(authentication);
        helper.requireNoQueryString(request, ERR_INVALID_INPUT);
        return toView(controlService.status());
    }

    @PutMapping("/api/oauth/control/mode")
    public ChangeView changeMode(HttpServletRequest request, Authentication authentication) {
        AdminPrincipal.OwnerSession principal = helper.requireBrowserOwnerSession(authentication);
        helper.requireNoQueryString(request, ERR_INVALID_INPUT);
        helper.requireStepUp(request, authentication);
        JsonNode body = readValidatedJsonBody(request, Set.of(FIELD_MODE), Set.of());
        helper.reverifyPrincipal(request, authentication, AdminApiErrorCode.OWNER_REAUTH_REQUIRED.wireCode());
        OAuthOperatingMode target = parseMode(body.get(FIELD_MODE));
        try {
            return toChangeView(controlService.changeMode(target, principal.ownerIdentity()));
        } catch (ControlRefusedException e) {
            throw refusal(e);
        }
    }

    @PutMapping("/api/oauth/control/urls")
    public ChangeView updateUrls(HttpServletRequest request, Authentication authentication) {
        AdminPrincipal.OwnerSession principal = helper.requireBrowserOwnerSession(authentication);
        helper.requireNoQueryString(request, ERR_INVALID_INPUT);
        helper.requireStepUp(request, authentication);
        JsonNode body = readValidatedJsonBody(
            request,
            Set.of(FIELD_PUBLIC_URL, FIELD_AUTHORIZATION_URL, FIELD_ADMIN_MCP_RESOURCE_URL),
            Set.of()
        );
        helper.reverifyPrincipal(request, authentication, AdminApiErrorCode.OWNER_REAUTH_REQUIRED.wireCode());
        String publicUrl = readUrl(body.get(FIELD_PUBLIC_URL));
        String authorizationUrl = readUrl(body.get(FIELD_AUTHORIZATION_URL));
        String resourceUrl = readUrl(body.get(FIELD_ADMIN_MCP_RESOURCE_URL));
        try {
            return toChangeView(controlService.updateUrls(publicUrl, authorizationUrl, resourceUrl, principal.ownerIdentity()));
        } catch (ControlRefusedException e) {
            throw refusal(e);
        }
    }

    @PostMapping("/api/oauth/control/revoke-all")
    public RevokeAllView revokeAll(HttpServletRequest request, Authentication authentication) {
        AdminPrincipal.OwnerSession principal = helper.requireBrowserOwnerSession(authentication);
        helper.requireNoQueryString(request, ERR_INVALID_INPUT);
        helper.requireStepUp(request, authentication);
        JsonNode body = readValidatedJsonBody(request, Set.of(FIELD_REASON), Set.of());
        helper.reverifyPrincipal(request, authentication, AdminApiErrorCode.OWNER_REAUTH_REQUIRED.wireCode());
        JsonNode reasonNode = body.get(FIELD_REASON);
        if (reasonNode == null || !reasonNode.isString()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, ERR_INVALID_INPUT);
        }
        try {
            int revoked = controlService.revokeAllConnections(reasonNode.asString(""), principal.ownerIdentity());
            return new RevokeAllView(revoked);
        } catch (ControlRefusedException e) {
            throw refusal(e);
        }
    }

    @PostMapping("/api/oauth/control/pending-consents/clear")
    public ClearPendingView clearPendingConsents(HttpServletRequest request, Authentication authentication) {
        AdminPrincipal.OwnerSession principal = helper.requireBrowserOwnerSession(authentication);
        helper.requireNoQueryString(request, ERR_INVALID_INPUT);
        helper.requireStepUp(request, authentication);
        return new ClearPendingView(controlService.clearPendingConsents(principal.ownerIdentity()));
    }

    @PostMapping("/api/oauth/control/dcr-clients/cleanup")
    public DcrCleanupView cleanupUnusedDcrClients(HttpServletRequest request, Authentication authentication) {
        AdminPrincipal.OwnerSession principal = helper.requireBrowserOwnerSession(authentication);
        helper.requireNoQueryString(request, ERR_INVALID_INPUT);
        helper.requireStepUp(request, authentication);
        return new DcrCleanupView(controlService.cleanupUnusedDcrClients(principal.ownerIdentity()));
    }

    private JsonNode readValidatedJsonBody(HttpServletRequest request, Set<String> requiredKeys, Set<String> optionalKeys) {
        helper.requireContentTypeAndEncoding(request, CONTENT_TYPE_JSON, false, ERR_JSON_REQUIRED);
        JsonNode body = helper.readJsonObject(request, MAX_BODY_BYTES, ERR_TOO_LARGE, ERR_INVALID_JSON);
        helper.requireExactOrAllowedKeys(body, requiredKeys, optionalKeys, ERR_INVALID_INPUT);
        return body;
    }

    private static OAuthOperatingMode parseMode(JsonNode node) {
        if (node == null || !node.isString()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, ERR_INVALID_INPUT);
        }
        OAuthOperatingMode parsed = WRITABLE_MODES.get(node.asString(""));
        if (parsed == null) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, ERR_INVALID_INPUT);
        }
        return parsed;
    }

    private static String readUrl(JsonNode node) {
        if (node == null || !node.isString()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, ERR_INVALID_INPUT);
        }
        String raw = node.asString("");
        if (Utf8Text.hasInvalidOrHiddenCharacters(raw)) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, AdminApiErrorCode.OAUTH_INVALID_URL.wireCode());
        }
        String value = raw.trim();
        if (value.length() > MAX_URL_LENGTH) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, AdminApiErrorCode.OAUTH_INVALID_URL.wireCode());
        }
        return value;
    }

    static AdminApiException refusal(ControlRefusedException e) {
        return switch (e.refusal()) {
            case FORCED_OFF -> new AdminApiException(HttpStatus.CONFLICT, AdminApiErrorCode.OAUTH_FORCED_OFF.wireCode(), e);
            case URLS_LOCKED -> new AdminApiException(HttpStatus.CONFLICT, AdminApiErrorCode.OAUTH_URLS_LOCKED.wireCode(), e);
            case INVALID_URL -> new AdminApiException(HttpStatus.BAD_REQUEST, AdminApiErrorCode.OAUTH_INVALID_URL.wireCode(), e);
            case KEY_RING_UNAVAILABLE -> new AdminApiException(HttpStatus.CONFLICT, AdminApiErrorCode.OAUTH_KEY_RING_UNAVAILABLE.wireCode(), e);
            case INVALID_REASON -> new AdminApiException(HttpStatus.BAD_REQUEST, ERR_INVALID_INPUT, e);
            case PERSIST_FAILED -> new AdminApiException(HttpStatus.SERVICE_UNAVAILABLE, AdminApiErrorCode.OAUTH_SETTINGS_NOT_SAVED.wireCode(), e);
        };
    }

    private static ControlView toView(ControlStatus s) {
        return new ControlView(
            s.mode().name(),
            s.forceOff(),
            s.publicUrl(),
            s.authorizationUrl(),
            s.adminMcpResourceUrl(),
            s.mode() == OAuthOperatingMode.OFF && !s.forceOff(),
            s.keyDirectoryConfigured(),
            s.persistenceAvailable(),
            new CapacityView(
                s.pendingConsents(),
                s.pendingConsentLimit(),
                s.pendingConsentPerClientLimit(),
                s.dcrClients(),
                s.dcrClientLimit(),
                s.dcrEnabled(),
                s.activeConnections()
            )
        );
    }

    private static ChangeView toChangeView(ChangeResult result) {
        return new ChangeView(toView(result.status()), result.changed(), result.persisted());
    }

    public record CapacityView(
        long pendingConsents,
        int pendingConsentLimit,
        int pendingConsentPerClientLimit,
        long dcrClients,
        int dcrClientLimit,
        boolean dcrEnabled,
        long activeConnections
    ) {
    }

    public record ControlView(
        String mode,
        boolean forceOff,
        String publicUrl,
        String authorizationUrl,
        String adminMcpResourceUrl,
        boolean urlsEditable,
        boolean keyDirectoryConfigured,
        boolean persistenceAvailable,
        CapacityView capacity
    ) {
    }

    public record ChangeView(ControlView control, boolean changed, boolean persistedToEnv) {
    }

    public record RevokeAllView(int revokedConnections) {
    }

    public record ClearPendingView(int clearedConsents) {
    }

    public record DcrCleanupView(int revokedClients) {
    }
}
