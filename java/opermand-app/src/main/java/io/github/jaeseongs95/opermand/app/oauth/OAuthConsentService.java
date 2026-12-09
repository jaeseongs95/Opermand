package io.github.jaeseongs95.opermand.app.oauth;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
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
 * Browser-bound OAuth 2.1 consent & handoff service (Consent Fixation / Open Redirect defense).
 * Uses atomic CAS 1 to consume single-use handoff cookies and issue short-lived authorization codes.
 */
@Service
public final class OAuthConsentService {

    public static final int MAX_PENDING_HANDOFFS = 256;

    private final OAuthServerSettings settings;
    private final OAuthServerSettings.RuntimePolicyHolder policyHolder;
    private final OAuthRepository repository;
    private final OAuthUriPolicy uriPolicy;
    private final TransactionTemplate tx;
    private final TransactionTemplate readTx;
    private final Clock clock;
    private final SecureRandom random;

    public OAuthConsentService(
        OAuthServerSettings settings,
        OAuthServerSettings.RuntimePolicyHolder policyHolder,
        OAuthRepository repository,
        OAuthUriPolicy uriPolicy,
        PlatformTransactionManager txManager,
        Clock clock,
        SecureRandom random
    ) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.policyHolder = Objects.requireNonNull(policyHolder, "policyHolder");
        this.repository = Objects.requireNonNull(repository, "repository");
        this.uriPolicy = Objects.requireNonNull(uriPolicy, "uriPolicy");
        this.tx = new TransactionTemplate(Objects.requireNonNull(txManager, "txManager"));
        TransactionTemplate ro = new TransactionTemplate(txManager);
        ro.setReadOnly(true);
        this.readTx = ro;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.random = Objects.requireNonNull(random, "random");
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

    public HandoffResult createHandoff(AuthorizeRequest req) {
        if (!settings.adminOAuthEnabled()) {
            return new HandoffResult.Rejected(OAuthProtocolError.TEMPORARILY_UNAVAILABLE, "Admin OAuth is disabled");
        }
        if (!"code".equals(req.responseType())) {
            return new HandoffResult.Rejected(OAuthProtocolError.INVALID_REQUEST, "response_type must be code");
        }
        if (!"S256".equals(req.codeChallengeMethod()) || !OAuthTokens.isValidPkceChallenge(req.codeChallenge())) {
            return new HandoffResult.Rejected(OAuthProtocolError.INVALID_REQUEST, "PKCE S256 code_challenge is required");
        }
        if (req.state() != null && req.state().length() > 1000) {
            return new HandoffResult.Rejected(OAuthProtocolError.INVALID_REQUEST, "state is too long");
        }
        OAuthClientId clientId;
        try {
            clientId = new OAuthClientId(req.clientId());
        } catch (RuntimeException e) {
            return new HandoffResult.Rejected(OAuthProtocolError.INVALID_CLIENT, "Unknown client_id");
        }
        String normalizedExpectedResource;
        String normalizedRequestedResource;
        try {
            normalizedExpectedResource = uriPolicy.normalizeResourceUrl(settings.adminMcpResourceUrl());
            normalizedRequestedResource = uriPolicy.normalizeResourceUrl(req.resource());
        } catch (IllegalArgumentException e) {
            return new HandoffResult.Rejected(OAuthProtocolError.INVALID_TARGET, "Invalid resource parameter");
        }
        if (!normalizedExpectedResource.equals(normalizedRequestedResource)) {
            return new HandoffResult.Rejected(OAuthProtocolError.INVALID_TARGET, "resource does not match configured MCP resource URL");
        }
        Set<OAuthScope> scopes;
        try {
            scopes = (req.scope() == null || req.scope().isBlank())
                ? Set.of(OAuthScope.MCP_TOOLS)
                : OAuthScope.parseSpaceDelimited(req.scope());
        } catch (IllegalArgumentException e) {
            return new HandoffResult.Rejected(OAuthProtocolError.INVALID_SCOPE, "Unsupported scope");
        }
        if (!scopes.contains(OAuthScope.MCP_TOOLS)) {
            return new HandoffResult.Rejected(OAuthProtocolError.INVALID_SCOPE, "mcp:tools scope is required");
        }

        OAuthRuntimePolicy policy = policyHolder.current();
        Instant now = clock.instant();
        return tx.execute(status -> {
            if (repository.countPendingHandoffs(now) >= MAX_PENDING_HANDOFFS) {
                return new HandoffResult.Rejected(OAuthProtocolError.TEMPORARILY_UNAVAILABLE, "Too many pending authorization handoffs");
            }
            ClientRow client = repository.findClient(clientId).orElse(null);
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
                clientId,
                null,
                null,
                req.redirectUri(),
                req.state(),
                req.codeChallenge(),
                normalizedRequestedResource,
                OAuthScope.formatSpaceDelimited(scopes),
                now,
                handoffExp,
                null,
                null,
                null,
                null
            ));
            return new HandoffResult.Created(rawHandoff, policy.handoffTtl().toSeconds());
        });
    }

    /** Server-side check for {@code GET /api/session} (called only on authenticated owner sessions per F8). */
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
        return readTx.execute(status -> {
            AuthCodeRow row = repository.findAuthCodeByHandoffHash(hash).orElse(null);
            if (row == null || row.handedOffAt() != null || !row.handoffExpiresAt().isAfter(now)) {
                return Optional.empty();
            }
            ClientRow client = repository.findClient(row.clientId()).orElse(null);
            if (client == null || client.isRevoked()) {
                return Optional.empty();
            }
            String suggested = suggestOwnerId(client.clientId());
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
                suggested,
                row.handoffExpiresAt()
            ));
        });
    }

    public ConsentDecisionResult decideConsent(String rawHandoffCookie, boolean approve, String requestedOwnerId, String approvedBy) {
        if (!settings.adminOAuthEnabled() || rawHandoffCookie == null || rawHandoffCookie.isBlank()) {
            return new ConsentDecisionResult.Rejected(OAuthProtocolError.INVALID_REQUEST, "Missing OAuth consent handoff");
        }
        String handoffHash = OAuthTokens.sha256Hex(rawHandoffCookie);
        OAuthRuntimePolicy policy = policyHolder.current();
        Instant now = clock.instant();
        return tx.execute(status -> {
            AuthCodeRow row = repository.findAuthCodeByHandoffHash(handoffHash).orElse(null);
            if (row == null || row.handedOffAt() != null || !row.handoffExpiresAt().isAfter(now)) {
                return new ConsentDecisionResult.Rejected(OAuthProtocolError.INVALID_GRANT, "Consent handoff expired or already used");
            }
            ClientRow client = repository.findClient(row.clientId()).orElse(null);
            if (client == null || client.isRevoked()) {
                return new ConsentDecisionResult.Rejected(OAuthProtocolError.INVALID_CLIENT, "Client is revoked");
            }
            if (!approve) {
                int updated = repository.consumeHandoffDenied(handoffHash, now, approvedBy);
                if (updated != 1) {
                    return new ConsentDecisionResult.Rejected(OAuthProtocolError.INVALID_GRANT, "Consent handoff already consumed");
                }
                return new ConsentDecisionResult.Redirect(buildErrorRedirect(row.redirectUri(), "access_denied", row.clientState()));
            }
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
            Instant codeExp = now.plus(policy.authCodeTtl());
            int updated = repository.consumeHandoffAndIssueCode(handoffHash, now, codeHash, validatedOwner.value(), approvedBy, codeExp);
            if (updated != 1) {
                return new ConsentDecisionResult.Rejected(OAuthProtocolError.INVALID_GRANT, "Consent handoff already consumed");
            }
            return new ConsentDecisionResult.Redirect(buildCodeRedirect(row.redirectUri(), rawCode, row.clientState()));
        });
    }

    private static String suggestOwnerId(OAuthClientId clientId) {
        String suffix = clientId.value().replaceFirst("^oc_", "").toLowerCase(java.util.Locale.ROOT)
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
        String sep = redirectUri.contains("?") ? "&" : "?";
        StringBuilder sb = new StringBuilder(redirectUri)
            .append(sep).append("code=").append(urlEncode(code));
        if (state != null && !state.isEmpty()) {
            sb.append("&state=").append(urlEncode(state));
        }
        return sb.toString();
    }

    private static String buildErrorRedirect(String redirectUri, String error, String state) {
        String sep = redirectUri.contains("?") ? "&" : "?";
        StringBuilder sb = new StringBuilder(redirectUri)
            .append(sep).append("error=").append(urlEncode(error));
        if (state != null && !state.isEmpty()) {
            sb.append("&state=").append(urlEncode(state));
        }
        return sb.toString();
    }

    private static String urlEncode(String v) {
        return URLEncoder.encode(v, StandardCharsets.UTF_8);
    }
}
