package io.github.jaeseongs95.opermand.app.oauth;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.jaeseongs95.opermand.app.audit.AuditAction;
import io.github.jaeseongs95.opermand.app.audit.AuditActorKind;
import io.github.jaeseongs95.opermand.app.audit.AuditEvent;
import io.github.jaeseongs95.opermand.app.audit.AuditFailedException;
import io.github.jaeseongs95.opermand.app.audit.AuditLog;
import io.github.jaeseongs95.opermand.app.audit.AuditSubject;
import io.github.jaeseongs95.opermand.app.oauth.OAuthAccessTokenCodec.AccessTokenIssueRequest;
import io.github.jaeseongs95.opermand.app.oauth.OAuthAccessTokenCodec.AccessTokenSubject;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.AuthCodeRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.ClientRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.RefreshTokenRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.TokenFamilyRow;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthClientAuthMethod;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthClientId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthFamilyId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthOwnerIdFormat;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthRegistrationKind;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthRevocationReason;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthScope;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;

/**
 * OAuth 2.1 MCP-port protocol service: DCR ({@code /oauth/register}), token exchange &amp; rotation ({@code /oauth/token}),
 * revocation ({@code /oauth/revoke}), and short read-only token-family active check for {@code /mcp}.
 *
 * <p>Guarantees revocation commits on {@code CODE_REPLAY} and {@code REUSE_DETECTED} by returning typed rejection results
 * without throwing exceptions, re-querying CAS losers under {@code ISOLATION_READ_COMMITTED} in a fresh transaction,
 * and isolating audit-log writes from revocation commits.
 */
public final class OAuthTokenService {

    private static final Logger LOG = LoggerFactory.getLogger(OAuthTokenService.class);
    private static final int MAX_REDIRECT_URIS = 10;
    /** Self-declared DCR client names are short and free of control/format characters. */
    static final int MAX_CLIENT_NAME_LENGTH = 64;

    private final OAuthServerSettings settings;
    private final OAuthServerSettings.RuntimePolicyHolder policyHolder;
    private final OAuthServerSettings.KeyRingHolder keyRingHolder;
    private final OAuthRepository repository;
    private final OAuthUriPolicy uriPolicy;
    private final OAuthAccessTokenCodec tokenCodec;
    private final AuditLog auditLog;
    private final TransactionTemplate tx;
    private final TransactionTemplate readCommittedTx;
    private final TransactionTemplate readOnlyTx;
    private final Clock clock;
    private final SecureRandom random;
    /** Serializes count-then-insert of DCR clients within this Opermand process. */
    private final Object dcrCapacityLock = new Object();

    public OAuthTokenService(
        OAuthServerRuntime runtime,
        OAuthRepository repository,
        OAuthAccessTokenCodec tokenCodec,
        AuditLog auditLog,
        PlatformTransactionManager txManager
    ) {
        Objects.requireNonNull(runtime, "runtime");
        this.settings = runtime.settings();
        this.policyHolder = runtime.policyHolder();
        this.keyRingHolder = runtime.keyRingHolder();
        this.uriPolicy = runtime.uriPolicy();
        this.clock = runtime.clock();
        this.random = runtime.random();
        this.repository = Objects.requireNonNull(repository, "repository");
        this.tokenCodec = Objects.requireNonNull(tokenCodec, "tokenCodec");
        this.auditLog = Objects.requireNonNull(auditLog, "auditLog");
        Objects.requireNonNull(txManager, "txManager");
        this.tx = new TransactionTemplate(txManager);

        TransactionTemplate rc = new TransactionTemplate(txManager);
        rc.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        rc.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.readCommittedTx = rc;

        TransactionTemplate ro = new TransactionTemplate(txManager);
        ro.setReadOnly(true);
        this.readOnlyTx = ro;
    }

    public sealed interface DcrResult permits DcrResult.Registered, DcrResult.Rejected {
        record Registered(
            String clientId,
            String clientName,
            List<String> redirectUris,
            String tokenEndpointAuthMethod,
            long clientIdIssuedAt
        ) implements DcrResult {
        }

        record Rejected(OAuthProtocolError error, String errorDescription) implements DcrResult {
            public Rejected(OAuthProtocolError error) {
                this(error, null);
            }
        }
    }

    public sealed interface TokenExchangeResult permits TokenExchangeResult.Issued, TokenExchangeResult.Rejected {
        record Issued(
            String accessToken,
            String tokenType,
            long expiresInSeconds,
            String refreshToken,
            String scope
        ) implements TokenExchangeResult {
        }

        record Rejected(OAuthProtocolError error) implements TokenExchangeResult {
        }
    }

    public record TokenRequest(
        String grantType,
        String code,
        String redirectUri,
        String codeVerifier,
        String refreshToken,
        String resource,
        String clientId,
        String clientSecret,
        OAuthClientAuthMethod presentedAuthMethod
    ) {
    }

    private record CodeOutcome(TokenExchangeResult result, OAuthFamilyId issuedFamilyId) {
    }

    private record ValidatedExchangeContext(OAuthClientId clientId, LoadedSigningKey signingKey, String expectedResource) {
    }

    private record ExchangeContextCheck(ValidatedExchangeContext context, TokenExchangeResult rejection) {
    }

    private record RedirectUriCheck(List<String> cleanedUris, DcrResult.Rejected rejection) {
    }

    private record ClientNameCheck(String normalizedName, DcrResult.Rejected rejection) {
    }

    // ---- Dynamic Client Registration (RFC 7591) ----

    public DcrResult registerDcrClient(String clientName, List<String> redirectUris, String tokenEndpointAuthMethod) {
        OAuthServerSettings.Snapshot snap = settings.snapshot();
        OAuthRuntimePolicy policy = policyHolder.current();
        if (!snap.mcpOAuthEnabled() || !policy.dcrEnabled() || snap.paused()) {
            return new DcrResult.Rejected(OAuthProtocolError.TEMPORARILY_UNAVAILABLE);
        }
        String authMethodWire;
        if (tokenEndpointAuthMethod == null || tokenEndpointAuthMethod.isEmpty()) {
            authMethodWire = OAuthProtocolConstants.AUTH_METHOD_NONE;
        } else if (containsControlOrFormatChar(tokenEndpointAuthMethod) || new Utf8Text(tokenEndpointAuthMethod).hasOuterWhitespace()) {
            return new DcrResult.Rejected(OAuthProtocolError.INVALID_CLIENT_METADATA);
        } else {
            authMethodWire = tokenEndpointAuthMethod;
        }
        if (!OAuthProtocolConstants.AUTH_METHOD_NONE.equals(authMethodWire)) {
            return new DcrResult.Rejected(OAuthProtocolError.INVALID_CLIENT_METADATA);
        }
        RedirectUriCheck uriCheck = validateDcrRedirectUris(redirectUris, policy);
        if (uriCheck.rejection() != null) {
            return uriCheck.rejection();
        }
        ClientNameCheck nameCheck = validateDcrClientName(clientName);
        if (nameCheck.rejection() != null) {
            return nameCheck.rejection();
        }

        Instant now = clock.instant();
        DcrResult result;
        synchronized (dcrCapacityLock) {
            result = tx.execute(_ -> persistDcrClient(policy, nameCheck.normalizedName(), uriCheck.cleanedUris(), now));
        }
        if (result instanceof DcrResult.Registered reg) {
            appendAuditSafely(AuditAction.OAUTH_CLIENT_ADDED, reg.clientId(),
                "Dynamic Client Registration: " + reg.clientName());
        }
        return result;
    }

    private static ClientNameCheck validateDcrClientName(String clientName) {
        if (clientName == null) {
            return new ClientNameCheck(OAuthProtocolConstants.DEFAULT_DCR_CLIENT_NAME, null);
        }
        if (containsControlOrFormatChar(clientName)) {
            return new ClientNameCheck(null, new DcrResult.Rejected(
                OAuthProtocolError.INVALID_CLIENT_METADATA,
                "client_name must not contain control or format characters"
            ));
        }
        Utf8Text nameText = new Utf8Text(clientName);
        String trimmed = nameText.trimmed().value();
        String normalizedName = trimmed.isEmpty() ? OAuthProtocolConstants.DEFAULT_DCR_CLIENT_NAME : trimmed;
        if (normalizedName.length() > MAX_CLIENT_NAME_LENGTH) {
            return new ClientNameCheck(null, new DcrResult.Rejected(OAuthProtocolError.INVALID_CLIENT_METADATA));
        }
        return new ClientNameCheck(normalizedName, null);
    }

    static boolean containsControlOrFormatChar(String value) {
        return Utf8Text.hasInvalidOrHiddenCharacters(value);
    }

    private RedirectUriCheck validateDcrRedirectUris(List<String> redirectUris, OAuthRuntimePolicy policy) {
        if (redirectUris == null || redirectUris.isEmpty() || redirectUris.size() > MAX_REDIRECT_URIS) {
            return new RedirectUriCheck(null, new DcrResult.Rejected(OAuthProtocolError.INVALID_REDIRECT_URI));
        }
        for (String raw : redirectUris) {
            if (raw == null || containsControlOrFormatChar(raw) || new Utf8Text(raw).hasOuterWhitespace()) {
                return new RedirectUriCheck(null, new DcrResult.Rejected(OAuthProtocolError.INVALID_REDIRECT_URI));
            }
        }
        List<String> cleanedUris = redirectUris.stream().distinct().toList();
        for (String uri : cleanedUris) {
            try {
                uriPolicy.validateRedirectUriForRegistration(uri, OAuthRegistrationKind.DCR);
            } catch (IllegalArgumentException e) {
                return new RedirectUriCheck(null, new DcrResult.Rejected(OAuthProtocolError.INVALID_REDIRECT_URI));
            }
            if (!uriPolicy.isAllowedDcrRedirect(uri, policy)) {
                LOG.warn("OAuth dynamic client registration refused: redirect_uri host '{}' is not on BRIDGE_OAUTH_DCR_REDIRECT_HOSTS",
                    safeHostOf(uri));
                return new RedirectUriCheck(null, new DcrResult.Rejected(
                    OAuthProtocolError.INVALID_REDIRECT_URI,
                    "redirect_uri host is not allowed; add it to BRIDGE_OAUTH_DCR_REDIRECT_HOSTS or use loopback"
                ));
            }
        }
        return new RedirectUriCheck(cleanedUris, null);
    }

    private String safeHostOf(String redirectUri) {
        try {
            return uriPolicy.hostOf(redirectUri);
        } catch (IllegalArgumentException e) {
            return "<invalid>";
        }
    }

    private DcrResult persistDcrClient(OAuthRuntimePolicy policy, String normalizedName, List<String> cleanedUris, Instant now) {
        if (repository.countActiveDcrClients() >= policy.dcrMaxClients()) {
            LOG.warn("OAuth dynamic client registration refused: the limit of {} active dynamic clients is reached", policy.dcrMaxClients());
            return new DcrResult.Rejected(OAuthProtocolError.TEMPORARILY_UNAVAILABLE);
        }
        OAuthClientId clientId = new OAuthClientId(OAuthProtocolConstants.CLIENT_ID_PREFIX + OAuthTokens.randomOpaqueToken(random, 16));
        ClientRow row = new ClientRow(
            clientId, null, normalizedName, cleanedUris,
            OAuthRegistrationKind.DCR, OAuthClientAuthMethod.NONE, now, OAuthProtocolConstants.ACTOR_DCR, null, null, null
        );
        repository.insertClient(row);
        return new DcrResult.Registered(
            clientId.value(), normalizedName, cleanedUris, OAuthProtocolConstants.AUTH_METHOD_NONE, now.getEpochSecond()
        );
    }

    // ---- Token Endpoint (RFC 6749 / OAuth 2.1 / RFC 7636 / RFC 8707) ----

    public TokenExchangeResult exchangeToken(TokenRequest req) {
        OAuthServerSettings.Snapshot snap = settings.snapshot();
        if (!snap.mcpOAuthEnabled()) {
            return new TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_REQUEST);
        }
        if (OAuthProtocolConstants.GRANT_TYPE_AUTHORIZATION_CODE.equals(req.grantType())) {
            if (snap.paused()) {
                return new TokenExchangeResult.Rejected(OAuthProtocolError.TEMPORARILY_UNAVAILABLE);
            }
            return exchangeAuthorizationCode(req, snap);
        }
        if (OAuthProtocolConstants.GRANT_TYPE_REFRESH_TOKEN.equals(req.grantType())) {
            return exchangeRefreshToken(req, snap);
        }
        return new TokenExchangeResult.Rejected(OAuthProtocolError.UNSUPPORTED_GRANT_TYPE);
    }

    private TokenExchangeResult exchangeAuthorizationCode(TokenRequest req, OAuthServerSettings.Snapshot snap) {
        if (isBlank(req.code()) || isBlank(req.redirectUri()) || isBlank(req.codeVerifier()) || isBlank(req.clientId())
            || hasControlOrOuterWhitespace(req.code())
            || hasControlOrOuterWhitespace(req.redirectUri())
            || hasControlOrOuterWhitespace(req.codeVerifier())
            || hasControlOrOuterWhitespace(req.clientId())) {
            return new TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_REQUEST);
        }
        ExchangeContextCheck contextCheck = validateAndResolveExchangeContext(req.resource(), req.clientId(), snap);
        if (contextCheck.rejection() != null) {
            return contextCheck.rejection();
        }
        ValidatedExchangeContext ctx = contextCheck.context();
        String codeHash = OAuthTokens.sha256Hex(req.code());
        OAuthRuntimePolicy policy = policyHolder.current();
        Instant now = clock.instant();

        CodeOutcome outcome = tx.execute(_ -> executeAuthCodeExchange(req, ctx, codeHash, policy, now, snap));
        if (outcome != null && outcome.result() != null) {
            if (outcome.issuedFamilyId() != null) {
                appendAuditSafely(AuditAction.OAUTH_GRANT_ISSUED, outcome.issuedFamilyId().value(),
                    "Issued OAuth grant via authorization_code for client " + ctx.clientId().value());
            }
            return outcome.result();
        }
        handleAuthCodeReplay(codeHash, now);
        return new TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_GRANT);
    }

    private CodeOutcome executeAuthCodeExchange(
        TokenRequest req,
        ValidatedExchangeContext ctx,
        String codeHash,
        OAuthRuntimePolicy policy,
        Instant now,
        OAuthServerSettings.Snapshot snap
    ) {
        ClientRow client = repository.findClient(ctx.clientId()).orElse(null);
        if (!authenticateClient(client, req.clientSecret(), req.presentedAuthMethod())) {
            return new CodeOutcome(new TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_CLIENT), null);
        }
        AuthCodeRow authCode = repository.findAuthCodeByCodeHash(codeHash).orElse(null);
        if (!matchesAuthCodeBinding(authCode, req, ctx)) {
            return new CodeOutcome(new TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_GRANT), null);
        }
        if (client.registrationKind() == OAuthRegistrationKind.DCR
            && !uriPolicy.isAllowedDcrRedirect(authCode.redirectUri(), policy)) {
            LOG.warn("OAuth token exchange refused for DCR client {}: redirect_uri host '{}' is no longer on BRIDGE_OAUTH_DCR_REDIRECT_HOSTS",
                client.clientId().value(), safeHostOf(authCode.redirectUri()));
            return new CodeOutcome(new TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_GRANT), null);
        }
        OAuthFamilyId newFamilyId = OAuthFamilyId.random();
        if (repository.consumeAuthCode(authCode.id(), now, newFamilyId) != 1) {
            return new CodeOutcome(null, null);
        }
        TokenExchangeResult issued = issueFamilyAndTokens(authCode, ctx, newFamilyId, policy, now, snap);
        return new CodeOutcome(issued, newFamilyId);
    }

    private static boolean matchesAuthCodeBinding(AuthCodeRow authCode, TokenRequest req, ValidatedExchangeContext ctx) {
        return authCode != null
            && authCode.clientId().equals(ctx.clientId())
            && authCode.redirectUri().equals(req.redirectUri())
            && authCode.resourceUri().equals(ctx.expectedResource())
            && OAuthTokens.verifyPkceS256(req.codeVerifier(), authCode.codeChallenge())
            && authCode.ownerId() != null
            && authCode.approvedBy() != null;
    }

    private TokenExchangeResult issueFamilyAndTokens(
        AuthCodeRow authCode,
        ValidatedExchangeContext ctx,
        OAuthFamilyId newFamilyId,
        OAuthRuntimePolicy policy,
        Instant now,
        OAuthServerSettings.Snapshot snap
    ) {
        Set<OAuthScope> scopes = OAuthScope.parseSpaceDelimited(authCode.grantedScopes());
        Instant familyExpiresAt = scopes.contains(OAuthScope.OFFLINE_ACCESS)
            ? now.plus(policy.refreshTokenTtl())
            : now.plus(policy.accessTokenTtl());

        repository.insertTokenFamily(new TokenFamilyRow(
            newFamilyId, ctx.clientId(), authCode.ownerId(), authCode.resourceUri(),
            authCode.grantedScopes(), authCode.approvedBy(), now, null, familyExpiresAt, null, null, null
        ));
        repository.markClientAuthorizedIfFirst(ctx.clientId(), now);

        String rawRefreshToken = null;
        if (scopes.contains(OAuthScope.OFFLINE_ACCESS)) {
            rawRefreshToken = OAuthProtocolConstants.REFRESH_TOKEN_PREFIX + OAuthTokens.randomOpaqueToken(random, 32);
            repository.insertRefreshToken(new RefreshTokenRow(
                OAuthTokens.sha256Hex(rawRefreshToken), newFamilyId, now, null
            ));
        }

        String jwt = signAccessToken(ctx, OAuthOwnerIdFormat.parse(authCode.ownerId()), newFamilyId, scopes, policy, now, snap);
        return new TokenExchangeResult.Issued(
            jwt, OAuthProtocolConstants.TOKEN_TYPE_BEARER, policy.accessTokenTtl().toSeconds(), rawRefreshToken, authCode.grantedScopes()
        );
    }

    private void handleAuthCodeReplay(String codeHash, Instant now) {
        OAuthFamilyId revokedFamily = readCommittedTx.execute(_ -> {
            AuthCodeRow latest = repository.findAuthCodeByCodeHash(codeHash).orElse(null);
            if (latest == null || latest.consumedAt() == null || latest.familyId() == null) {
                return null;
            }
            OAuthFamilyId famId = new OAuthFamilyId(latest.familyId());
            int revoked = repository.revokeTokenFamily(famId, now, OAuthProtocolConstants.ACTOR_SYSTEM, OAuthRevocationReason.CODE_REPLAY);
            return revoked > 0 ? famId : null;
        });
        if (revokedFamily != null) {
            appendAuditSafely(AuditAction.OAUTH_GRANT_REVOKED, revokedFamily.value(),
                "Revoked OAuth token family due to CODE_REPLAY");
        }
    }

    private TokenExchangeResult exchangeRefreshToken(TokenRequest req, OAuthServerSettings.Snapshot snap) {
        if (isBlank(req.refreshToken()) || isBlank(req.clientId())
            || hasControlOrOuterWhitespace(req.refreshToken())
            || hasControlOrOuterWhitespace(req.clientId())) {
            return new TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_REQUEST);
        }
        ExchangeContextCheck contextCheck = validateAndResolveExchangeContext(req.resource(), req.clientId(), snap);
        if (contextCheck.rejection() != null) {
            return contextCheck.rejection();
        }
        ValidatedExchangeContext ctx = contextCheck.context();
        if (clientAuthFailedReadOnly(ctx.clientId(), req.clientSecret(), req.presentedAuthMethod())) {
            return new TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_CLIENT);
        }

        String tokenHash = OAuthTokens.sha256Hex(req.refreshToken());
        OAuthRuntimePolicy policy = policyHolder.current();
        Instant now = clock.instant();

        TokenExchangeResult rotatedResult = tx.execute(status -> executeRefreshRotation(status, ctx, tokenHash, policy, now, snap));
        if (rotatedResult != null) {
            return rotatedResult;
        }
        handleRefreshTokenReuse(tokenHash, ctx.clientId(), now);
        return new TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_GRANT);
    }

    private TokenExchangeResult executeRefreshRotation(
        org.springframework.transaction.TransactionStatus status,
        ValidatedExchangeContext ctx,
        String tokenHash,
        OAuthRuntimePolicy policy,
        Instant now,
        OAuthServerSettings.Snapshot snap
    ) {
        if (repository.rotateRefreshTokenIfActive(tokenHash, now) != 1) {
            return null;
        }
        RefreshTokenRow row = repository.findRefreshToken(tokenHash).orElse(null);
        if (row == null) {
            status.setRollbackOnly();
            return new TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_GRANT);
        }
        TokenFamilyRow family = repository.findTokenFamily(row.familyId()).orElse(null);
        if (family == null || !family.clientId().equals(ctx.clientId()) || !family.resourceUri().equals(ctx.expectedResource())) {
            status.setRollbackOnly();
            return new TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_GRANT);
        }
        if (repository.updateTokenFamilyRefreshed(family.familyId(), now, now.plus(policy.refreshTokenTtl())) != 1) {
            status.setRollbackOnly();
            return new TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_GRANT);
        }

        String nextRawRefresh = OAuthProtocolConstants.REFRESH_TOKEN_PREFIX + OAuthTokens.randomOpaqueToken(random, 32);
        repository.insertRefreshToken(new RefreshTokenRow(
            OAuthTokens.sha256Hex(nextRawRefresh), family.familyId(), now, null
        ));

        Set<OAuthScope> scopes = OAuthScope.parseSpaceDelimited(family.grantedScopes());
        String jwt = signAccessToken(ctx, OAuthOwnerIdFormat.parse(family.ownerId()), family.familyId(), scopes, policy, now, snap);
        return new TokenExchangeResult.Issued(
            jwt, OAuthProtocolConstants.TOKEN_TYPE_BEARER, policy.accessTokenTtl().toSeconds(), nextRawRefresh, family.grantedScopes()
        );
    }

    private void handleRefreshTokenReuse(String tokenHash, OAuthClientId clientId, Instant now) {
        OAuthFamilyId reusedFamily = readCommittedTx.execute(_ -> {
            RefreshTokenRow latestToken = repository.findRefreshToken(tokenHash).orElse(null);
            if (latestToken == null || latestToken.rotatedAt() == null) {
                return null;
            }
            TokenFamilyRow family = repository.findTokenFamily(latestToken.familyId()).orElse(null);
            if (family == null || !family.clientId().equals(clientId) || !family.isActiveAt(now)) {
                return null;
            }
            int revoked = repository.revokeTokenFamily(family.familyId(), now, OAuthProtocolConstants.ACTOR_SYSTEM, OAuthRevocationReason.REUSE_DETECTED);
            return revoked > 0 ? family.familyId() : null;
        });
        if (reusedFamily != null) {
            appendAuditSafely(AuditAction.OAUTH_GRANT_REVOKED, reusedFamily.value(),
                "Revoked OAuth token family due to refresh token REUSE_DETECTED");
        }
    }

    // ---- Revocation Endpoint (RFC 7009) ----

    public boolean revokeToken(String token, String clientIdRaw, String clientSecret, OAuthClientAuthMethod authMethod) {
        OAuthServerSettings.Snapshot snap = settings.snapshot();
        if (!snap.mcpOAuthEnabled() || isBlank(clientIdRaw)) {
            return false;
        }
        OAuthClientId clientId = parseClientIdOrNull(clientIdRaw);
        if (clientId == null || clientAuthFailedReadOnly(clientId, clientSecret, authMethod)) {
            return false;
        }
        if (isBlank(token) || hasControlOrOuterWhitespace(token)) {
            return true;
        }
        Instant now = clock.instant();
        OAuthFamilyId revokedFamily = revokeOwnedRefreshToken(token, clientId, now);
        if (revokedFamily == null && token.contains(".")) {
            revokedFamily = revokeOwnedAccessToken(token, clientId, now, snap);
        }
        if (revokedFamily != null) {
            appendAuditSafely(AuditAction.OAUTH_GRANT_REVOKED, revokedFamily.value(),
                "Revoked OAuth token family via RFC 7009 /oauth/revoke");
        }
        return true;
    }

    private OAuthFamilyId revokeOwnedRefreshToken(String rawToken, OAuthClientId callerClientId, Instant now) {
        String tokenHash = OAuthTokens.sha256Hex(rawToken);
        return tx.execute(_ -> {
            RefreshTokenRow rt = repository.findRefreshToken(tokenHash).orElse(null);
            if (rt == null) {
                return null;
            }
            TokenFamilyRow family = repository.findTokenFamily(rt.familyId()).orElse(null);
            if (family == null || !family.clientId().equals(callerClientId)) {
                return null;
            }
            int changed = repository.revokeTokenFamily(rt.familyId(), now, OAuthProtocolConstants.ACTOR_CLIENT, OAuthRevocationReason.TOKEN_REVOKED);
            return changed > 0 ? rt.familyId() : null;
        });
    }

    private OAuthFamilyId revokeOwnedAccessToken(
        String rawJwt,
        OAuthClientId callerClientId,
        Instant now,
        OAuthServerSettings.Snapshot snap
    ) {
        String issuer = uriPolicy.originOf(snap.publicUrl());
        String audience = normalizeExpectedResource(snap);
        OAuthAccessTokenCodec.AccessTokenClaims claims = tokenCodec
            .verifyClaimsIgnoringExpiry(rawJwt, keyRingHolder.current(), issuer, audience, now)
            .orElse(null);
        if (claims == null || !claims.clientId().equals(callerClientId)) {
            return null;
        }
        OAuthFamilyId famId = claims.familyId();
        return tx.execute(_ -> {
            TokenFamilyRow family = repository.findTokenFamily(famId).orElse(null);
            if (family == null || !family.clientId().equals(callerClientId)) {
                return null;
            }
            int changed = repository.revokeTokenFamily(famId, now, OAuthProtocolConstants.ACTOR_CLIENT, OAuthRevocationReason.TOKEN_REVOKED);
            return changed > 0 ? famId : null;
        });
    }

    /** Short read-only PK check executed only after full JWT signature &amp; claims verification passes. */
    public boolean isTokenFamilyActive(OAuthFamilyId familyId) {
        Instant now = clock.instant();
        return Boolean.TRUE.equals(readOnlyTx.execute(_ -> repository.isTokenFamilyActive(familyId, now)));
    }

    // ---- Shared Validation & Signing Helpers ----

    private ExchangeContextCheck validateAndResolveExchangeContext(
        String resource,
        String clientIdRaw,
        OAuthServerSettings.Snapshot snap
    ) {
        String expectedResource = normalizeExpectedResource(snap);
        if (!matchesExpectedResource(resource, expectedResource)) {
            return new ExchangeContextCheck(null, new TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_TARGET));
        }
        OAuthClientId clientId = parseClientIdOrNull(clientIdRaw);
        if (clientId == null) {
            return new ExchangeContextCheck(null, new TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_CLIENT));
        }
        LoadedSigningKey signingKey = keyRingHolder.current().activeKey().orElse(null);
        if (signingKey == null) {
            return new ExchangeContextCheck(null, new TokenExchangeResult.Rejected(OAuthProtocolError.TEMPORARILY_UNAVAILABLE));
        }
        return new ExchangeContextCheck(new ValidatedExchangeContext(clientId, signingKey, expectedResource), null);
    }

    private String signAccessToken(
        ValidatedExchangeContext ctx,
        OwnerId ownerId,
        OAuthFamilyId familyId,
        Set<OAuthScope> scopes,
        OAuthRuntimePolicy policy,
        Instant now,
        OAuthServerSettings.Snapshot snap
    ) {
        return tokenCodec.sign(new AccessTokenIssueRequest(
            ctx.signingKey(),
            uriPolicy.originOf(snap.publicUrl()),
            ctx.expectedResource(),
            new AccessTokenSubject(ownerId, ctx.clientId(), familyId, scopes),
            now,
            now.plus(policy.accessTokenTtl())
        ));
    }

    private boolean clientAuthFailedReadOnly(OAuthClientId clientId, String clientSecret, OAuthClientAuthMethod authMethod) {
        return !Boolean.TRUE.equals(readOnlyTx.execute(_ -> {
            ClientRow client = repository.findClient(clientId).orElse(null);
            return authenticateClient(client, clientSecret, authMethod);
        }));
    }

    private static OAuthClientId parseClientIdOrNull(String raw) {
        if (isBlank(raw) || hasControlOrOuterWhitespace(raw) || !OAuthClientId.isValid(raw)) {
            return null;
        }
        return new OAuthClientId(raw);
    }

    private static boolean hasControlOrOuterWhitespace(String value) {
        return containsControlOrFormatChar(value) || new Utf8Text(value).hasOuterWhitespace();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private boolean authenticateClient(ClientRow client, String presentedSecret, OAuthClientAuthMethod presentedMethod) {
        if (client == null || client.isRevoked()) {
            return false;
        }
        if (client.authMethod() == OAuthClientAuthMethod.NONE) {
            return isBlank(presentedSecret);
        }
        if (presentedMethod != client.authMethod() || isBlank(presentedSecret)) {
            return false;
        }
        String presentedHash = OAuthTokens.sha256Hex(presentedSecret);
        return OAuthTokens.constantTimeEquals(client.secretHash(), presentedHash);
    }

    private String normalizeExpectedResource(OAuthServerSettings.Snapshot snap) {
        return uriPolicy.normalizeResourceUrl(snap.publicUrl());
    }

    private boolean matchesExpectedResource(String rawResource, String expectedNormalized) {
        if (isBlank(rawResource)) {
            return false;
        }
        try {
            return expectedNormalized.equals(uriPolicy.normalizeResourceUrl(rawResource));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private void appendAuditSafely(AuditAction action, String subjectId, String note) {
        try {
            auditLog.append(new AuditEvent(action, new AuditSubject.OAuthSubject(subjectId), AuditActorKind.SYSTEM, null, AuditEvent.truncateNote(note)));
        } catch (AuditFailedException | DataAccessException e) {
            LOG.warn("Failed to append OAuth audit event {} for {}", action, subjectId, e);
        }
    }
}
