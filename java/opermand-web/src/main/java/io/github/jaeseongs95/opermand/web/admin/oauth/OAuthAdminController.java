package io.github.jaeseongs95.opermand.web.admin.oauth;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import io.github.jaeseongs95.opermand.app.oauth.OAuthAdminService;
import io.github.jaeseongs95.opermand.app.oauth.OAuthAdminService.RegisteredClient;
import io.github.jaeseongs95.opermand.app.oauth.OAuthConsentService;
import io.github.jaeseongs95.opermand.app.oauth.OAuthConsentService.ConsentDecisionResult;
import io.github.jaeseongs95.opermand.app.oauth.OAuthConsentService.ConsentSummary;
import io.github.jaeseongs95.opermand.app.oauth.OAuthKeyAdminService;
import io.github.jaeseongs95.opermand.app.oauth.OAuthProtocolConstants;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.ClientRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.SigningKeyRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.TokenFamilyRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRuntimePolicy;
import io.github.jaeseongs95.opermand.app.oauth.OAuthServerSettings;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthClientAuthMethod;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthClientId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthFamilyId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthKeyId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError;
import io.github.jaeseongs95.opermand.domain.operation.DecisionAction;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.web.admin.AdminRequestHelper;
import io.github.jaeseongs95.opermand.web.error.AdminApiErrorCode;
import io.github.jaeseongs95.opermand.web.presentation.AdminApiException;
import io.github.jaeseongs95.opermand.web.security.AdminPrincipal;
import io.github.jaeseongs95.opermand.web.security.AdminRequestPolicy;
import io.github.jaeseongs95.opermand.web.security.OAuthHandoffCookie;
import io.github.jaeseongs95.opermand.web.security.WebSecuritySettings;

/**
 * Owner-only Admin REST API for OAuth 2.1 consent, clients, active connections, Ed25519 signing keys,
 * and runtime policy (token TTLs, DCR limits, prune retention).
 * All mutating endpoints enforce step-up re-authentication ({@link AdminRequestHelper#requireStepUp}).
 */
@RestController
public final class OAuthAdminController {

    private static final int MAX_BODY_BYTES = 16_384;
    private static final String CONTENT_TYPE_JSON = "application/json";
    private static final String ERR_INVALID_INPUT = RequestErrorCode.INVALID_OPERATION_INPUT.name();
    private static final String ERR_JSON_REQUIRED = AdminApiErrorCode.JSON_REQUIRED.wireCode();
    private static final String ERR_TOO_LARGE = OperationErrorCode.OPERATION_TOO_LARGE.name();
    private static final String ERR_INVALID_JSON = AdminApiErrorCode.INVALID_JSON.wireCode();

    private static final String FIELD_DECISION = "decision";
    private static final String FIELD_OWNER_ID = "ownerId";
    private static final String FIELD_CONSENT_ID = "consentId";
    private static final String FIELD_CLIENT_NAME = "clientName";
    private static final String FIELD_REDIRECT_URIS = "redirectUris";
    private static final String FIELD_AUTH_METHOD = "tokenEndpointAuthMethod";
    private static final String FIELD_ACCESS_TTL = "accessTokenTtlSeconds";
    private static final String FIELD_REFRESH_TTL = "refreshTokenTtlSeconds";
    private static final String FIELD_AUTH_CODE_TTL = "authCodeTtlSeconds";
    private static final String FIELD_HANDOFF_TTL = "handoffTtlSeconds";
    private static final String FIELD_DCR_ENABLED = "dcrEnabled";
    private static final String FIELD_DCR_MAX_CLIENTS = "dcrMaxClients";
    private static final String FIELD_PRUNE_RETENTION = "pruneRetentionSeconds";
    private static final String FIELD_DCR_REDIRECT_HOSTS = "dcrRedirectHosts";

    private static final Set<String> POLICY_FIELDS = Set.of(
        FIELD_ACCESS_TTL,
        FIELD_REFRESH_TTL,
        FIELD_AUTH_CODE_TTL,
        FIELD_HANDOFF_TTL,
        FIELD_DCR_ENABLED,
        FIELD_DCR_MAX_CLIENTS,
        FIELD_PRUNE_RETENTION,
        FIELD_DCR_REDIRECT_HOSTS
    );

    private final OAuthServerSettings oauthSettings;
    private final OAuthServerSettings.RuntimePolicyHolder policyHolder;
    private final OAuthConsentService consentService;
    private final OAuthAdminService adminService;
    private final OAuthKeyAdminService keyAdminService;
    private final AdminRequestHelper helper;
    private final WebSecuritySettings securitySettings;

    public OAuthAdminController(
        OAuthServerSettings oauthSettings,
        OAuthServerSettings.RuntimePolicyHolder policyHolder,
        OAuthConsentService consentService,
        OAuthAdminService adminService,
        OAuthKeyAdminService keyAdminService,
        AdminRequestHelper helper,
        WebSecuritySettings securitySettings
    ) {
        this.oauthSettings = Objects.requireNonNull(oauthSettings, "oauthSettings");
        this.policyHolder = Objects.requireNonNull(policyHolder, "policyHolder");
        this.consentService = Objects.requireNonNull(consentService, "consentService");
        this.adminService = Objects.requireNonNull(adminService, "adminService");
        this.keyAdminService = Objects.requireNonNull(keyAdminService, "keyAdminService");
        this.helper = Objects.requireNonNull(helper, "helper");
        this.securitySettings = Objects.requireNonNull(securitySettings, "securitySettings");
    }

    // -------------------------------------------------------------------------
    // Consent (browser OwnerSession ONLY)
    // -------------------------------------------------------------------------

    @GetMapping("/api/oauth/consent/current")
    public ConsentCurrentView currentConsent(HttpServletRequest request, Authentication authentication) {
        requireAdminOAuthEnabled();
        helper.requireBrowserOwnerSession(authentication);
        helper.requireNoQueryString(request, ERR_INVALID_INPUT);
        String rawCookie = OAuthHandoffCookie.read(request, securitySettings);
        ConsentSummary summary = consentService.currentConsent(rawCookie).orElse(null);
        if (summary == null) {
            return new ConsentCurrentView(false, null, null, null, null, null, null, null, null, null, null);
        }
        return new ConsentCurrentView(
            true,
            summary.consentId(),
            summary.clientId(),
            summary.clientName(),
            summary.registrationKind().name(),
            summary.redirectUri(),
            summary.redirectHost(),
            summary.resourceUri(),
            summary.scopes(),
            summary.suggestedOwnerId(),
            summary.expiresAt().toString()
        );
    }

    @PostMapping("/api/oauth/consent/current")
    public ConsentDecisionView decideConsent(
        HttpServletRequest request,
        HttpServletResponse response,
        Authentication authentication
    ) {
        requireAdminOAuthEnabled();
        AdminPrincipal.OwnerSession ownerSession = helper.requireBrowserOwnerSession(authentication);
        helper.requireNoQueryString(request, ERR_INVALID_INPUT);
        helper.requireStepUp(request, authentication);
        JsonNode body = readValidatedJsonBody(request, Set.of(FIELD_DECISION, FIELD_CONSENT_ID), Set.of(FIELD_OWNER_ID));
        helper.reverifyPrincipal(request, authentication, AdminApiErrorCode.OWNER_REAUTH_REQUIRED.wireCode());

        boolean approve = parseDecision(requireString(body, FIELD_DECISION));
        String ownerId = optionalString(body, FIELD_OWNER_ID, null);
        String consentId = requireString(body, FIELD_CONSENT_ID);
        if (consentId.isBlank()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, ERR_INVALID_INPUT);
        }
        String rawCookie = OAuthHandoffCookie.read(request, securitySettings);
        ConsentDecisionResult result = consentService.decideConsent(
            rawCookie, consentId, approve, ownerId, ownerSession.ownerIdentity());
        if (result instanceof ConsentDecisionResult.ConsentChanged) {
            // The browser's pending consent was replaced after the owner opened this screen; keep it.
            throw new AdminApiException(HttpStatus.CONFLICT, AdminApiErrorCode.OAUTH_CONSENT_CHANGED.wireCode());
        }
        boolean secure = OAuthHandoffCookie.useSecureCookie(request, securitySettings);
        if (result instanceof ConsentDecisionResult.Rejected rejected) {
            if (rejected.error() != OAuthProtocolError.INVALID_REQUEST) {
                OAuthHandoffCookie.clear(response, secure);
            }
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "OAUTH_" + rejected.error().name());
        }
        OAuthHandoffCookie.clear(response, secure);
        if (result instanceof ConsentDecisionResult.DeniedLocally) {
            return new ConsentDecisionView(null);
        }
        ConsentDecisionResult.Redirect redirect = (ConsentDecisionResult.Redirect) result;
        return new ConsentDecisionView(redirect.redirectUrl());
    }

    // -------------------------------------------------------------------------
    // Clients
    // -------------------------------------------------------------------------

    @GetMapping("/api/oauth/clients")
    public ClientsListView listClients(HttpServletRequest request, Authentication authentication) {
        requireAdminOAuthEnabled();
        helper.requireBrowserOwnerSession(authentication);
        helper.requireNoQueryString(request, ERR_INVALID_INPUT);
        List<ClientItemView> items = adminService.listClients().stream().map(OAuthAdminController::toClientView).toList();
        return new ClientsListView(items);
    }

    @PostMapping("/api/oauth/clients")
    public ResponseEntity<ClientCreatedView> createClient(HttpServletRequest request, Authentication authentication) {
        requireAdminOAuthEnabled();
        AdminPrincipal.OwnerSession principal = helper.requireBrowserOwnerSession(authentication);
        helper.requireNoQueryString(request, ERR_INVALID_INPUT);
        helper.requireStepUp(request, authentication);
        JsonNode body = readValidatedJsonBody(request, Set.of(FIELD_CLIENT_NAME, FIELD_REDIRECT_URIS), Set.of(FIELD_AUTH_METHOD));
        helper.reverifyPrincipal(request, authentication, AdminApiErrorCode.OWNER_REAUTH_REQUIRED.wireCode());

        String clientName = requireString(body, FIELD_CLIENT_NAME);
        List<String> redirectUris = readStringArray(body.get(FIELD_REDIRECT_URIS));
        String authMethodRaw = optionalString(body, FIELD_AUTH_METHOD, OAuthProtocolConstants.AUTH_METHOD_NONE);
        OAuthClientAuthMethod authMethod = parseAuthMethod(authMethodRaw);

        try {
            RegisteredClient created = adminService.registerManualClient(clientName, redirectUris, authMethod, principal.ownerIdentity());
            return ResponseEntity.status(HttpStatus.CREATED)
                .body(new ClientCreatedView(toClientView(created.client()), created.oneTimeClientSecret()));
        } catch (IllegalArgumentException e) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, ERR_INVALID_INPUT, e);
        }
    }

    @PutMapping("/api/oauth/clients/{clientId}")
    public ClientItemView updateClient(
        @PathVariable("clientId") String rawClientId,
        HttpServletRequest request,
        Authentication authentication
    ) {
        requireAdminOAuthEnabled();
        AdminPrincipal.OwnerSession principal = helper.requireBrowserOwnerSession(authentication);
        helper.requireNoQueryString(request, ERR_INVALID_INPUT);
        helper.requireStepUp(request, authentication);
        JsonNode body = readValidatedJsonBody(request, Set.of(FIELD_CLIENT_NAME, FIELD_REDIRECT_URIS), Set.of());
        helper.reverifyPrincipal(request, authentication, AdminApiErrorCode.OWNER_REAUTH_REQUIRED.wireCode());

        OAuthClientId clientId = parseClientId(rawClientId);
        String clientName = requireString(body, FIELD_CLIENT_NAME);
        List<String> redirectUris = readStringArray(body.get(FIELD_REDIRECT_URIS));
        try {
            ClientRow updated = adminService.updateManualClient(clientId, clientName, redirectUris, principal.ownerIdentity());
            return toClientView(updated);
        } catch (IllegalArgumentException e) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, ERR_INVALID_INPUT, e);
        }
    }

    @PostMapping("/api/oauth/clients/{clientId}/revoke")
    public ClientRevokeView revokeClient(
        @PathVariable("clientId") String rawClientId,
        HttpServletRequest request,
        Authentication authentication
    ) {
        requireAdminOAuthEnabled();
        AdminPrincipal.OwnerSession principal = helper.requireBrowserOwnerSession(authentication);
        helper.requireNoQueryString(request, ERR_INVALID_INPUT);
        helper.requireStepUp(request, authentication);
        OAuthClientId clientId = parseClientId(rawClientId);
        try {
            int revokedConnections = adminService.revokeClient(clientId, principal.ownerIdentity());
            return new ClientRevokeView(clientId.value(), true, revokedConnections);
        } catch (IllegalArgumentException e) {
            throw new AdminApiException(HttpStatus.NOT_FOUND, AdminApiErrorCode.OAUTH_CLIENT_NOT_FOUND.wireCode(), e);
        }
    }

    // -------------------------------------------------------------------------
    // Connections (Active Token Families)
    // -------------------------------------------------------------------------

    @GetMapping("/api/oauth/connections")
    public ConnectionsListView listConnections(HttpServletRequest request, Authentication authentication) {
        requireAdminOAuthEnabled();
        helper.requireBrowserOwnerSession(authentication);
        helper.requireNoQueryString(request, ERR_INVALID_INPUT);
        List<ConnectionItemView> items = adminService.listActiveConnections().stream()
            .map(OAuthAdminController::toConnectionView)
            .toList();
        return new ConnectionsListView(items);
    }

    @PostMapping("/api/oauth/connections/{familyId}/revoke")
    public ConnectionRevokeView revokeConnection(
        @PathVariable("familyId") String rawFamilyId,
        HttpServletRequest request,
        Authentication authentication
    ) {
        requireAdminOAuthEnabled();
        AdminPrincipal.OwnerSession principal = helper.requireBrowserOwnerSession(authentication);
        helper.requireNoQueryString(request, ERR_INVALID_INPUT);
        helper.requireStepUp(request, authentication);
        OAuthFamilyId familyId = parseFamilyId(rawFamilyId);
        try {
            adminService.revokeConnection(familyId, principal.ownerIdentity());
            return new ConnectionRevokeView(familyId.value(), true);
        } catch (IllegalArgumentException e) {
            throw new AdminApiException(HttpStatus.NOT_FOUND, AdminApiErrorCode.OAUTH_CONNECTION_NOT_FOUND.wireCode(), e);
        }
    }

    // -------------------------------------------------------------------------
    // Signing Keys
    // -------------------------------------------------------------------------

    @GetMapping("/api/oauth/keys")
    public KeysListView listKeys(HttpServletRequest request, Authentication authentication) {
        requireAdminOAuthEnabled();
        helper.requireBrowserOwnerSession(authentication);
        helper.requireNoQueryString(request, ERR_INVALID_INPUT);
        List<SigningKeyView> items = keyAdminService.listKeys().stream()
            .map(OAuthAdminController::toKeyView)
            .toList();
        return new KeysListView(items);
    }

    @PostMapping("/api/oauth/keys/{keyId}/retire")
    public SigningKeyView retireKey(
        @PathVariable("keyId") String rawKeyId,
        HttpServletRequest request,
        Authentication authentication
    ) {
        requireAdminOAuthEnabled();
        AdminPrincipal.OwnerSession principal = helper.requireBrowserOwnerSession(authentication);
        helper.requireNoQueryString(request, ERR_INVALID_INPUT);
        helper.requireStepUp(request, authentication);
        OAuthKeyId keyId = parseKeyId(rawKeyId);
        try {
            return toKeyView(keyAdminService.retireKey(keyId, principal.ownerIdentity()));
        } catch (IllegalArgumentException e) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, ERR_INVALID_INPUT, e);
        }
    }

    @PostMapping("/api/oauth/keys/{keyId}/force-retire")
    public SigningKeyView forceRetireKey(
        @PathVariable("keyId") String rawKeyId,
        HttpServletRequest request,
        Authentication authentication
    ) {
        requireAdminOAuthEnabled();
        AdminPrincipal.OwnerSession principal = helper.requireBrowserOwnerSession(authentication);
        helper.requireNoQueryString(request, ERR_INVALID_INPUT);
        helper.requireStepUp(request, authentication);
        OAuthKeyId keyId = parseKeyId(rawKeyId);
        try {
            return toKeyView(keyAdminService.forceRetireKey(keyId, principal.ownerIdentity()));
        } catch (IllegalArgumentException e) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, ERR_INVALID_INPUT, e);
        }
    }

    // -------------------------------------------------------------------------
    // Runtime Policy (Token TTLs, DCR Limits, Prune Retention)
    // -------------------------------------------------------------------------

    @GetMapping("/api/oauth/policy")
    public OAuthPolicyView getPolicy(HttpServletRequest request, Authentication authentication) {
        helper.requireBrowserOwnerSession(authentication);
        helper.requireNoQueryString(request, ERR_INVALID_INPUT);
        return toPolicyView(policyHolder.current(), false);
    }

    @PutMapping("/api/oauth/policy")
    public OAuthPolicyView updatePolicy(HttpServletRequest request, Authentication authentication) {
        AdminPrincipal.OwnerSession principal = helper.requireBrowserOwnerSession(authentication);
        helper.requireNoQueryString(request, ERR_INVALID_INPUT);
        helper.requireStepUp(request, authentication);
        JsonNode body = readValidatedJsonBody(request, Set.of(), POLICY_FIELDS);
        helper.reverifyPrincipal(request, authentication, AdminApiErrorCode.OWNER_REAUTH_REQUIRED.wireCode());

        OAuthRuntimePolicy cur = policyHolder.current();
        long accessTtl = readLongOrDefault(body, FIELD_ACCESS_TTL, cur.accessTokenTtl().toSeconds());
        long refreshTtl = readLongOrDefault(body, FIELD_REFRESH_TTL, cur.refreshTokenTtl().toSeconds());
        long authCodeTtl = readLongOrDefault(body, FIELD_AUTH_CODE_TTL, cur.authCodeTtl().toSeconds());
        long handoffTtl = readLongOrDefault(body, FIELD_HANDOFF_TTL, cur.handoffTtl().toSeconds());
        boolean dcrEnabled = readDcrEnabledOrDefault(body, cur.dcrEnabled());
        long dcrMaxClientsRaw = readLongOrDefault(body, FIELD_DCR_MAX_CLIENTS, cur.dcrMaxClients());
        if (dcrMaxClientsRaw < OAuthRuntimePolicy.MIN_DCR_MAX_CLIENTS
            || dcrMaxClientsRaw > OAuthRuntimePolicy.MAX_DCR_MAX_CLIENTS) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, ERR_INVALID_INPUT);
        }
        int dcrMaxClients = Math.toIntExact(dcrMaxClientsRaw);
        long pruneRetention = readLongOrDefault(body, FIELD_PRUNE_RETENTION, cur.pruneRetention().toSeconds());
        List<String> dcrRedirectHosts = readHostListOrDefault(body, cur.dcrRedirectHosts());

        OAuthRuntimePolicy next;
        try {
            next = new OAuthRuntimePolicy(
                Duration.ofSeconds(accessTtl),
                Duration.ofSeconds(refreshTtl),
                Duration.ofSeconds(authCodeTtl),
                Duration.ofSeconds(handoffTtl),
                dcrEnabled,
                dcrMaxClients,
                Duration.ofSeconds(pruneRetention),
                dcrRedirectHosts
            );
        } catch (IllegalArgumentException e) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, ERR_INVALID_INPUT, e);
        }

        boolean persistedToEnv = adminService.updateRuntimePolicy(next, principal.ownerIdentity());
        return toPolicyView(next, persistedToEnv);
    }

    // -------------------------------------------------------------------------
    // Helpers & View Records
    // -------------------------------------------------------------------------

    private static List<String> readHostListOrDefault(JsonNode body, List<String> current) {
        if (!body.has(FIELD_DCR_REDIRECT_HOSTS)) {
            return current;
        }
        JsonNode node = body.get(FIELD_DCR_REDIRECT_HOSTS);
        if (node == null || !node.isArray() || node.size() > OAuthRuntimePolicy.MAX_DCR_REDIRECT_HOSTS) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, ERR_INVALID_INPUT);
        }
        List<String> hosts = new ArrayList<>(node.size());
        for (JsonNode item : node) {
            if (!item.isString()) {
                throw new AdminApiException(HttpStatus.BAD_REQUEST, ERR_INVALID_INPUT);
            }
            String rawHost = item.asString("");
            if (rawHost.isEmpty() || Utf8Text.hasInvalidOrHiddenCharacters(rawHost)
                || rawHost.indexOf(',') >= 0 || AdminRequestPolicy.containsWhitespace(rawHost)) {
                throw new AdminApiException(HttpStatus.BAD_REQUEST, ERR_INVALID_INPUT);
            }
            hosts.add(rawHost);
        }
        return hosts;
    }

    private static String requireString(JsonNode body, String field) {
        JsonNode node = body.get(field);
        if (node == null || !node.isString()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, ERR_INVALID_INPUT);
        }
        return node.asString("");
    }

    private static String optionalString(JsonNode body, String field, String fallback) {
        if (!body.has(field)) {
            return fallback;
        }
        JsonNode node = body.get(field);
        if (node == null || node.isNull()) {
            return fallback;
        }
        if (!node.isString()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, ERR_INVALID_INPUT);
        }
        return node.asString("");
    }

    private JsonNode readValidatedJsonBody(HttpServletRequest request, Set<String> requiredKeys, Set<String> optionalKeys) {
        helper.requireContentTypeAndEncoding(request, CONTENT_TYPE_JSON, false, ERR_JSON_REQUIRED);
        JsonNode body = helper.readJsonObject(request, MAX_BODY_BYTES, ERR_TOO_LARGE, ERR_INVALID_JSON);
        helper.requireExactOrAllowedKeys(body, requiredKeys, optionalKeys, ERR_INVALID_INPUT);
        return body;
    }

    private void requireAdminOAuthEnabled() {
        if (!oauthSettings.adminOAuthEnabled()) {
            throw new AdminApiException(HttpStatus.NOT_FOUND, AdminApiErrorCode.OAUTH_DISABLED.wireCode());
        }
    }

    private static boolean parseDecision(String decision) {
        DecisionAction parsed = DecisionAction.fromWire(decision)
            .orElseThrow(() -> new AdminApiException(HttpStatus.BAD_REQUEST, ERR_INVALID_INPUT));
        return parsed == DecisionAction.APPROVE;
    }

    private static OAuthClientAuthMethod parseAuthMethod(String raw) {
        try {
            return OAuthClientAuthMethod.fromWire(raw);
        } catch (IllegalArgumentException e) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, ERR_INVALID_INPUT, e);
        }
    }

    static OAuthClientId parseClientId(String raw) {
        if (raw == null) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, ERR_INVALID_INPUT);
        }
        try {
            return new OAuthClientId(raw);
        } catch (IllegalArgumentException e) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, ERR_INVALID_INPUT, e);
        }
    }

    static OAuthFamilyId parseFamilyId(String raw) {
        if (raw == null) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, ERR_INVALID_INPUT);
        }
        try {
            return new OAuthFamilyId(raw);
        } catch (IllegalArgumentException e) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, ERR_INVALID_INPUT, e);
        }
    }

    static OAuthKeyId parseKeyId(String raw) {
        if (raw == null) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, ERR_INVALID_INPUT);
        }
        try {
            return new OAuthKeyId(raw);
        } catch (IllegalArgumentException e) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, ERR_INVALID_INPUT, e);
        }
    }

    private static List<String> readStringArray(JsonNode node) {
        if (node == null || !node.isArray()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, ERR_INVALID_INPUT);
        }
        List<String> out = new ArrayList<>();
        for (JsonNode el : node) {
            if (!el.isString()) {
                throw new AdminApiException(HttpStatus.BAD_REQUEST, ERR_INVALID_INPUT);
            }
            out.add(el.asString(""));
        }
        return out;
    }

    private static long readLongOrDefault(JsonNode body, String field, long fallback) {
        if (!body.has(field) || body.get(field).isNull()) {
            return fallback;
        }
        return AdminRequestHelper.exactLong(body.get(field))
            .orElseThrow(() -> new AdminApiException(HttpStatus.BAD_REQUEST, ERR_INVALID_INPUT));
    }

    private static boolean readDcrEnabledOrDefault(JsonNode body, boolean fallback) {
        if (!body.has(FIELD_DCR_ENABLED) || body.get(FIELD_DCR_ENABLED).isNull()) {
            return fallback;
        }
        JsonNode node = body.get(FIELD_DCR_ENABLED);
        if (!node.isBoolean()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, ERR_INVALID_INPUT);
        }
        return node.asBoolean();
    }

    private OAuthPolicyView toPolicyView(OAuthRuntimePolicy policy, boolean persistedToEnv) {
        return new OAuthPolicyView(
            oauthSettings.mcpOAuthEnabled(),
            oauthSettings.adminOAuthEnabled(),
            oauthSettings.publicUrl(),
            oauthSettings.authorizationUrl(),
            oauthSettings.adminMcpResourceUrl(),
            policy.accessTokenTtl().toSeconds(),
            policy.refreshTokenTtl().toSeconds(),
            policy.authCodeTtl().toSeconds(),
            policy.handoffTtl().toSeconds(),
            policy.dcrEnabled(),
            policy.dcrMaxClients(),
            policy.pruneRetention().toSeconds(),
            policy.dcrRedirectHosts(),
            persistedToEnv,
            new PolicyBoundsView(
                OAuthRuntimePolicy.MIN_ACCESS_TOKEN_TTL_SECONDS, OAuthRuntimePolicy.MAX_ACCESS_TOKEN_TTL_SECONDS,
                OAuthRuntimePolicy.MIN_REFRESH_TOKEN_TTL_SECONDS, OAuthRuntimePolicy.MAX_REFRESH_TOKEN_TTL_SECONDS,
                OAuthRuntimePolicy.MIN_AUTH_CODE_TTL_SECONDS, OAuthRuntimePolicy.MAX_AUTH_CODE_TTL_SECONDS,
                OAuthRuntimePolicy.MIN_HANDOFF_TTL_SECONDS, OAuthRuntimePolicy.MAX_HANDOFF_TTL_SECONDS,
                OAuthRuntimePolicy.MIN_DCR_MAX_CLIENTS, OAuthRuntimePolicy.MAX_DCR_MAX_CLIENTS,
                OAuthRuntimePolicy.MIN_PRUNE_RETENTION_SECONDS, OAuthRuntimePolicy.MAX_PRUNE_RETENTION_SECONDS
            )
        );
    }

    private static ClientItemView toClientView(ClientRow row) {
        return new ClientItemView(
            row.clientId().value(),
            row.clientName(),
            row.redirectUris(),
            row.registrationKind().name(),
            row.authMethod().wire(),
            row.createdAt().toString(),
            row.createdBy(),
            row.revokedAt() != null ? row.revokedAt().toString() : null,
            row.revokedBy()
        );
    }

    private static ConnectionItemView toConnectionView(TokenFamilyRow row) {
        return new ConnectionItemView(
            row.familyId().value(),
            row.clientId().value(),
            row.ownerId(),
            row.resourceUri(),
            row.grantedScopes(),
            row.createdAt().toString(),
            row.refreshedAt() != null ? row.refreshedAt().toString() : null,
            row.expiresAt().toString()
        );
    }

    private static SigningKeyView toKeyView(SigningKeyRow row) {
        return new SigningKeyView(
            row.keyId().value(),
            row.state().name(),
            row.createdAt().toString(),
            row.retireRequestedAt() != null ? row.retireRequestedAt().toString() : null,
            row.retiredAt() != null ? row.retiredAt().toString() : null
        );
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ConsentCurrentView(
        boolean pending,
        String consentId,
        String clientId,
        String clientName,
        String registrationKind,
        String redirectUri,
        String redirectHost,
        String resourceUri,
        List<String> scopes,
        String suggestedOwnerId,
        String expiresAt
    ) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ConsentDecisionView(String redirectUrl) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ClientItemView(
        String clientId,
        String clientName,
        List<String> redirectUris,
        String registrationKind,
        String tokenEndpointAuthMethod,
        String createdAt,
        String createdBy,
        String revokedAt,
        String revokedBy
    ) {
    }

    public record ClientsListView(List<ClientItemView> clients) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ClientCreatedView(ClientItemView client, String clientSecret) {
    }

    public record ClientRevokeView(String clientId, boolean revoked, int revokedConnections) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ConnectionItemView(
        String familyId,
        String clientId,
        String ownerId,
        String resourceUri,
        String grantedScopes,
        String createdAt,
        String lastUsedAt,
        String expiresAt
    ) {
    }

    public record ConnectionsListView(List<ConnectionItemView> connections) {
    }

    public record ConnectionRevokeView(String familyId, boolean revoked) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SigningKeyView(
        String keyId,
        String state,
        String createdAt,
        String verifyOnlySince,
        String retiredAt
    ) {
    }

    public record KeysListView(List<SigningKeyView> keys) {
    }

    public record PolicyBoundsView(
        long minAccessTokenTtlSeconds,
        long maxAccessTokenTtlSeconds,
        long minRefreshTokenTtlSeconds,
        long maxRefreshTokenTtlSeconds,
        long minAuthCodeTtlSeconds,
        long maxAuthCodeTtlSeconds,
        long minHandoffTtlSeconds,
        long maxHandoffTtlSeconds,
        int minDcrMaxClients,
        int maxDcrMaxClients,
        long minPruneRetentionSeconds,
        long maxPruneRetentionSeconds
    ) {
    }

    public record OAuthPolicyView(
        boolean mcpOAuthEnabled,
        boolean adminOAuthEnabled,
        String publicUrl,
        String authorizationUrl,
        String adminMcpResourceUrl,
        long accessTokenTtlSeconds,
        long refreshTokenTtlSeconds,
        long authCodeTtlSeconds,
        long handoffTtlSeconds,
        boolean dcrEnabled,
        int dcrMaxClients,
        long pruneRetentionSeconds,
        List<String> dcrRedirectHosts,
        boolean persistedToEnv,
        PolicyBoundsView bounds
    ) {
    }
}
