package io.github.jaeseongs95.opermand.web.security;

import io.github.jaeseongs95.opermand.domain.auth.AdminAuthMode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.CharacterCodingException;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;

import io.github.jaeseongs95.opermand.app.capacity.ConfiguredTargets;
import io.github.jaeseongs95.opermand.app.oauth.OAuthConsentService;
import io.github.jaeseongs95.opermand.app.session.AdminSessionFamily;
import io.github.jaeseongs95.opermand.app.session.AdminSessionPolicy;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.web.error.AdminApiErrorCode;

/**
 * {@code GET /api/session} ({@code auth30: session-probe}), {@code POST /api/session/reauth}
 * (step-up re-authentication), {@code GET/POST /api/session/policy} (expiration policy and active sessions),
 * {@code POST /api/session/revoke}, and {@code POST /api/session/revoke-all}.
 */
@RestController
public class SessionProbeController {

    private static final int MAX_REAUTH_BODY_BYTES = 4096;
    private static final String REAUTH_THROTTLE_SCOPE = "reauth";
    private static final JsonFactory JSON = JsonFactory.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .build();

    private final WebSecuritySettings settings;
    private final BrowserSessionAdapter sessionAdapter;
    private final AdminPersistentSessionService persistentSessionService;
    private final LoginThrottle loginThrottle;
    private final LoginRefusalRecorder refusalRecorder;
    private final ConfiguredTargets configuredTargets;
    private final OAuthConsentService oauthConsentService;

    public SessionProbeController(WebSecuritySettings settings, BrowserSessionAdapter sessionAdapter) {
        this(settings, sessionAdapter, null, null, null, null, null);
    }

    public SessionProbeController(
        WebSecuritySettings settings,
        BrowserSessionAdapter sessionAdapter,
        ObjectProvider<AdminPersistentSessionService> persistentSessionServiceProvider
    ) {
        this(settings, sessionAdapter, persistentSessionServiceProvider, null, null, null, null);
    }

    public SessionProbeController(
        WebSecuritySettings settings,
        BrowserSessionAdapter sessionAdapter,
        ObjectProvider<AdminPersistentSessionService> persistentSessionServiceProvider,
        ObjectProvider<LoginThrottle> loginThrottleProvider,
        ObjectProvider<LoginRefusalRecorder> refusalRecorderProvider
    ) {
        this(settings, sessionAdapter, persistentSessionServiceProvider, loginThrottleProvider, refusalRecorderProvider, null, null);
    }

    public SessionProbeController(
        WebSecuritySettings settings,
        BrowserSessionAdapter sessionAdapter,
        ObjectProvider<AdminPersistentSessionService> persistentSessionServiceProvider,
        ObjectProvider<LoginThrottle> loginThrottleProvider,
        ObjectProvider<LoginRefusalRecorder> refusalRecorderProvider,
        ObjectProvider<ConfiguredTargets> configuredTargetsProvider
    ) {
        this(settings, sessionAdapter, persistentSessionServiceProvider, loginThrottleProvider, refusalRecorderProvider, configuredTargetsProvider, null);
    }

    @Autowired
    public SessionProbeController(
        WebSecuritySettings settings,
        BrowserSessionAdapter sessionAdapter,
        ObjectProvider<AdminPersistentSessionService> persistentSessionServiceProvider,
        ObjectProvider<LoginThrottle> loginThrottleProvider,
        ObjectProvider<LoginRefusalRecorder> refusalRecorderProvider,
        ObjectProvider<ConfiguredTargets> configuredTargetsProvider,
        ObjectProvider<OAuthConsentService> oauthConsentServiceProvider
    ) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.sessionAdapter = Objects.requireNonNull(sessionAdapter, "sessionAdapter");
        this.persistentSessionService = persistentSessionServiceProvider != null ? persistentSessionServiceProvider.getIfAvailable() : null;
        this.loginThrottle = loginThrottleProvider != null ? loginThrottleProvider.getIfAvailable() : null;
        this.refusalRecorder = refusalRecorderProvider != null ? refusalRecorderProvider.getIfAvailable() : null;
        this.configuredTargets = configuredTargetsProvider != null ? configuredTargetsProvider.getIfAvailable() : null;
        this.oauthConsentService = oauthConsentServiceProvider != null ? oauthConsentServiceProvider.getIfAvailable() : null;
    }

    @GetMapping("/api/session")
    public SessionProbeResponse probe(HttpServletRequest request, Authentication authentication) {
        AdminSessionFamily family = AdminPersistentSessionService.currentRecord(request).orElse(null);
        HttpSession session = request.getSession(false);
        if (!hasAuthenticatedSession(authentication, family, session)) {
            return new SessionProbeResponse(
                settings.authMode().wire(),
                false,
                settings.bridgeDisplayName(),
                settings.targetDisplayName(),
                null,
                null
            );
        }
        SessionTiming timing = resolveSessionTiming(family, session);
        return new SessionProbeResponse(
            settings.authMode().wire(),
            true,
            settings.bridgeDisplayName(),
            settings.targetDisplayName(),
            isDynamicMultiTarget(),
            resolveCsrfToken(request),
            isStepUpFreshFor(family, session),
            settings.stepUpWindow().toSeconds(),
            sessionAdapter.effectiveIdleTimeout().toSeconds(),
            timing.maxLifetimeSeconds(),
            timing.createdAt(),
            timing.expiresAt(),
            timing.ttlMinutes(),
            timing.effectiveExpiresAt(),
            pendingOAuthConsentFlag(request)
        );
    }

    private boolean isValidHttpSession(HttpSession session) {
        return session != null
            && sessionAdapter.isAuthenticatedSession(session)
            && !sessionAdapter.isExpired(session);
    }

    private boolean hasAuthenticatedSession(Authentication authentication, AdminSessionFamily family, HttpSession session) {
        return authentication != null
            && authentication.isAuthenticated()
            && (family != null || isValidHttpSession(session));
    }

    private String resolveCsrfToken(HttpServletRequest request) {
        return AdminPersistentSessionService.currentCsrfToken(request).orElseGet(() -> {
            CsrfToken csrf = (CsrfToken) request.getAttribute(CsrfToken.class.getName());
            return csrf != null ? csrf.getToken() : null;
        });
    }

    private boolean isStepUpFreshFor(AdminSessionFamily family, HttpSession session) {
        if (family != null) {
            return sessionAdapter.isStepUpFresh(family.authTime(), settings.stepUpWindow());
        }
        return sessionAdapter.isStepUpFresh(session, settings.stepUpWindow());
    }

    private SessionTiming resolveSessionTiming(AdminSessionFamily family, HttpSession session) {
        AdminSessionPolicy policy = effectivePolicy();
        if (family != null) {
            String effective = family.effectiveExpiresAt(policy.ttlMinutes()).toString();
            return new SessionTiming(
                policy.ttlSeconds(),
                family.createdAt().toString(),
                effective,
                effective,
                policy.ttlMinutes()
            );
        }
        String created = formatInstantOrNull(sessionAdapter.createdAt(session));
        String expires = formatInstantOrNull(sessionAdapter.expiresAt(session));
        return new SessionTiming(
            sessionAdapter.effectiveMaxLifetime().toSeconds(),
            created,
            expires,
            expires,
            policy.ttlMinutes()
        );
    }

    private boolean isDynamicMultiTarget() {
        return configuredTargets != null
            ? configuredTargets.entries().size() > 1
            : settings.multiTarget();
    }

    private Boolean pendingOAuthConsentFlag(HttpServletRequest request) {
        if (oauthConsentService != null && oauthConsentService.hasPendingHandoff(OAuthHandoffCookie.read(request, settings))) {
            return Boolean.TRUE;
        }
        return null;
    }

    public ResponseEntity<Object> reauth(HttpServletRequest request, Authentication authentication) throws IOException {
        return reauth(request, null, authentication);
    }

    @PostMapping("/api/session/reauth")
    public ResponseEntity<Object> reauth(
        HttpServletRequest request,
        HttpServletResponse response,
        Authentication authentication
    ) throws IOException {
        AdminSessionFamily family = AdminPersistentSessionService.currentRecord(request).orElse(null);
        HttpSession session = request.getSession(false);
        boolean validHttpSession = isValidHttpSession(session);
        if (!hasAuthenticatedSession(authentication, family, session)) {
            return refusal(HttpStatus.UNAUTHORIZED, WebLayerErrorCode.UNAUTHENTICATED.name());
        }
        ResponseEntity<Object> formatError = validateJsonPostRequest(request);
        if (formatError != null) {
            return formatError;
        }
        if (settings.authMode() == AdminAuthMode.OIDC) {
            return handleOidcReauth(request, authentication, family, session);
        }
        return handleTokenReauth(request, response, authentication, session, validHttpSession);
    }

    private ResponseEntity<Object> validateJsonOwnerPost(HttpServletRequest request, Authentication authentication) {
        if (!isOwnerSessionValid(request, authentication)) {
            return refusal(HttpStatus.UNAUTHORIZED, WebLayerErrorCode.UNAUTHENTICATED.name());
        }
        return validateJsonPostRequest(request);
    }

    private static ResponseEntity<Object> validateJsonPostRequest(HttpServletRequest request) {
        if (hasQueryString(request)) {
            return refusal(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
        if (!isJsonContentType(request)) {
            return refusal(HttpStatus.UNSUPPORTED_MEDIA_TYPE, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
        return null;
    }

    private ResponseEntity<Object> handleOidcReauth(
        HttpServletRequest request,
        Authentication authentication,
        AdminSessionFamily family,
        HttpSession session
    ) {
        if (!isStepUpFreshFor(family, session)) {
            return refusal(HttpStatus.FORBIDDEN, AdminApiErrorCode.OWNER_REAUTH_REQUIRED.wireCode());
        }
        return ResponseEntity.ok(probe(request, authentication));
    }

    private ResponseEntity<Object> handleTokenReauth(
        HttpServletRequest request,
        HttpServletResponse response,
        Authentication authentication,
        HttpSession session,
        boolean validHttpSession
    ) throws IOException {
        SourceAddressKey source = SourceAddressKey.fromRequest(request, settings.trustProxy());
        SourceAddressKey throttleKey = source.scoped(REAUTH_THROTTLE_SCOPE);
        ResponseEntity<Object> throttled = checkReauthThrottle(source, throttleKey);
        if (throttled != null) {
            return throttled;
        }
        ParsedToken parsed = readPresentedToken(request);
        if (parsed instanceof ParsedToken.Error(String code)) {
            return refusal(HttpStatus.BAD_REQUEST, code);
        }
        String presentedToken = ((ParsedToken.Found) parsed).token();
        if (!settings.matchesAdminToken(presentedToken)) {
            return recordReauthMismatch(source, throttleKey);
        }
        recordReauthSuccess(source, throttleKey);
        if (!refreshPersistentStepUpOrInvalidate(request, response, session)) {
            return refusal(HttpStatus.UNAUTHORIZED, WebLayerErrorCode.UNAUTHENTICATED.name());
        }
        if (validHttpSession) {
            sessionAdapter.refreshStepUp(session);
        }
        return ResponseEntity.ok(probe(request, authentication));
    }

    private ResponseEntity<Object> checkReauthThrottle(SourceAddressKey source, SourceAddressKey throttleKey) {
        if (loginThrottle == null) {
            return null;
        }
        long retryAfter = loginThrottle.checkRetryAfterSeconds(throttleKey);
        if (retryAfter <= 0) {
            return null;
        }
        recordTokenMismatch(source);
        long updatedDelay = loginThrottle.recordFailure(throttleKey);
        return throttledRefusal(Math.max(retryAfter, updatedDelay));
    }

    private ResponseEntity<Object> recordReauthMismatch(SourceAddressKey source, SourceAddressKey throttleKey) {
        recordTokenMismatch(source);
        if (loginThrottle != null) {
            long delay = loginThrottle.recordFailure(throttleKey);
            if (delay > 0) {
                return throttledRefusal(delay);
            }
        }
        return refusal(HttpStatus.UNAUTHORIZED, WebLayerErrorCode.UNAUTHENTICATED.name());
    }

    private void recordReauthSuccess(SourceAddressKey source, SourceAddressKey throttleKey) {
        if (loginThrottle != null) {
            loginThrottle.recordSuccess(throttleKey);
        }
        if (refusalRecorder != null) {
            refusalRecorder.recordLoginSuccess(source);
        }
    }

    private void recordTokenMismatch(SourceAddressKey source) {
        if (refusalRecorder != null) {
            refusalRecorder.recordTokenMismatch(source);
        }
    }

    private boolean refreshPersistentStepUpOrInvalidate(
        HttpServletRequest request,
        HttpServletResponse response,
        HttpSession session
    ) {
        if (persistentSessionService == null || currentFamilyId(request) == null) {
            return true;
        }
        if (persistentSessionService.refreshStepUp(request, response).isPresent()) {
            return true;
        }
        if (session != null) {
            session.invalidate();
        }
        return false;
    }

    @GetMapping("/api/session/policy")
    public ResponseEntity<Object> getPolicy(HttpServletRequest request, Authentication authentication) {
        if (!isOwnerSessionValid(request, authentication)) {
            return refusal(HttpStatus.UNAUTHORIZED, WebLayerErrorCode.UNAUTHENTICATED.name());
        }
        if (hasQueryString(request)) {
            return refusal(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
        return ResponseEntity.ok(buildPolicyResponse(request));
    }

    @PostMapping("/api/session/policy")
    public ResponseEntity<Object> updatePolicy(
        HttpServletRequest request,
        Authentication authentication
    ) throws IOException {
        ResponseEntity<Object> invalid = validateJsonOwnerPost(request, authentication);
        if (invalid != null) {
            return invalid;
        }
        if (!isStepUpFresh(request)) {
            return refusal(HttpStatus.FORBIDDEN, AdminApiErrorCode.OWNER_REAUTH_REQUIRED.wireCode());
        }
        if (persistentSessionService == null) {
            return refusal(HttpStatus.SERVICE_UNAVAILABLE, AdminApiErrorCode.SESSION_STORE_UNAVAILABLE.wireCode());
        }
        ParsedPolicyBody parsed = readPolicyBody(request);
        if (parsed instanceof ParsedPolicyBody.Error(HttpStatus status, String code)) {
            return refusal(status, code);
        }
        int ttlMinutes = ((ParsedPolicyBody.Valid) parsed).ttlMinutes();
        try {
            AdminSessionPolicy.validateTtlMinutes(ttlMinutes);
        } catch (IllegalArgumentException ex) {
            return refusal(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
        persistentSessionService.updatePolicy(ttlMinutes, actorIdentity(authentication));
        return ResponseEntity.ok(buildPolicyResponse(request));
    }

    @PostMapping("/api/session/revoke")
    public ResponseEntity<Object> revokeSession(
        HttpServletRequest request,
        HttpServletResponse response,
        Authentication authentication
    ) throws IOException {
        ResponseEntity<Object> invalid = validateJsonOwnerPost(request, authentication);
        if (invalid != null) {
            return invalid;
        }
        if (persistentSessionService == null) {
            return refusal(HttpStatus.SERVICE_UNAVAILABLE, AdminApiErrorCode.SESSION_STORE_UNAVAILABLE.wireCode());
        }
        ParsedRevokeBody parsed = readRevokeBody(request);
        if (parsed instanceof ParsedRevokeBody.Error(HttpStatus status, String code)) {
            return refusal(status, code);
        }
        String targetFamilyId = ((ParsedRevokeBody.Valid) parsed).familyId();
        String currentFamilyId = currentFamilyId(request);
        boolean revokedCurrent = currentFamilyId != null && currentFamilyId.equals(targetFamilyId);
        boolean revoked = persistentSessionService.revokeFamily(targetFamilyId, actorIdentity(authentication));
        if (revokedCurrent) {
            HttpSession session = request.getSession(false);
            if (session != null) {
                session.invalidate();
            }
            if (response != null) {
                persistentSessionService.clearAllSessionCookies(response);
            }
        }
        AdminPersistentSessionService.SessionsOverview overview = persistentSessionService.overview(revokedCurrent ? null : currentFamilyId);
        return ResponseEntity.ok(new SessionRevokeResponse(
            revoked,
            revokedCurrent,
            toActiveSessionItems(overview.activeSessions())
        ));
    }

    @PostMapping("/api/session/revoke-all")
    public ResponseEntity<Object> revokeAllSessions(
        HttpServletRequest request,
        HttpServletResponse response,
        Authentication authentication
    ) {
        if (!isOwnerSessionValid(request, authentication)) {
            return refusal(HttpStatus.UNAUTHORIZED, WebLayerErrorCode.UNAUTHENTICATED.name());
        }
        if (hasQueryString(request)) {
            return refusal(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
        if (persistentSessionService == null || response == null) {
            return refusal(HttpStatus.SERVICE_UNAVAILABLE, AdminApiErrorCode.SESSION_STORE_UNAVAILABLE.wireCode());
        }
        int revokedCount = persistentSessionService.revokeAll(request, response, actorIdentity(authentication));
        return ResponseEntity.ok(new SessionRevokeAllResponse(revokedCount, true));
    }

    private SessionPolicyResponse buildPolicyResponse(HttpServletRequest request) {
        String currentFamilyId = currentFamilyId(request);
        String csrfToken = AdminPersistentSessionService.currentCsrfToken(request).orElse(null);
        if (persistentSessionService != null) {
            AdminPersistentSessionService.SessionsOverview overview = persistentSessionService.overview(currentFamilyId);
            AdminSessionPolicy policy = overview.policy();
            AdminSessionFamily current = AdminPersistentSessionService.currentRecord(request).orElse(null);
            String effectiveExpiresAt = current != null
                ? current.effectiveExpiresAt(policy.ttlMinutes()).toString()
                : formatInstantOrNull(sessionAdapter.expiresAt(request.getSession(false)));
            return new SessionPolicyResponse(
                policy.ttlMinutes(),
                AdminSessionPolicy.MIN_TTL_MINUTES,
                AdminSessionPolicy.MAX_TTL_MINUTES,
                AdminSessionPolicy.DEFAULT_TTL_MINUTES,
                policy.updatedBy(),
                policy.updatedAt().toString(),
                currentFamilyId,
                effectiveExpiresAt,
                csrfToken,
                toActiveSessionItems(overview.activeSessions())
            );
        }
        AdminSessionPolicy fallback = effectivePolicy();
        return new SessionPolicyResponse(
            fallback.ttlMinutes(),
            AdminSessionPolicy.MIN_TTL_MINUTES,
            AdminSessionPolicy.MAX_TTL_MINUTES,
            AdminSessionPolicy.DEFAULT_TTL_MINUTES,
            fallback.updatedBy(),
            fallback.updatedAt().toString(),
            currentFamilyId,
            formatInstantOrNull(sessionAdapter.expiresAt(request.getSession(false))),
            csrfToken,
            List.of()
        );
    }

    private static List<ActiveSessionItem> toActiveSessionItems(List<AdminPersistentSessionService.ActiveSessionView> views) {
        return views.stream()
            .map(v -> new ActiveSessionItem(
                v.familyId(),
                v.shortId(),
                v.authMode(),
                v.clientFamily(),
                v.createdAt().toString(),
                v.lastSeenAt().toString(),
                v.effectiveExpiresAt().toString(),
                v.current()
            ))
            .toList();
    }

    private static String currentFamilyId(HttpServletRequest request) {
        AdminSessionFamily attr = AdminPersistentSessionService.currentRecord(request).orElse(null);
        if (attr != null) {
            return attr.familyId();
        }
        HttpSession session = request.getSession(false);
        Object raw = session != null ? session.getAttribute(AdminPersistentSessionService.FAMILY_ID_ATTR) : null;
        return raw instanceof String s && !s.isBlank() ? s : null;
    }

    private static String actorIdentity(Authentication authentication) {
        if (authentication != null && authentication.getPrincipal() instanceof AdminPrincipal principal) {
            return principal.ownerIdentity();
        }
        return "owner";
    }

    private boolean isOwnerSessionValid(HttpServletRequest request, Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            return false;
        }
        boolean hasOwner = authentication.getAuthorities().stream()
            .anyMatch(a -> BearerTokenAuthenticationProvider.ROLE_OWNER.equals(a.getAuthority()));
        if (!hasOwner) {
            return false;
        }
        AdminSessionFamily rec = AdminPersistentSessionService.currentRecord(request).orElse(null);
        if (rec != null) {
            return persistentSessionService == null || persistentSessionService.isFamilyStillActive(rec);
        }
        HttpSession session = request.getSession(false);
        return session != null && sessionAdapter.isAuthenticatedSession(session) && !sessionAdapter.isExpired(session);
    }

    private boolean isStepUpFresh(HttpServletRequest request) {
        AdminSessionFamily family = AdminPersistentSessionService.currentRecord(request).orElse(null);
        if (family != null) {
            return sessionAdapter.isStepUpFresh(family.authTime(), settings.stepUpWindow());
        }
        HttpSession session = request.getSession(false);
        return session != null && sessionAdapter.isStepUpFresh(session, settings.stepUpWindow());
    }

    private AdminSessionPolicy effectivePolicy() {
        if (persistentSessionService != null) {
            return persistentSessionService.currentPolicy();
        }
        long minutes = Math.clamp(
            sessionAdapter.effectiveMaxLifetime().toMinutes(),
            AdminSessionPolicy.MIN_TTL_MINUTES,
            AdminSessionPolicy.MAX_TTL_MINUTES
        );
        return new AdminSessionPolicy((int) minutes, "system", Instant.EPOCH);
    }

    private static String formatInstantOrNull(Instant instant) {
        return instant != null ? instant.toString() : null;
    }

    private static boolean hasQueryString(HttpServletRequest request) {
        String q = request.getQueryString();
        return q != null && !q.isEmpty();
    }

    private static boolean isJsonContentType(HttpServletRequest request) {
        return AdminRequestPolicy.hasAllowedContentEncoding(request)
            && AdminRequestPolicy.hasMediaType(request, MediaType.APPLICATION_JSON_VALUE, false);
    }

    private static Optional<String> decodeStrictUtf8(byte[] bytes) {
        try {
            return Optional.of(AdminRequestPolicy.decodeUtf8Strict(bytes));
        } catch (CharacterCodingException ex) {
            return Optional.empty();
        }
    }

    private static ParsedPolicyBody readPolicyBody(HttpServletRequest request) throws IOException {
        byte[] bytes = readBoundedBody(request);
        if (bytes == null) {
            return new ParsedPolicyBody.Error(HttpStatus.CONTENT_TOO_LARGE, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
        if (bytes.length == 0) {
            return new ParsedPolicyBody.Error(HttpStatus.BAD_REQUEST, AdminApiErrorCode.INVALID_JSON.wireCode());
        }
        String body = decodeStrictUtf8(bytes).orElse(null);
        if (body == null) {
            return new ParsedPolicyBody.Error(HttpStatus.BAD_REQUEST, AdminApiErrorCode.INVALID_JSON.wireCode());
        }
        Long ttlMinutes = null;
        try (JsonParser parser = JSON.createParser(ObjectReadContext.empty(), body)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                return new ParsedPolicyBody.Error(HttpStatus.BAD_REQUEST, AdminApiErrorCode.INVALID_JSON.wireCode());
            }
            JsonToken keyTok;
            while ((keyTok = parser.nextToken()) != JsonToken.END_OBJECT) {
                if (keyTok != JsonToken.PROPERTY_NAME) {
                    return new ParsedPolicyBody.Error(HttpStatus.BAD_REQUEST, AdminApiErrorCode.INVALID_JSON.wireCode());
                }
                String field = parser.currentName();
                JsonToken valTok = parser.nextToken();
                if (!"ttlMinutes".equals(field) || valTok != JsonToken.VALUE_NUMBER_INT || ttlMinutes != null) {
                    return new ParsedPolicyBody.Error(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
                }
                ttlMinutes = parser.getLongValue();
            }
            if (parser.nextToken() != null) {
                return new ParsedPolicyBody.Error(HttpStatus.BAD_REQUEST, AdminApiErrorCode.INVALID_JSON.wireCode());
            }
        } catch (JacksonException ex) {
            return new ParsedPolicyBody.Error(HttpStatus.BAD_REQUEST, AdminApiErrorCode.INVALID_JSON.wireCode());
        }
        if (ttlMinutes == null || ttlMinutes < Integer.MIN_VALUE || ttlMinutes > Integer.MAX_VALUE) {
            return new ParsedPolicyBody.Error(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
        return new ParsedPolicyBody.Valid(ttlMinutes.intValue());
    }

    private static ParsedRevokeBody readRevokeBody(HttpServletRequest request) throws IOException {
        byte[] bytes = readBoundedBody(request);
        if (bytes == null) {
            return new ParsedRevokeBody.Error(HttpStatus.CONTENT_TOO_LARGE, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
        if (bytes.length == 0) {
            return new ParsedRevokeBody.Error(HttpStatus.BAD_REQUEST, AdminApiErrorCode.INVALID_JSON.wireCode());
        }
        String body = decodeStrictUtf8(bytes).orElse(null);
        if (body == null) {
            return new ParsedRevokeBody.Error(HttpStatus.BAD_REQUEST, AdminApiErrorCode.INVALID_JSON.wireCode());
        }
        String familyId = null;
        try (JsonParser parser = JSON.createParser(ObjectReadContext.empty(), body)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                return new ParsedRevokeBody.Error(HttpStatus.BAD_REQUEST, AdminApiErrorCode.INVALID_JSON.wireCode());
            }
            JsonToken keyTok;
            while ((keyTok = parser.nextToken()) != JsonToken.END_OBJECT) {
                if (keyTok != JsonToken.PROPERTY_NAME) {
                    return new ParsedRevokeBody.Error(HttpStatus.BAD_REQUEST, AdminApiErrorCode.INVALID_JSON.wireCode());
                }
                String field = parser.currentName();
                JsonToken valTok = parser.nextToken();
                if (!"familyId".equals(field) || valTok != JsonToken.VALUE_STRING || familyId != null) {
                    return new ParsedRevokeBody.Error(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
                }
                familyId = parser.getString();
            }
            if (parser.nextToken() != null) {
                return new ParsedRevokeBody.Error(HttpStatus.BAD_REQUEST, AdminApiErrorCode.INVALID_JSON.wireCode());
            }
        } catch (JacksonException ex) {
            return new ParsedRevokeBody.Error(HttpStatus.BAD_REQUEST, AdminApiErrorCode.INVALID_JSON.wireCode());
        }
        if (familyId == null || familyId.isBlank() || Utf8Text.hasInvalidOrHiddenCharacters(familyId)) {
            return new ParsedRevokeBody.Error(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
        try {
            UUID parsedUuid = UUID.fromString(familyId);
            if (!parsedUuid.toString().equals(familyId)) {
                return new ParsedRevokeBody.Error(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
            }
            return new ParsedRevokeBody.Valid(parsedUuid.toString());
        } catch (IllegalArgumentException ex) {
            return new ParsedRevokeBody.Error(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
    }

    private static ResponseEntity<Object> refusal(HttpStatus status, String code) {
        ProblemDetail problem = ProblemDetail.forStatus(status);
        problem.setType(URI.create("urn:opermand:error:" + code));
        problem.setTitle(code);
        problem.setProperty("code", code);
        problem.setProperty("retryable", Boolean.FALSE);
        problem.setProperty("executionAttempted", Boolean.FALSE);
        return ResponseEntity.status(status)
            .contentType(MediaType.APPLICATION_PROBLEM_JSON)
            .body(problem);
    }

    private static ResponseEntity<Object> throttledRefusal(long retryAfterSeconds) {
        String code = WebLayerErrorCode.LOGIN_THROTTLED.name();
        ProblemDetail problem = ProblemDetail.forStatus(HttpStatus.TOO_MANY_REQUESTS);
        problem.setType(URI.create("urn:opermand:error:" + code));
        problem.setTitle(code);
        problem.setProperty("code", code);
        problem.setProperty("retryable", Boolean.TRUE);
        problem.setProperty("executionAttempted", Boolean.FALSE);
        problem.setProperty("retryAfterSeconds", retryAfterSeconds);
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
            .header(HttpHeaders.RETRY_AFTER, Long.toString(Math.max(1L, retryAfterSeconds)))
            .contentType(MediaType.APPLICATION_PROBLEM_JSON)
            .body(problem);
    }

    private static ParsedToken readPresentedToken(HttpServletRequest request) throws IOException {
        byte[] bytes = readBoundedBody(request);
        if (bytes == null) {
            return new ParsedToken.Error(RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
        if (bytes.length == 0) {
            return new ParsedToken.Found(null);
        }
        String body = decodeStrictUtf8(bytes).orElse(null);
        if (body == null) {
            return new ParsedToken.Error(AdminApiErrorCode.INVALID_JSON.wireCode());
        }
        try (JsonParser parser = JSON.createParser(ObjectReadContext.empty(), body)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                return new ParsedToken.Error(AdminApiErrorCode.INVALID_JSON.wireCode());
            }
            String tokenValue = null;
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                if (parser.currentToken() != JsonToken.PROPERTY_NAME) {
                    return new ParsedToken.Error(AdminApiErrorCode.INVALID_JSON.wireCode());
                }
                String field = parser.currentName();
                JsonToken token = parser.nextToken();
                if ("token".equals(field)) {
                    if (token != JsonToken.VALUE_STRING || tokenValue != null) {
                        return new ParsedToken.Error(RequestErrorCode.INVALID_OPERATION_INPUT.name());
                    }
                    tokenValue = parser.getString();
                } else {
                    return new ParsedToken.Error(RequestErrorCode.INVALID_OPERATION_INPUT.name());
                }
            }
            if (parser.nextToken() != null) {
                return new ParsedToken.Error(AdminApiErrorCode.INVALID_JSON.wireCode());
            }
            return new ParsedToken.Found(tokenValue);
        } catch (JacksonException ex) {
            return new ParsedToken.Error(AdminApiErrorCode.INVALID_JSON.wireCode());
        }
    }

    private static byte[] readBoundedBody(HttpServletRequest request) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[512];
        try (InputStream in = request.getInputStream()) {
            int n;
            while ((n = in.read(buf)) != -1) {
                if (out.size() + n > MAX_REAUTH_BODY_BYTES) {
                    return null;
                }
                out.write(buf, 0, n);
            }
        }
        return out.toByteArray();
    }

    private record SessionTiming(
        long maxLifetimeSeconds,
        String createdAt,
        String expiresAt,
        String effectiveExpiresAt,
        int ttlMinutes
    ) {
    }

    private sealed interface ParsedPolicyBody permits ParsedPolicyBody.Valid, ParsedPolicyBody.Error {
        record Valid(int ttlMinutes) implements ParsedPolicyBody { }
        record Error(HttpStatus status, String code) implements ParsedPolicyBody { }
    }

    private sealed interface ParsedRevokeBody permits ParsedRevokeBody.Valid, ParsedRevokeBody.Error {
        record Valid(String familyId) implements ParsedRevokeBody { }
        record Error(HttpStatus status, String code) implements ParsedRevokeBody { }
    }

    private sealed interface ParsedToken permits ParsedToken.Found, ParsedToken.Error {
        record Found(String token) implements ParsedToken { }
        record Error(String code) implements ParsedToken { }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SessionProbeResponse(
        String mode,
        boolean authenticated,
        String bridgeDisplayName,
        String targetDisplayName,
        Boolean multiTarget,
        String csrfToken,
        Boolean stepUpFresh,
        Long stepUpWindowSeconds,
        Long idleTimeoutSeconds,
        Long maxLifetimeSeconds,
        String sessionCreatedAt,
        String sessionExpiresAt,
        Integer ttlMinutes,
        String effectiveExpiresAt,
        Boolean hasPendingOAuthConsent
    ) {
        public SessionProbeResponse(
            String mode,
            boolean authenticated,
            String bridgeDisplayName,
            String targetDisplayName,
            Boolean multiTarget,
            String csrfToken
        ) {
            this(mode, authenticated, bridgeDisplayName, targetDisplayName, multiTarget, csrfToken, null, null, null, null, null, null, null, null, null);
        }

        public SessionProbeResponse(
            String mode,
            boolean authenticated,
            String bridgeDisplayName,
            String targetDisplayName,
            Boolean multiTarget,
            String csrfToken,
            Boolean stepUpFresh,
            Long stepUpWindowSeconds
        ) {
            this(mode, authenticated, bridgeDisplayName, targetDisplayName, multiTarget, csrfToken, stepUpFresh, stepUpWindowSeconds, null, null, null, null, null, null, null);
        }

        public SessionProbeResponse(
            String mode,
            boolean authenticated,
            String bridgeDisplayName,
            String targetDisplayName,
            Boolean multiTarget,
            String csrfToken,
            Boolean stepUpFresh,
            Long stepUpWindowSeconds,
            Long idleTimeoutSeconds,
            Long maxLifetimeSeconds,
            String sessionCreatedAt,
            String sessionExpiresAt
        ) {
            this(mode, authenticated, bridgeDisplayName, targetDisplayName, multiTarget, csrfToken, stepUpFresh, stepUpWindowSeconds,
                idleTimeoutSeconds, maxLifetimeSeconds, sessionCreatedAt, sessionExpiresAt, null, null, null);
        }

        public SessionProbeResponse(
            String mode,
            boolean authenticated,
            String bridgeDisplayName,
            String targetDisplayName,
            Boolean multiTarget,
            String csrfToken,
            Boolean stepUpFresh,
            Long stepUpWindowSeconds,
            Long idleTimeoutSeconds,
            Long maxLifetimeSeconds,
            String sessionCreatedAt,
            String sessionExpiresAt,
            Integer ttlMinutes,
            String effectiveExpiresAt
        ) {
            this(mode, authenticated, bridgeDisplayName, targetDisplayName, multiTarget, csrfToken, stepUpFresh, stepUpWindowSeconds,
                idleTimeoutSeconds, maxLifetimeSeconds, sessionCreatedAt, sessionExpiresAt, ttlMinutes, effectiveExpiresAt, null);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ActiveSessionItem(
        String familyId,
        String shortId,
        String authMode,
        String clientFamily,
        String createdAt,
        String lastSeenAt,
        String effectiveExpiresAt,
        boolean current
    ) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SessionPolicyResponse(
        int ttlMinutes,
        int minTtlMinutes,
        int maxTtlMinutes,
        int defaultTtlMinutes,
        String updatedBy,
        String updatedAt,
        String currentFamilyId,
        String effectiveExpiresAt,
        String csrfToken,
        List<ActiveSessionItem> activeSessions
    ) {
    }

    public record SessionRevokeResponse(
        boolean revoked,
        boolean revokedCurrent,
        List<ActiveSessionItem> activeSessions
    ) {
    }

    public record SessionRevokeAllResponse(
        int revokedCount,
        boolean signedOut
    ) {
    }
}
