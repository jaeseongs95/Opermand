package io.github.jaeseongs95.opermand.web.admin.oauth;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import io.github.jaeseongs95.opermand.app.audit.AuditAction;
import io.github.jaeseongs95.opermand.app.audit.AuditActorKind;
import io.github.jaeseongs95.opermand.app.audit.AuditEvent;
import io.github.jaeseongs95.opermand.app.audit.AuditLog;
import io.github.jaeseongs95.opermand.app.audit.AuditSubject;
import io.github.jaeseongs95.opermand.app.oauth.OAuthAdminService;
import io.github.jaeseongs95.opermand.app.oauth.OAuthAdminService.RegisteredClient;
import io.github.jaeseongs95.opermand.app.oauth.OAuthConsentService;
import io.github.jaeseongs95.opermand.app.oauth.OAuthConsentService.ConsentDecisionResult;
import io.github.jaeseongs95.opermand.app.oauth.OAuthConsentService.ConsentSummary;
import io.github.jaeseongs95.opermand.app.oauth.OAuthKeyAdminService;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.ClientRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.SigningKeyRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.TokenFamilyRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRuntimePolicy;
import io.github.jaeseongs95.opermand.app.oauth.OAuthServerSettings;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthClientAuthMethod;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthClientId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthFamilyId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthKeyId;
import io.github.jaeseongs95.opermand.web.admin.AdminRequestHelper;
import io.github.jaeseongs95.opermand.web.presentation.AdminApiException;
import io.github.jaeseongs95.opermand.web.security.AdminPrincipal;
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

    private final OAuthServerSettings oauthSettings;
    private final OAuthServerSettings.RuntimePolicyHolder policyHolder;
    private final OAuthConsentService consentService;
    private final OAuthAdminService adminService;
    private final OAuthKeyAdminService keyAdminService;
    private final AdminRequestHelper helper;
    private final WebSecuritySettings securitySettings;
    private final AuditLog auditLog;
    private final OAuthPolicyPersistencePort policyPersistence;

    public OAuthAdminController(
        OAuthServerSettings oauthSettings,
        OAuthServerSettings.RuntimePolicyHolder policyHolder,
        OAuthConsentService consentService,
        OAuthAdminService adminService,
        OAuthKeyAdminService keyAdminService,
        AdminRequestHelper helper,
        WebSecuritySettings securitySettings,
        AuditLog auditLog,
        ObjectProvider<OAuthPolicyPersistencePort> policyPersistenceProvider
    ) {
        this.oauthSettings = Objects.requireNonNull(oauthSettings, "oauthSettings");
        this.policyHolder = Objects.requireNonNull(policyHolder, "policyHolder");
        this.consentService = Objects.requireNonNull(consentService, "consentService");
        this.adminService = Objects.requireNonNull(adminService, "adminService");
        this.keyAdminService = Objects.requireNonNull(keyAdminService, "keyAdminService");
        this.helper = Objects.requireNonNull(helper, "helper");
        this.securitySettings = Objects.requireNonNull(securitySettings, "securitySettings");
        this.auditLog = Objects.requireNonNull(auditLog, "auditLog");
        this.policyPersistence = policyPersistenceProvider != null ? policyPersistenceProvider.getIfAvailable() : null;
    }

    // -------------------------------------------------------------------------
    // Consent (browser OwnerSession ONLY)
    // -------------------------------------------------------------------------

    @GetMapping("/api/oauth/consent/current")
    public ConsentCurrentView currentConsent(HttpServletRequest request, Authentication authentication) {
        requireAdminOAuthEnabled();
        requireBrowserOwnerSession(authentication);
        helper.requireNoQueryString(request, "INVALID_OPERATION_INPUT");
        String rawCookie = OAuthHandoffCookie.read(request);
        ConsentSummary summary = consentService.currentConsent(rawCookie).orElse(null);
        if (summary == null) {
            return new ConsentCurrentView(false, null, null, null, null, null, null, null, null, null);
        }
        return new ConsentCurrentView(
            true,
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
        AdminPrincipal.OwnerSession ownerSession = requireBrowserOwnerSession(authentication);
        helper.requireNoQueryString(request, "INVALID_OPERATION_INPUT");
        helper.requireStepUp(request, authentication);
        helper.requireContentTypeAndEncoding(request, "application/json", false, "JSON_REQUIRED");
        JsonNode body = helper.readJsonObject(request, MAX_BODY_BYTES, "OPERATION_TOO_LARGE", "INVALID_JSON");
        helper.requireExactOrAllowedKeys(body, Set.of("decision"), Set.of("ownerId"), "INVALID_OPERATION_INPUT");

        String decision = body.path("decision").asString("");
        boolean approve;
        if ("approve".equals(decision)) {
            approve = true;
        } else if ("deny".equals(decision)) {
            approve = false;
        } else {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
        }
        String ownerId = body.has("ownerId") && !body.get("ownerId").isNull() ? body.get("ownerId").asString("") : null;
        String rawCookie = OAuthHandoffCookie.read(request);
        ConsentDecisionResult result = consentService.decideConsent(rawCookie, approve, ownerId, ownerSession.ownerIdentity());
        boolean secure = OAuthHandoffCookie.useSecureCookie(request, securitySettings);
        OAuthHandoffCookie.clear(response, secure);
        if (result instanceof ConsentDecisionResult.Rejected rejected) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "OAUTH_" + rejected.error().name());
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
        helper.requirePrincipal(authentication);
        helper.requireNoQueryString(request, "INVALID_OPERATION_INPUT");
        List<ClientItemView> items = adminService.listClients().stream().map(OAuthAdminController::toClientView).toList();
        return new ClientsListView(items);
    }

    @PostMapping("/api/oauth/clients")
    public ResponseEntity<ClientCreatedView> createClient(HttpServletRequest request, Authentication authentication) {
        requireAdminOAuthEnabled();
        AdminPrincipal principal = helper.requirePrincipal(authentication);
        helper.requireNoQueryString(request, "INVALID_OPERATION_INPUT");
        helper.requireStepUp(request, authentication);
        helper.requireContentTypeAndEncoding(request, "application/json", false, "JSON_REQUIRED");
        JsonNode body = helper.readJsonObject(request, MAX_BODY_BYTES, "OPERATION_TOO_LARGE", "INVALID_JSON");
        helper.requireExactOrAllowedKeys(body, Set.of("clientName", "redirectUris"), Set.of("tokenEndpointAuthMethod"), "INVALID_OPERATION_INPUT");

        String clientName = body.path("clientName").asString("");
        List<String> redirectUris = readStringArray(body.get("redirectUris"));
        String authMethodRaw = body.has("tokenEndpointAuthMethod") && !body.get("tokenEndpointAuthMethod").isNull()
            ? body.get("tokenEndpointAuthMethod").asString("none")
            : "none";
        OAuthClientAuthMethod authMethod;
        try {
            authMethod = OAuthClientAuthMethod.fromWire(authMethodRaw);
        } catch (IllegalArgumentException e) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
        }

        try {
            RegisteredClient created = adminService.registerManualClient(clientName, redirectUris, authMethod, principal.ownerIdentity());
            return ResponseEntity.status(HttpStatus.CREATED)
                .body(new ClientCreatedView(toClientView(created.client()), created.oneTimeClientSecret()));
        } catch (IllegalArgumentException e) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
        }
    }

    @PutMapping("/api/oauth/clients/{clientId}")
    public ClientItemView updateClient(
        @PathVariable("clientId") String rawClientId,
        HttpServletRequest request,
        Authentication authentication
    ) {
        requireAdminOAuthEnabled();
        AdminPrincipal principal = helper.requirePrincipal(authentication);
        helper.requireNoQueryString(request, "INVALID_OPERATION_INPUT");
        helper.requireStepUp(request, authentication);
        helper.requireContentTypeAndEncoding(request, "application/json", false, "JSON_REQUIRED");
        JsonNode body = helper.readJsonObject(request, MAX_BODY_BYTES, "OPERATION_TOO_LARGE", "INVALID_JSON");
        helper.requireExactOrAllowedKeys(body, Set.of("clientName", "redirectUris"), Set.of(), "INVALID_OPERATION_INPUT");

        OAuthClientId clientId = parseClientId(rawClientId);
        String clientName = body.path("clientName").asString("");
        List<String> redirectUris = readStringArray(body.get("redirectUris"));
        try {
            ClientRow updated = adminService.updateManualClient(clientId, clientName, redirectUris, principal.ownerIdentity());
            return toClientView(updated);
        } catch (IllegalArgumentException e) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
        }
    }

    @PostMapping("/api/oauth/clients/{clientId}/revoke")
    public ClientRevokeView revokeClient(
        @PathVariable("clientId") String rawClientId,
        HttpServletRequest request,
        Authentication authentication
    ) {
        requireAdminOAuthEnabled();
        AdminPrincipal principal = helper.requirePrincipal(authentication);
        helper.requireNoQueryString(request, "INVALID_OPERATION_INPUT");
        helper.requireStepUp(request, authentication);
        OAuthClientId clientId = parseClientId(rawClientId);
        try {
            int revokedConnections = adminService.revokeClient(clientId, principal.ownerIdentity());
            return new ClientRevokeView(clientId.value(), true, revokedConnections);
        } catch (IllegalArgumentException e) {
            throw new AdminApiException(HttpStatus.NOT_FOUND, "OAUTH_CLIENT_NOT_FOUND");
        }
    }

    // -------------------------------------------------------------------------
    // Connections (Active Token Families)
    // -------------------------------------------------------------------------

    @GetMapping("/api/oauth/connections")
    public ConnectionsListView listConnections(HttpServletRequest request, Authentication authentication) {
        requireAdminOAuthEnabled();
        helper.requirePrincipal(authentication);
        helper.requireNoQueryString(request, "INVALID_OPERATION_INPUT");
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
        AdminPrincipal principal = helper.requirePrincipal(authentication);
        helper.requireNoQueryString(request, "INVALID_OPERATION_INPUT");
        helper.requireStepUp(request, authentication);
        OAuthFamilyId familyId;
        try {
            familyId = new OAuthFamilyId(rawFamilyId);
        } catch (RuntimeException e) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
        }
        try {
            adminService.revokeConnection(familyId, principal.ownerIdentity());
            return new ConnectionRevokeView(familyId.value(), true);
        } catch (IllegalArgumentException e) {
            throw new AdminApiException(HttpStatus.NOT_FOUND, "OAUTH_CONNECTION_NOT_FOUND");
        }
    }

    // -------------------------------------------------------------------------
    // Signing Keys
    // -------------------------------------------------------------------------

    @GetMapping("/api/oauth/keys")
    public KeysListView listKeys(HttpServletRequest request, Authentication authentication) {
        requireAdminOAuthEnabled();
        helper.requirePrincipal(authentication);
        helper.requireNoQueryString(request, "INVALID_OPERATION_INPUT");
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
        AdminPrincipal principal = helper.requirePrincipal(authentication);
        helper.requireNoQueryString(request, "INVALID_OPERATION_INPUT");
        helper.requireStepUp(request, authentication);
        OAuthKeyId keyId = parseKeyId(rawKeyId);
        try {
            return toKeyView(keyAdminService.retireKey(keyId, principal.ownerIdentity()));
        } catch (IllegalArgumentException e) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
        }
    }

    @PostMapping("/api/oauth/keys/{keyId}/force-retire")
    public SigningKeyView forceRetireKey(
        @PathVariable("keyId") String rawKeyId,
        HttpServletRequest request,
        Authentication authentication
    ) {
        requireAdminOAuthEnabled();
        AdminPrincipal principal = helper.requirePrincipal(authentication);
        helper.requireNoQueryString(request, "INVALID_OPERATION_INPUT");
        helper.requireStepUp(request, authentication);
        OAuthKeyId keyId = parseKeyId(rawKeyId);
        try {
            return toKeyView(keyAdminService.forceRetireKey(keyId, principal.ownerIdentity()));
        } catch (IllegalArgumentException e) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
        }
    }

    // -------------------------------------------------------------------------
    // Runtime Policy (Token TTLs, DCR Limits, Prune Retention)
    // -------------------------------------------------------------------------

    @GetMapping("/api/oauth/policy")
    public OAuthPolicyView getPolicy(HttpServletRequest request, Authentication authentication) {
        helper.requirePrincipal(authentication);
        helper.requireNoQueryString(request, "INVALID_OPERATION_INPUT");
        return toPolicyView(policyHolder.current(), false);
    }

    @PutMapping("/api/oauth/policy")
    public OAuthPolicyView updatePolicy(HttpServletRequest request, Authentication authentication) {
        AdminPrincipal principal = helper.requirePrincipal(authentication);
        helper.requireNoQueryString(request, "INVALID_OPERATION_INPUT");
        helper.requireStepUp(request, authentication);
        helper.requireContentTypeAndEncoding(request, "application/json", false, "JSON_REQUIRED");
        JsonNode body = helper.readJsonObject(request, MAX_BODY_BYTES, "OPERATION_TOO_LARGE", "INVALID_JSON");
        helper.requireExactOrAllowedKeys(
            body,
            Set.of(),
            Set.of(
                "accessTokenTtlSeconds",
                "refreshTokenTtlSeconds",
                "authCodeTtlSeconds",
                "handoffTtlSeconds",
                "dcrEnabled",
                "dcrMaxClients",
                "pruneRetentionSeconds"
            ),
            "INVALID_OPERATION_INPUT"
        );

        OAuthRuntimePolicy cur = policyHolder.current();
        long accessTtl = readLongOrDefault(body, "accessTokenTtlSeconds", cur.accessTokenTtl().toSeconds());
        long refreshTtl = readLongOrDefault(body, "refreshTokenTtlSeconds", cur.refreshTokenTtl().toSeconds());
        long authCodeTtl = readLongOrDefault(body, "authCodeTtlSeconds", cur.authCodeTtl().toSeconds());
        long handoffTtl = readLongOrDefault(body, "handoffTtlSeconds", cur.handoffTtl().toSeconds());
        boolean dcrEnabled = readBooleanOrDefault(body, "dcrEnabled", cur.dcrEnabled());
        int dcrMaxClients = (int) readLongOrDefault(body, "dcrMaxClients", cur.dcrMaxClients());
        long pruneRetention = readLongOrDefault(body, "pruneRetentionSeconds", cur.pruneRetention().toSeconds());

        OAuthRuntimePolicy next;
        try {
            next = new OAuthRuntimePolicy(
                Duration.ofSeconds(accessTtl),
                Duration.ofSeconds(refreshTtl),
                Duration.ofSeconds(authCodeTtl),
                Duration.ofSeconds(handoffTtl),
                dcrEnabled,
                dcrMaxClients,
                Duration.ofSeconds(pruneRetention)
            );
        } catch (IllegalArgumentException e) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
        }

        boolean persistedToEnv = false;
        if (policyPersistence != null) {
            persistedToEnv = policyPersistence.persistPolicy(next);
        }
        policyHolder.update(next);
        auditLog.append(new AuditEvent(
            AuditAction.OAUTH_POLICY_UPDATED,
            new AuditSubject.OAuthSubject("policy"),
            AuditActorKind.OWNER,
            null,
            "Updated OAuth runtime policy by " + principal.ownerIdentity()
                + " (accessTtl=" + accessTtl + "s, refreshTtl=" + refreshTtl + "s, authCodeTtl=" + authCodeTtl
                + "s, handoffTtl=" + handoffTtl + "s, dcrEnabled=" + dcrEnabled + ", dcrMaxClients=" + dcrMaxClients
                + ", pruneRetention=" + pruneRetention + "s)"
        ));
        return toPolicyView(next, persistedToEnv);
    }

    // -------------------------------------------------------------------------
    // Helpers & View Records
    // -------------------------------------------------------------------------

    private void requireAdminOAuthEnabled() {
        if (!oauthSettings.adminOAuthEnabled()) {
            throw new AdminApiException(HttpStatus.NOT_FOUND, "OAUTH_DISABLED");
        }
    }

    private AdminPrincipal.OwnerSession requireBrowserOwnerSession(Authentication authentication) {
        AdminPrincipal principal = helper.requirePrincipal(authentication);
        if (principal instanceof AdminPrincipal.OwnerSession ownerSession) {
            return ownerSession;
        }
        throw new AdminApiException(HttpStatus.FORBIDDEN, "FORBIDDEN");
    }

    private static OAuthClientId parseClientId(String raw) {
        try {
            return new OAuthClientId(raw);
        } catch (RuntimeException e) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
        }
    }

    private static OAuthKeyId parseKeyId(String raw) {
        try {
            return new OAuthKeyId(raw);
        } catch (RuntimeException e) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
        }
    }

    private static List<String> readStringArray(JsonNode node) {
        if (node == null || !node.isArray()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
        }
        List<String> out = new ArrayList<>();
        for (JsonNode el : node) {
            if (!el.isString()) {
                throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
            }
            out.add(el.asString(""));
        }
        return out;
    }

    private static long readLongOrDefault(JsonNode body, String field, long fallback) {
        if (!body.has(field) || body.get(field).isNull()) {
            return fallback;
        }
        JsonNode node = body.get(field);
        if (!node.isIntegralNumber()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
        }
        return node.asLong();
    }

    private static boolean readBooleanOrDefault(JsonNode body, String field, boolean fallback) {
        if (!body.has(field) || body.get(field).isNull()) {
            return fallback;
        }
        JsonNode node = body.get(field);
        if (!node.isBoolean()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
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
        boolean persistedToEnv,
        PolicyBoundsView bounds
    ) {
    }
}
