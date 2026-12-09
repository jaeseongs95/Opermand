package io.github.jaeseongs95.opermand.app.oauth;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.jaeseongs95.opermand.app.audit.AuditAction;
import io.github.jaeseongs95.opermand.app.audit.AuditActorKind;
import io.github.jaeseongs95.opermand.app.audit.AuditEvent;
import io.github.jaeseongs95.opermand.app.audit.AuditLog;
import io.github.jaeseongs95.opermand.app.audit.AuditSubject;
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

/**
 * OAuth 2.1 MCP-port protocol service: DCR ({@code /oauth/register}), token exchange & rotation ({@code /oauth/token}),
 * revocation ({@code /oauth/revoke}), and short read-only token-family active check for {@code /mcp}.
 *
 * <p>Guarantees revocation commits on {@code CODE_REPLAY} and {@code REUSE_DETECTED} by returning typed rejection results
 * without throwing exceptions, re-querying CAS losers under {@code ISOLATION_READ_COMMITTED} in a fresh transaction
 * (preventing InnoDB {@code REPEATABLE_READ} MVCC snapshot masking per F7), and isolating audit-log writes from revocation commits.
 */
@Service
public final class OAuthTokenService {

    private static final Logger LOG = LoggerFactory.getLogger(OAuthTokenService.class);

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

    public OAuthTokenService(
        OAuthServerSettings settings,
        OAuthServerSettings.RuntimePolicyHolder policyHolder,
        OAuthServerSettings.KeyRingHolder keyRingHolder,
        OAuthRepository repository,
        OAuthUriPolicy uriPolicy,
        OAuthAccessTokenCodec tokenCodec,
        AuditLog auditLog,
        PlatformTransactionManager txManager,
        Clock clock,
        SecureRandom random
    ) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.policyHolder = Objects.requireNonNull(policyHolder, "policyHolder");
        this.keyRingHolder = Objects.requireNonNull(keyRingHolder, "keyRingHolder");
        this.repository = Objects.requireNonNull(repository, "repository");
        this.uriPolicy = Objects.requireNonNull(uriPolicy, "uriPolicy");
        this.tokenCodec = Objects.requireNonNull(tokenCodec, "tokenCodec");
        this.auditLog = Objects.requireNonNull(auditLog, "auditLog");
        this.tx = new TransactionTemplate(Objects.requireNonNull(txManager, "txManager"));

        TransactionTemplate rc = new TransactionTemplate(txManager);
        rc.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        rc.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.readCommittedTx = rc;

        TransactionTemplate ro = new TransactionTemplate(txManager);
        ro.setReadOnly(true);
        this.readOnlyTx = ro;

        this.clock = Objects.requireNonNull(clock, "clock");
        this.random = Objects.requireNonNull(random, "random");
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

        record Rejected(OAuthProtocolError error) implements DcrResult {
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

    // ---- Dynamic Client Registration (RFC 7591) ----

    public DcrResult registerDcrClient(String clientName, List<String> redirectUris, String tokenEndpointAuthMethod) {
        OAuthRuntimePolicy policy = policyHolder.current();
        if (!settings.mcpOAuthEnabled() || !policy.dcrEnabled()) {
            return new DcrResult.Rejected(OAuthProtocolError.TEMPORARILY_UNAVAILABLE);
        }
        String authMethodWire = (tokenEndpointAuthMethod == null || tokenEndpointAuthMethod.isBlank()) ? "none" : tokenEndpointAuthMethod.trim();
        if (!"none".equals(authMethodWire)) {
            return new DcrResult.Rejected(OAuthProtocolError.INVALID_CLIENT_METADATA);
        }
        if (redirectUris == null || redirectUris.isEmpty() || redirectUris.size() > 10) {
            return new DcrResult.Rejected(OAuthProtocolError.INVALID_REDIRECT_URI);
        }
        List<String> cleanedUris = redirectUris.stream().map(u -> u == null ? "" : u.trim()).distinct().toList();
        for (String uri : cleanedUris) {
            try {
                uriPolicy.validateRedirectUriForRegistration(uri, OAuthRegistrationKind.DCR);
            } catch (IllegalArgumentException e) {
                return new DcrResult.Rejected(OAuthProtocolError.INVALID_REDIRECT_URI);
            }
        }
        String normalizedName = (clientName == null || clientName.isBlank()) ? "Remote MCP Client" : clientName.trim();
        if (normalizedName.length() > 200) {
            return new DcrResult.Rejected(OAuthProtocolError.INVALID_CLIENT_METADATA);
        }

        Instant now = clock.instant();
        DcrResult result = tx.execute(status -> {
            if (repository.countActiveDcrClients() >= policy.dcrMaxClients()) {
                return new DcrResult.Rejected(OAuthProtocolError.TEMPORARILY_UNAVAILABLE);
            }
            OAuthClientId clientId = new OAuthClientId("oc_" + OAuthTokens.randomOpaqueToken(random, 16));
            ClientRow row = new ClientRow(
                clientId, null, normalizedName, cleanedUris,
                OAuthRegistrationKind.DCR, OAuthClientAuthMethod.NONE, now, "dcr", null, null
            );
            repository.insertClient(row);
            return new DcrResult.Registered(clientId.value(), normalizedName, cleanedUris, "none", now.getEpochSecond());
        });
        if (result instanceof DcrResult.Registered reg) {
            appendAuditSafely(AuditAction.OAUTH_CLIENT_ADDED, reg.clientId(), AuditActorKind.SYSTEM,
                "Dynamic Client Registration: " + reg.clientName());
        }
        return result;
    }

    // ---- Token Endpoint (RFC 6749 / OAuth 2.1 / RFC 7636 / RFC 8707) ----

    public TokenExchangeResult exchangeToken(TokenRequest req) {
        if (!settings.mcpOAuthEnabled()) {
            return new TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_REQUEST);
        }
        if ("authorization_code".equals(req.grantType())) {
            return exchangeAuthorizationCode(req);
        }
        if ("refresh_token".equals(req.grantType())) {
            return exchangeRefreshToken(req);
        }
        return new TokenExchangeResult.Rejected(OAuthProtocolError.UNSUPPORTED_GRANT_TYPE);
    }

    private TokenExchangeResult exchangeAuthorizationCode(TokenRequest req) {
        if (req.code() == null || req.code().isBlank() || req.redirectUri() == null || req.redirectUri().isBlank()
            || req.codeVerifier() == null || req.codeVerifier().isBlank() || req.clientId() == null || req.clientId().isBlank()) {
            return new TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_REQUEST);
        }
        String expectedResource = normalizeExpectedResource();
        if (!matchesExpectedResource(req.resource(), expectedResource)) {
            return new TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_TARGET);
        }
        OAuthClientId clientId;
        try {
            clientId = new OAuthClientId(req.clientId().trim());
        } catch (IllegalArgumentException e) {
            return new TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_CLIENT);
        }
        LoadedSigningKey signingKey = keyRingHolder.current().activeKey().orElse(null);
        if (signingKey == null) {
            return new TokenExchangeResult.Rejected(OAuthProtocolError.TEMPORARILY_UNAVAILABLE);
        }

        String codeHash = OAuthTokens.sha256Hex(req.code().trim());
        OAuthRuntimePolicy policy = policyHolder.current();
        Instant now = clock.instant();

        // Step 1: validate client & locate auth code row, then attempt atomic CAS 2.
        record CodeOutcome(TokenExchangeResult result, OAuthFamilyId issuedFamilyId, OAuthFamilyId replayedFamilyId) {
        }

        CodeOutcome outcome = tx.execute(status -> {
            ClientRow client = repository.findClient(clientId).orElse(null);
            if (!authenticateClient(client, req.clientSecret(), req.presentedAuthMethod())) {
                return new CodeOutcome(new TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_CLIENT), null, null);
            }
            AuthCodeRow authCode = repository.findAuthCodeByCodeHash(codeHash).orElse(null);
            if (authCode == null || !authCode.clientId().equals(clientId)) {
                return new CodeOutcome(new TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_GRANT), null, null);
            }
            if (!authCode.redirectUri().equals(req.redirectUri().trim())
                || !authCode.resourceUri().equals(expectedResource)
                || !OAuthTokens.verifyPkceS256(req.codeVerifier().trim(), authCode.codeChallenge())
                || authCode.ownerId() == null || authCode.approvedBy() == null) {
                return new CodeOutcome(new TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_GRANT), null, null);
            }

            OAuthFamilyId newFamilyId = OAuthFamilyId.random();
            int consumed = repository.consumeAuthCode(authCode.id(), now, newFamilyId);
            if (consumed != 1) {
                return new CodeOutcome(null, null, null);
            }

            Set<OAuthScope> scopes = OAuthScope.parseSpaceDelimited(authCode.grantedScopes());
            Instant familyExpiresAt = scopes.contains(OAuthScope.OFFLINE_ACCESS)
                ? now.plus(policy.refreshTokenTtl())
                : now.plus(policy.accessTokenTtl());

            repository.insertTokenFamily(new TokenFamilyRow(
                newFamilyId, clientId, authCode.ownerId(), authCode.resourceUri(),
                authCode.grantedScopes(), authCode.approvedBy(), now, null, familyExpiresAt, null, null, null
            ));

            String rawRefreshToken = null;
            if (scopes.contains(OAuthScope.OFFLINE_ACCESS)) {
                rawRefreshToken = "ort_" + OAuthTokens.randomOpaqueToken(random, 32);
                repository.insertRefreshToken(new RefreshTokenRow(
                    OAuthTokens.sha256Hex(rawRefreshToken), newFamilyId, now, null
                ));
            }

            Instant accessExp = now.plus(policy.accessTokenTtl());
            String issuer = uriPolicy.originOf(settings.publicUrl());
            OwnerId ownerId = OAuthOwnerIdFormat.parse(authCode.ownerId());
            String jwt = tokenCodec.sign(
                signingKey, issuer, expectedResource, ownerId, clientId, newFamilyId, scopes, now, accessExp
            );
            return new CodeOutcome(
                new TokenExchangeResult.Issued(jwt, "Bearer", policy.accessTokenTtl().toSeconds(), rawRefreshToken, authCode.grantedScopes()),
                newFamilyId,
                null
            );
        });

        if (outcome != null && outcome.result() != null) {
            if (outcome.issuedFamilyId() != null) {
                appendAuditSafely(AuditAction.OAUTH_GRANT_ISSUED, outcome.issuedFamilyId().value(), AuditActorKind.SYSTEM,
                    "Issued OAuth grant via authorization_code for client " + clientId.value());
            }
            return outcome.result();
        }

        // CAS 2 loser path: re-query under READ_COMMITTED in a separate transaction and commit CODE_REPLAY revocation.
        OAuthFamilyId revokedFamily = readCommittedTx.execute(status -> {
            AuthCodeRow latest = repository.findAuthCodeByCodeHash(codeHash).orElse(null);
            if (latest != null && latest.consumedAt() != null && latest.familyId() != null) {
                OAuthFamilyId famId = new OAuthFamilyId(latest.familyId());
                int revoked = repository.revokeTokenFamily(famId, now, "system", OAuthRevocationReason.CODE_REPLAY);
                return revoked > 0 ? famId : null;
            }
            return null;
        });
        if (revokedFamily != null) {
            appendAuditSafely(AuditAction.OAUTH_GRANT_REVOKED, revokedFamily.value(), AuditActorKind.SYSTEM,
                "Revoked OAuth token family due to CODE_REPLAY");
        }
        return new TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_GRANT);
    }

    private TokenExchangeResult exchangeRefreshToken(TokenRequest req) {
        if (req.refreshToken() == null || req.refreshToken().isBlank() || req.clientId() == null || req.clientId().isBlank()) {
            return new TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_REQUEST);
        }
        String expectedResource = normalizeExpectedResource();
        if (!matchesExpectedResource(req.resource(), expectedResource)) {
            return new TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_TARGET);
        }
        OAuthClientId clientId;
        try {
            clientId = new OAuthClientId(req.clientId().trim());
        } catch (IllegalArgumentException e) {
            return new TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_CLIENT);
        }
        LoadedSigningKey signingKey = keyRingHolder.current().activeKey().orElse(null);
        if (signingKey == null) {
            return new TokenExchangeResult.Rejected(OAuthProtocolError.TEMPORARILY_UNAVAILABLE);
        }

        String tokenHash = OAuthTokens.sha256Hex(req.refreshToken().trim());
        OAuthRuntimePolicy policy = policyHolder.current();
        Instant now = clock.instant();

        // Step 1: validate client outside/before refresh-token CAS, then execute atomic CAS 3 first in transaction.
        Boolean clientAuthOk = readOnlyTx.execute(status -> {
            ClientRow client = repository.findClient(clientId).orElse(null);
            return authenticateClient(client, req.clientSecret(), req.presentedAuthMethod());
        });
        if (!Boolean.TRUE.equals(clientAuthOk)) {
            return new TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_CLIENT);
        }

        TokenExchangeResult rotatedResult = tx.execute(status -> {
            // Execute UPDATE first so InnoDB does not freeze an earlier MVCC snapshot before CAS.
            int rotated = repository.rotateRefreshTokenIfActive(tokenHash, now);
            if (rotated != 1) {
                return null;
            }
            RefreshTokenRow row = repository.findRefreshToken(tokenHash).orElse(null);
            if (row == null) {
                return new TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_GRANT);
            }
            TokenFamilyRow family = repository.findTokenFamily(row.familyId()).orElse(null);
            if (family == null || !family.clientId().equals(clientId) || !family.resourceUri().equals(expectedResource)) {
                status.setRollbackOnly();
                return new TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_GRANT);
            }
            Instant newFamilyExp = now.plus(policy.refreshTokenTtl());
            repository.updateTokenFamilyRefreshed(family.familyId(), now, newFamilyExp);

            String nextRawRefresh = "ort_" + OAuthTokens.randomOpaqueToken(random, 32);
            repository.insertRefreshToken(new RefreshTokenRow(
                OAuthTokens.sha256Hex(nextRawRefresh), family.familyId(), now, null
            ));

            Set<OAuthScope> scopes = OAuthScope.parseSpaceDelimited(family.grantedScopes());
            Instant accessExp = now.plus(policy.accessTokenTtl());
            String issuer = uriPolicy.originOf(settings.publicUrl());
            OwnerId ownerId = OAuthOwnerIdFormat.parse(family.ownerId());
            String jwt = tokenCodec.sign(
                signingKey, issuer, expectedResource, ownerId, clientId, family.familyId(), scopes, now, accessExp
            );
            return new TokenExchangeResult.Issued(jwt, "Bearer", policy.accessTokenTtl().toSeconds(), nextRawRefresh, family.grantedScopes());
        });

        if (rotatedResult != null) {
            return rotatedResult;
        }

        // CAS 3 loser path (F7): re-query under READ_COMMITTED in a separate transaction to prevent InnoDB REPEATABLE_READ snapshot masking.
        OAuthFamilyId reusedFamily = readCommittedTx.execute(status -> {
            RefreshTokenRow latestToken = repository.findRefreshToken(tokenHash).orElse(null);
            if (latestToken == null || latestToken.rotatedAt() == null) {
                return null;
            }
            TokenFamilyRow family = repository.findTokenFamily(latestToken.familyId()).orElse(null);
            if (family == null || !family.clientId().equals(clientId)) {
                return null;
            }
            if (family.isActiveAt(now)) {
                int revoked = repository.revokeTokenFamily(family.familyId(), now, "system", OAuthRevocationReason.REUSE_DETECTED);
                return revoked > 0 ? family.familyId() : null;
            }
            return null;
        });
        if (reusedFamily != null) {
            appendAuditSafely(AuditAction.OAUTH_GRANT_REVOKED, reusedFamily.value(), AuditActorKind.SYSTEM,
                "Revoked OAuth token family due to refresh token REUSE_DETECTED");
        }
        return new TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_GRANT);
    }

    // ---- Revocation Endpoint (RFC 7009) ----

    public boolean revokeToken(String token, String clientIdRaw, String clientSecret, OAuthClientAuthMethod authMethod) {
        if (!settings.mcpOAuthEnabled()) {
            return false;
        }
        if (clientIdRaw != null && !clientIdRaw.isBlank()) {
            OAuthClientId clientId;
            try {
                clientId = new OAuthClientId(clientIdRaw.trim());
            } catch (IllegalArgumentException e) {
                return false;
            }
            Boolean validClient = readOnlyTx.execute(status -> {
                ClientRow client = repository.findClient(clientId).orElse(null);
                return authenticateClient(client, clientSecret, authMethod);
            });
            if (!Boolean.TRUE.equals(validClient)) {
                return false;
            }
        }
        if (token == null || token.isBlank()) {
            return true;
        }
        String trimmed = token.trim();
        Instant now = clock.instant();
        // 1. Try refresh token hash lookup.
        String tokenHash = OAuthTokens.sha256Hex(trimmed);
        OAuthFamilyId revokedFamily = tx.execute(status -> {
            RefreshTokenRow rt = repository.findRefreshToken(tokenHash).orElse(null);
            if (rt != null) {
                int changed = repository.revokeTokenFamily(rt.familyId(), now, "client", OAuthRevocationReason.TOKEN_REVOKED);
                return changed > 0 ? rt.familyId() : null;
            }
            return null;
        });
        if (revokedFamily == null && trimmed.contains(".")) {
            // 2. Try access token JWT (valid signature -> extract familyId and revoke whole family).
            String issuer = uriPolicy.originOf(settings.publicUrl());
            String audience = normalizeExpectedResource();
            var verified = tokenCodec.verify(trimmed, keyRingHolder.current(), issuer, audience, now, false);
            if (verified instanceof OAuthAccessTokenCodec.VerifyResult.Valid valid) {
                OAuthFamilyId famId = valid.claims().familyId();
                revokedFamily = tx.execute(status -> {
                    int changed = repository.revokeTokenFamily(famId, now, "client", OAuthRevocationReason.TOKEN_REVOKED);
                    return changed > 0 ? famId : null;
                });
            }
        }
        if (revokedFamily != null) {
            appendAuditSafely(AuditAction.OAUTH_GRANT_REVOKED, revokedFamily.value(), AuditActorKind.SYSTEM,
                "Revoked OAuth token family via RFC 7009 /oauth/revoke");
        }
        return true;
    }

    /** Short read-only PK check executed only after full JWT signature & claims verification passes. */
    public boolean isTokenFamilyActive(OAuthFamilyId familyId) {
        Instant now = clock.instant();
        return Boolean.TRUE.equals(readOnlyTx.execute(status -> repository.isTokenFamilyActive(familyId, now)));
    }

    private boolean authenticateClient(ClientRow client, String presentedSecret, OAuthClientAuthMethod presentedMethod) {
        if (client == null || client.isRevoked()) {
            return false;
        }
        if (client.authMethod() == OAuthClientAuthMethod.NONE) {
            return presentedSecret == null || presentedSecret.isBlank();
        }
        if (presentedMethod != client.authMethod() || presentedSecret == null || presentedSecret.isBlank()) {
            return false;
        }
        String presentedHash = OAuthTokens.sha256Hex(presentedSecret);
        return OAuthTokens.constantTimeEquals(client.secretHash(), presentedHash);
    }

    private String normalizeExpectedResource() {
        return uriPolicy.normalizeResourceUrl(settings.publicUrl());
    }

    private boolean matchesExpectedResource(String rawResource, String expectedNormalized) {
        if (rawResource == null || rawResource.isBlank()) {
            return false;
        }
        try {
            return expectedNormalized.equals(uriPolicy.normalizeResourceUrl(rawResource));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private void appendAuditSafely(AuditAction action, String subjectId, AuditActorKind actor, String note) {
        try {
            auditLog.append(new AuditEvent(action, new AuditSubject.OAuthSubject(subjectId), actor, null, note));
        } catch (RuntimeException e) {
            LOG.warn("Failed to append OAuth audit event {} for {}: {}", action, subjectId, e.getMessage());
        }
    }
}
