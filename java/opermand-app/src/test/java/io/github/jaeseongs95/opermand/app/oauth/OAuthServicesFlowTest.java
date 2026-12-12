package io.github.jaeseongs95.opermand.app.oauth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.audit.AuditEvent;
import io.github.jaeseongs95.opermand.app.audit.AuditLog;
import io.github.jaeseongs95.opermand.app.oauth.OAuthAdminService.RegisteredClient;
import io.github.jaeseongs95.opermand.app.oauth.OAuthConsentService.AuthorizeRequest;
import io.github.jaeseongs95.opermand.app.oauth.OAuthConsentService.ConsentDecisionResult;
import io.github.jaeseongs95.opermand.app.oauth.OAuthConsentService.HandoffResult;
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
import io.github.jaeseongs95.opermand.domain.oauth.OAuthRegistrationKind;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthRevocationReason;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthScope;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import org.springframework.dao.DataIntegrityViolationException;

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
                throw new RuntimeException("audit store offline");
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
        consentService = new OAuthConsentService(runtime, repo, txManager);
        tokenService = new OAuthTokenService(runtime, repo, new OAuthAccessTokenCodec(JsonMapper.shared()), auditLog, txManager);
        adminService = new OAuthAdminService(runtime, repo, persistenceProvider, auditLog, txManager);
    }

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
        String codeA = extractQueryParam(((ConsentDecisionResult.Redirect) approved).redirectUrl(), "code");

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

    @Test
    void authCodeReplayAndRefreshTokenReuseRevokeTokenFamily() throws Exception {
        DcrResult dcr = tokenService.registerDcrClient("Replay Client", List.of("http://127.0.0.1/cb"), "none");
        String clientId = ((DcrResult.Registered) dcr).clientId();
        String verifier = OAuthTokens.randomOpaqueToken(new SecureRandom(), 32);
        String challenge = pkceChallenge(verifier);

        String rawHandoff = ((HandoffResult.Created) consentService.createHandoff(new AuthorizeRequest(
            clientId, "http://127.0.0.1/cb", "code", challenge, "S256", PUBLIC_URL, "mcp:tools offline_access", null
        ))).rawHandoffToken();
        String code = extractQueryParam(((ConsentDecisionResult.Redirect) consentService.decideConsent(rawHandoff, consentService.pendingConsentId(rawHandoff).orElse("no-pending-consent"), true, null, "owner")).redirectUrl(), "code");

        TokenExchangeResult first = tokenService.exchangeToken(new TokenRequest(
            "authorization_code", code, "http://127.0.0.1/cb", verifier, null, PUBLIC_URL, clientId, null, OAuthClientAuthMethod.NONE
        ));
        assertThat(first).isInstanceOf(TokenExchangeResult.Issued.class);
        assertThat(adminService.listActiveConnections()).hasSize(1);

        // Replay consumed auth code -> family revoked with CODE_REPLAY
        TokenExchangeResult replay = tokenService.exchangeToken(new TokenRequest(
            "authorization_code", code, "http://127.0.0.1/cb", verifier, null, PUBLIC_URL, clientId, null, OAuthClientAuthMethod.NONE
        ));
        assertThat(replay).isInstanceOf(TokenExchangeResult.Rejected.class);
        assertThat(adminService.listActiveConnections()).isEmpty();

        // Fresh grant for refresh reuse test
        String rawHandoff2 = ((HandoffResult.Created) consentService.createHandoff(new AuthorizeRequest(
            clientId, "http://127.0.0.1/cb", "code", challenge, "S256", PUBLIC_URL, "mcp:tools offline_access", null
        ))).rawHandoffToken();
        String code2 = extractQueryParam(((ConsentDecisionResult.Redirect) consentService.decideConsent(rawHandoff2, consentService.pendingConsentId(rawHandoff2).orElse("no-pending-consent"), true, null, "owner")).redirectUrl(), "code");
        TokenExchangeResult.Issued grant2 = (TokenExchangeResult.Issued) tokenService.exchangeToken(new TokenRequest(
            "authorization_code", code2, "http://127.0.0.1/cb", verifier, null, PUBLIC_URL, clientId, null, OAuthClientAuthMethod.NONE
        ));
        // Rotate once
        assertThat(tokenService.exchangeToken(new TokenRequest(
            "refresh_token", null, null, null, grant2.refreshToken(), PUBLIC_URL, clientId, null, OAuthClientAuthMethod.NONE
        ))).isInstanceOf(TokenExchangeResult.Issued.class);
        // Reuse rotated refresh token -> family revoked!
        assertThat(tokenService.exchangeToken(new TokenRequest(
            "refresh_token", null, null, null, grant2.refreshToken(), PUBLIC_URL, clientId, null, OAuthClientAuthMethod.NONE
        ))).isInstanceOf(TokenExchangeResult.Rejected.class);
        assertThat(adminService.listActiveConnections()).isEmpty();
    }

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

        // Runtime policy update delegates to persistence + holder + audit
        OAuthRuntimePolicy updatedPolicy = new OAuthRuntimePolicy(
            Duration.ofSeconds(600), Duration.ofSeconds(7200), Duration.ofSeconds(60),
            Duration.ofSeconds(300), false, 16, Duration.ofSeconds(7200)
        );
        assertThat(adminService.updateRuntimePolicy(updatedPolicy, "owner")).isTrue();
        assertThat(persistedPolicy.get()).isEqualTo(updatedPolicy);
        assertThat(policyHolder.current()).isEqualTo(updatedPolicy);
    }


    @Test
    void tokensAndAccessTokenCodecRejectMalformedInputs() throws Exception {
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

    @Test
    void consentServiceCoversValidationDenialAndHandoffBoundaries() throws Exception {
        DcrResult dcr = tokenService.registerDcrClient("Consent Client", List.of("http://127.0.0.1/cb"), "none");
        String cid = ((DcrResult.Registered) dcr).clientId();
        String challenge = pkceChallenge(OAuthTokens.randomOpaqueToken(new SecureRandom(), 32));

        // Validation rejections
        assertThat(consentService.createHandoff(new AuthorizeRequest(cid, "http://127.0.0.1/cb", "token", challenge, "S256", PUBLIC_URL, "mcp:tools", "s1")))
            .isInstanceOf(HandoffResult.Rejected.class);
        assertThat(consentService.createHandoff(new AuthorizeRequest(cid, "http://127.0.0.1/cb", "code", challenge, "plain", PUBLIC_URL, "mcp:tools", "s1")))
            .isInstanceOf(HandoffResult.Rejected.class);
        assertThat(consentService.createHandoff(new AuthorizeRequest(cid, "http://127.0.0.1/cb", "code", "short", "S256", PUBLIC_URL, "mcp:tools", "s1")))
            .isInstanceOf(HandoffResult.Rejected.class);
        assertThat(consentService.createHandoff(new AuthorizeRequest(cid, "http://127.0.0.1/cb", "code", challenge, "S256", "https://wrong.example/mcp", "mcp:tools", "s1")))
            .isInstanceOf(HandoffResult.Rejected.class);
        assertThat(consentService.createHandoff(new AuthorizeRequest(cid, "http://127.0.0.1/cb", "code", challenge, "S256", PUBLIC_URL, "bad:scope", "s1")))
            .isInstanceOf(HandoffResult.Rejected.class);
        assertThat(consentService.createHandoff(new AuthorizeRequest("oc_unknown", "http://127.0.0.1/cb", "code", challenge, "S256", PUBLIC_URL, "mcp:tools", "s1")))
            .isInstanceOf(HandoffResult.Rejected.class);
        assertThat(consentService.createHandoff(new AuthorizeRequest(cid, "https://unregistered.example/cb", "code", challenge, "S256", PUBLIC_URL, "mcp:tools", "s1")))
            .isInstanceOf(HandoffResult.Rejected.class);

        // Empty/unknown handoff lookups
        assertThat(consentService.hasPendingHandoff(null)).isFalse();
        assertThat(consentService.hasPendingHandoff("   ")).isFalse();
        assertThat(consentService.hasPendingHandoff("unknown-cookie")).isFalse();
        assertThat(consentService.currentConsent(null)).isEmpty();
        assertThat(consentService.currentConsent("unknown-cookie")).isEmpty();
        assertThat(consentService.decideConsent(null, consentService.pendingConsentId(null).orElse("no-pending-consent"), true, "oauth:u1", "admin")).isInstanceOf(ConsentDecisionResult.Rejected.class);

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
        assertThat(consentService.decideConsent(cookie, consentService.pendingConsentId(cookie).orElse("no-pending-consent"), false, null, "admin")).isInstanceOf(ConsentDecisionResult.Rejected.class);
    }

    @Test
    void dcrRegistrationEnforcesRedirectHostAllowlistAndClientNameRules() {
        // Empty allowlist: loopback only (ADR-0014 2).
        assertThat(tokenService.registerDcrClient("Loopback", List.of("http://127.0.0.1:4567/cb"), "none"))
            .isInstanceOf(DcrResult.Registered.class);
        assertThat(tokenService.registerDcrClient("Remote", List.of("https://app.example.com/cb"), "none"))
            .isInstanceOf(DcrResult.Rejected.class);

        policyHolder.update(policyHolder.current().withDcrRedirectHosts(List.of("App.Example.com")));
        assertThat(tokenService.registerDcrClient("Remote", List.of("https://app.example.com/cb"), "none"))
            .isInstanceOf(DcrResult.Registered.class);
        assertThat(tokenService.registerDcrClient("Sub", List.of("https://evil.app.example.com/cb"), "none"))
            .as("allowlist entries are exact hosts, not suffixes")
            .isInstanceOf(DcrResult.Rejected.class);
        assertThat(tokenService.registerDcrClient("Plain http", List.of("http://app.example.com/cb"), "none"))
            .isInstanceOf(DcrResult.Rejected.class);

        // client_name: 1..64 characters, no control, format or bidi characters (ADR-0014 3).
        assertThat(tokenService.registerDcrClient("x".repeat(64), List.of("http://127.0.0.1/cb"), "none"))
            .isInstanceOf(DcrResult.Registered.class);
        assertThat(tokenService.registerDcrClient("x".repeat(65), List.of("http://127.0.0.1/cb"), "none"))
            .isInstanceOf(DcrResult.Rejected.class);
        assertThat(tokenService.registerDcrClient("Trusted\u202Eppa", List.of("http://127.0.0.1/cb"), "none"))
            .isInstanceOf(DcrResult.Rejected.class);
        assertThat(tokenService.registerDcrClient("Zero\u200Bwidth", List.of("http://127.0.0.1/cb"), "none"))
            .isInstanceOf(DcrResult.Rejected.class);
        assertThat(tokenService.registerDcrClient("Line\nbreak", List.of("http://127.0.0.1/cb"), "none"))
            .isInstanceOf(DcrResult.Rejected.class);

        assertThatThrownBy(() -> OAuthRuntimePolicy.parseHostList("ok.example, bad host!"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(OAuthRuntimePolicy.parseHostList(" A.example ,a.example [::1]")).containsExactly("a.example", "::1");
    }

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
            .isInstanceOf(ConsentDecisionResult.Rejected.class);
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
            .isInstanceOf(HandoffResult.Rejected.class);
        assertThat(consentService.createHandoff(new AuthorizeRequest(cidB, "http://127.0.0.1/cb", "code", challenge, "S256", PUBLIC_URL, "mcp:tools", "b")))
            .as("one client's pending requests do not block another client")
            .isInstanceOf(HandoffResult.Created.class);

        clock.advance(policyHolder.current().handoffTtl().plusSeconds(1));
        assertThat(consentService.createHandoff(new AuthorizeRequest(cidA, "http://127.0.0.1/cb", "code", challenge, "S256", PUBLIC_URL, "mcp:tools", "after")))
            .as("expired handoffs no longer count")
            .isInstanceOf(HandoffResult.Created.class);
    }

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

    @Test
    void keyAdminAndTokenServiceAndPruneCoverErrorAndFallbackPaths() throws Exception {
        // KeyAdmin listKeys + retire / forceRetire boundaries
        List<SigningKeyRow> keys = keyAdminService.listKeys();
        assertThat(keys).hasSize(1);
        OAuthKeyId activeId = keys.get(0).keyId();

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
        assertThat(tokenService.registerDcrClient("Bad", List.of(), "none")).isInstanceOf(DcrResult.Rejected.class);
        assertThat(tokenService.registerDcrClient("Bad", List.of("http://remote.example/cb"), "none")).isInstanceOf(DcrResult.Rejected.class);
        assertThat(tokenService.registerDcrClient("Bad", List.of("http://127.0.0.1/cb"), "client_secret_basic")).isInstanceOf(DcrResult.Rejected.class);

        assertThat(tokenService.exchangeToken(new TokenRequest("client_credentials", null, null, null, null, PUBLIC_URL, "oc_1", null, OAuthClientAuthMethod.NONE)))
            .isInstanceOf(TokenExchangeResult.Rejected.class);
        assertThat(tokenService.exchangeToken(new TokenRequest("authorization_code", "code1", "http://127.0.0.1/cb", "v".repeat(43), null, PUBLIC_URL, "bad client!", null, OAuthClientAuthMethod.NONE)))
            .isInstanceOf(TokenExchangeResult.Rejected.class);
        assertThat(tokenService.exchangeToken(new TokenRequest("authorization_code", "code1", "http://127.0.0.1/cb", "v".repeat(43), null, PUBLIC_URL, "oc_missing", null, OAuthClientAuthMethod.NONE)))
            .isInstanceOf(TokenExchangeResult.Rejected.class);
        assertThat(tokenService.exchangeToken(new TokenRequest("refresh_token", null, null, null, "ort_missing", PUBLIC_URL, "oc_missing", null, OAuthClientAuthMethod.NONE)))
            .isInstanceOf(TokenExchangeResult.Rejected.class);

        // Confidential client wrong secret
        RegisteredClient conf = adminService.registerManualClient("Conf", List.of("https://conf.example/cb"), OAuthClientAuthMethod.CLIENT_SECRET_POST, "admin");
        assertThat(tokenService.exchangeToken(new TokenRequest(
            "authorization_code", "code1", "https://conf.example/cb", "v".repeat(43), null, PUBLIC_URL,
            conf.client().clientId().value(), "wrong-secret", OAuthClientAuthMethod.CLIENT_SECRET_POST
        ))).isInstanceOf(TokenExchangeResult.Rejected.class);
        assertThat(tokenService.exchangeToken(new TokenRequest(
            "authorization_code", "code1", "https://conf.example/cb", "v".repeat(43), null, PUBLIC_URL,
            conf.client().clientId().value(), null, OAuthClientAuthMethod.NONE
        ))).isInstanceOf(TokenExchangeResult.Rejected.class);

        // Revoke token edge cases (null/blank/unknown/wrong client)
        tokenService.revokeToken(null, conf.client().clientId().value(), conf.oneTimeClientSecret(), OAuthClientAuthMethod.CLIENT_SECRET_POST);
        tokenService.revokeToken("ort_unknown", conf.client().clientId().value(), conf.oneTimeClientSecret(), OAuthClientAuthMethod.CLIENT_SECRET_POST);
        tokenService.revokeToken("ort_unknown", conf.client().clientId().value(), "wrong-secret", OAuthClientAuthMethod.CLIENT_SECRET_POST);

        // PruneService individual DCR fallback + batch loops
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
        OAuthPruneService fallbackPruner = new OAuthPruneService(pruningRepo, settings, keyStore, bootstrapService, txManager, clock);
        OAuthPruneService.PruneSummary summary = fallbackPruner.pruneOnce(policyHolder.current());
        assertThat(summary.deletedRefreshTokens()).isEqualTo(2);
        assertThat(summary.deletedTokenFamilies()).isEqualTo(1);
        assertThat(summary.deletedAuthCodes()).isEqualTo(1);
        assertThat(summary.deletedUnusedDcrClients()).isEqualTo(1);
    }


    @Test
    void keyRingSnapshotAndAdditionalServiceBranches() throws Exception {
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
        OAuthKeyAdminService noKeyDirAdmin = new OAuthKeyAdminService(fullyDisabled, keyStore, repo, bootstrapService, e -> {}, txManager, clock);
        assertThatThrownBy(() -> noKeyDirAdmin.retireKey(active2, "admin")).isInstanceOf(IllegalStateException.class);

        OAuthKeyId active3 = keyAdminService.listKeys().stream()
            .filter(k -> k.state() == OAuthKeyState.ACTIVE).findFirst().orElseThrow().keyId();
        InMemoryOAuthRepository racingRepo = new InMemoryOAuthRepository() {
            @Override public int markSigningKeyVerifyOnly(OAuthKeyId keyId, Instant retireRequestedAt) { return 0; }
        };
        racingRepo.keys.putAll(repo.keys);
        OAuthKeyAdminService racingKeyAdmin = new OAuthKeyAdminService(settings, keyStore, racingRepo, bootstrapService, e -> {}, txManager, clock);
        assertThatThrownBy(() -> racingKeyAdmin.retireKey(active3, "admin")).isInstanceOf(IllegalStateException.class);

        OAuthServerSettings disabledSettings = new OAuthServerSettings(false, false, PUBLIC_URL, AUTH_URL, PUBLIC_URL, settings.keyDirectory());
        OAuthKeyAdminService disabledKeyAdmin = new OAuthKeyAdminService(disabledSettings, keyStore, repo, bootstrapService, e -> {}, txManager, clock);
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
            .isInstanceOf(DcrResult.Rejected.class);

        policyHolder.update(new OAuthRuntimePolicy(
            prev.accessTokenTtl(), prev.refreshTokenTtl(), prev.authCodeTtl(), prev.handoffTtl(),
            true, 1, prev.pruneRetention()
        ));
        assertThat(tokenService.registerDcrClient("First", List.of("http://127.0.0.1/cb"), "none"))
            .isInstanceOf(DcrResult.Registered.class);
        assertThat(tokenService.registerDcrClient("Second", List.of("http://127.0.0.1/cb"), "none"))
            .isInstanceOf(DcrResult.Rejected.class);
    }

    private static String pkceChallenge(String verifier) throws Exception {
        return Base64.getUrlEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
    }

    private static String extractQueryParam(String url, String name) {
        String q = url.substring(url.indexOf('?') + 1);
        for (String part : q.split("&")) {
            int eq = part.indexOf('=');
            if (eq > 0 && part.substring(0, eq).equals(name)) {
                return part.substring(eq + 1);
            }
        }
        throw new AssertionError("Missing query param " + name + " in " + url);
    }

    private static <T> ObjectProvider<T> singleProvider(T instance) {
        return new ObjectProvider<>() {
            @Override public T getObject() { return instance; }
            @Override public T getObject(Object... args) { return instance; }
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
        @Override public TransactionStatus getTransaction(TransactionDefinition definition) { return new SimpleTransactionStatus(); }
        @Override public void commit(TransactionStatus status) {}
        @Override public void rollback(TransactionStatus status) {}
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
            } catch (Exception e) {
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
            clients.put(clientId, new ClientRow(cur.clientId(), cur.secretHash(), clientName, redirectUris, cur.registrationKind(), cur.authMethod(), cur.createdAt(), cur.createdBy(), null, null));
            return 1;
        }
        @Override public int revokeClient(OAuthClientId clientId, Instant revokedAt, String revokedBy) {
            ClientRow cur = clients.get(clientId);
            if (cur == null || cur.isRevoked()) return 0;
            clients.put(clientId, new ClientRow(cur.clientId(), cur.secretHash(), cur.clientName(), cur.redirectUris(), cur.registrationKind(), cur.authMethod(), cur.createdAt(), cur.createdBy(), revokedAt, revokedBy));
            return 1;
        }

        @Override public long countPendingHandoffsByClient(OAuthClientId clientId, Instant now) {
            return authCodes.values().stream().filter(r -> clientId.equals(r.clientId()) && r.handedOffAt() == null && r.handoffExpiresAt().isAfter(now)).count();
        }
        @Override public List<String> findUnusedDcrClientIdsToRevoke(Instant createdBefore, Instant now, int limit) {
            return clients.values().stream()
                .filter(c -> c.registrationKind() == io.github.jaeseongs95.opermand.domain.oauth.OAuthRegistrationKind.DCR)
                .filter(c -> !c.isRevoked() && !c.createdAt().isAfter(createdBefore))
                .filter(c -> authCodes.values().stream().noneMatch(r -> c.clientId().equals(r.clientId())
                    && (r.handedOffAt() != null || r.handoffExpiresAt().isAfter(now))))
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
        @Override public int consumeHandoffAndIssueCode(String handoffHash, Instant now, String codeHash, String ownerId, String approvedBy, Instant codeExpiresAt) {
            AuthCodeRow r = findAuthCodeByHandoffHash(handoffHash).orElse(null);
            if (r == null || r.handedOffAt() != null || !r.handoffExpiresAt().isAfter(now)) return 0;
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
            if (r == null || r.codeHash() == null || r.consumedAt() != null || !r.expiresAt().isAfter(now)) return 0;
            authCodes.put(id, new AuthCodeRow(r.id(), r.handoffHash(), r.codeHash(), r.clientId(), r.ownerId(), r.approvedBy(), r.redirectUri(), r.clientState(), r.codeChallenge(), r.resourceUri(), r.grantedScopes(), r.issuedAt(), r.handoffExpiresAt(), r.handedOffAt(), r.expiresAt(), now, familyId.value()));
            return 1;
        }

        @Override public void insertTokenFamily(TokenFamilyRow family) { families.put(family.familyId(), family); }
        @Override public Optional<TokenFamilyRow> findTokenFamily(OAuthFamilyId familyId) { return Optional.ofNullable(families.get(familyId)); }
        @Override public boolean isTokenFamilyActive(OAuthFamilyId familyId, Instant now) {
            TokenFamilyRow f = families.get(familyId);
            return f != null && f.isActiveAt(now);
        }
        @Override public List<TokenFamilyRow> listActiveTokenFamilies(Instant now) {
            return families.values().stream().filter(f -> f.isActiveAt(now)).toList();
        }
        @Override public int updateTokenFamilyRefreshed(OAuthFamilyId familyId, Instant refreshedAt, Instant newExpiresAt) {
            TokenFamilyRow f = families.get(familyId);
            if (f == null) return 0;
            families.put(familyId, new TokenFamilyRow(f.familyId(), f.clientId(), f.ownerId(), f.resourceUri(), f.grantedScopes(), f.approvedBy(), f.createdAt(), refreshedAt, newExpiresAt, f.revokedAt(), f.revokedBy(), f.revocationReason()));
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
        @Override public void insertRefreshToken(RefreshTokenRow row) { refreshTokens.put(row.tokenHash(), row); }
        @Override public Optional<RefreshTokenRow> findRefreshToken(String tokenHash) { return Optional.ofNullable(refreshTokens.get(tokenHash)); }
        @Override public int rotateRefreshTokenIfActive(String tokenHash, Instant now) {
            RefreshTokenRow r = refreshTokens.get(tokenHash);
            if (r == null || r.rotatedAt() != null) return 0;
            TokenFamilyRow f = families.get(r.familyId());
            if (f == null || !f.isActiveAt(now)) return 0;
            refreshTokens.put(tokenHash, new RefreshTokenRow(r.tokenHash(), r.familyId(), r.issuedAt(), now));
            return 1;
        }

        @Override public List<String> findPrunableRefreshTokenHashes(Instant cutoff, int limit) { return List.of(); }
        @Override public int deleteRefreshTokensByHashes(List<String> hashes) { return 0; }
        @Override public List<String> findPrunableTokenFamilyIds(Instant cutoff, int limit) { return List.of(); }
        @Override public int deleteTokenFamiliesByIds(List<String> familyIds) { return 0; }
        @Override public List<String> findPrunableAuthCodeIds(Instant cutoff, int limit) { return List.of(); }
        @Override public int deleteAuthCodesByIds(List<String> ids) { return 0; }
        @Override public List<String> findPrunableUnusedDcrClientIds(Instant createdBefore, int limit) { return List.of(); }
        @Override public int deleteClientById(String clientId) { return clients.remove(new OAuthClientId(clientId)) != null ? 1 : 0; }
    }
}
