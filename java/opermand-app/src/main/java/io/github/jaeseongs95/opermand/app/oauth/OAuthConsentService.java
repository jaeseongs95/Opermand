package io.github.jaeseongs95.opermand.app.oauth;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.AuthCodeRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.ClientRow;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthAuthCodeId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthClientId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthOwnerIdFormat;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthRegistrationKind;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthScope;

/**
 * Browser-bound OAuth 2.1 consent &amp; handoff service (Consent Fixation / Open Redirect defense).
 * Uses atomic CAS 1 to consume single-use handoff cookies and issue short-lived authorization codes.
 */
@Service
public final class OAuthConsentService {

    public static final int MAX_PENDING_HANDOFFS = 256;
    private static final int MAX_STATE_LENGTH = 1000;
    private static final String MSG_HANDOFF_CONSUMED = "Consent handoff already consumed";

    private final OAuthServerSettings settings;
    private final OAuthServerSettings.RuntimePolicyHolder policyHolder;
    private final OAuthRepository repository;
    private final OAuthUriPolicy uriPolicy;
    private final TransactionTemplate tx;
    private final TransactionTemplate readTx;
    private final Clock clock;
    private final SecureRandom random;

    public OAuthConsentService(
        OAuthServerRuntime runtime,
        OAuthRepository repository,
        PlatformTransactionManager txManager
    ) {
        Objects.requireNonNull(runtime, "runtime");
        this.settings = runtime.settings();
        this.policyHolder = runtime.policyHolder();
        this.uriPolicy = runtime.uriPolicy();
        this.clock = runtime.clock();
        this.random = runtime.random();
        this.repository = Objects.requireNonNull(repository, "repository");
        this.tx = new TransactionTemplate(Objects.requireNonNull(txManager, "txManager"));
        TransactionTemplate ro = new TransactionTemplate(txManager);
        ro.setReadOnly(true);
        this.readTx = ro;
    }

    public record AuthorizeRequest(
        String clientId,
        String redirectUri,
        String responseType,
        String codeChallenge,
        String codeChallengeMethod,
        String resource,
        String scope,
        String state
    ) {
    }

    public sealed interface HandoffResult permits HandoffResult.Created, HandoffResult.Rejected {
        record Created(String rawHandoffToken, long ttlSeconds) implements HandoffResult {
        }

        record Rejected(OAuthProtocolError error, String message) implements HandoffResult {
        }
    }

    public record ConsentSummary(
        String clientId,
        String clientName,
        OAuthRegistrationKind registrationKind,
        String redirectUri,
        String redirectHost,
        String resourceUri,
        List<String> scopes,
        String suggestedOwnerId,
        Instant expiresAt
    ) {
    }

    public sealed interface ConsentDecisionResult permits ConsentDecisionResult.Redirect, ConsentDecisionResult.Rejected {
        record Redirect(String redirectUrl) implements ConsentDecisionResult {
        }

        record Rejected(OAuthProtocolError error, String message) implements ConsentDecisionResult {
        }
    }

    private record ValidatedAuthorizeInput(OAuthClientId clientId, String normalizedResource, Set<OAuthScope> scopes) {
    }

    public HandoffResult createHandoff(AuthorizeRequest req) {
        HandoffResult.Rejected validationError = validateAuthorizeParams(req);
        if (validationError != null) {
            return validationError;
        }
        ValidatedAuthorizeInput validated = resolveAuthorizeInput(req);
        OAuthRuntimePolicy policy = policyHolder.current();
        Instant now = clock.instant();
        return tx.execute(status -> persistHandoff(req, validated, policy, now));
    }

    private HandoffResult.Rejected validateAuthorizeParams(AuthorizeRequest req) {
        if (!settings.adminOAuthEnabled()) {
            return new HandoffResult.Rejected(OAuthProtocolError.TEMPORARILY_UNAVAILABLE, "Admin OAuth is disabled");
        }
        if (!OAuthProtocolConstants.RESPONSE_TYPE_CODE.equals(req.responseType())) {
            return new HandoffResult.Rejected(OAuthProtocolError.INVALID_REQUEST, "response_type must be code");
        }
        if (!OAuthProtocolConstants.PKCE_METHOD_S256.equals(req.codeChallengeMethod())
            || !OAuthTokens.isValidPkceChallenge(req.codeChallenge())) {
            return new HandoffResult.Rejected(OAuthProtocolError.INVALID_REQUEST, "PKCE S256 code_challenge is required");
        }
        if (req.state() != null && req.state().length() > MAX_STATE_LENGTH) {
            return new HandoffResult.Rejected(OAuthProtocolError.INVALID_REQUEST, "state is too long");
        }
        if (!isValidClientId(req.clientId())) {
            return new HandoffResult.Rejected(OAuthProtocolError.INVALID_CLIENT, "Unknown client_id");
        }
        if (!matchesConfiguredResource(req.resource())) {
            return new HandoffResult.Rejected(OAuthProtocolError.INVALID_TARGET, "Invalid or mismatched resource parameter");
        }
        return validateRequestedScopes(req.scope());
    }

    private static boolean isValidClientId(String rawClientId) {
        try {
            new OAuthClientId(rawClientId);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private boolean matchesConfiguredResource(String requestedResource) {
        try {
            String expected = uriPolicy.normalizeResourceUrl(settings.adminMcpResourceUrl());
            String requested = uriPolicy.normalizeResourceUrl(requestedResource);
            return expected.equals(requested);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static HandoffResult.Rejected validateRequestedScopes(String rawScope) {
        try {
            Set<OAuthScope> scopes = parseScopesOrDefault(rawScope);
            if (!scopes.contains(OAuthScope.MCP_TOOLS)) {
                return new HandoffResult.Rejected(OAuthProtocolError.INVALID_SCOPE, "mcp:tools scope is required");
            }
            return null;
        } catch (IllegalArgumentException e) {
            return new HandoffResult.Rejected(OAuthProtocolError.INVALID_SCOPE, "Unsupported scope");
        }
    }

    private ValidatedAuthorizeInput resolveAuthorizeInput(AuthorizeRequest req) {
        return new ValidatedAuthorizeInput(
            new OAuthClientId(req.clientId()),
            uriPolicy.normalizeResourceUrl(req.resource()),
            parseScopesOrDefault(req.scope())
        );
    }

    private static Set<OAuthScope> parseScopesOrDefault(String rawScope) {
        return (rawScope == null || rawScope.isBlank())
            ? Set.of(OAuthScope.MCP_TOOLS)
            : OAuthScope.parseSpaceDelimited(rawScope);
    }

    private HandoffResult persistHandoff(
        AuthorizeRequest req,
        ValidatedAuthorizeInput validated,
        OAuthRuntimePolicy policy,
        Instant now
    ) {
        if (repository.countPendingHandoffs(now) >= MAX_PENDING_HANDOFFS) {
            return new HandoffResult.Rejected(OAuthProtocolError.TEMPORARILY_UNAVAILABLE, "Too many pending authorization handoffs");
        }
        ClientRow client = repository.findClient(validated.clientId()).orElse(null);
        if (client == null || client.isRevoked()) {
            return new HandoffResult.Rejected(OAuthProtocolError.INVALID_CLIENT, "Unknown or revoked client");
        }
        if (!uriPolicy.matchesRegisteredRedirectUri(req.redirectUri(), client.redirectUris(), client.registrationKind())) {
            return new HandoffResult.Rejected(OAuthProtocolError.INVALID_REDIRECT_URI, "redirect_uri is not registered for client");
        }
        String rawHandoff = OAuthTokens.randomOpaqueToken(random, 32);
        String handoffHash = OAuthTokens.sha256Hex(rawHandoff);
        Instant handoffExp = now.plus(policy.handoffTtl());
        repository.insertHandoff(new AuthCodeRow(
            OAuthAuthCodeId.random(),
            handoffHash,
            null,
            validated.clientId(),
            null,
            null,
            req.redirectUri(),
            req.state(),
            req.codeChallenge(),
            validated.normalizedResource(),
            OAuthScope.formatSpaceDelimited(validated.scopes()),
            now,
            handoffExp,
            null,
            null,
            null,
            null
        ));
        return new HandoffResult.Created(rawHandoff, policy.handoffTtl().toSeconds());
    }

    /** Server-side check for {@code GET /api/session} (called only on authenticated owner sessions). */
    public boolean hasPendingHandoff(String rawHandoffCookie) {
        if (!settings.adminOAuthEnabled() || rawHandoffCookie == null || rawHandoffCookie.isBlank()) {
            return false;
        }
        String hash = OAuthTokens.sha256Hex(rawHandoffCookie);
        Instant now = clock.instant();
        return Boolean.TRUE.equals(readTx.execute(status -> repository.existsUnconsumedHandoff(hash, now)));
    }

    public Optional<ConsentSummary> currentConsent(String rawHandoffCookie) {
        if (!settings.adminOAuthEnabled() || rawHandoffCookie == null || rawHandoffCookie.isBlank()) {
            return Optional.empty();
        }
        String hash = OAuthTokens.sha256Hex(rawHandoffCookie);
        Instant now = clock.instant();
        return readTx.execute(status -> loadConsentSummary(hash, now));
    }

    private Optional<ConsentSummary> loadConsentSummary(String handoffHash, Instant now) {
        AuthCodeRow row = repository.findAuthCodeByHandoffHash(handoffHash).orElse(null);
        if (row == null || row.handedOffAt() != null || !row.handoffExpiresAt().isAfter(now)) {
            return Optional.empty();
        }
        ClientRow client = repository.findClient(row.clientId()).orElse(null);
        if (client == null || client.isRevoked()) {
            return Optional.empty();
        }
        List<String> scopes = OAuthScope.parseSpaceDelimited(row.grantedScopes()).stream()
            .map(OAuthScope::wire)
            .toList();
        return Optional.of(new ConsentSummary(
            client.clientId().value(),
            client.clientName(),
            client.registrationKind(),
            row.redirectUri(),
            uriPolicy.hostOf(row.redirectUri()),
            row.resourceUri(),
            scopes,
            suggestOwnerId(client.clientId()),
            row.handoffExpiresAt()
        ));
    }

    public ConsentDecisionResult decideConsent(String rawHandoffCookie, boolean approve, String requestedOwnerId, String approvedBy) {
        if (!settings.adminOAuthEnabled() || rawHandoffCookie == null || rawHandoffCookie.isBlank()) {
            return new ConsentDecisionResult.Rejected(OAuthProtocolError.INVALID_REQUEST, "Missing OAuth consent handoff");
        }
        String handoffHash = OAuthTokens.sha256Hex(rawHandoffCookie);
        OAuthRuntimePolicy policy = policyHolder.current();
        Instant now = clock.instant();
        return tx.execute(status -> executeConsentDecision(handoffHash, approve, requestedOwnerId, approvedBy, policy, now));
    }

    private ConsentDecisionResult executeConsentDecision(
        String handoffHash,
        boolean approve,
        String requestedOwnerId,
        String approvedBy,
        OAuthRuntimePolicy policy,
        Instant now
    ) {
        AuthCodeRow row = repository.findAuthCodeByHandoffHash(handoffHash).orElse(null);
        if (row == null || row.handedOffAt() != null || !row.handoffExpiresAt().isAfter(now)) {
            return new ConsentDecisionResult.Rejected(OAuthProtocolError.INVALID_GRANT, "Consent handoff expired or already used");
        }
        ClientRow client = repository.findClient(row.clientId()).orElse(null);
        if (client == null || client.isRevoked()) {
            return new ConsentDecisionResult.Rejected(OAuthProtocolError.INVALID_CLIENT, "Client is revoked");
        }
        if (!approve) {
            return denyHandoff(row, handoffHash, approvedBy, now);
        }
        return approveHandoff(row, client, handoffHash, requestedOwnerId, approvedBy, policy, now);
    }

    private ConsentDecisionResult denyHandoff(AuthCodeRow row, String handoffHash, String approvedBy, Instant now) {
        if (repository.consumeHandoffDenied(handoffHash, now, approvedBy) != 1) {
            return new ConsentDecisionResult.Rejected(OAuthProtocolError.INVALID_GRANT, MSG_HANDOFF_CONSUMED);
        }
        return new ConsentDecisionResult.Redirect(
            buildErrorRedirect(row.redirectUri(), OAuthProtocolConstants.ERROR_ACCESS_DENIED, row.clientState())
        );
    }

    private ConsentDecisionResult approveHandoff(
        AuthCodeRow row,
        ClientRow client,
        String handoffHash,
        String requestedOwnerId,
        String approvedBy,
        OAuthRuntimePolicy policy,
        Instant now
    ) {
        String resolvedOwner = (requestedOwnerId == null || requestedOwnerId.isBlank())
            ? suggestOwnerId(client.clientId())
            : requestedOwnerId.trim();
        OwnerId validatedOwner;
        try {
            validatedOwner = OAuthOwnerIdFormat.parse(resolvedOwner);
        } catch (IllegalArgumentException e) {
            return new ConsentDecisionResult.Rejected(OAuthProtocolError.INVALID_REQUEST, e.getMessage());
        }
        String rawCode = OAuthTokens.randomOpaqueToken(random, 32);
        String codeHash = OAuthTokens.sha256Hex(rawCode);
        int updated = repository.consumeHandoffAndIssueCode(
            handoffHash, now, codeHash, validatedOwner.value(), approvedBy, now.plus(policy.authCodeTtl())
        );
        if (updated != 1) {
            return new ConsentDecisionResult.Rejected(OAuthProtocolError.INVALID_GRANT, MSG_HANDOFF_CONSUMED);
        }
        return new ConsentDecisionResult.Redirect(buildCodeRedirect(row.redirectUri(), rawCode, row.clientState()));
    }

    private static String suggestOwnerId(OAuthClientId clientId) {
        String suffix = clientId.value().replaceFirst("^" + OAuthProtocolConstants.CLIENT_ID_PREFIX, "")
            .toLowerCase(Locale.ROOT)
            .replaceAll("[^a-z0-9._-]", "-");
        if (suffix.isEmpty() || !Character.isLetterOrDigit(suffix.charAt(0))) {
            suffix = "c" + suffix;
        }
        if (suffix.length() > 62) {
            suffix = suffix.substring(0, 62);
        }
        return OAuthOwnerIdFormat.PREFIX + suffix;
    }

    private static String buildCodeRedirect(String redirectUri, String code, String state) {
        return appendQueryParams(redirectUri, "code", code, state);
    }

    private static String buildErrorRedirect(String redirectUri, String error, String state) {
        return appendQueryParams(redirectUri, "error", error, state);
    }

    private static String appendQueryParams(String redirectUri, String key, String value, String state) {
        String sep = redirectUri.contains("?") ? "&" : "?";
        StringBuilder sb = new StringBuilder(redirectUri)
            .append(sep).append(key).append('=').append(urlEncode(value));
        if (state != null && !state.isEmpty()) {
            sb.append("&state=").append(urlEncode(state));
        }
        return sb.toString();
    }

    private static String urlEncode(String v) {
        return URLEncoder.encode(v, StandardCharsets.UTF_8);
    }
}
