package io.github.jaeseongs95.opermand.app.oauth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.audit.AuditAction;
import io.github.jaeseongs95.opermand.app.audit.AuditActorKind;
import io.github.jaeseongs95.opermand.app.audit.AuditEvent;
import io.github.jaeseongs95.opermand.app.audit.AuditFailedException;
import io.github.jaeseongs95.opermand.app.audit.AuditLog;
import io.github.jaeseongs95.opermand.app.oauth.OAuthAdminService.RegisteredClient;
import io.github.jaeseongs95.opermand.app.oauth.OAuthConsentService.AuthorizeRequest;
import io.github.jaeseongs95.opermand.app.oauth.OAuthConsentService.ConsentDecisionResult;
import io.github.jaeseongs95.opermand.app.oauth.OAuthConsentService.HandoffResult;
import io.github.jaeseongs95.opermand.app.oauth.OAuthControlService.ChangeResult;
import io.github.jaeseongs95.opermand.app.oauth.OAuthControlService.ControlRefusedException;
import io.github.jaeseongs95.opermand.app.oauth.OAuthControlService.ControlStatus;
import io.github.jaeseongs95.opermand.app.oauth.OAuthControlService.Refusal;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.AuthCodeRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.ClientRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.RefreshTokenRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.SigningKeyRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.TokenFamilyRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthTokenService.DcrResult;
import io.github.jaeseongs95.opermand.app.oauth.OAuthTokenService.TokenExchangeResult;
import io.github.jaeseongs95.opermand.app.oauth.OAuthTokenService.TokenRequest;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthAuthCodeId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthClientAuthMethod;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthClientId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthFamilyId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthKeyId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthKeyState;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthRevocationReason;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthScope;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import org.springframework.dao.DataIntegrityViolationException;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("SEC")
class OAuthServicesFlowTest {

    private static final String PUBLIC_URL = "https://mcp.example/mcp";
    private static final String AUTH_URL = "https://admin.example/oauth/authorize";

    private MutableClock clock;
    private InMemoryOAuthRepository repo;
    private InMemoryKeyStore keyStore;
    private OAuthServerSettings settings;
    private OAuthServerSettings.RuntimePolicyHolder policyHolder;
    private OAuthServerSettings.KeyRingHolder keyRingHolder;
    private OAuthServerRuntime runtime;
    private List<AuditEvent> auditEvents;
    private AtomicBoolean failAudit;
    private PlatformTransactionManager txManager;
    private OAuthKeyBootstrapService bootstrapService;
    private OAuthKeyAdminService keyAdminService;
    private OAuthPruneService pruneService;
    private OAuthConsentService consentService;
    private OAuthTokenService tokenService;
    private OAuthAdminService adminService;
    private AtomicReference<OAuthRuntimePolicy> persistedPolicy;

    @BeforeEach
    void setUp(@TempDir Path tempDir) {
        clock = new MutableClock(Instant.parse("2026-12-09T10:00:00Z"));
        repo = new InMemoryOAuthRepository();
        keyStore = new InMemoryKeyStore();
        settings = new OAuthServerSettings(true, true, PUBLIC_URL, AUTH_URL, PUBLIC_URL, tempDir.resolve("keys"));
        OAuthRuntimePolicy d = OAuthRuntimePolicy.defaults();
        policyHolder = new OAuthServerSettings.RuntimePolicyHolder(new OAuthRuntimePolicy(
            d.accessTokenTtl(), d.refreshTokenTtl(), d.authCodeTtl(), d.handoffTtl(),
            true, d.dcrMaxClients(), d.pruneRetention()
        ));
        keyRingHolder = new OAuthServerSettings.KeyRingHolder();
        runtime = new OAuthServerRuntime(settings, policyHolder, keyRingHolder, new OAuthUriPolicy(), clock, new SecureRandom());
        auditEvents = new ArrayList<>();
        failAudit = new AtomicBoolean(false);
        AuditLog auditLog = event -> {
            if (failAudit.get()) {
                throw new AuditFailedException("audit store offline");
            }
            auditEvents.add(event);
        };
        txManager = new NoopTxManager();
        persistedPolicy = new AtomicReference<>();
        ObjectProvider<OAuthPolicyPersistencePort> persistenceProvider = singleProvider(p -> {
            persistedPolicy.set(p);
            return true;
        });

        bootstrapService = new OAuthKeyBootstrapService(settings, keyStore, repo, keyRingHolder, txManager, clock, new SecureRandom());
        bootstrapService.run();

        keyAdminService = new OAuthKeyAdminService(settings, keyStore, repo, bootstrapService, auditLog, txManager, clock);
        pruneService = new OAuthPruneService(repo, settings, keyStore, bootstrapService, txManager, clock);
        consentService = new OAuthConsentService(runtime, repo, auditLog, txManager);
        tokenService = new OAuthTokenService(runtime, repo, new OAuthAccessTokenCodec(JsonMapper.shared()), auditLog, txManager);
        adminService = new OAuthAdminService(runtime, repo, persistenceProvider, auditLog, txManager);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0427")
    @Test
    void fullOAuthFlowIncludingReplayReuseAndRfc7009Ownership() throws Exception {
        // 1. Register two clients: one DCR public, one manual confidential
        DcrResult dcr = tokenService.registerDcrClient("Client A", List.of("http://127.0.0.1/cb"), "none");
        assertThat(dcr).isInstanceOf(DcrResult.Registered.class);
        String clientA = ((DcrResult.Registered) dcr).clientId();

        RegisteredClient clientBReg = adminService.registerManualClient(
            "Client B", List.of("https://client-b.example/cb"), OAuthClientAuthMethod.CLIENT_SECRET_POST, "owner"
        );
        String clientB = clientBReg.client().clientId().value();
        String clientBSecret = clientBReg.oneTimeClientSecret();
        assertThat(clientBSecret).startsWith("ocs_");

        // 2. Authorize + consent + token exchange for Client A
        String verifierA = OAuthTokens.randomOpaqueToken(new SecureRandom(), 32);
        String challengeA = pkceChallenge(verifierA);
        HandoffResult handoff = consentService.createHandoff(new AuthorizeRequest(
            clientA, "http://127.0.0.1:41234/cb", "code", challengeA, "S256", PUBLIC_URL, "mcp:tools offline_access", "stA"
        ));
        assertThat(handoff).isInstanceOf(HandoffResult.Created.class);
        String rawHandoff = ((HandoffResult.Created) handoff).rawHandoffToken();
        assertThat(consentService.hasPendingHandoff(rawHandoff)).isTrue();
        assertThat(consentService.currentConsent(rawHandoff)).isPresent();

        // Recoverable invalid ownerId does not consume handoff
        ConsentDecisionResult badOwner = consentService.decideConsent(rawHandoff, consentService.pendingConsentId(rawHandoff).orElse("no-pending-consent"), true, "bad-owner", "owner");
        assertThat(badOwner).isInstanceOf(ConsentDecisionResult.Rejected.class);
        assertThat(((ConsentDecisionResult.Rejected) badOwner).error()).isEqualTo(OAuthProtocolError.INVALID_REQUEST);
        assertThat(consentService.hasPendingHandoff(rawHandoff)).isTrue();

        ConsentDecisionResult approved = consentService.decideConsent(rawHandoff, consentService.pendingConsentId(rawHandoff).orElse("no-pending-consent"), true, "oauth:client-a", "owner");
        assertThat(approved).isInstanceOf(ConsentDecisionResult.Redirect.class);
        String codeA = extractCodeParam(((ConsentDecisionResult.Redirect) approved).redirectUrl());

        TokenExchangeResult exchanged = tokenService.exchangeToken(new TokenRequest(
            "authorization_code", codeA, "http://127.0.0.1:41234/cb", verifierA, null, PUBLIC_URL, clientA, null, OAuthClientAuthMethod.NONE
        ));
        assertThat(exchanged).isInstanceOf(TokenExchangeResult.Issued.class);
        TokenExchangeResult.Issued issuedA = (TokenExchangeResult.Issued) exchanged;
        assertThat(issuedA.refreshToken()).startsWith("ort_");

        // 3. RFC 7009 revocation ownership & mandatory client auth checks
        assertThat(tokenService.revokeToken(issuedA.refreshToken(), null, null, OAuthClientAuthMethod.NONE)).isFalse();
        assertThat(tokenService.revokeToken(issuedA.refreshToken(), "", null, OAuthClientAuthMethod.NONE)).isFalse();
        assertThat(tokenService.revokeToken(issuedA.refreshToken(), clientB, "wrong-secret", OAuthClientAuthMethod.CLIENT_SECRET_POST)).isFalse();

        // Client B authenticated, tries to revoke Client A's refresh token & access token -> must NOT revoke Client A's family!
        assertThat(tokenService.revokeToken(issuedA.refreshToken(), clientB, clientBSecret, OAuthClientAuthMethod.CLIENT_SECRET_POST)).isTrue();
        assertThat(tokenService.revokeToken(issuedA.accessToken(), clientB, clientBSecret, OAuthClientAuthMethod.CLIENT_SECRET_POST)).isTrue();
        assertThat(adminService.listActiveConnections()).hasSize(1);

        // Refresh rotation succeeds for Client A
        TokenExchangeResult rotated = tokenService.exchangeToken(new TokenRequest(
            "refresh_token", null, null, null, issuedA.refreshToken(), PUBLIC_URL, clientA, null, OAuthClientAuthMethod.NONE
        ));
        assertThat(rotated).isInstanceOf(TokenExchangeResult.Issued.class);
        TokenExchangeResult.Issued issuedA2 = (TokenExchangeResult.Issued) rotated;

        // Client A revokes its own access token -> revokes family!
        assertThat(tokenService.revokeToken(issuedA2.accessToken(), clientA, null, OAuthClientAuthMethod.NONE)).isTrue();
        assertThat(adminService.listActiveConnections()).isEmpty();

        // Blank token with valid client returns true (RFC 7009 no-op)
        assertThat(tokenService.revokeToken("  ", clientA, null, OAuthClientAuthMethod.NONE)).isTrue();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0428")
    @Test
    void authCodeReplayAndRefreshTokenReuseRevokeTokenFamily() throws Exception {
        DcrResult dcr = tokenService.registerDcrClient("Replay Client", List.of("http://127.0.0.1/cb"), "none");
        String clientId = ((DcrResult.Registered) dcr).clientId();
        String verifier = OAuthTokens.randomOpaqueToken(new SecureRandom(), 32);
        String challenge = pkceChallenge(verifier);

        String rawHandoff = ((HandoffResult.Created) consentService.createHandoff(new AuthorizeRequest(
            clientId, "http://127.0.0.1/cb", "code", challenge, "S256", PUBLIC_URL, "mcp:tools offline_access", null
        ))).rawHandoffToken();
        String code = extractCodeParam(((ConsentDecisionResult.Redirect) consentService.decideConsent(rawHandoff, consentService.pendingConsentId(rawHandoff).orElse("no-pending-consent"), true, null, "owner")).redirectUrl());

        TokenRequest authCodeReq = new TokenRequest(
            "authorization_code", code, "http://127.0.0.1/cb", verifier, null, PUBLIC_URL, clientId, null, OAuthClientAuthMethod.NONE
        );
        TokenExchangeResult first = tokenService.exchangeToken(authCodeReq);
        assertThat(first).isInstanceOf(TokenExchangeResult.Issued.class);
        assertThat(adminService.listActiveConnections()).hasSize(1);

        // Replay consumed auth code -> family revoked with CODE_REPLAY
        TokenExchangeResult replay = tokenService.exchangeToken(authCodeReq);
        assertThat(replay).isEqualTo(new TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_GRANT));
        assertThat(adminService.listActiveConnections()).isEmpty();
        assertThat(repo.families.values()).anyMatch(f -> f.revocationReason() == OAuthRevocationReason.CODE_REPLAY && f.revokedAt() != null);

        // Fresh grant for refresh reuse test
        String rawHandoff2 = ((HandoffResult.Created) consentService.createHandoff(new AuthorizeRequest(
            clientId, "http://127.0.0.1/cb", "code", challenge, "S256", PUBLIC_URL, "mcp:tools offline_access", null
        ))).rawHandoffToken();
        String code2 = extractCodeParam(((ConsentDecisionResult.Redirect) consentService.decideConsent(rawHandoff2, consentService.pendingConsentId(rawHandoff2).orElse("no-pending-consent"), true, null, "owner")).redirectUrl());
        TokenExchangeResult.Issued grant2 = (TokenExchangeResult.Issued) tokenService.exchangeToken(new TokenRequest(
            "authorization_code", code2, "http://127.0.0.1/cb", verifier, null, PUBLIC_URL, clientId, null, OAuthClientAuthMethod.NONE
        ));
        // Rotate once
        TokenRequest refreshReq = new TokenRequest(
            "refresh_token", null, null, null, grant2.refreshToken(), PUBLIC_URL, clientId, null, OAuthClientAuthMethod.NONE
        );
        assertThat(tokenService.exchangeToken(refreshReq)).isInstanceOf(TokenExchangeResult.Issued.class);
        // Reuse rotated refresh token -> family revoked!
        assertThat(tokenService.exchangeToken(refreshReq)).isEqualTo(new TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_GRANT));
        assertThat(adminService.listActiveConnections()).isEmpty();
        assertThat(repo.families.values()).anyMatch(f -> f.revocationReason() == OAuthRevocationReason.REUSE_DETECTED && f.revokedAt() != null);

        // DCR boundary checks: null client_name uses default name; control chars or null redirect_uri are rejected
        OAuthTokenService.DcrResult nullNameReg = tokenService.registerDcrClient(
            null,
            List.of("http://127.0.0.1:41234/cb"),
            OAuthProtocolConstants.AUTH_METHOD_NONE
        );
        assertThat(nullNameReg).isInstanceOf(OAuthTokenService.DcrResult.Registered.class);
        assertThat(((OAuthTokenService.DcrResult.Registered) nullNameReg).clientName())
            .isEqualTo(OAuthProtocolConstants.DEFAULT_DCR_CLIENT_NAME);

        assertThat(tokenService.registerDcrClient(
            "Ctrl Redirect Client",
            List.of("http://127.0.0.1:41234/cb\u0007"),
            OAuthProtocolConstants.AUTH_METHOD_NONE
        )).isEqualTo(new OAuthTokenService.DcrResult.Rejected(OAuthProtocolError.INVALID_REDIRECT_URI));

        java.util.List<String> urisWithNull = new java.util.ArrayList<>();
        urisWithNull.add(null);
        assertThat(tokenService.registerDcrClient(
            "Null Redirect Client",
            urisWithNull,
            OAuthProtocolConstants.AUTH_METHOD_NONE
        )).isEqualTo(new OAuthTokenService.DcrResult.Rejected(OAuthProtocolError.INVALID_REDIRECT_URI));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0429")
    @Test
    void keyRotationPruneAndFailureCleanupMaintainDiskAndKeyRingConsistency() {
        OAuthKeyId initialKeyId = keyRingHolder.current().activeKey().orElseThrow().keyId();
        assertThat(keyStore.keys).containsKey(initialKeyId.value());

        // Graceful retire moves initial key to VERIFY_ONLY and activates replacement
        SigningKeyRow verifyOnly = keyAdminService.retireKey(initialKeyId, "owner");
        assertThat(verifyOnly.state()).isEqualTo(OAuthKeyState.VERIFY_ONLY);
        OAuthKeyId secondKeyId = keyRingHolder.current().activeKey().orElseThrow().keyId();
        assertThat(secondKeyId).isNotEqualTo(initialKeyId);

        // Advance clock past accessTokenTtl + skew -> prune retires VERIFY_ONLY key, refreshes KeyRingHolder, and deletes disk file!
        clock.advance(Duration.ofHours(2));
        OAuthPruneService.PruneSummary summary = pruneService.pruneOnce(policyHolder.current());
        assertThat(summary.retiredKeys()).isEqualTo(1);
        assertThat(keyRingHolder.current().verificationKey(initialKeyId.value())).isEmpty();
        assertThat(keyStore.keys).doesNotContainKey(initialKeyId.value());

        // Force retire with failing audit log still succeeds without rolling back / throwing
        failAudit.set(true);
        SigningKeyRow forceRetired = keyAdminService.forceRetireKey(secondKeyId, "owner");
        assertThat(forceRetired.state()).isEqualTo(OAuthKeyState.RETIRED);
        assertThat(keyStore.keys).doesNotContainKey(secondKeyId.value());
        assertThat(keyRingHolder.current().activeKey()).isPresent();
        failAudit.set(false);

        // Long actor (>512 chars) truncates audit note cleanly instead of failing AuditEvent construction
        OAuthKeyId thirdKeyId = keyRingHolder.current().activeKey().orElseThrow().keyId();
        String longActor = "owner-" + "x".repeat(600);
        int auditsBefore = auditEvents.size();
        keyAdminService.retireKey(thirdKeyId, longActor);
        assertThat(auditEvents).hasSize(auditsBefore + 1);
        AuditEvent lastKeyAudit = auditEvents.getLast();
        assertThat(lastKeyAudit.action()).isEqualTo(AuditAction.OAUTH_KEY_RETIRED);
        assertThat(lastKeyAudit.note().length()).isLessThanOrEqualTo(AuditEvent.MAX_NOTE_CHARS);

        // Runtime policy update delegates to persistence + holder + audit
        OAuthRuntimePolicy updatedPolicy = new OAuthRuntimePolicy(
            Duration.ofSeconds(600), Duration.ofSeconds(7200), Duration.ofSeconds(60),
            Duration.ofSeconds(300), false, 16, Duration.ofSeconds(7200)
        );
        assertThat(adminService.updateRuntimePolicy(updatedPolicy, "owner")).isTrue();
        assertThat(persistedPolicy.get()).isEqualTo(updatedPolicy);
        assertThat(policyHolder.current()).isEqualTo(updatedPolicy);
    }


    @VeridgerCase("SSH_PORTAL-TC-SEC-0430")
    @Test
    void tokensAndAccessTokenCodecRejectMalformedInputs() {
        assertThat(OAuthTokens.constantTimeEquals(null, "a")).isFalse();
        assertThat(OAuthTokens.constantTimeEquals("a", null)).isFalse();
        assertThat(OAuthTokens.constantTimeEquals("abc", "abcd")).isFalse();
        assertThat(OAuthTokens.isValidPkceChallenge(null)).isFalse();
        assertThat(OAuthTokens.isValidPkceChallenge("short")).isFalse();
        assertThat(OAuthTokens.verifyPkceS256(null, "x".repeat(43))).isFalse();
        assertThat(OAuthTokens.verifyPkceS256("short", "x".repeat(43))).isFalse();
        assertThat(OAuthTokens.verifyPkceS256("a".repeat(129), "x".repeat(43))).isFalse();
        assertThat(OAuthTokens.verifyPkceS256("bad!char".repeat(8), "x".repeat(43))).isFalse();
        assertThat(OAuthTokens.verifyPkceS256("a".repeat(43), "b".repeat(43))).isFalse();

        OAuthAccessTokenCodec codec = new OAuthAccessTokenCodec(JsonMapper.shared());
        OAuthKeyRingSnapshot ring = keyRingHolder.current();
        LoadedSigningKey activeKey = ring.activeKey().orElseThrow();
        Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();

        assertThat(codec.verify(null, ring, "https://mcp.example", PUBLIC_URL, clock.instant(), true)).isInstanceOf(OAuthAccessTokenCodec.VerifyResult.Invalid.class);
        assertThat(codec.verify("a".repeat(9000), ring, "https://mcp.example", PUBLIC_URL, clock.instant(), true)).isInstanceOf(OAuthAccessTokenCodec.VerifyResult.Invalid.class);
        assertThat(codec.verify("only.two", ring, "https://mcp.example", PUBLIC_URL, clock.instant(), true)).isInstanceOf(OAuthAccessTokenCodec.VerifyResult.Invalid.class);
        assertThat(codec.verify("!!!.@@@.###", ring, "https://mcp.example", PUBLIC_URL, clock.instant(), true)).isInstanceOf(OAuthAccessTokenCodec.VerifyResult.Invalid.class);

        String notJson = b64.encodeToString("not-json".getBytes(StandardCharsets.UTF_8));
        assertThat(codec.verify(notJson + "." + notJson + "." + notJson, ring, "https://mcp.example", PUBLIC_URL, clock.instant(), true))
            .isInstanceOf(OAuthAccessTokenCodec.VerifyResult.Invalid.class);

        String badAlgHdr = b64.encodeToString("{\"alg\":\"HS256\",\"typ\":\"at+jwt\",\"kid\":\"k1\"}".getBytes(StandardCharsets.UTF_8));
        String badTypHdr = b64.encodeToString("{\"alg\":\"EdDSA\",\"typ\":\"jwt\",\"kid\":\"k1\"}".getBytes(StandardCharsets.UTF_8));
        String unknownKidHdr = b64.encodeToString("{\"alg\":\"EdDSA\",\"typ\":\"at+jwt\",\"kid\":\"ok_missing\"}".getBytes(StandardCharsets.UTF_8));
        String emptyPayload = b64.encodeToString("{}".getBytes(StandardCharsets.UTF_8));
        String fakeSig = b64.encodeToString(new byte[64]);
        assertThat(codec.verify(badAlgHdr + "." + emptyPayload + "." + fakeSig, ring, "https://mcp.example", PUBLIC_URL, clock.instant(), true)).isInstanceOf(OAuthAccessTokenCodec.VerifyResult.Invalid.class);
        assertThat(codec.verify(badTypHdr + "." + emptyPayload + "." + fakeSig, ring, "https://mcp.example", PUBLIC_URL, clock.instant(), true)).isInstanceOf(OAuthAccessTokenCodec.VerifyResult.Invalid.class);
        assertThat(codec.verify(unknownKidHdr + "." + emptyPayload + "." + fakeSig, ring, "https://mcp.example", PUBLIC_URL, clock.instant(), true)).isInstanceOf(OAuthAccessTokenCodec.VerifyResult.Invalid.class);

        // Validly signed token with wrong issuer / audience / tampered signature
        String validJwt = codec.sign(new OAuthAccessTokenCodec.AccessTokenIssueRequest(
            activeKey, "https://mcp.example", PUBLIC_URL,
            new OAuthAccessTokenCodec.AccessTokenSubject(new OwnerId("oauth:u1"), new OAuthClientId("oc_client_01"), OAuthFamilyId.random(), Set.of(OAuthScope.MCP_TOOLS)),
            clock.instant(), clock.instant().plusSeconds(300)
        ));
        assertThat(codec.verify(validJwt, ring, "https://other.example", PUBLIC_URL, clock.instant(), true)).isInstanceOf(OAuthAccessTokenCodec.VerifyResult.Invalid.class);
        assertThat(codec.verify(validJwt, ring, "https://mcp.example", "https://other.example/mcp", clock.instant(), true)).isInstanceOf(OAuthAccessTokenCodec.VerifyResult.Invalid.class);
        int lastDot = validJwt.lastIndexOf('.');
        char flipped = validJwt.charAt(lastDot + 1) == 'A' ? 'B' : 'A';
        String tamperedJwt = validJwt.substring(0, lastDot + 1) + flipped + validJwt.substring(lastDot + 2);
        assertThat(codec.verify(tamperedJwt, ring, "https://mcp.example", PUBLIC_URL, clock.instant(), true)).isInstanceOf(OAuthAccessTokenCodec.VerifyResult.Invalid.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0431")
    @Test
    void consentServiceCoversValidationDenialAndHandoffBoundaries() throws Exception {
        DcrResult dcr = tokenService.registerDcrClient("Consent Client", List.of("http://127.0.0.1/cb"), "none");
        String cid = ((DcrResult.Registered) dcr).clientId();
        String challenge = pkceChallenge(OAuthTokens.randomOpaqueToken(new SecureRandom(), 32));

        // Validation rejections
        assertThat(consentService.createHandoff(new AuthorizeRequest(cid, "http://127.0.0.1/cb", "token", challenge, "S256", PUBLIC_URL, "mcp:tools", "s1")))
            .isInstanceOfSatisfying(HandoffResult.Rejected.class, r -> assertThat(r.error()).isEqualTo(OAuthProtocolError.INVALID_REQUEST));
        assertThat(consentService.createHandoff(new AuthorizeRequest(cid, "http://127.0.0.1/cb", "code", challenge, "plain", PUBLIC_URL, "mcp:tools", "s1")))
            .isInstanceOfSatisfying(HandoffResult.Rejected.class, r -> assertThat(r.error()).isEqualTo(OAuthProtocolError.INVALID_REQUEST));
        assertThat(consentService.createHandoff(new AuthorizeRequest(cid, "http://127.0.0.1/cb", "code", "short", "S256", PUBLIC_URL, "mcp:tools", "s1")))
            .isInstanceOfSatisfying(HandoffResult.Rejected.class, r -> assertThat(r.error()).isEqualTo(OAuthProtocolError.INVALID_REQUEST));
        assertThat(consentService.createHandoff(new AuthorizeRequest(cid, "http://127.0.0.1/cb", "code", challenge, "S256", "https://wrong.example/mcp", "mcp:tools", "s1")))
            .isInstanceOfSatisfying(HandoffResult.Rejected.class, r -> assertThat(r.error()).isEqualTo(OAuthProtocolError.INVALID_TARGET));
        assertThat(consentService.createHandoff(new AuthorizeRequest(cid, "http://127.0.0.1/cb", "code", challenge, "S256", PUBLIC_URL, "bad:scope", "s1")))
            .isInstanceOfSatisfying(HandoffResult.Rejected.class, r -> assertThat(r.error()).isEqualTo(OAuthProtocolError.INVALID_SCOPE));
        assertThat(consentService.createHandoff(new AuthorizeRequest("oc_unknown", "http://127.0.0.1/cb", "code", challenge, "S256", PUBLIC_URL, "mcp:tools", "s1")))
            .isInstanceOfSatisfying(HandoffResult.Rejected.class, r -> assertThat(r.error()).isEqualTo(OAuthProtocolError.INVALID_CLIENT));
        assertThat(consentService.createHandoff(new AuthorizeRequest(cid, "https://unregistered.example/cb", "code", challenge, "S256", PUBLIC_URL, "mcp:tools", "s1")))
            .isInstanceOfSatisfying(HandoffResult.Rejected.class, r -> assertThat(r.error()).isEqualTo(OAuthProtocolError.INVALID_REDIRECT_URI));

        // Empty/unknown handoff lookups
        assertThat(consentService.hasPendingHandoff(null)).isFalse();
        assertThat(consentService.hasPendingHandoff("   ")).isFalse();
        assertThat(consentService.hasPendingHandoff("unknown-cookie")).isFalse();
        assertThat(consentService.currentConsent(null)).isEmpty();
        assertThat(consentService.currentConsent("unknown-cookie")).isEmpty();
        assertThat(consentService.decideConsent(null, consentService.pendingConsentId(null).orElse("no-pending-consent"), true, "oauth:u1", "admin"))
            .isInstanceOfSatisfying(ConsentDecisionResult.Rejected.class, r -> assertThat(r.error()).isEqualTo(OAuthProtocolError.INVALID_REQUEST));

        // Create handoff with default scopes (null scope) and DENY it
        HandoffResult created = consentService.createHandoff(new AuthorizeRequest(
            cid, "http://127.0.0.1:50000/cb", "code", challenge, "S256", PUBLIC_URL, null, "st-deny"
        ));
        assertThat(created).isInstanceOf(HandoffResult.Created.class);
        String cookie = ((HandoffResult.Created) created).rawHandoffToken();
        assertThat(consentService.hasPendingHandoff(cookie)).isTrue();
        assertThat(consentService.currentConsent(cookie)).isPresent();

        ConsentDecisionResult denied = consentService.decideConsent(cookie, consentService.pendingConsentId(cookie).orElse("no-pending-consent"), false, null, "admin");
        assertThat(denied).isInstanceOf(ConsentDecisionResult.Redirect.class);
        assertThat(((ConsentDecisionResult.Redirect) denied).redirectUrl()).contains("error=access_denied").contains("state=st-deny");
        assertThat(consentService.hasPendingHandoff(cookie)).isFalse();
        assertThat(consentService.currentConsent(cookie)).isEmpty();
        assertThat(consentService.decideConsent(cookie, consentService.pendingConsentId(cookie).orElse("no-pending-consent"), false, null, "admin"))
            .isInstanceOfSatisfying(ConsentDecisionResult.Rejected.class, r -> assertThat(r.error()).isEqualTo(OAuthProtocolError.INVALID_GRANT));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0432")
    @Test
    void dcrRegistrationEnforcesRedirectHostAllowlistAndClientNameRules() {
        // Empty allowlist: loopback only.
        assertThat(tokenService.registerDcrClient("Loopback", List.of("http://127.0.0.1:4567/cb"), "none"))
            .isInstanceOf(DcrResult.Registered.class);
        DcrResult disallowedRemote = tokenService.registerDcrClient("Remote", List.of("https://app.example.com/cb"), "none");
        assertThat(disallowedRemote).isInstanceOfSatisfying(DcrResult.Rejected.class, rej -> {
            assertThat(rej.error()).isEqualTo(OAuthProtocolError.INVALID_REDIRECT_URI);
            assertThat(rej.errorDescription()).contains("BRIDGE_OAUTH_DCR_REDIRECT_HOSTS");
        });

        policyHolder.update(policyHolder.current().withDcrRedirectHosts(List.of("App.Example.com")));
        assertThat(tokenService.registerDcrClient("Remote", List.of("https://app.example.com/cb"), "none"))
            .isInstanceOf(DcrResult.Registered.class);
        assertThat(tokenService.registerDcrClient("Sub", List.of("https://evil.app.example.com/cb"), "none"))
            .as("allowlist entries are exact hosts, not suffixes")
            .isInstanceOfSatisfying(DcrResult.Rejected.class, rej -> assertThat(rej.error()).isEqualTo(OAuthProtocolError.INVALID_REDIRECT_URI));
        assertThat(tokenService.registerDcrClient("Plain http", List.of("http://app.example.com/cb"), "none"))
            .isInstanceOfSatisfying(DcrResult.Rejected.class, rej -> assertThat(rej.error()).isEqualTo(OAuthProtocolError.INVALID_REDIRECT_URI));

        // client_name: 1..64 characters, no control, format or bidi characters (checked before trim).
        assertThat(tokenService.registerDcrClient("x".repeat(64), List.of("http://127.0.0.1/cb"), "none"))
            .isInstanceOf(DcrResult.Registered.class);
        assertThat(tokenService.registerDcrClient("x".repeat(65), List.of("http://127.0.0.1/cb"), "none"))
            .isEqualTo(new DcrResult.Rejected(OAuthProtocolError.INVALID_CLIENT_METADATA));
        for (String badName : List.of(
            "Trusted\u202Eppa",
            "Zero\u200Bwidth",
            "Line\nbreak",
            "\u0007",
            "\u0000",
            "\u001B",
            "\u001BTrustedApp",
            "\nTrustedApp",
            "\t",
            "Tag\uDB40\uDC20App"
        )) {
            assertThat(tokenService.registerDcrClient(badName, List.of("http://127.0.0.1/cb"), "none"))
                .as("client_name containing control/format chars must be rejected before trim")
                .isInstanceOfSatisfying(DcrResult.Rejected.class, rej -> {
                    assertThat(rej.error()).isEqualTo(OAuthProtocolError.INVALID_CLIENT_METADATA);
                    assertThat(rej.errorDescription()).isNotBlank();
                });
        }

        assertThatThrownBy(() -> OAuthRuntimePolicy.parseHostList("ok.example, bad host!"))
            .isInstanceOf(IllegalArgumentException.class);
        for (String invalidHost : List.of(
            "127.0.0.1:8443",
            "example.com:443",
            ":::",
            "1::2::3",
            "bad-.example",
            "-bad.example",
            "a.-bad.example",
            "a.bad-.example",
            "a..example",
            ".example",
            "example.",
            "a".repeat(64) + ".example",
            "[example.com]",
            "::ffff:192.0.2.128"
        )) {
            assertThatThrownBy(() -> OAuthRuntimePolicy.parseHostList(invalidHost))
                .as("parseHostList must reject invalid host %s", invalidHost)
                .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(OAuthRuntimePolicy.parseHostList(" A.example ,a.example [::1] 2001:db8::1"))
            .containsExactly("a.example", "::1", "2001:db8::1");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0433")
    @Test
    void consentDecisionIsBoundToTheConsentShownAndRechecksTheAllowlist() throws Exception {
        policyHolder.update(policyHolder.current().withDcrRedirectHosts(List.of("app.example.com")));
        String cid = ((DcrResult.Registered) tokenService.registerDcrClient("Bound", List.of("https://app.example.com/cb"), "none")).clientId();
        String challenge = pkceChallenge(OAuthTokens.randomOpaqueToken(new SecureRandom(), 32));
        String cookie = ((HandoffResult.Created) consentService.createHandoff(new AuthorizeRequest(
            cid, "https://app.example.com/cb", "code", challenge, "S256", PUBLIC_URL, "mcp:tools", "s1"
        ))).rawHandoffToken();
        String shown = consentService.pendingConsentId(cookie).orElseThrow();

        assertThat(consentService.decideConsent(cookie, null, true, null, "owner"))
            .isInstanceOfSatisfying(ConsentDecisionResult.Rejected.class, r -> assertThat(r.error()).isEqualTo(OAuthProtocolError.INVALID_REQUEST));
        assertThat(consentService.decideConsent(cookie, "another-consent", true, null, "owner"))
            .isInstanceOf(ConsentDecisionResult.ConsentChanged.class);
        assertThat(consentService.hasPendingHandoff(cookie)).as("a mismatched decision consumes nothing").isTrue();

        // The owner removes the host before approving: the approval is refused.
        policyHolder.update(policyHolder.current().withDcrRedirectHosts(List.of()));
        assertThat(consentService.decideConsent(cookie, shown, true, null, "owner"))
            .isEqualTo(new ConsentDecisionResult.Rejected(OAuthProtocolError.INVALID_REDIRECT_URI,
                "redirect_uri host is no longer allowed for dynamically registered clients"));

        policyHolder.update(policyHolder.current().withDcrRedirectHosts(List.of("app.example.com")));
        assertThat(consentService.decideConsent(cookie, shown, true, null, "owner"))
            .isInstanceOf(ConsentDecisionResult.Redirect.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0434")
    @Test
    void pendingHandoffsAreCappedPerClient() throws Exception {
        String cidA = ((DcrResult.Registered) tokenService.registerDcrClient("A", List.of("http://127.0.0.1/cb"), "none")).clientId();
        String cidB = ((DcrResult.Registered) tokenService.registerDcrClient("B", List.of("http://127.0.0.1/cb"), "none")).clientId();
        String challenge = pkceChallenge(OAuthTokens.randomOpaqueToken(new SecureRandom(), 32));
        for (int i = 0; i < OAuthConsentService.MAX_PENDING_HANDOFFS_PER_CLIENT; i++) {
            assertThat(consentService.createHandoff(new AuthorizeRequest(cidA, "http://127.0.0.1/cb", "code", challenge, "S256", PUBLIC_URL, "mcp:tools", "s" + i)))
                .isInstanceOf(HandoffResult.Created.class);
        }
        assertThat(consentService.createHandoff(new AuthorizeRequest(cidA, "http://127.0.0.1/cb", "code", challenge, "S256", PUBLIC_URL, "mcp:tools", "over")))
            .isInstanceOfSatisfying(HandoffResult.Rejected.class, r -> assertThat(r.error()).isEqualTo(OAuthProtocolError.TEMPORARILY_UNAVAILABLE));
        assertThat(consentService.createHandoff(new AuthorizeRequest(cidB, "http://127.0.0.1/cb", "code", challenge, "S256", PUBLIC_URL, "mcp:tools", "b")))
            .as("one client's pending requests do not block another client")
            .isInstanceOf(HandoffResult.Created.class);

        clock.advance(policyHolder.current().handoffTtl().plusSeconds(1));
        assertThat(consentService.createHandoff(new AuthorizeRequest(cidA, "http://127.0.0.1/cb", "code", challenge, "S256", PUBLIC_URL, "mcp:tools", "after")))
            .as("expired handoffs no longer count")
            .isInstanceOf(HandoffResult.Created.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0435")
    @Test
    void neverApprovedDcrClientsAreRevokedAfterTheGracePeriod() throws Exception {
        String unused = ((DcrResult.Registered) tokenService.registerDcrClient("Unused", List.of("http://127.0.0.1/cb"), "none")).clientId();
        String approved = ((DcrResult.Registered) tokenService.registerDcrClient("Approved", List.of("http://127.0.0.1/cb"), "none")).clientId();
        String challenge = pkceChallenge(OAuthTokens.randomOpaqueToken(new SecureRandom(), 32));
        String cookie = ((HandoffResult.Created) consentService.createHandoff(new AuthorizeRequest(
            approved, "http://127.0.0.1/cb", "code", challenge, "S256", PUBLIC_URL, "mcp:tools", "s1"
        ))).rawHandoffToken();
        assertThat(consentService.decideConsent(cookie, consentService.pendingConsentId(cookie).orElseThrow(), true, null, "owner"))
            .isInstanceOf(ConsentDecisionResult.Redirect.class);

        assertThat(pruneService.revokeUnusedDcrClients(clock.instant())).as("inside the grace period").isZero();

        clock.advance(OAuthPruneService.UNUSED_DCR_GRACE.plusMinutes(1));
        String fresh = ((DcrResult.Registered) tokenService.registerDcrClient("Fresh", List.of("http://127.0.0.1/cb"), "none")).clientId();

        assertThat(pruneService.revokeUnusedDcrClients(clock.instant())).isEqualTo(1);
        assertThat(repo.clients.get(new OAuthClientId(unused)).isRevoked()).isTrue();
        assertThat(repo.clients.get(new OAuthClientId(unused)).revokedBy()).isEqualTo(OAuthPruneService.UNUSED_DCR_REVOKED_BY);
        assertThat(repo.clients.get(new OAuthClientId(approved)).isRevoked()).isFalse();
        assertThat(repo.clients.get(new OAuthClientId(fresh)).isRevoked()).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0436")
    @Test
    void keyAdminAndTokenServiceAndPruneCoverErrorAndFallbackPaths() {
        // KeyAdmin listKeys + retire / forceRetire boundaries
        List<SigningKeyRow> keys = keyAdminService.listKeys();
        assertThat(keys).hasSize(1);
        OAuthKeyId activeId = keys.getFirst().keyId();

        assertThatThrownBy(() -> keyAdminService.retireKey(new OAuthKeyId("ok_missing"), "admin")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> keyAdminService.forceRetireKey(new OAuthKeyId("ok_missing"), "admin")).isInstanceOf(IllegalArgumentException.class);

        // Gracefully retire ACTIVE key -> VERIFY_ONLY + replacement ACTIVE key
        SigningKeyRow retiredRow = keyAdminService.retireKey(activeId, "admin");
        assertThat(retiredRow.state()).isEqualTo(OAuthKeyState.VERIFY_ONLY);
        SigningKeyRow replacement = keyAdminService.listKeys().stream()
            .filter(k -> k.state() == OAuthKeyState.ACTIVE).findFirst().orElseThrow();
        assertThat(replacement.keyId()).isNotEqualTo(activeId);
        // Retiring a VERIFY_ONLY key throws IllegalStateException
        assertThatThrownBy(() -> keyAdminService.retireKey(activeId, "admin")).isInstanceOf(IllegalArgumentException.class);
        // Force-retire VERIFY_ONLY key -> RETIRED
        SigningKeyRow forceRetiredVerifyOnly = keyAdminService.forceRetireKey(activeId, "admin");
        assertThat(forceRetiredVerifyOnly.state()).isEqualTo(OAuthKeyState.RETIRED);
        // Force-retire ACTIVE replacement key -> RETIRED + new replacement generated
        SigningKeyRow forceRetiredActive = keyAdminService.forceRetireKey(replacement.keyId(), "admin");
        assertThat(forceRetiredActive.state()).isEqualTo(OAuthKeyState.RETIRED);
        assertThat(keyAdminService.listKeys()).hasSizeGreaterThanOrEqualTo(3);

        // TokenService DCR + Exchange rejection branches
        assertThat(tokenService.registerDcrClient(" ", List.of("http://127.0.0.1/cb"), "none")).isInstanceOf(DcrResult.Registered.class);
        assertThat(tokenService.registerDcrClient("Bad", List.of(), "none")).isEqualTo(new DcrResult.Rejected(OAuthProtocolError.INVALID_REDIRECT_URI));
        assertThat(tokenService.registerDcrClient("Bad", List.of("http://remote.example/cb"), "none")).isEqualTo(new DcrResult.Rejected(OAuthProtocolError.INVALID_REDIRECT_URI));
        assertThat(tokenService.registerDcrClient("Bad", List.of("http://127.0.0.1/cb"), "client_secret_basic")).isEqualTo(new DcrResult.Rejected(OAuthProtocolError.INVALID_CLIENT_METADATA));

        assertThat(tokenService.exchangeToken(new TokenRequest("client_credentials", null, null, null, null, PUBLIC_URL, "oc_1", null, OAuthClientAuthMethod.NONE)))
            .isEqualTo(new TokenExchangeResult.Rejected(OAuthProtocolError.UNSUPPORTED_GRANT_TYPE));
        assertThat(tokenService.exchangeToken(new TokenRequest("authorization_code", "code1", "http://127.0.0.1/cb", "v".repeat(43), null, PUBLIC_URL, "bad client!", null, OAuthClientAuthMethod.NONE)))
            .isEqualTo(new TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_CLIENT));
        assertThat(tokenService.exchangeToken(new TokenRequest("authorization_code", "code1", "http://127.0.0.1/cb", "v".repeat(43), null, PUBLIC_URL, "oc_missing", null, OAuthClientAuthMethod.NONE)))
            .isEqualTo(new TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_CLIENT));
        assertThat(tokenService.exchangeToken(new TokenRequest("refresh_token", null, null, null, "ort_missing", PUBLIC_URL, "oc_missing", null, OAuthClientAuthMethod.NONE)))
            .isEqualTo(new TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_CLIENT));

        // Confidential client wrong secret
        RegisteredClient conf = adminService.registerManualClient("Conf", List.of("https://conf.example/cb"), OAuthClientAuthMethod.CLIENT_SECRET_POST, "admin");
        assertThat(tokenService.exchangeToken(new TokenRequest(
            "authorization_code", "code1", "https://conf.example/cb", "v".repeat(43), null, PUBLIC_URL,
            conf.client().clientId().value(), "wrong-secret", OAuthClientAuthMethod.CLIENT_SECRET_POST
        ))).isEqualTo(new TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_CLIENT));
        assertThat(tokenService.exchangeToken(new TokenRequest(
            "authorization_code", "code1", "https://conf.example/cb", "v".repeat(43), null, PUBLIC_URL,
            conf.client().clientId().value(), null, OAuthClientAuthMethod.NONE
        ))).isEqualTo(new TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_CLIENT));

        // Revoke token edge cases (null/blank/unknown/wrong client)
        assertThat(tokenService.revokeToken(null, conf.client().clientId().value(), conf.oneTimeClientSecret(), OAuthClientAuthMethod.CLIENT_SECRET_POST)).isTrue();
        assertThat(tokenService.revokeToken("ort_unknown", conf.client().clientId().value(), conf.oneTimeClientSecret(), OAuthClientAuthMethod.CLIENT_SECRET_POST)).isTrue();
        assertThat(tokenService.revokeToken("ort_unknown", conf.client().clientId().value(), "wrong-secret", OAuthClientAuthMethod.CLIENT_SECRET_POST)).isFalse();
        assertThat(repo.families).isEmpty();

        // PruneService individual DCR fallback + batch loops
        OAuthPruneService fallbackPruner = fallbackPruner();
        OAuthPruneService.PruneSummary summary = fallbackPruner.pruneOnce(policyHolder.current());
        assertThat(summary.deletedRefreshTokens()).isEqualTo(2);
        assertThat(summary.deletedTokenFamilies()).isEqualTo(1);
        assertThat(summary.deletedAuthCodes()).isEqualTo(1);
        assertThat(summary.deletedUnusedDcrClients()).isEqualTo(1);
    }


    @VeridgerCase("SSH_PORTAL-TC-SEC-0437")
    @Test
    void keyRingSnapshotAndAdditionalServiceBranches() {
        // OAuthKeyRingSnapshot null/blank/containsKey/jwksKeys branches
        OAuthKeyRingSnapshot emptySnap = new OAuthKeyRingSnapshot(null, null);
        assertThat(emptySnap.activeKey()).isEmpty();
        assertThat(emptySnap.verificationKey(null)).isEmpty();
        assertThat(emptySnap.verificationKey("   ")).isEmpty();
        assertThat(emptySnap.jwksKeys()).isEmpty();
        assertThat(emptySnap.containsKey(new OAuthKeyId("ok_none_01"))).isFalse();

        OAuthKeyRingSnapshot currentSnap = keyRingHolder.current();
        LoadedSigningKey act = currentSnap.activeKey().orElseThrow();
        assertThat(currentSnap.containsKey(act.keyId())).isTrue();
        assertThat(currentSnap.jwksKeys()).isNotEmpty();

        // OAuthKeyAdminService: forceRetire on already RETIRED key + audit failure safety
        SigningKeyRow retiredOnce = keyAdminService.forceRetireKey(act.keyId(), "admin");
        assertThat(retiredOnce.state()).isEqualTo(OAuthKeyState.RETIRED);
        assertThatThrownBy(() -> keyAdminService.forceRetireKey(act.keyId(), "admin")).isInstanceOf(IllegalArgumentException.class);

        OAuthKeyId active2 = keyAdminService.listKeys().stream()
            .filter(k -> k.state() == OAuthKeyState.ACTIVE).findFirst().orElseThrow().keyId();
        failAudit.set(true);
        try {
            assertThat(keyAdminService.retireKey(active2, "admin").state()).isEqualTo(OAuthKeyState.VERIFY_ONLY);
            assertThat(keyAdminService.forceRetireKey(active2, "admin").state()).isEqualTo(OAuthKeyState.RETIRED);
        } finally {
            failAudit.set(false);
        }
        OAuthServerSettings fullyDisabled = OAuthServerSettings.disabled();
        assertThat(fullyDisabled.anyOAuthEnabled()).isFalse();
        assertThat(new OAuthServerSettings(false, true, PUBLIC_URL, AUTH_URL, PUBLIC_URL, settings.keyDirectory()).anyOAuthEnabled()).isTrue();
        OAuthKeyAdminService noKeyDirAdmin = new OAuthKeyAdminService(fullyDisabled, keyStore, repo, bootstrapService, _ -> {}, txManager, clock);
        assertThatThrownBy(() -> noKeyDirAdmin.retireKey(active2, "admin")).isInstanceOf(IllegalStateException.class);

        OAuthKeyId active3 = keyAdminService.listKeys().stream()
            .filter(k -> k.state() == OAuthKeyState.ACTIVE).findFirst().orElseThrow().keyId();
        InMemoryOAuthRepository racingRepo = new InMemoryOAuthRepository() {
            @Override public int markSigningKeyVerifyOnly(OAuthKeyId keyId, Instant retireRequestedAt) { return 0; }
        };
        racingRepo.keys.putAll(repo.keys);
        OAuthKeyAdminService racingKeyAdmin = new OAuthKeyAdminService(settings, keyStore, racingRepo, bootstrapService, _ -> {}, txManager, clock);
        assertThatThrownBy(() -> racingKeyAdmin.retireKey(active3, "admin")).isInstanceOf(IllegalStateException.class);

        OAuthServerSettings disabledSettings = new OAuthServerSettings(false, false, PUBLIC_URL, AUTH_URL, PUBLIC_URL, settings.keyDirectory());
        OAuthKeyAdminService disabledKeyAdmin = new OAuthKeyAdminService(disabledSettings, keyStore, repo, bootstrapService, _ -> {}, txManager, clock);
        assertThat(disabledKeyAdmin.listKeys()).isNotEmpty();
        assertThatThrownBy(() -> disabledKeyAdmin.retireKey(active2, "admin")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> disabledKeyAdmin.forceRetireKey(active2, "admin")).isInstanceOf(IllegalArgumentException.class);

        // OAuthTokenService: DCR null authMethod, overly long name, disabled & max-clients limit
        assertThat(tokenService.registerDcrClient("a".repeat(300), List.of("http://127.0.0.1/cb"), null))
            .isEqualTo(new DcrResult.Rejected(OAuthProtocolError.INVALID_CLIENT_METADATA));
        OAuthRuntimePolicy prev = policyHolder.current();
        policyHolder.update(new OAuthRuntimePolicy(
            prev.accessTokenTtl(), prev.refreshTokenTtl(), prev.authCodeTtl(), prev.handoffTtl(),
            false, prev.dcrMaxClients(), prev.pruneRetention()
        ));
        assertThat(tokenService.registerDcrClient("Blocked", List.of("http://127.0.0.1/cb"), "none"))
            .isEqualTo(new DcrResult.Rejected(OAuthProtocolError.TEMPORARILY_UNAVAILABLE));

        policyHolder.update(new OAuthRuntimePolicy(
            prev.accessTokenTtl(), prev.refreshTokenTtl(), prev.authCodeTtl(), prev.handoffTtl(),
            true, 1, prev.pruneRetention()
        ));
        assertThat(tokenService.registerDcrClient("First", List.of("http://127.0.0.1/cb"), "none"))
            .isInstanceOf(DcrResult.Registered.class);
        assertThat(tokenService.registerDcrClient("Second", List.of("http://127.0.0.1/cb"), "none"))
            .isEqualTo(new DcrResult.Rejected(OAuthProtocolError.TEMPORARILY_UNAVAILABLE));
    }

    private OAuthControlService controlService(OAuthServerRuntime rt, OAuthKeyBootstrapService bootstrap, OAuthControlPersistencePort port) {
        AuditLog auditLog = auditEvents::add;
        OAuthPruneService prune = new OAuthPruneService(repo, rt.settings(), keyStore, bootstrap, txManager, clock);
        return new OAuthControlService(rt, repo, bootstrap, prune, port == null ? singleProvider(null) : singleProvider(port), auditLog, txManager);
    }

    private OAuthControlService controlService(AtomicReference<OAuthServerSettings.Snapshot> saved) {
        return controlService(runtime, bootstrapService, saved::set);
    }

    private String approvedCode(String clientId, String verifier) throws Exception {
        String raw = ((HandoffResult.Created) consentService.createHandoff(new AuthorizeRequest(
            clientId, "http://127.0.0.1/cb", "code", pkceChallenge(verifier), "S256", PUBLIC_URL, "mcp:tools offline_access", null
        ))).rawHandoffToken();
        return extractCodeParam(((ConsentDecisionResult.Redirect) consentService.decideConsent(
            raw, consentService.pendingConsentId(raw).orElseThrow(), true, null, "owner")).redirectUrl());
    }

    private TokenExchangeResult exchange(String clientId, String code, String verifier) {
        return tokenService.exchangeToken(new TokenRequest(
            "authorization_code", code, "http://127.0.0.1/cb", verifier, null, PUBLIC_URL, clientId, null, OAuthClientAuthMethod.NONE
        ));
    }

    private static OAuthProtocolError rejected(Object result) {
        if (result instanceof TokenExchangeResult.Rejected(OAuthProtocolError error)) return error;
        if (result instanceof DcrResult.Rejected r) return r.error();
        if (result instanceof HandoffResult.Rejected r) return r.error();
        if (result instanceof ConsentDecisionResult.Rejected r) return r.error();
        throw new AssertionError("not rejected: " + result);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0438")
    @Test
    void pauseStopsNewAuthorizationsButKeepsRefreshAndResumesLive() throws Exception {
        AtomicReference<OAuthServerSettings.Snapshot> saved = new AtomicReference<>();
        OAuthControlService control = controlService(saved);
        String clientId = ((DcrResult.Registered) tokenService.registerDcrClient("Pause Client", List.of("http://127.0.0.1/cb"), "none")).clientId();
        String verifier = OAuthTokens.randomOpaqueToken(new SecureRandom(), 32);
        TokenExchangeResult.Issued issued = (TokenExchangeResult.Issued) exchange(clientId, approvedCode(clientId, verifier), verifier);
        String verifier2 = OAuthTokens.randomOpaqueToken(new SecureRandom(), 32);
        String code2 = approvedCode(clientId, verifier2);
        String pendingRaw = ((HandoffResult.Created) consentService.createHandoff(new AuthorizeRequest(
            clientId, "http://127.0.0.1/cb", "code", pkceChallenge(verifier2), "S256", PUBLIC_URL, "mcp:tools", null
        ))).rawHandoffToken();

        ChangeResult paused = control.changeMode(OAuthOperatingMode.PAUSED, "owner");
        assertThat(paused.changed()).isTrue();
        assertThat(paused.persisted()).isTrue();
        assertThat(paused.status().mode()).isEqualTo(OAuthOperatingMode.PAUSED);
        assertThat(saved.get().paused()).isTrue();
        assertThat(settings.paused()).isTrue();
        assertThat(settings.mcpOAuthEnabled()).as("paused keeps bearer tokens working").isTrue();

        assertThat(rejected(consentService.createHandoff(new AuthorizeRequest(
            clientId, "http://127.0.0.1/cb", "code", pkceChallenge(verifier2), "S256", PUBLIC_URL, "mcp:tools", null
        )))).isEqualTo(OAuthProtocolError.TEMPORARILY_UNAVAILABLE);
        assertThat(rejected(consentService.decideConsent(pendingRaw, consentService.pendingConsentId(pendingRaw).orElseThrow(), true, null, "owner")))
            .isEqualTo(OAuthProtocolError.TEMPORARILY_UNAVAILABLE);
        assertThat(consentService.hasPendingHandoff(pendingRaw)).as("a refused approval keeps the consent").isTrue();
        assertThat(rejected(tokenService.registerDcrClient("Blocked", List.of("http://127.0.0.1/cb"), "none")))
            .isEqualTo(OAuthProtocolError.TEMPORARILY_UNAVAILABLE);
        assertThat(rejected(exchange(clientId, code2, verifier2))).isEqualTo(OAuthProtocolError.TEMPORARILY_UNAVAILABLE);
        assertThat(tokenService.exchangeToken(new TokenRequest(
            "refresh_token", null, null, null, issued.refreshToken(), PUBLIC_URL, clientId, null, OAuthClientAuthMethod.NONE
        ))).as("refresh keeps working while paused").isInstanceOf(TokenExchangeResult.Issued.class);
        assertThat(consentService.decideConsent(pendingRaw, consentService.pendingConsentId(pendingRaw).orElseThrow(), false, null, "owner"))
            .as("denying still works while paused").isInstanceOf(ConsentDecisionResult.Redirect.class);

        assertThat(control.changeMode(OAuthOperatingMode.PAUSED, "owner").changed()).isFalse();
        ChangeResult resumed = control.changeMode(OAuthOperatingMode.ON, "owner");
        assertThat(resumed.status().mode()).isEqualTo(OAuthOperatingMode.ON);
        assertThat(exchange(clientId, code2, verifier2)).as("an unused code works again once resumed").isInstanceOf(TokenExchangeResult.Issued.class);
        assertThat(auditEvents).filteredOn(e -> e.action() == AuditAction.OAUTH_STATE_CHANGED).hasSize(2)
            .last().satisfies(e -> assertThat(e.note()).contains("PAUSED to ON", "saved to the env file"));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0439")
    @Test
    void offRefusesTokensUnlocksAddressesAndOnRevalidatesThem(@TempDir Path keyDir) {
        AtomicReference<OAuthServerSettings.Snapshot> saved = new AtomicReference<>();
        OAuthControlService control = controlService(saved);
        assertThatThrownBy(() -> control.updateUrls("https://other.example/mcp", AUTH_URL, PUBLIC_URL, "owner"))
            .isInstanceOfSatisfying(ControlRefusedException.class, e -> assertThat(e.refusal()).isEqualTo(Refusal.URLS_LOCKED));
        assertThatThrownBy(() -> control.changeMode(OAuthOperatingMode.MIXED, "owner")).isInstanceOf(IllegalArgumentException.class);

        ChangeResult off = control.changeMode(OAuthOperatingMode.OFF, "owner");
        assertThat(off.status().mode()).isEqualTo(OAuthOperatingMode.OFF);
        assertThat(settings.mcpOAuthEnabled()).isFalse();
        assertThat(settings.adminOAuthEnabled()).isFalse();
        assertThat(saved.get().mcpOAuthEnabled()).isFalse();

        assertThatThrownBy(() -> control.updateUrls("http://evil.example/mcp", AUTH_URL, PUBLIC_URL, "owner"))
            .isInstanceOfSatisfying(ControlRefusedException.class, e -> {
                assertThat(e.refusal()).isEqualTo(Refusal.INVALID_URL);
                assertThat(e.getCause()).isInstanceOf(IllegalArgumentException.class);
            });
        assertThat(control.updateUrls(PUBLIC_URL, AUTH_URL, PUBLIC_URL, "owner").changed()).isFalse();
        ChangeResult moved = control.updateUrls("https://mcp2.example/mcp", AUTH_URL, "https://mcp2.example/mcp", "owner");
        assertThat(moved.changed()).isTrue();
        assertThat(settings.publicUrl()).isEqualTo("https://mcp2.example/mcp");
        assertThat(saved.get().adminMcpResourceUrl()).isEqualTo("https://mcp2.example/mcp");

        control.updateUrls("", AUTH_URL, "https://mcp2.example/mcp", "owner");
        assertThatThrownBy(() -> control.changeMode(OAuthOperatingMode.ON, "owner"))
            .isInstanceOfSatisfying(ControlRefusedException.class, e -> {
                assertThat(e.refusal()).isEqualTo(Refusal.INVALID_URL);
                assertThat(e.getCause()).isInstanceOf(IllegalArgumentException.class);
            });
        assertThat(settings.mode()).as("a refused switch changes nothing").isEqualTo(OAuthOperatingMode.OFF);
        control.updateUrls("https://mcp2.example/mcp", AUTH_URL, "https://mcp2.example/mcp", "owner");

        OAuthControlService failing = controlService(runtime, bootstrapService, _ -> {
            throw new IllegalStateException("disk full");
        });
        assertThatThrownBy(() -> failing.changeMode(OAuthOperatingMode.ON, "owner"))
            .isInstanceOfSatisfying(ControlRefusedException.class, e -> {
                assertThat(e.refusal()).isEqualTo(Refusal.PERSIST_FAILED);
                assertThat(e.getCause()).isInstanceOf(IllegalStateException.class).hasMessage("disk full");
            });
        assertThat(settings.mode()).isEqualTo(OAuthOperatingMode.OFF);

        OAuthControlService memoryOnly = controlService(runtime, bootstrapService, null);
        ChangeResult on = memoryOnly.changeMode(OAuthOperatingMode.ON, "owner");
        assertThat(on.persisted()).isFalse();
        assertThat(on.status().persistenceAvailable()).isFalse();
        assertThat(settings.mode()).isEqualTo(OAuthOperatingMode.ON);
        assertThat(auditEvents).filteredOn(e -> e.action() == AuditAction.OAUTH_STATE_CHANGED).last()
            .satisfies(e -> assertThat(e.note()).contains("applied in memory only"));

        // Turning on with no signing key yet creates one.
        OAuthServerSettings offAtBoot = new OAuthServerSettings(
            new OAuthServerSettings.Snapshot(false, false, false, PUBLIC_URL, AUTH_URL, PUBLIC_URL), keyDir, false);
        OAuthServerSettings.KeyRingHolder ring = new OAuthServerSettings.KeyRingHolder();
        OAuthServerRuntime offRuntime = new OAuthServerRuntime(offAtBoot, policyHolder, ring, new OAuthUriPolicy(), clock, new SecureRandom());
        InMemoryKeyStore freshStore = new InMemoryKeyStore();
        InMemoryOAuthRepository freshRepo = new InMemoryOAuthRepository();
        OAuthKeyBootstrapService offBootstrap = new OAuthKeyBootstrapService(offAtBoot, freshStore, freshRepo, ring, txManager, clock, new SecureRandom());
        offBootstrap.run();
        assertThat(ring.current().activeKey()).isEmpty();
        OAuthControlService offControl = new OAuthControlService(offRuntime, freshRepo, offBootstrap,
            new OAuthPruneService(freshRepo, offAtBoot, freshStore, offBootstrap, txManager, clock), singleProvider(null), auditEvents::add, txManager);
        assertThat(offControl.status().mode()).isEqualTo(OAuthOperatingMode.OFF);
        assertThat(offControl.changeMode(OAuthOperatingMode.ON, "owner").status().mode()).isEqualTo(OAuthOperatingMode.ON);
        assertThat(ring.current().activeKey()).isPresent();

        OAuthServerSettings noKeyDir = new OAuthServerSettings(
            new OAuthServerSettings.Snapshot(false, false, false, PUBLIC_URL, AUTH_URL, PUBLIC_URL), null, false);
        OAuthControlService noKeyControl = noKeyControl(noKeyDir, freshRepo, freshStore);
        assertThat(noKeyControl.status().keyDirectoryConfigured()).isFalse();
        assertThatThrownBy(() -> noKeyControl.changeMode(OAuthOperatingMode.ON, "owner"))
            .isInstanceOfSatisfying(ControlRefusedException.class, e -> assertThat(e.refusal()).isEqualTo(Refusal.KEY_RING_UNAVAILABLE));
        assertThat(noKeyDir.mode()).isEqualTo(OAuthOperatingMode.OFF);

        // Key-ring bootstrap failure preserves underlying cause on ControlRefusedException
        OAuthControlService brokenKeyControl = brokenKeyControl(keyDir, freshRepo);
        assertThatThrownBy(() -> brokenKeyControl.changeMode(OAuthOperatingMode.ON, "owner"))
            .isInstanceOfSatisfying(ControlRefusedException.class, e -> {
                assertThat(e.refusal()).isEqualTo(Refusal.KEY_RING_UNAVAILABLE);
                assertThat(e.getCause()).isInstanceOf(IllegalStateException.class).hasMessage("corrupted key directory");
            });
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0440")
    @Test
    void forceOffStartsOffAndAllowsOnlyOff(@TempDir Path keyDir) {
        OAuthServerSettings forced = new OAuthServerSettings(
            new OAuthServerSettings.Snapshot(true, true, false, PUBLIC_URL, AUTH_URL, PUBLIC_URL), keyDir, true);
        assertThat(forced.mode()).isEqualTo(OAuthOperatingMode.OFF);
        assertThat(forced.forceOff()).isTrue();
        assertThatThrownBy(() -> forced.publish(forced.snapshot().withMode(OAuthOperatingMode.ON))).isInstanceOf(IllegalStateException.class);
        OAuthServerSettings.KeyRingHolder ring = new OAuthServerSettings.KeyRingHolder();
        OAuthServerRuntime forcedRuntime = new OAuthServerRuntime(forced, policyHolder, ring, new OAuthUriPolicy(), clock, new SecureRandom());
        OAuthKeyBootstrapService forcedBootstrap = new OAuthKeyBootstrapService(forced, keyStore, repo, ring, txManager, clock, new SecureRandom());
        AtomicReference<OAuthServerSettings.Snapshot> saved = new AtomicReference<>();
        OAuthControlService control = controlService(forcedRuntime, forcedBootstrap, saved::set);
        assertThat(control.status().forceOff()).isTrue();
        for (OAuthOperatingMode target : List.of(OAuthOperatingMode.ON, OAuthOperatingMode.PAUSED)) {
            assertThatThrownBy(() -> control.changeMode(target, "owner"))
                .isInstanceOfSatisfying(ControlRefusedException.class, e -> assertThat(e.refusal()).isEqualTo(Refusal.FORCED_OFF));
        }
        assertThat(control.changeMode(OAuthOperatingMode.OFF, "owner").changed()).isFalse();
        assertThat(saved.get()).as("nothing was saved").isNull();
        assertThat(auditEvents).noneMatch(e -> e.action() == AuditAction.OAUTH_STATE_CHANGED);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0441")
    @Test
    void bulkActionsClearConsentsRemoveUnusedClientsAndDisconnectAllWithAReason() throws Exception {
        OAuthControlService control = controlService(new AtomicReference<>());
        String usedClient = ((DcrResult.Registered) tokenService.registerDcrClient("Used", List.of("http://127.0.0.1/cb"), "none")).clientId();
        String spamClient = ((DcrResult.Registered) tokenService.registerDcrClient("Spam", List.of("http://127.0.0.1/cb"), "none")).clientId();
        String verifier = OAuthTokens.randomOpaqueToken(new SecureRandom(), 32);
        exchange(usedClient, approvedCode(usedClient, verifier), verifier);
        String verifier2 = OAuthTokens.randomOpaqueToken(new SecureRandom(), 32);
        exchange(usedClient, approvedCode(usedClient, verifier2), verifier2);
        String spamRaw = ((HandoffResult.Created) consentService.createHandoff(new AuthorizeRequest(
            spamClient, "http://127.0.0.1/cb", "code", pkceChallenge(verifier), "S256", PUBLIC_URL, "mcp:tools", null
        ))).rawHandoffToken();

        ControlStatus before = control.status();
        assertThat(before.pendingConsents()).isEqualTo(1);
        assertThat(before.pendingConsentLimit()).isEqualTo(OAuthConsentService.MAX_PENDING_HANDOFFS);
        assertThat(before.pendingConsentPerClientLimit()).isEqualTo(OAuthConsentService.MAX_PENDING_HANDOFFS_PER_CLIENT);
        assertThat(before.dcrClients()).isEqualTo(2);
        assertThat(before.activeConnections()).isEqualTo(2);
        assertThat(control.cleanupUnusedDcrClients("owner")).as("a live pending consent keeps the client").isZero();

        assertThat(control.clearPendingConsents("owner")).isEqualTo(1);
        assertThat(consentService.hasPendingHandoff(spamRaw)).isFalse();
        assertThat(control.cleanupUnusedDcrClients("owner")).as("a cleared consent is not use").isEqualTo(1);
        assertThat(repo.findClient(new OAuthClientId(spamClient)).orElseThrow().isRevoked()).isTrue();
        assertThat(repo.findClient(new OAuthClientId(usedClient)).orElseThrow().isRevoked()).isFalse();

        for (String bad : List.of("", "   ", "a".repeat(OAuthControlService.MAX_REASON_LENGTH + 1), "leak\nnext", "leak\u202Eevil")) {
            assertThatThrownBy(() -> control.revokeAllConnections(bad, "owner"))
                .isInstanceOfSatisfying(ControlRefusedException.class, e -> assertThat(e.refusal()).isEqualTo(Refusal.INVALID_REASON));
        }
        assertThat(control.revokeAllConnections("  suspected token leak ", "owner")).isEqualTo(2);
        assertThat(adminService.listActiveConnections()).isEmpty();
        assertThat(families().stream().allMatch(f -> f.revocationReason() == OAuthRevocationReason.OWNER_REVOKED)).isTrue();
        assertThat(control.revokeAllConnections("again", "owner")).isZero();

        assertThat(auditEvents).extracting(AuditEvent::action).contains(
            AuditAction.OAUTH_PENDING_CONSENTS_CLEARED, AuditAction.OAUTH_UNUSED_DCR_CLEANED, AuditAction.OAUTH_ALL_GRANTS_REVOKED);
        assertThat(auditEvents).filteredOn(e -> e.action() == AuditAction.OAUTH_ALL_GRANTS_REVOKED).first()
            .satisfies(e -> assertThat(e.note()).contains("disconnected all 2", "Reason: suspected token leak"));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0442")
    @Test
    void consentApproveAndDenyRecordOwnerAuditEvents() throws Exception {
        String cid = ((DcrResult.Registered) tokenService.registerDcrClient("Audit App", List.of("http://127.0.0.1/cb"), "none")).clientId();
        String challenge = pkceChallenge(OAuthTokens.randomOpaqueToken(new SecureRandom(), 32));

        String approveCookie = ((HandoffResult.Created) consentService.createHandoff(new AuthorizeRequest(
            cid, "http://127.0.0.1/cb", "code", challenge, "S256", PUBLIC_URL, "mcp:tools", "s1"
        ))).rawHandoffToken();
        String approveId = consentService.pendingConsentId(approveCookie).orElseThrow();
        assertThat(consentService.decideConsent(approveCookie, approveId, true, "oauth:alice", "admin-owner"))
            .isInstanceOf(ConsentDecisionResult.Redirect.class);

        assertThat(auditEvents).filteredOn(e -> e.action() == AuditAction.OAUTH_CONSENT_APPROVED).hasSize(1)
            .first().satisfies(e -> {
                assertThat(e.actor()).isEqualTo(AuditActorKind.OWNER);
                assertThat(e.subject().subjectId()).isEqualTo(cid);
                assertThat(e.note()).contains("admin-owner", approveId, "oauth:alice");
            });

        String denyCookie = ((HandoffResult.Created) consentService.createHandoff(new AuthorizeRequest(
            cid, "http://127.0.0.1/cb", "code", challenge, "S256", PUBLIC_URL, "mcp:tools", "s2"
        ))).rawHandoffToken();
        String denyId = consentService.pendingConsentId(denyCookie).orElseThrow();
        assertThat(consentService.decideConsent(denyCookie, denyId, false, null, "admin-owner"))
            .isInstanceOf(ConsentDecisionResult.Redirect.class);

        assertThat(auditEvents).filteredOn(e -> e.action() == AuditAction.OAUTH_CONSENT_DENIED).hasSize(1)
            .first().satisfies(e -> {
                assertThat(e.actor()).isEqualTo(AuditActorKind.OWNER);
                assertThat(e.subject().subjectId()).isEqualTo(cid);
                assertThat(e.note()).contains("admin-owner", denyId);
            });

        // Audit failure during consent decision propagates so the transaction rolls back atomically.
        String failingCookie = ((HandoffResult.Created) consentService.createHandoff(new AuthorizeRequest(
            cid, "http://127.0.0.1/cb", "code", challenge, "S256", PUBLIC_URL, "mcp:tools", "s3"
        ))).rawHandoffToken();
        String failingId = consentService.pendingConsentId(failingCookie).orElseThrow();
        failAudit.set(true);
        try {
            assertThatThrownBy(() -> consentService.decideConsent(failingCookie, failingId, true, "oauth:bob", "admin-owner"))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("audit store offline");
        } finally {
            failAudit.set(false);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0443")
    @Test
    void denyOnRemovedDcrHostReturnsDeniedLocallyAndPostApprovalTokenExchangeIsRejected() throws Exception {
        policyHolder.update(policyHolder.current().withDcrRedirectHosts(List.of("app.example.com")));
        String cid = ((DcrResult.Registered) tokenService.registerDcrClient("Remote DCR", List.of("https://app.example.com/cb"), "none")).clientId();
        String verifier1 = OAuthTokens.randomOpaqueToken(new SecureRandom(), 32);
        String verifier2 = OAuthTokens.randomOpaqueToken(new SecureRandom(), 32);

        String denyCookie = ((HandoffResult.Created) consentService.createHandoff(new AuthorizeRequest(
            cid, "https://app.example.com/cb", "code", pkceChallenge(verifier1), "S256", PUBLIC_URL, "mcp:tools", "st-deny"
        ))).rawHandoffToken();
        String denyId = consentService.pendingConsentId(denyCookie).orElseThrow();

        String approveCookie = ((HandoffResult.Created) consentService.createHandoff(new AuthorizeRequest(
            cid, "https://app.example.com/cb", "code", pkceChallenge(verifier2), "S256", PUBLIC_URL, "mcp:tools", "st-ok"
        ))).rawHandoffToken();
        String approveId = consentService.pendingConsentId(approveCookie).orElseThrow();
        String code = extractCodeParam(((ConsentDecisionResult.Redirect) consentService.decideConsent(
            approveCookie, approveId, true, "oauth:u1", "owner")).redirectUrl());

        // Owner removes app.example.com from BRIDGE_OAUTH_DCR_REDIRECT_HOSTS.
        policyHolder.update(policyHolder.current().withDcrRedirectHosts(List.of()));

        // Denying consumes the handoff locally without redirecting to the disallowed external host.
        assertThat(consentService.decideConsent(denyCookie, denyId, false, null, "owner"))
            .isEqualTo(new ConsentDecisionResult.DeniedLocally());
        assertThat(consentService.hasPendingHandoff(denyCookie)).isFalse();
        assertThat(auditEvents).filteredOn(e -> e.action() == AuditAction.OAUTH_CONSENT_DENIED).last()
            .satisfies(e -> assertThat(e.note()).contains("owner", denyId, "redirect suppressed"));

        // Creating a new handoff for the disallowed host is refused.
        assertThat(consentService.createHandoff(new AuthorizeRequest(
            cid, "https://app.example.com/cb", "code", pkceChallenge(verifier1), "S256", PUBLIC_URL, "mcp:tools", "st-new"
        ))).isInstanceOfSatisfying(HandoffResult.Rejected.class,
            rej -> assertThat(rej.error()).isEqualTo(OAuthProtocolError.INVALID_REDIRECT_URI));

        // Exchanging the already-issued code is also refused without issuing a token family.
        assertThat(tokenService.exchangeToken(new TokenRequest(
            "authorization_code", code, "https://app.example.com/cb", verifier2, null, PUBLIC_URL, cid, null, OAuthClientAuthMethod.NONE
        ))).isEqualTo(new TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_GRANT));
        assertThat(adminService.listActiveConnections()).isEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0444")
    @Test
    void previouslyAuthorizedDcrClientSurvivesTokenAndCodePruningAndCleanup() throws Exception {
        String authorizedCid = ((DcrResult.Registered) tokenService.registerDcrClient("Authorized DCR", List.of("http://127.0.0.1/cb"), "none")).clientId();
        String neverUsedCid = ((DcrResult.Registered) tokenService.registerDcrClient("Unused DCR", List.of("http://127.0.0.1/cb"), "none")).clientId();
        String verifier = OAuthTokens.randomOpaqueToken(new SecureRandom(), 32);
        String code = approvedCode(authorizedCid, verifier);
        assertThat(exchange(authorizedCid, code, verifier)).isInstanceOf(TokenExchangeResult.Issued.class);
        assertThat(repo.findClient(new OAuthClientId(authorizedCid)).orElseThrow().firstAuthorizedAt()).isNotNull();

        // Advance well past refresh token TTL + prune retention so all tokens, families, and auth codes expire and prune.
        OAuthRuntimePolicy policy = policyHolder.current();
        clock.advance(policy.refreshTokenTtl().plus(policy.pruneRetention()).plusHours(1));

        OAuthPruneService.PruneSummary firstPrune = pruneService.pruneOnce(policy);
        assertThat(firstPrune.deletedRefreshTokens()).isEqualTo(1);
        assertThat(firstPrune.deletedTokenFamilies()).isEqualTo(1);
        assertThat(firstPrune.deletedAuthCodes()).isEqualTo(1);
        assertThat(firstPrune.revokedUnusedDcrClients()).isEqualTo(1);
        assertThat(repo.authCodes).isEmpty();
        assertThat(repo.families).isEmpty();

        // Even with zero auth_code and zero token_family rows left, the authorized DCR client stays active.
        assertThat(repo.findClient(new OAuthClientId(authorizedCid))).isPresent()
            .get().satisfies(c -> assertThat(c.isRevoked()).isFalse());
        assertThat(pruneService.revokeUnusedDcrClients(clock.instant())).isZero();
        assertThat(pruneService.revokeNeverUsedDcrClients(clock.instant(), "owner")).isZero();

        // After another retention window, the revoked never-used DCR client is deleted, while the authorized DCR client remains.
        clock.advance(policy.pruneRetention().plusHours(1));
        OAuthPruneService.PruneSummary secondPrune = pruneService.pruneOnce(policy);
        assertThat(secondPrune.deletedUnusedDcrClients()).isEqualTo(1);
        assertThat(repo.findClient(new OAuthClientId(neverUsedCid))).isEmpty();
        assertThat(repo.findClient(new OAuthClientId(authorizedCid))).isPresent()
            .get().satisfies(c -> assertThat(c.isRevoked()).isFalse());
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0445")
    @Test
    void revokeAllConnectionsInvalidatesUnconsumedAuthCodesAndPendingConsents() throws Exception {
        OAuthControlService control = controlService(new AtomicReference<>());
        String cid = ((DcrResult.Registered) tokenService.registerDcrClient("Emergency App", List.of("http://127.0.0.1/cb"), "none")).clientId();
        String verifierActive = OAuthTokens.randomOpaqueToken(new SecureRandom(), 32);
        assertThat(exchange(cid, approvedCode(cid, verifierActive), verifierActive)).isInstanceOf(TokenExchangeResult.Issued.class);

        String verifierUnconsumed = OAuthTokens.randomOpaqueToken(new SecureRandom(), 32);
        String unconsumedCode = approvedCode(cid, verifierUnconsumed);

        String pendingCookie = ((HandoffResult.Created) consentService.createHandoff(new AuthorizeRequest(
            cid, "http://127.0.0.1/cb", "code", pkceChallenge(verifierUnconsumed), "S256", PUBLIC_URL, "mcp:tools", "st"
        ))).rawHandoffToken();

        assertThat(control.revokeAllConnections("suspected compromise", "owner")).isEqualTo(1);
        assertThat(adminService.listActiveConnections()).isEmpty();
        assertThat(consentService.hasPendingHandoff(pendingCookie)).isFalse();

        // Attempting to exchange the pre-revocation unconsumed authorization_code must fail with INVALID_GRANT.
        assertThat(exchange(cid, unconsumedCode, verifierUnconsumed))
            .isEqualTo(new TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_GRANT));
        assertThat(adminService.listActiveConnections()).isEmpty();

        assertThat(auditEvents).filteredOn(e -> e.action() == AuditAction.OAUTH_ALL_GRANTS_REVOKED).last()
            .satisfies(e -> assertThat(e.note()).contains("invalidated 1 authorization codes", "cleared 1 pending consents"));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0446")
    @Test
    void controlServiceEnforcesThreeWayUrlCrossInvariantsAndSupplementaryUnicodeReasonRejection(@TempDir Path keyDir) {
        OAuthControlService control = controlService(new AtomicReference<>());
        control.changeMode(OAuthOperatingMode.OFF, "owner");

        // Mismatched publicUrl vs adminMcpResourceUrl
        assertThatThrownBy(() -> control.updateUrls("https://mcp-a.example/mcp", AUTH_URL, "https://mcp-b.example/mcp", "owner"))
            .isInstanceOfSatisfying(ControlRefusedException.class, e -> assertThat(e.refusal()).isEqualTo(Refusal.INVALID_URL));
        // authorizationUrl colliding with publicUrl
        assertThatThrownBy(() -> control.updateUrls(AUTH_URL, AUTH_URL, AUTH_URL, "owner"))
            .isInstanceOfSatisfying(ControlRefusedException.class, e -> assertThat(e.refusal()).isEqualTo(Refusal.INVALID_URL));
        // authorizationUrl colliding with adminMcpResourceUrl when publicUrl is cleared
        assertThatThrownBy(() -> control.updateUrls("", AUTH_URL, AUTH_URL, "owner"))
            .isInstanceOfSatisfying(ControlRefusedException.class, e -> assertThat(e.refusal()).isEqualTo(Refusal.INVALID_URL));
        // authorizationUrl path must end with /oauth/authorize
        assertThatThrownBy(() -> control.updateUrls(PUBLIC_URL, "https://admin.example/login", PUBLIC_URL, "owner"))
            .isInstanceOfSatisfying(ControlRefusedException.class, e -> assertThat(e.refusal()).isEqualTo(Refusal.INVALID_URL));

        // Equivalent normalized URLs (case, default port, trailing slash) are accepted
        ChangeResult normalizedOk = control.updateUrls(
            "https://MCP.EXAMPLE:443/mcp/", "https://admin.example/sub/oauth/authorize/", "https://mcp.example/mcp", "owner"
        );
        assertThat(normalizedOk.changed()).isTrue();

        // Pre-populated mismatched URLs are refused by both changeMode(ON) and changeMode(PAUSED)
        OAuthServerSettings badSettings = new OAuthServerSettings(
            new OAuthServerSettings.Snapshot(false, false, false, "https://mcp-a.example/mcp", AUTH_URL, "https://mcp-b.example/mcp"),
            keyDir, false
        );
        OAuthServerRuntime badRuntime = new OAuthServerRuntime(badSettings, policyHolder, keyRingHolder, new OAuthUriPolicy(), clock, new SecureRandom());
        OAuthKeyBootstrapService badBootstrap = new OAuthKeyBootstrapService(badSettings, keyStore, repo, keyRingHolder, txManager, clock, new SecureRandom());
        OAuthControlService badControl = controlService(badRuntime, badBootstrap, null);
        for (OAuthOperatingMode target : List.of(OAuthOperatingMode.ON, OAuthOperatingMode.PAUSED)) {
            assertThatThrownBy(() -> badControl.changeMode(target, "owner"))
                .isInstanceOfSatisfying(ControlRefusedException.class, e -> assertThat(e.refusal()).isEqualTo(Refusal.INVALID_URL));
        }

        // Supplementary-plane Unicode Tag Cf characters (surrogate pairs in UTF-16) and leading/trailing control chars must be rejected in revoke reasons
        for (String tagReason : List.of("\uDB40\uDC20", "leak\uDB40\uDC01tag", "\u0007bell", "trailing\u001B", "\nleading", "trailing\t")) {
            assertThatThrownBy(() -> control.revokeAllConnections(tagReason, "owner"))
                .isInstanceOfSatisfying(ControlRefusedException.class, e -> assertThat(e.refusal()).isEqualTo(Refusal.INVALID_REASON));
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0447")
    @Test
    void manualClientsRejectControlAndFormatCharsInNamesAndRedirectUrisAndAllowSpaces() {
        for (String badName : List.of(
            "Manual\u0007Bell",
            "\u0000LeadingNull",
            "Esc\u001BSequence",
            "Line\nBreak",
            "Tab\tName",
            "BiDi\u202EName",
            "Tag\uDB40\uDC20Name",
            "Sep\u2028Line",
            "Para\u2029Sep"
        )) {
            assertThatThrownBy(() -> adminService.registerManualClient(
                badName, List.of("https://client.example/cb"), OAuthClientAuthMethod.NONE, "owner"
            )).isInstanceOf(IllegalArgumentException.class)
              .hasMessageContaining("control or format");
        }
        assertThatThrownBy(() -> adminService.registerManualClient(
            "Valid Client", List.of("https://client.example/cb\u0007"), OAuthClientAuthMethod.NONE, "owner"
        )).isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("control or format");

        assertThatThrownBy(() -> adminService.registerManualClient(
            "Valid Client", List.of("  https://client.example/cb  "), OAuthClientAuthMethod.NONE, "owner"
        )).isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("leading or trailing whitespace");

        var created = adminService.registerManualClient(
            "  Trimmed Manual Client  ", List.of("https://client.example/cb"), OAuthClientAuthMethod.NONE, "owner"
        );
        assertThat(created.client().clientName()).isEqualTo("Trimmed Manual Client");
        assertThat(created.client().redirectUris()).containsExactly("https://client.example/cb");

        assertThatThrownBy(() -> adminService.updateManualClient(
            created.client().clientId(), "Updated Client", List.of("https://client.example/cb "), "owner"
        )).isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("leading or trailing whitespace");

        assertThatThrownBy(() -> adminService.updateManualClient(
            created.client().clientId(), "Updated\u0007Bell", List.of("https://client.example/cb"), "owner"
        )).isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("control or format");

        // OAuthRuntimePolicy must reject control/format chars in direct host lists and host lookups before trim()
        OAuthRuntimePolicy basePolicy = OAuthRuntimePolicy.defaults();
        for (String badHost : List.of("app.example\u0000", "\u0007app.example", "app.example\u001B", "\u202Eapp.example")) {
            assertThatThrownBy(() -> basePolicy.withDcrRedirectHosts(List.of(badHost)))
                .isInstanceOf(IllegalArgumentException.class);
        }
        OAuthRuntimePolicy allowlisted = basePolicy.withDcrRedirectHosts(List.of("app.example.com"));
        assertThat(allowlisted.allowsDcrRedirectHost("app.example.com")).isTrue();
        assertThat(allowlisted.allowsDcrRedirectHost("\u0000app.example.com")).isFalse();
        assertThat(allowlisted.allowsDcrRedirectHost("app.example.com\u0007")).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0448")
    @Test
    void updateRuntimePolicyHandlesMaximumHostListWithinAuditLimitAndSurrogateSafeTruncation() {
        List<String> thirtyTwoLongHosts = new ArrayList<>();
        for (int i = 0; i < OAuthRuntimePolicy.MAX_DCR_REDIRECT_HOSTS; i++) {
            String label = String.format("host-%02d-%s", i, "a".repeat(50));
            thirtyTwoLongHosts.add(label + "." + "b".repeat(50) + "." + "c".repeat(50) + ".example.com");
        }
        OAuthRuntimePolicy hugePolicy = OAuthRuntimePolicy.defaults().withDcrRedirectHosts(thirtyTwoLongHosts);
        assertThat(hugePolicy.dcrRedirectHostsCsv().length()).isGreaterThan(AuditEvent.MAX_NOTE_CHARS * 4);

        AtomicBoolean persisted = new AtomicBoolean(false);
        OAuthAdminService persistingAdmin = new OAuthAdminService(
            runtime, repo, singleProvider(_ -> { persisted.set(true); return true; }), auditEvents::add, txManager
        );
        auditEvents.clear();
        assertThat(persistingAdmin.updateRuntimePolicy(hugePolicy, "owner")).isTrue();
        assertThat(persisted.get()).isTrue();
        assertThat(policyHolder.current().dcrRedirectHosts()).hasSize(OAuthRuntimePolicy.MAX_DCR_REDIRECT_HOSTS);
        assertThat(auditEvents).singleElement().satisfies(ev -> {
            assertThat(ev.action()).isEqualTo(AuditAction.OAUTH_POLICY_UPDATED);
            assertThat(ev.note().length()).isLessThanOrEqualTo(AuditEvent.MAX_NOTE_CHARS);
            assertThat(ev.note()).contains("dcrRedirectHostsCount=32");
            assertThat(ev.note()).endsWith("...])");
        });

        // Surrogate pair straddling MAX_NOTE_CHARS (index 511 = high surrogate, 512 = low surrogate) must not split
        String surrogateBoundary = "a".repeat(AuditEvent.MAX_NOTE_CHARS - 1) + "\uD83D\uDE80tail";
        String truncated = AuditEvent.truncateNote(surrogateBoundary);
        assertThat(truncated.length()).isEqualTo(AuditEvent.MAX_NOTE_CHARS - 1);
        assertThat(Character.isHighSurrogate(truncated.charAt(truncated.length() - 1))).isFalse();
        assertThat(AuditEvent.truncateNote("short")).isEqualTo("short");
        assertThatThrownBy(() -> AuditEvent.truncateNote("x", -1)).isInstanceOf(IllegalArgumentException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0449")
    @Test
    void revokeClientAtomicallyInvalidatesPendingHandoffsAndUnconsumedAuthCodes() throws Exception {
        var client = adminService.registerManualClient(
            "Revocable Client", List.of("https://client.example/cb"), OAuthClientAuthMethod.NONE, "owner"
        ).client();
        String verifier = "v".repeat(48);
        String challenge = pkceChallenge(verifier);

        // 1. One pending handoff waiting for consent
        var pending = (OAuthConsentService.HandoffResult.Created) consentService.createHandoff(
            new OAuthConsentService.AuthorizeRequest(
                client.clientId().value(), "https://client.example/cb", "code", challenge, "S256",
                "https://mcp.example/mcp", "mcp:tools", "st-pending"
            )
        );
        String pendingConsentId = consentService.currentConsent(pending.rawHandoffToken()).orElseThrow().consentId();

        // 2. One approved handoff with an unconsumed authorization code
        var approved = (OAuthConsentService.HandoffResult.Created) consentService.createHandoff(
            new OAuthConsentService.AuthorizeRequest(
                client.clientId().value(), "https://client.example/cb", "code", challenge, "S256",
                "https://mcp.example/mcp", "mcp:tools offline_access", "st-approved"
            )
        );
        String approvedConsentId = consentService.currentConsent(approved.rawHandoffToken()).orElseThrow().consentId();
        var redirect = (OAuthConsentService.ConsentDecisionResult.Redirect) consentService.decideConsent(
            approved.rawHandoffToken(), approvedConsentId, true, "oauth:u1", "owner"
        );
        String issuedCode = extractCodeParam(redirect.redirectUrl());

        // Revoking the client must deny the pending handoff, invalidate the unconsumed auth code, and block both paths
        assertThat(adminService.revokeClient(client.clientId(), "owner")).isZero();
        assertThat(consentService.hasPendingHandoff(pending.rawHandoffToken())).isFalse();
        assertThat(consentService.decideConsent(pending.rawHandoffToken(), pendingConsentId, true, "oauth:u1", "owner"))
            .isInstanceOfSatisfying(OAuthConsentService.ConsentDecisionResult.Rejected.class,
                r -> assertThat(r.error()).isEqualTo(OAuthProtocolError.INVALID_GRANT));

        AuthCodeRow issuedRow = repo.findAuthCodeByCodeHash(OAuthTokens.sha256Hex(issuedCode)).orElseThrow();
        assertThat(issuedRow.consumedAt()).isNotNull();
        assertThat(tokenService.exchangeToken(new OAuthTokenService.TokenRequest(
            "authorization_code", issuedCode, "https://client.example/cb", verifier,
            null, "https://mcp.example/mcp", client.clientId().value(), null, OAuthClientAuthMethod.NONE
        ))).isEqualTo(new OAuthTokenService.TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_CLIENT));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0450")
    @Test
    void refreshRotationRollsBackAndRejectsWhenFamilyUpdateReturnsZero() throws Exception {
        var client = adminService.registerManualClient(
            "Refresh Race Client", List.of("https://client.example/cb"), OAuthClientAuthMethod.NONE, "owner"
        ).client();
        String verifier = "r".repeat(48);
        var handoff = (OAuthConsentService.HandoffResult.Created) consentService.createHandoff(
            new OAuthConsentService.AuthorizeRequest(
                client.clientId().value(), "https://client.example/cb", "code", pkceChallenge(verifier), "S256",
                "https://mcp.example/mcp", "mcp:tools offline_access", "st-race"
            )
        );
        String consentId = consentService.currentConsent(handoff.rawHandoffToken()).orElseThrow().consentId();
        var redirect = (OAuthConsentService.ConsentDecisionResult.Redirect) consentService.decideConsent(
            handoff.rawHandoffToken(), consentId, true, "oauth:u1", "owner"
        );
        String code = extractCodeParam(redirect.redirectUrl());
        var issued = (OAuthTokenService.TokenExchangeResult.Issued) tokenService.exchangeToken(new OAuthTokenService.TokenRequest(
            "authorization_code", code, "https://client.example/cb", verifier,
            null, "https://mcp.example/mcp", client.clientId().value(), null, OAuthClientAuthMethod.NONE
        ));

        // Simulate concurrent revocation occurring between rotateRefreshTokenIfActive and updateTokenFamilyRefreshed
        AtomicBoolean rolledBack = new AtomicBoolean(false);
        PlatformTransactionManager trackingTx = new PlatformTransactionManager() {
            @Override public @NonNull TransactionStatus getTransaction(TransactionDefinition definition) { return new SimpleTransactionStatus(); }
            @Override public void commit(@NonNull TransactionStatus status) {
                if (status.isRollbackOnly()) {
                    rolledBack.set(true);
                }
            }
            @Override public void rollback(@NonNull TransactionStatus status) { rolledBack.set(true); }
        };
        InMemoryOAuthRepository racingRepo = new InMemoryOAuthRepository() {
            @Override
            public int updateTokenFamilyRefreshed(OAuthFamilyId familyId, Instant refreshedAt, Instant newExpiresAt) {
                return 0;
            }
        };
        racingRepo.clients.putAll(repo.clients);
        racingRepo.families.putAll(repo.families);
        racingRepo.refreshTokens.putAll(repo.refreshTokens);

        OAuthTokenService racingTokenService = new OAuthTokenService(runtime, racingRepo, new OAuthAccessTokenCodec(JsonMapper.shared()), auditEvents::add, trackingTx);
        int refreshCountBefore = racingRepo.refreshTokens.size();
        OAuthTokenService.TokenRequest refreshReq = new OAuthTokenService.TokenRequest(
            "refresh_token", null, null, null, issued.refreshToken(),
            "https://mcp.example/mcp", client.clientId().value(), null, OAuthClientAuthMethod.NONE
        );
        var result = racingTokenService.exchangeToken(refreshReq);
        assertThat(result).isEqualTo(new OAuthTokenService.TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_GRANT));
        assertThat(rolledBack.get()).isTrue();
        assertThat(racingRepo.refreshTokens).hasSize(refreshCountBefore);

        // Simulate missing refresh token row after rotation -> rolls back & rejects INVALID_GRANT
        AtomicBoolean missingRolledBack = new AtomicBoolean(false);
        PlatformTransactionManager missingTx = new PlatformTransactionManager() {
            @Override public @NonNull TransactionStatus getTransaction(TransactionDefinition definition) { return new SimpleTransactionStatus(); }
            @Override public void commit(@NonNull TransactionStatus status) {
                if (status.isRollbackOnly()) {
                    missingRolledBack.set(true);
                }
            }
            @Override public void rollback(@NonNull TransactionStatus status) { missingRolledBack.set(true); }
        };
        InMemoryOAuthRepository missingRowRepo = new InMemoryOAuthRepository() {
            @Override
            public int rotateRefreshTokenIfActive(String tokenHash, Instant rotatedAt) {
                return 1;
            }
            @Override
            public Optional<RefreshTokenRow> findRefreshToken(String tokenHash) {
                return Optional.empty();
            }
        };
        missingRowRepo.clients.putAll(repo.clients);
        missingRowRepo.families.putAll(repo.families);
        OAuthTokenService missingRowService = new OAuthTokenService(runtime, missingRowRepo, new OAuthAccessTokenCodec(JsonMapper.shared()), auditEvents::add, missingTx);
        var missingResult = missingRowService.exchangeToken(refreshReq);
        assertThat(missingResult).isEqualTo(new OAuthTokenService.TokenExchangeResult.Rejected(OAuthProtocolError.INVALID_GRANT));
        assertThat(missingRolledBack.get()).isTrue();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0451")
    @Test
    void auditNoteTruncationAndValidationEdgeBoundaries() {
        assertThat(AuditEvent.truncateNote("hello", 0)).isEmpty();
        assertThat(AuditEvent.truncateNote("hi", 10)).isEqualTo("hi");
        assertThat(AuditEvent.truncateNote("ab\uD83D\uDE00cd", 3)).isEqualTo("ab");
        assertThatThrownBy(() -> AuditEvent.truncateNote("hello", -1))
            .isInstanceOf(IllegalArgumentException.class);

        // Very long updatedBy forces header-only truncation fallback (availableForHosts <= 0) without throwing
        List<String> hosts = List.of("alpha.example.com", "beta.example.com", "gamma.example.com");
        OAuthRuntimePolicy policy = new OAuthRuntimePolicy(
            Duration.ofSeconds(900), Duration.ofSeconds(3600), Duration.ofSeconds(120), Duration.ofSeconds(300),
            true, 32, Duration.ofSeconds(86_400), hosts
        );
        int auditBefore = auditEvents.size();
        adminService.updateRuntimePolicy(policy, "owner-" + "x".repeat(420));
        assertThat(auditEvents).hasSize(auditBefore + 1);
        assertThat(auditEvents.getLast().note().length()).isLessThanOrEqualTo(AuditEvent.MAX_NOTE_CHARS);

        // Client name null / blank / > 200 chars rejected cleanly
        for (String badName : new String[] { null, "   ", "a".repeat(201) }) {
            assertThatThrownBy(() -> adminService.registerManualClient(
                badName, List.of("https://client.example/cb"), OAuthClientAuthMethod.NONE, "owner"
            )).isInstanceOf(IllegalArgumentException.class);
        }

        // Null control reason rejected cleanly
        assertThatThrownBy(() -> OAuthControlService.requireValidReason(null))
            .isInstanceOf(OAuthControlService.ControlRefusedException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0452")
    @Test
    void concurrentKeyRingReloadNeverResurrectsForceRetiredKey() throws Exception {
        // Case 1: Thread A commits retireKey (activeBeforeRace -> VERIFY_ONLY) and pauses before publishing.
        // Thread B force-retires activeBeforeRace -> RETIRED while key file deletion fails transiently so the
        // file remains on disk. When Thread A resumes, reloadAndPublishKeyRing must consult the latest DB rows
        // and never resurrect the force-retired key from stale pre-captured rows.
        AtomicBoolean failDeleteOnDisk = new AtomicBoolean(true);
        OAuthSigningKeyStore syncKeyStore = new OAuthSigningKeyStore() {
            @Override public synchronized void ensureSafeDirectory(Path directory) { keyStore.ensureSafeDirectory(directory); }
            @Override public synchronized LoadedSigningKey generateAndSaveKey(Path keyDirectory, OAuthKeyId keyId) {
                return keyStore.generateAndSaveKey(keyDirectory, keyId);
            }
            @Override public synchronized Map<String, LoadedSigningKey> loadAllKeys(Path keyDirectory) {
                return keyStore.loadAllKeys(keyDirectory);
            }
            @Override public synchronized void deleteKeyFileIfExists(Path keyDirectory, OAuthKeyId keyId) {
                if (failDeleteOnDisk.get()) {
                    throw new UncheckedIOException(new IOException("simulated transient key file lock"));
                }
                keyStore.deleteKeyFileIfExists(keyDirectory, keyId);
            }
        };
        OAuthRepository syncRepo = new InMemoryOAuthRepository() {
            @Override public synchronized List<SigningKeyRow> listSigningKeys() { return repo.listSigningKeys(); }
            @Override public synchronized Optional<SigningKeyRow> findSigningKey(OAuthKeyId keyId) { return repo.findSigningKey(keyId); }
            @Override public synchronized void insertSigningKey(SigningKeyRow row) { repo.insertSigningKey(row); }
            @Override public synchronized int markSigningKeyVerifyOnly(OAuthKeyId keyId, Instant retireRequestedAt) {
                return repo.markSigningKeyVerifyOnly(keyId, retireRequestedAt);
            }
            @Override public synchronized int markSigningKeyRetired(OAuthKeyId keyId, Instant retiredAt) {
                return repo.markSigningKeyRetired(keyId, retiredAt);
            }
            @Override public synchronized int markSigningKeyForceRetired(OAuthKeyId keyId, Instant retiredAt) {
                return repo.markSigningKeyForceRetired(keyId, retiredAt);
            }
            @Override public synchronized List<OAuthKeyId> findVerifyOnlyKeysReadyToRetire(Instant before, int limit) {
                return repo.findVerifyOnlyKeysReadyToRetire(before, limit);
            }
        };

        OAuthKeyBootstrapService sharedBootstrap = new OAuthKeyBootstrapService(
            settings, syncKeyStore, syncRepo, keyRingHolder, txManager, clock, new SecureRandom()
        );
        OAuthKeyAdminService forceRetireAdmin = new OAuthKeyAdminService(
            settings, syncKeyStore, syncRepo, sharedBootstrap, auditEvents::add, txManager, clock
        );

        OAuthKeyId activeBeforeRace = keyRingHolder.current().activeKey().orElseThrow().keyId();
        CountDownLatch writeTxDone = new CountDownLatch(1);
        CountDownLatch allowPublish = new CountDownLatch(1);
        AtomicBoolean pauseAfterWriteCommit = new AtomicBoolean(false);
        OAuthRepository markingRepo = new InMemoryOAuthRepository() {
            @Override public synchronized List<SigningKeyRow> listSigningKeys() { return repo.listSigningKeys(); }
            @Override public synchronized Optional<SigningKeyRow> findSigningKey(OAuthKeyId keyId) { return repo.findSigningKey(keyId); }
            @Override public synchronized void insertSigningKey(SigningKeyRow row) { repo.insertSigningKey(row); }
            @Override public synchronized int markSigningKeyVerifyOnly(OAuthKeyId keyId, Instant retireRequestedAt) {
                int changed = repo.markSigningKeyVerifyOnly(keyId, retireRequestedAt);
                if (changed == 1) {
                    pauseAfterWriteCommit.set(true);
                }
                return changed;
            }
            @Override public synchronized int markSigningKeyRetired(OAuthKeyId keyId, Instant retiredAt) {
                return repo.markSigningKeyRetired(keyId, retiredAt);
            }
            @Override public synchronized int markSigningKeyForceRetired(OAuthKeyId keyId, Instant retiredAt) {
                return repo.markSigningKeyForceRetired(keyId, retiredAt);
            }
        };
        PlatformTransactionManager barrierTx = new PlatformTransactionManager() {
            @Override public @NonNull TransactionStatus getTransaction(TransactionDefinition definition) {
                return new SimpleTransactionStatus();
            }
            @Override public void commit(@NonNull TransactionStatus status) {
                if (pauseAfterWriteCommit.compareAndSet(true, false)) {
                    writeTxDone.countDown();
                    try {
                        assertThat(allowPublish.await(5, TimeUnit.SECONDS)).isTrue();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                }
            }
            @Override public void rollback(@NonNull TransactionStatus status) {}
        };
        OAuthKeyAdminService delayedRetireAdmin = new OAuthKeyAdminService(
            settings, syncKeyStore, markingRepo, sharedBootstrap, auditEvents::add, barrierTx, clock
        );

        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            Future<SigningKeyRow> delayedRetire = pool.submit(() -> delayedRetireAdmin.retireKey(activeBeforeRace, "owner-a"));
            assertThat(writeTxDone.await(5, TimeUnit.SECONDS)).isTrue();

            forceRetireAdmin.forceRetireKey(activeBeforeRace, "owner-emergency");
            assertThat(keyStore.keys).containsKey(activeBeforeRace.value());
            assertThat(keyRingHolder.current().verificationKey(activeBeforeRace.value())).isEmpty();
            assertThat(keyRingHolder.current().containsKey(activeBeforeRace)).isFalse();

            allowPublish.countDown();
            delayedRetire.get(5, TimeUnit.SECONDS);
        }

        assertThat(keyRingHolder.current().verificationKey(activeBeforeRace.value())).isEmpty();
        assertThat(keyRingHolder.current().containsKey(activeBeforeRace)).isFalse();
        assertThat(keyRingHolder.current().activeKey()).isPresent();
        assertThat(keyRingHolder.current().activeKey().orElseThrow().keyId()).isNotEqualTo(activeBeforeRace);

        // Case 2: Thread A pauses inside loadAllKeys() during reloadAndPublishKeyRing() after reading DB rows
        // (active2 -> VERIFY_ONLY). Thread B commits forceRetireKey(active2 -> RETIRED) and attempts to reload
        // and publish concurrently. The bootstrap keyRingLock must serialize the two reloads so Thread B waits
        // for Thread A rather than letting Thread A overwrite Thread B's cleaner snapshot afterward.
        failDeleteOnDisk.set(false);
        OAuthKeyId activeSecondRace = keyRingHolder.current().activeKey().orElseThrow().keyId();
        CountDownLatch threadAInLoadAllKeys = new CountDownLatch(1);
        CountDownLatch releaseThreadALoad = new CountDownLatch(1);
        CountDownLatch threadBDbCommitted = new CountDownLatch(1);
        CountDownLatch threadBFinished = new CountDownLatch(1);
        AtomicBoolean pauseFirstLoad = new AtomicBoolean(true);
        AtomicInteger concurrentLoads = new AtomicInteger();
        AtomicInteger maxConcurrentLoads = new AtomicInteger();
        AtomicReference<Thread> threadBRef = new AtomicReference<>();

        OAuthSigningKeyStore lockingProbeKeyStore = new OAuthSigningKeyStore() {
            @Override public void ensureSafeDirectory(Path directory) { syncKeyStore.ensureSafeDirectory(directory); }
            @Override public LoadedSigningKey generateAndSaveKey(Path keyDirectory, OAuthKeyId keyId) {
                return syncKeyStore.generateAndSaveKey(keyDirectory, keyId);
            }
            @Override public Map<String, LoadedSigningKey> loadAllKeys(Path keyDirectory) {
                int active = concurrentLoads.incrementAndGet();
                maxConcurrentLoads.accumulateAndGet(active, Math::max);
                try {
                    Map<String, LoadedSigningKey> snapshot = syncKeyStore.loadAllKeys(keyDirectory);
                    if (pauseFirstLoad.compareAndSet(true, false)) {
                        threadAInLoadAllKeys.countDown();
                        try {
                            assertThat(releaseThreadALoad.await(5, TimeUnit.SECONDS)).isTrue();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(e);
                        }
                    }
                    return snapshot;
                } finally {
                    concurrentLoads.decrementAndGet();
                }
            }
            @Override public void deleteKeyFileIfExists(Path keyDirectory, OAuthKeyId keyId) {
                syncKeyStore.deleteKeyFileIfExists(keyDirectory, keyId);
            }
        };
        AtomicBoolean markForceRetireCommit = new AtomicBoolean(false);
        OAuthRepository forceRetireMarkingRepo = new InMemoryOAuthRepository() {
            @Override public synchronized List<SigningKeyRow> listSigningKeys() { return repo.listSigningKeys(); }
            @Override public synchronized Optional<SigningKeyRow> findSigningKey(OAuthKeyId keyId) { return repo.findSigningKey(keyId); }
            @Override public synchronized void insertSigningKey(SigningKeyRow row) { repo.insertSigningKey(row); }
            @Override public synchronized int markSigningKeyVerifyOnly(OAuthKeyId keyId, Instant retireRequestedAt) {
                return repo.markSigningKeyVerifyOnly(keyId, retireRequestedAt);
            }
            @Override public synchronized int markSigningKeyRetired(OAuthKeyId keyId, Instant retiredAt) {
                return repo.markSigningKeyRetired(keyId, retiredAt);
            }
            @Override public synchronized int markSigningKeyForceRetired(OAuthKeyId keyId, Instant retiredAt) {
                int changed = repo.markSigningKeyForceRetired(keyId, retiredAt);
                if (changed == 1) {
                    markForceRetireCommit.set(true);
                }
                return changed;
            }
        };
        PlatformTransactionManager forceRetireTx = new PlatformTransactionManager() {
            @Override public @NonNull TransactionStatus getTransaction(TransactionDefinition definition) {
                return new SimpleTransactionStatus();
            }
            @Override public void commit(@NonNull TransactionStatus status) {
                if (markForceRetireCommit.compareAndSet(true, false)) {
                    threadBDbCommitted.countDown();
                }
            }
            @Override public void rollback(@NonNull TransactionStatus status) {}
        };
        OAuthKeyBootstrapService lockedBootstrap = new OAuthKeyBootstrapService(
            settings, lockingProbeKeyStore, syncRepo, keyRingHolder, txManager, clock, new SecureRandom()
        );
        OAuthKeyAdminService retireWithLoadBarrier = new OAuthKeyAdminService(
            settings, lockingProbeKeyStore, syncRepo, lockedBootstrap, auditEvents::add, txManager, clock
        );
        OAuthKeyAdminService concurrentForceRetire = new OAuthKeyAdminService(
            settings, lockingProbeKeyStore, forceRetireMarkingRepo, lockedBootstrap, auditEvents::add, forceRetireTx, clock
        );

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<SigningKeyRow> retireFuture = pool.submit(() -> retireWithLoadBarrier.retireKey(activeSecondRace, "owner-a2"));
            assertThat(threadAInLoadAllKeys.await(5, TimeUnit.SECONDS)).isTrue();

            Future<SigningKeyRow> forceRetireFuture = pool.submit(() -> {
                threadBRef.set(Thread.currentThread());
                try {
                    return concurrentForceRetire.forceRetireKey(activeSecondRace, "owner-emergency2");
                } finally {
                    threadBFinished.countDown();
                }
            });
            assertThat(threadBDbCommitted.await(5, TimeUnit.SECONDS)).isTrue();

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline && threadBFinished.getCount() > 0) {
                Thread t = threadBRef.get();
                if (t != null && t.getState() == Thread.State.WAITING) {
                    break;
                }
                Thread.onSpinWait();
            }
            releaseThreadALoad.countDown();
            retireFuture.get(5, TimeUnit.SECONDS);
            forceRetireFuture.get(5, TimeUnit.SECONDS);
        }

        assertThat(maxConcurrentLoads.get()).isEqualTo(1);
        assertThat(keyRingHolder.current().verificationKey(activeSecondRace.value())).isEmpty();
        assertThat(keyRingHolder.current().containsKey(activeSecondRace)).isFalse();
        assertThat(keyRingHolder.current().activeKey()).isPresent();
        assertThat(keyRingHolder.current().activeKey().orElseThrow().keyId()).isNotEqualTo(activeSecondRace);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0453")
    @Test
    void bootstrapCleansUpGeneratedKeyOnDbFailureAndControlIsolatesAuditFailure(@TempDir Path tempDir) {
        // 1. Bootstrap Phase 3 DB insert failure deletes the newly generated key file on disk
        InMemoryKeyStore failingBootstrapStore = new InMemoryKeyStore();
        OAuthKeyBootstrapService failingBootstrap = failingBootstrap(tempDir, failingBootstrapStore);
        assertThatThrownBy(failingBootstrap::run)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("db insert boom");
        assertThat(failingBootstrapStore.keys).isEmpty();

        // 2. OAuthControlService.changeMode and updateUrls succeed even if auditLog fails after commit
        AtomicReference<OAuthServerSettings.Snapshot> saved = new AtomicReference<>();
        OAuthControlService control = controlService(saved);
        failAudit.set(true);
        try {
            ChangeResult off = control.changeMode(OAuthOperatingMode.OFF, "owner");
            assertThat(off.changed()).isTrue();
            assertThat(off.status().mode()).isEqualTo(OAuthOperatingMode.OFF);

            ChangeResult updated = control.updateUrls("https://mcp3.example/mcp", AUTH_URL, "https://mcp3.example/mcp", "owner");
            assertThat(updated.changed()).isTrue();
            assertThat(updated.status().publicUrl()).isEqualTo("https://mcp3.example/mcp");
        } finally {
            failAudit.set(false);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0454")
    @Test
    void controlBatchActionsIsolateAuditFailuresAndKeyAdminRejectsInvalidActors() throws Exception {
        // 1. revokeAllConnections, clearPendingConsents, cleanupUnusedDcrClients isolate AuditFailedException and DataAccessException
        String dcrId = ((DcrResult.Registered) tokenService.registerDcrClient("Audit Iso App", List.of("http://127.0.0.1/cb"), "none")).clientId();
        String verifier = OAuthTokens.randomOpaqueToken(new SecureRandom(), 32);
        assertThat(exchange(dcrId, approvedCode(dcrId, verifier), verifier)).isInstanceOf(TokenExchangeResult.Issued.class);
        String unusedDcrId = ((DcrResult.Registered) tokenService.registerDcrClient("Unused Iso App", List.of("http://127.0.0.1/cb"), "none")).clientId();
        String challenge = pkceChallenge(OAuthTokens.randomOpaqueToken(new SecureRandom(), 32));
        consentService.createHandoff(new AuthorizeRequest(
            unusedDcrId, "http://127.0.0.1/cb", "code", challenge, "S256", PUBLIC_URL, "mcp:tools", "st"
        ));

        OAuthControlService control = controlService(new AtomicReference<>());
        failAudit.set(true);
        try {
            assertThat(control.clearPendingConsents("owner")).isEqualTo(1);
            assertThat(control.cleanupUnusedDcrClients("owner")).isEqualTo(1);
            assertThat(control.revokeAllConnections("incident", "owner")).isEqualTo(1);
        } finally {
            failAudit.set(false);
        }

        OAuthControlService dbAuditFailControl = new OAuthControlService(
            runtime, repo, bootstrapService, pruneService, singleProvider(_ -> { }),
            _ -> { throw new org.springframework.dao.TransientDataAccessResourceException("audit db down"); }, txManager
        );
        consentService.createHandoff(new AuthorizeRequest(
            dcrId, "http://127.0.0.1/cb", "code", challenge, "S256", PUBLIC_URL, "mcp:tools", "st2"
        ));
        assertThat(dbAuditFailControl.clearPendingConsents("owner")).isEqualTo(1);
        assertThat(dbAuditFailControl.revokeAllConnections("incident2", "owner")).isZero();

        // 2. OAuthKeyAdminService rejects hidden/control actor strings before mutating keys or recording audit notes
        SigningKeyRow activeKey = keyAdminService.listKeys().stream()
            .filter(k -> k.state() == OAuthKeyState.ACTIVE).findFirst().orElseThrow();
        int auditsBefore = auditEvents.size();
        int keysBefore = keyAdminService.listKeys().size();
        for (String badActor : List.of("owner\n\u202Eforged", "owner\0bad", "owner\u200Bbad", "owner\uD800bad")) {
            assertThatThrownBy(() -> keyAdminService.retireKey(activeKey.keyId(), badActor))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> keyAdminService.forceRetireKey(activeKey.keyId(), badActor))
                .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(auditEvents).hasSize(auditsBefore);
        assertThat(keyAdminService.listKeys()).hasSize(keysBefore);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0455")
    @Test
    void concurrentUpdateRuntimePolicySerializesPersistenceAndMemory() throws Exception {
        OAuthRuntimePolicy policyOne = OAuthRuntimePolicy.defaults().withDcrRedirectHosts(List.of("one.example"));
        OAuthRuntimePolicy policyTwo = OAuthRuntimePolicy.defaults().withDcrRedirectHosts(List.of("two.example"));
        AtomicReference<OAuthRuntimePolicy> envState = new AtomicReference<>(OAuthRuntimePolicy.defaults());
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxInFlight = new AtomicInteger();
        CountDownLatch t1EnteredPersist = new CountDownLatch(1);
        CountDownLatch releaseT1 = new CountDownLatch(1);
        AtomicBoolean failPersist = new AtomicBoolean(false);

        OAuthAdminService serializedAdmin = new OAuthAdminService(
            runtime, repo, singleProvider(next -> {
                if (failPersist.get()) {
                    throw new IllegalStateException("env write failed");
                }
                int active = inFlight.incrementAndGet();
                maxInFlight.accumulateAndGet(active, Math::max);
                try {
                    if (next.equals(policyOne)) {
                        t1EnteredPersist.countDown();
                        try {
                            assertThat(releaseT1.await(5, TimeUnit.SECONDS)).isTrue();
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(ie);
                        }
                    }
                    envState.set(next);
                    return true;
                } finally {
                    inFlight.decrementAndGet();
                }
            }), auditEvents::add, txManager
        );

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            AtomicReference<Thread> t2Thread = new AtomicReference<>();
            CountDownLatch t2Starting = new CountDownLatch(1);
            Future<Boolean> f1 = pool.submit(() -> serializedAdmin.updateRuntimePolicy(policyOne, "owner"));
            assertThat(t1EnteredPersist.await(5, TimeUnit.SECONDS)).isTrue();
            Future<Boolean> f2 = pool.submit(() -> {
                t2Thread.set(Thread.currentThread());
                t2Starting.countDown();
                return serializedAdmin.updateRuntimePolicy(policyTwo, "owner");
            });
            assertThat(t2Starting.await(5, TimeUnit.SECONDS)).isTrue();
            long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (t2Thread.get().getState() != Thread.State.BLOCKED && System.nanoTime() < deadlineNanos) {
                Thread.onSpinWait();
            }
            assertThat(t2Thread.get().getState()).isEqualTo(Thread.State.BLOCKED);
            assertThat(maxInFlight.get()).isEqualTo(1);
            releaseT1.countDown();
            assertThat(f1.get(5, TimeUnit.SECONDS)).isTrue();
            assertThat(f2.get(5, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(maxInFlight.get()).isEqualTo(1);
        assertThat(policyHolder.current()).isEqualTo(policyTwo);
        assertThat(envState.get()).isEqualTo(policyTwo);

        OAuthRuntimePolicy beforeFailure = policyHolder.current();
        failPersist.set(true);
        assertThatThrownBy(() -> serializedAdmin.updateRuntimePolicy(policyOne, "owner"))
            .isInstanceOf(IllegalStateException.class);
        assertThat(policyHolder.current()).isEqualTo(beforeFailure);
        failPersist.set(false);
        assertThat(serializedAdmin.updateRuntimePolicy(policyOne, "owner")).isTrue();
        assertThat(policyHolder.current()).isEqualTo(policyOne);
        assertThat(envState.get()).isEqualTo(policyOne);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0456")
    @Test
    void controlUpdateUrlsAndConsentCreateHandoffRejectHiddenAndInvalidUnicode() throws Exception {
        AtomicReference<OAuthServerSettings.Snapshot> saved = new AtomicReference<>();
        OAuthControlService control = controlService(saved);
        RegisteredClient client = adminService.registerManualClient(
            "Hidden Uri Test Client", List.of("https://client.example/cb"), OAuthClientAuthMethod.NONE, "owner"
        );
        String verifier = "v".repeat(48);
        String challenge = pkceChallenge(verifier);
        List<String> hiddenTokens = List.of("\u200B", "\u202E", "\uFEFF", Character.toString(0x3164), "\u034F", Character.toString(0xFFA0), "\uDB40\uDC20", "\uD800");

        for (String token : hiddenTokens) {
            String badRedirect = "https://client.example/cb" + token;
            String badResource = "https://mcp.example/" + token + "/mcp";
            assertThat(consentService.createHandoff(new AuthorizeRequest(
                client.client().clientId().value(), badRedirect, "code", challenge, "S256",
                PUBLIC_URL, "mcp:tools", "st"
            ))).isInstanceOfSatisfying(HandoffResult.Rejected.class,
                r -> assertThat(r.error()).isEqualTo(OAuthProtocolError.INVALID_REDIRECT_URI));
            assertThat(consentService.createHandoff(new AuthorizeRequest(
                client.client().clientId().value(), "https://client.example/cb", "code", challenge, "S256",
                badResource, "mcp:tools", "st"
            ))).isInstanceOfSatisfying(HandoffResult.Rejected.class,
                r -> assertThat(r.error()).isEqualTo(OAuthProtocolError.INVALID_TARGET));
        }

        control.changeMode(OAuthOperatingMode.OFF, "owner");
        String beforePublic = settings.publicUrl();
        for (String token : hiddenTokens) {
            String badPublic = "https://mcp.example/" + token + "/mcp";
            String badAuth = "https://admin.example/" + token + "/oauth/authorize";
            assertThatThrownBy(() -> control.updateUrls(badPublic, AUTH_URL, badPublic, "owner"))
                .isInstanceOfSatisfying(ControlRefusedException.class,
                    e -> assertThat(e.refusal()).isEqualTo(Refusal.INVALID_URL));
            assertThatThrownBy(() -> control.updateUrls(PUBLIC_URL, badAuth, PUBLIC_URL, "owner"))
                .isInstanceOfSatisfying(ControlRefusedException.class,
                    e -> assertThat(e.refusal()).isEqualTo(Refusal.INVALID_URL));
            assertThat(settings.publicUrl()).isEqualTo(beforePublic);
        }
    }

    private OAuthPruneService fallbackPruner() {
        OAuthRepository pruningRepo = new InMemoryOAuthRepository() {
            private boolean rDone, fDone, aDone, cDone;
            @Override public List<String> findPrunableRefreshTokenHashes(Instant cutoff, int limit) {
                if (rDone) return List.of();
                rDone = true;
                return List.of("h1", "h2");
            }
            @Override public int deleteRefreshTokensByHashes(List<String> hashes) { return hashes.size(); }
            @Override public List<String> findPrunableTokenFamilyIds(Instant cutoff, int limit) {
                if (fDone) return List.of();
                fDone = true;
                return List.of("of_1");
            }
            @Override public int deleteTokenFamiliesByIds(List<String> familyIds) { return familyIds.size(); }
            @Override public List<String> findPrunableAuthCodeIds(Instant cutoff, int limit) {
                if (aDone) return List.of();
                aDone = true;
                return List.of("oa_1");
            }
            @Override public int deleteAuthCodesByIds(List<String> ids) { return ids.size(); }
            @Override public List<String> findPrunableUnusedDcrClientIds(Instant createdBefore, int limit) {
                if (cDone) return List.of();
                cDone = true;
                return List.of("oc_ok", "oc_fk_conflict");
            }
            @Override public int deleteClientById(String clientId) {
                if ("oc_fk_conflict".equals(clientId)) {
                    throw new DataIntegrityViolationException("fk still referenced");
                }
                return 1;
            }
        };
        return new OAuthPruneService(pruningRepo, settings, keyStore, bootstrapService, txManager, clock);
    }

    private OAuthControlService noKeyControl(OAuthServerSettings noKeyDir, InMemoryOAuthRepository freshRepo, InMemoryKeyStore freshStore) {
        OAuthServerSettings.KeyRingHolder ring2 = new OAuthServerSettings.KeyRingHolder();
        OAuthServerRuntime noKeyRuntime = new OAuthServerRuntime(noKeyDir, policyHolder, ring2, new OAuthUriPolicy(), clock, new SecureRandom());
        OAuthKeyBootstrapService noKeyBootstrap = new OAuthKeyBootstrapService(noKeyDir, freshStore, freshRepo, ring2, txManager, clock, new SecureRandom());
        return new OAuthControlService(noKeyRuntime, freshRepo, noKeyBootstrap,
            new OAuthPruneService(freshRepo, noKeyDir, freshStore, noKeyBootstrap, txManager, clock), singleProvider(null), auditEvents::add, txManager);
    }

    private OAuthControlService brokenKeyControl(Path keyDir, InMemoryOAuthRepository freshRepo) {
        OAuthServerSettings brokenKeySettings = new OAuthServerSettings(
            new OAuthServerSettings.Snapshot(false, false, false, PUBLIC_URL, AUTH_URL, PUBLIC_URL), keyDir, false
        );
        OAuthServerSettings.KeyRingHolder ring3 = new OAuthServerSettings.KeyRingHolder();
        OAuthServerRuntime brokenKeyRuntime = new OAuthServerRuntime(brokenKeySettings, policyHolder, ring3, new OAuthUriPolicy(), clock, new SecureRandom());
        OAuthSigningKeyStore brokenKeyStore = new OAuthSigningKeyStore() {
            @Override public void ensureSafeDirectory(Path directory) {}
            @Override public Map<String, LoadedSigningKey> loadAllKeys(Path directory) {
                throw new IllegalStateException("corrupted key directory");
            }
            @Override public LoadedSigningKey generateAndSaveKey(Path directory, OAuthKeyId keyId) {
                throw new IllegalStateException("unreachable");
            }
            @Override public void deleteKeyFileIfExists(Path directory, OAuthKeyId keyId) {}
        };
        OAuthKeyBootstrapService brokenBootstrap = new OAuthKeyBootstrapService(brokenKeySettings, brokenKeyStore, freshRepo, ring3, txManager, clock, new SecureRandom());
        return new OAuthControlService(brokenKeyRuntime, freshRepo, brokenBootstrap,
            new OAuthPruneService(freshRepo, brokenKeySettings, brokenKeyStore, brokenBootstrap, txManager, clock), singleProvider(null), auditEvents::add, txManager);
    }

    private OAuthKeyBootstrapService failingBootstrap(Path tempDir, InMemoryKeyStore failingBootstrapStore) {
        OAuthRepository failingInsertRepo = new InMemoryOAuthRepository() {
            @Override public void insertSigningKey(SigningKeyRow row) {
                throw new IllegalStateException("db insert boom");
            }
        };
        OAuthServerSettings freshSettings = new OAuthServerSettings(
            true, true, PUBLIC_URL, AUTH_URL, PUBLIC_URL, tempDir.resolve("orphan-check")
        );
        return new OAuthKeyBootstrapService(
            freshSettings, failingBootstrapStore, failingInsertRepo, new OAuthServerSettings.KeyRingHolder(),
            txManager, clock, new SecureRandom()
        );
    }

    private List<TokenFamilyRow> families() {
        return List.copyOf(repo.families.values());
    }

    private static String pkceChallenge(String verifier) throws Exception {
        return Base64.getUrlEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
    }

    private static String extractCodeParam(String url) {
        String q = url.substring(url.indexOf('?') + 1);
        for (String part : q.split("&")) {
            int eq = part.indexOf('=');
            if (eq > 0 && part.substring(0, eq).equals("code")) {
                return part.substring(eq + 1);
            }
        }
        throw new AssertionError("Missing query param code in " + url);
    }

    private static <T> ObjectProvider<T> singleProvider(T instance) {
        return new ObjectProvider<>() {
            @Override public @NonNull T getObject() { return Objects.requireNonNull(instance, "instance"); }
            @Override public @NonNull T getObject(Object @NonNull ... args) { return Objects.requireNonNull(instance, "instance"); }
            @Override public T getIfAvailable() { return instance; }
            @Override public T getIfUnique() { return instance; }
        };
    }

    private static final class MutableClock extends Clock {
        private Instant current;
        MutableClock(Instant initial) { this.current = initial; }
        void advance(Duration d) { this.current = this.current.plus(d); }
        @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return current; }
    }

    private static final class NoopTxManager implements PlatformTransactionManager {
        @Override public @NonNull TransactionStatus getTransaction(TransactionDefinition definition) { return new SimpleTransactionStatus(); }
        @Override public void commit(@NonNull TransactionStatus status) {}
        @Override public void rollback(@NonNull TransactionStatus status) {}
    }

    private static final class InMemoryKeyStore implements OAuthSigningKeyStore {
        final Map<String, LoadedSigningKey> keys = new LinkedHashMap<>();

        @Override
        public void ensureSafeDirectory(Path directory) {
        }

        @Override
        public LoadedSigningKey generateAndSaveKey(Path keyDirectory, OAuthKeyId keyId) {
            try {
                KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
                byte[] x509 = kp.getPublic().getEncoded();
                byte[] rawPub = new byte[32];
                System.arraycopy(x509, x509.length - 32, rawPub, 0, 32);
                String x = Base64.getUrlEncoder().withoutPadding().encodeToString(rawPub);
                LoadedSigningKey loaded = new LoadedSigningKey(keyId, kp.getPrivate(), kp.getPublic(), x);
                keys.put(keyId.value(), loaded);
                return loaded;
            } catch (java.security.GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public Map<String, LoadedSigningKey> loadAllKeys(Path keyDirectory) {
            return Map.copyOf(keys);
        }

        @Override
        public void deleteKeyFileIfExists(Path keyDirectory, OAuthKeyId keyId) {
            keys.remove(keyId.value());
        }
    }

    private static class InMemoryOAuthRepository implements OAuthRepository {
        final Map<OAuthClientId, ClientRow> clients = new LinkedHashMap<>();
        final Map<OAuthAuthCodeId, AuthCodeRow> authCodes = new LinkedHashMap<>();
        final Map<OAuthFamilyId, TokenFamilyRow> families = new LinkedHashMap<>();
        final Map<String, RefreshTokenRow> refreshTokens = new LinkedHashMap<>();
        final Map<OAuthKeyId, SigningKeyRow> keys = new LinkedHashMap<>();

        @Override public List<SigningKeyRow> listSigningKeys() { return List.copyOf(keys.values()); }
        @Override public Optional<SigningKeyRow> findSigningKey(OAuthKeyId keyId) { return Optional.ofNullable(keys.get(keyId)); }
        @Override public void insertSigningKey(SigningKeyRow row) { keys.put(row.keyId(), row); }
        @Override public int markSigningKeyVerifyOnly(OAuthKeyId keyId, Instant retireRequestedAt) {
            SigningKeyRow k = keys.get(keyId);
            if (k == null || k.state() != OAuthKeyState.ACTIVE) return 0;
            keys.put(keyId, new SigningKeyRow(k.keyId(), k.publicKeyBase64Url(), OAuthKeyState.VERIFY_ONLY, k.createdAt(), retireRequestedAt, null));
            return 1;
        }
        @Override public int markSigningKeyRetired(OAuthKeyId keyId, Instant retiredAt) {
            SigningKeyRow k = keys.get(keyId);
            if (k == null || k.state() != OAuthKeyState.VERIFY_ONLY) return 0;
            keys.put(keyId, new SigningKeyRow(k.keyId(), k.publicKeyBase64Url(), OAuthKeyState.RETIRED, k.createdAt(), k.retireRequestedAt(), retiredAt));
            return 1;
        }
        @Override public int markSigningKeyForceRetired(OAuthKeyId keyId, Instant retiredAt) {
            SigningKeyRow k = keys.get(keyId);
            if (k == null || k.state() == OAuthKeyState.RETIRED) return 0;
            keys.put(keyId, new SigningKeyRow(k.keyId(), k.publicKeyBase64Url(), OAuthKeyState.RETIRED, k.createdAt(), k.retireRequestedAt(), retiredAt));
            return 1;
        }
        @Override public List<OAuthKeyId> findVerifyOnlyKeysReadyToRetire(Instant retireRequestedBefore, int limit) {
            return keys.values().stream()
                .filter(k -> k.state() == OAuthKeyState.VERIFY_ONLY && k.retireRequestedAt() != null && !k.retireRequestedAt().isAfter(retireRequestedBefore))
                .map(SigningKeyRow::keyId)
                .limit(limit)
                .toList();
        }

        @Override public List<ClientRow> listClients() { return List.copyOf(clients.values()); }
        @Override public Optional<ClientRow> findClient(OAuthClientId clientId) { return Optional.ofNullable(clients.get(clientId)); }
        @Override public long countActiveDcrClients() {
            return clients.values().stream()
                .filter(c -> c.registrationKind() == io.github.jaeseongs95.opermand.domain.oauth.OAuthRegistrationKind.DCR && !c.isRevoked())
                .count();
        }
        @Override public void insertClient(ClientRow client) { clients.put(client.clientId(), client); }
        @Override public int updateManualClient(OAuthClientId clientId, String clientName, List<String> redirectUris) {
            ClientRow cur = clients.get(clientId);
            if (cur == null || cur.isRevoked() || cur.registrationKind() != io.github.jaeseongs95.opermand.domain.oauth.OAuthRegistrationKind.MANUAL) return 0;
            clients.put(clientId, new ClientRow(cur.clientId(), cur.secretHash(), clientName, redirectUris, cur.registrationKind(), cur.authMethod(), cur.createdAt(), cur.createdBy(), null, null, cur.firstAuthorizedAt()));
            return 1;
        }
        @Override public int revokeClient(OAuthClientId clientId, Instant revokedAt, String revokedBy) {
            ClientRow cur = clients.get(clientId);
            if (cur == null || cur.isRevoked()) return 0;
            clients.put(clientId, new ClientRow(cur.clientId(), cur.secretHash(), cur.clientName(), cur.redirectUris(), cur.registrationKind(), cur.authMethod(), cur.createdAt(), cur.createdBy(), revokedAt, revokedBy, cur.firstAuthorizedAt()));
            return 1;
        }
        @Override public int markClientAuthorizedIfFirst(OAuthClientId clientId, Instant authorizedAt) {
            ClientRow cur = clients.get(clientId);
            if (cur == null || cur.firstAuthorizedAt() != null) return 0;
            clients.put(clientId, new ClientRow(cur.clientId(), cur.secretHash(), cur.clientName(), cur.redirectUris(), cur.registrationKind(), cur.authMethod(), cur.createdAt(), cur.createdBy(), cur.revokedAt(), cur.revokedBy(), authorizedAt));
            return 1;
        }

        @Override public long countPendingHandoffsByClient(OAuthClientId clientId, Instant now) {
            return authCodes.values().stream().filter(r -> clientId.equals(r.clientId()) && r.handedOffAt() == null && r.handoffExpiresAt().isAfter(now)).count();
        }
        @Override public List<String> findUnusedDcrClientIdsToRevoke(Instant createdBefore, Instant now, int limit) {
            return clients.values().stream()
                .filter(c -> c.registrationKind() == io.github.jaeseongs95.opermand.domain.oauth.OAuthRegistrationKind.DCR)
                .filter(c -> !c.isRevoked() && c.firstAuthorizedAt() == null && !c.createdAt().isAfter(createdBefore))
                .filter(c -> authCodes.values().stream().noneMatch(r -> c.clientId().equals(r.clientId())
                    && (r.codeHash() != null || (r.handedOffAt() == null && r.handoffExpiresAt().isAfter(now)))))
                .filter(c -> families.values().stream().noneMatch(f -> c.clientId().equals(f.clientId())))
                .map(c -> c.clientId().value())
                .sorted()
                .limit(limit)
                .toList();
        }
        @Override public long countPendingHandoffs(Instant now) {
            return authCodes.values().stream().filter(r -> r.handedOffAt() == null && r.handoffExpiresAt().isAfter(now)).count();
        }
        @Override public void insertHandoff(AuthCodeRow row) { authCodes.put(row.id(), row); }
        @Override public Optional<AuthCodeRow> findAuthCodeByHandoffHash(String handoffHash) {
            return authCodes.values().stream().filter(r -> handoffHash.equals(r.handoffHash())).findFirst();
        }
        @Override public boolean existsUnconsumedHandoff(String handoffHash, Instant now) {
            return authCodes.values().stream().anyMatch(r -> handoffHash.equals(r.handoffHash()) && r.handedOffAt() == null && r.handoffExpiresAt().isAfter(now));
        }
        @Override public Optional<AuthCodeRow> findAuthCodeByCodeHash(String codeHash) {
            return authCodes.values().stream().filter(r -> codeHash.equals(r.codeHash())).findFirst();
        }
        @Override public Optional<AuthCodeRow> findAuthCodeById(OAuthAuthCodeId id) {
            return Optional.ofNullable(authCodes.get(id));
        }
        private boolean isClientRevoked(OAuthClientId clientId) {
            ClientRow c = clients.get(clientId);
            return c != null && c.isRevoked();
        }
        @Override public int consumeHandoffAndIssueCode(String handoffHash, Instant now, String codeHash, String ownerId, String approvedBy, Instant codeExpiresAt) {
            AuthCodeRow r = findAuthCodeByHandoffHash(handoffHash).orElse(null);
            if (r == null || r.handedOffAt() != null || !r.handoffExpiresAt().isAfter(now) || isClientRevoked(r.clientId())) return 0;
            authCodes.put(r.id(), new AuthCodeRow(r.id(), r.handoffHash(), codeHash, r.clientId(), ownerId, approvedBy, r.redirectUri(), r.clientState(), r.codeChallenge(), r.resourceUri(), r.grantedScopes(), r.issuedAt(), r.handoffExpiresAt(), now, codeExpiresAt, null, null));
            return 1;
        }
        @Override public int consumeHandoffDenied(String handoffHash, Instant now, String deniedBy) {
            AuthCodeRow r = findAuthCodeByHandoffHash(handoffHash).orElse(null);
            if (r == null || r.handedOffAt() != null || !r.handoffExpiresAt().isAfter(now)) return 0;
            authCodes.put(r.id(), new AuthCodeRow(r.id(), r.handoffHash(), null, r.clientId(), null, deniedBy, r.redirectUri(), r.clientState(), r.codeChallenge(), r.resourceUri(), r.grantedScopes(), r.issuedAt(), r.handoffExpiresAt(), now, null, now, null));
            return 1;
        }
        @Override public int consumeAuthCode(OAuthAuthCodeId id, Instant now, OAuthFamilyId familyId) {
            AuthCodeRow r = authCodes.get(id);
            if (r == null || r.codeHash() == null || r.consumedAt() != null || !r.expiresAt().isAfter(now) || isClientRevoked(r.clientId())) return 0;
            authCodes.put(id, new AuthCodeRow(r.id(), r.handoffHash(), r.codeHash(), r.clientId(), r.ownerId(), r.approvedBy(), r.redirectUri(), r.clientState(), r.codeChallenge(), r.resourceUri(), r.grantedScopes(), r.issuedAt(), r.handoffExpiresAt(), r.handedOffAt(), r.expiresAt(), now, familyId.value()));
            return 1;
        }

        @Override public void insertTokenFamily(TokenFamilyRow family) { families.put(family.familyId(), family); }
        @Override public Optional<TokenFamilyRow> findTokenFamily(OAuthFamilyId familyId) { return Optional.ofNullable(families.get(familyId)); }
        @Override public boolean isTokenFamilyActive(OAuthFamilyId familyId, Instant now) {
            TokenFamilyRow f = families.get(familyId);
            return f != null && f.isActiveAt(now) && !isClientRevoked(f.clientId());
        }
        @Override public List<TokenFamilyRow> listActiveTokenFamilies(Instant now) {
            return families.values().stream().filter(f -> f.isActiveAt(now) && !isClientRevoked(f.clientId())).toList();
        }
        @Override public int updateTokenFamilyRefreshed(OAuthFamilyId familyId, Instant refreshedAt, Instant newExpiresAt) {
            TokenFamilyRow f = families.get(familyId);
            if (f == null || f.revokedAt() != null || isClientRevoked(f.clientId())) return 0;
            families.put(familyId, new TokenFamilyRow(f.familyId(), f.clientId(), f.ownerId(), f.resourceUri(), f.grantedScopes(), f.approvedBy(), f.createdAt(), refreshedAt, newExpiresAt, null, f.revokedBy(), f.revocationReason()));
            return 1;
        }
        @Override public int revokeTokenFamily(OAuthFamilyId familyId, Instant revokedAt, String revokedBy, OAuthRevocationReason reason) {
            TokenFamilyRow f = families.get(familyId);
            if (f == null || f.revokedAt() != null) return 0;
            families.put(familyId, new TokenFamilyRow(f.familyId(), f.clientId(), f.ownerId(), f.resourceUri(), f.grantedScopes(), f.approvedBy(), f.createdAt(), f.refreshedAt(), f.expiresAt(), revokedAt, revokedBy, reason));
            return 1;
        }
        @Override public int revokeTokenFamiliesByClient(OAuthClientId clientId, Instant revokedAt, String revokedBy, OAuthRevocationReason reason) {
            int count = 0;
            for (TokenFamilyRow f : List.copyOf(families.values())) {
                if (f.clientId().equals(clientId) && f.revokedAt() == null) {
                    count += revokeTokenFamily(f.familyId(), revokedAt, revokedBy, reason);
                }
            }
            return count;
        }
        @Override public int revokeAllTokenFamilies(Instant revokedAt, String revokedBy, OAuthRevocationReason reason) {
            int count = 0;
            for (TokenFamilyRow f : List.copyOf(families.values())) {
                if (f.revokedAt() == null) {
                    count += revokeTokenFamily(f.familyId(), revokedAt, revokedBy, reason);
                }
            }
            return count;
        }
        @Override public int denyAllPendingHandoffs(Instant now, String deniedBy) {
            int count = 0;
            for (AuthCodeRow r : List.copyOf(authCodes.values())) {
                if (r.handedOffAt() == null && !r.handoffExpiresAt().isBefore(now)) {
                    authCodes.put(r.id(), new AuthCodeRow(r.id(), r.handoffHash(), null, r.clientId(), null, deniedBy, r.redirectUri(), r.clientState(), r.codeChallenge(), r.resourceUri(), r.grantedScopes(), r.issuedAt(), r.handoffExpiresAt(), now, null, now, null));
                    count++;
                }
            }
            return count;
        }
        @Override public int denyPendingHandoffsByClient(OAuthClientId clientId, Instant now, String deniedBy) {
            int count = 0;
            for (AuthCodeRow r : List.copyOf(authCodes.values())) {
                if (clientId.equals(r.clientId()) && r.handedOffAt() == null && !r.handoffExpiresAt().isBefore(now)) {
                    authCodes.put(r.id(), new AuthCodeRow(r.id(), r.handoffHash(), null, r.clientId(), null, deniedBy, r.redirectUri(), r.clientState(), r.codeChallenge(), r.resourceUri(), r.grantedScopes(), r.issuedAt(), r.handoffExpiresAt(), now, null, now, null));
                    count++;
                }
            }
            return count;
        }
        @Override public int invalidateAllUnconsumedAuthCodes(Instant now) {
            int count = 0;
            for (AuthCodeRow r : List.copyOf(authCodes.values())) {
                if (r.codeHash() != null && r.consumedAt() == null) {
                    authCodes.put(r.id(), new AuthCodeRow(r.id(), r.handoffHash(), r.codeHash(), r.clientId(),
                        r.ownerId(), r.approvedBy(), r.redirectUri(), r.clientState(), r.codeChallenge(),
                        r.resourceUri(), r.grantedScopes(), r.issuedAt(), r.handoffExpiresAt(),
                        r.handedOffAt(), r.expiresAt(), now, r.familyId()));
                    count++;
                }
            }
            return count;
        }
        @Override public int invalidateUnconsumedAuthCodesByClient(OAuthClientId clientId, Instant now) {
            int count = 0;
            for (AuthCodeRow r : List.copyOf(authCodes.values())) {
                if (clientId.equals(r.clientId()) && r.codeHash() != null && r.consumedAt() == null) {
                    authCodes.put(r.id(), new AuthCodeRow(r.id(), r.handoffHash(), r.codeHash(), r.clientId(),
                        r.ownerId(), r.approvedBy(), r.redirectUri(), r.clientState(), r.codeChallenge(),
                        r.resourceUri(), r.grantedScopes(), r.issuedAt(), r.handoffExpiresAt(),
                        r.handedOffAt(), r.expiresAt(), now, r.familyId()));
                    count++;
                }
            }
            return count;
        }
        @Override public void insertRefreshToken(RefreshTokenRow row) { refreshTokens.put(row.tokenHash(), row); }
        @Override public Optional<RefreshTokenRow> findRefreshToken(String tokenHash) { return Optional.ofNullable(refreshTokens.get(tokenHash)); }
        @Override public int rotateRefreshTokenIfActive(String tokenHash, Instant now) {
            RefreshTokenRow r = refreshTokens.get(tokenHash);
            if (r == null || r.rotatedAt() != null) return 0;
            TokenFamilyRow f = families.get(r.familyId());
            if (f == null || !f.isActiveAt(now) || isClientRevoked(f.clientId())) return 0;
            refreshTokens.put(tokenHash, new RefreshTokenRow(r.tokenHash(), r.familyId(), r.issuedAt(), now));
            return 1;
        }

        @Override public List<String> findPrunableRefreshTokenHashes(Instant cutoff, int limit) {
            return refreshTokens.values().stream()
                .filter(r -> {
                    TokenFamilyRow f = families.get(r.familyId());
                    return (f != null && ((f.revokedAt() != null && !f.revokedAt().isAfter(cutoff)) || !f.expiresAt().isAfter(cutoff)))
                        || (r.rotatedAt() != null && !r.rotatedAt().isAfter(cutoff));
                })
                .map(RefreshTokenRow::tokenHash)
                .sorted()
                .limit(limit)
                .toList();
        }
        @Override public int deleteRefreshTokensByHashes(List<String> hashes) {
            int removed = 0;
            for (String h : hashes) {
                if (refreshTokens.remove(h) != null) removed++;
            }
            return removed;
        }
        @Override public List<String> findPrunableTokenFamilyIds(Instant cutoff, int limit) {
            return families.values().stream()
                .filter(f -> (f.revokedAt() != null && !f.revokedAt().isAfter(cutoff)) || !f.expiresAt().isAfter(cutoff))
                .filter(f -> refreshTokens.values().stream().noneMatch(r -> f.familyId().equals(r.familyId())))
                .map(f -> f.familyId().value())
                .sorted()
                .limit(limit)
                .toList();
        }
        @Override public int deleteTokenFamiliesByIds(List<String> familyIds) {
            int removed = 0;
            for (String id : familyIds) {
                if (families.remove(new OAuthFamilyId(id)) != null) removed++;
            }
            return removed;
        }
        @Override public List<String> findPrunableAuthCodeIds(Instant cutoff, int limit) {
            return authCodes.values().stream()
                .filter(a -> (a.expiresAt() != null && !a.expiresAt().isAfter(cutoff))
                    || (a.expiresAt() == null && !a.handoffExpiresAt().isAfter(cutoff)))
                .map(a -> a.id().value())
                .sorted()
                .limit(limit)
                .toList();
        }
        @Override public int deleteAuthCodesByIds(List<String> ids) {
            int removed = 0;
            for (String id : ids) {
                if (authCodes.remove(new OAuthAuthCodeId(id)) != null) removed++;
            }
            return removed;
        }
        @Override public List<String> findPrunableUnusedDcrClientIds(Instant revokedBefore, int limit) {
            return clients.values().stream()
                .filter(c -> c.registrationKind() == io.github.jaeseongs95.opermand.domain.oauth.OAuthRegistrationKind.DCR)
                .filter(c -> c.revokedAt() != null && !c.revokedAt().isAfter(revokedBefore) && c.firstAuthorizedAt() == null)
                .filter(c -> authCodes.values().stream().noneMatch(a -> c.clientId().equals(a.clientId())))
                .filter(c -> families.values().stream().noneMatch(f -> c.clientId().equals(f.clientId())))
                .map(c -> c.clientId().value())
                .sorted()
                .limit(limit)
                .toList();
        }
        @Override public int deleteClientById(String clientId) { return clients.remove(new OAuthClientId(clientId)) != null ? 1 : 0; }
    }
}
