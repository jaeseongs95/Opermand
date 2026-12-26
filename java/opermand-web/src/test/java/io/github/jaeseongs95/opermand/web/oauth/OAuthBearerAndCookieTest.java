package io.github.jaeseongs95.opermand.web.oauth;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import jakarta.servlet.http.Cookie;
import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.oauth.LoadedSigningKey;
import io.github.jaeseongs95.opermand.app.oauth.OAuthAccessTokenCodec;
import io.github.jaeseongs95.opermand.app.oauth.OAuthKeyRingSnapshot;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.AuthCodeRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.ClientRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.RefreshTokenRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.SigningKeyRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.TokenFamilyRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRepository;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRuntimePolicy;
import io.github.jaeseongs95.opermand.app.oauth.OAuthServerRuntime;
import io.github.jaeseongs95.opermand.app.oauth.OAuthServerSettings;
import io.github.jaeseongs95.opermand.app.oauth.OAuthTokenService;
import io.github.jaeseongs95.opermand.app.oauth.OAuthUriPolicy;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.app.audit.AuditLog;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthAuthCodeId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthClientId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthFamilyId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthKeyId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthRevocationReason;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthScope;
import io.github.jaeseongs95.opermand.domain.auth.AdminAuthMode;
import io.github.jaeseongs95.opermand.web.security.OAuthBearerAuthenticator;
import io.github.jaeseongs95.opermand.web.security.OAuthBearerAuthenticator.AuthResult;
import io.github.jaeseongs95.opermand.web.security.OAuthHandoffCookie;
import io.github.jaeseongs95.opermand.web.security.OAuthDcrRateLimiter;
import io.github.jaeseongs95.opermand.web.security.SourceAddressKey;
import io.github.jaeseongs95.opermand.web.security.WebSecuritySettings;
import java.util.concurrent.atomic.AtomicReference;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("SEC")
class OAuthBearerAndCookieTest {

    private static final Instant T0 = Instant.parse("2026-12-09T10:00:00Z");
    private static final String PUBLIC_URL = "https://mcp.example/mcp";

    @VeridgerCase("SSH_PORTAL-TC-SEC-0300")
    @Test
    void oauthBearerAuthenticatorCoversAllOutcomes() throws Exception {
        KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte[] x509 = kp.getPublic().getEncoded();
        byte[] rawPub = new byte[32];
        System.arraycopy(x509, x509.length - 32, rawPub, 0, 32);
        OAuthKeyId keyId = new OAuthKeyId("ok_bearer_1");
        LoadedSigningKey key = new LoadedSigningKey(keyId, kp.getPrivate(), kp.getPublic(), Base64.getUrlEncoder().withoutPadding().encodeToString(rawPub));

        OAuthServerSettings.KeyRingHolder keyRing = new OAuthServerSettings.KeyRingHolder();
        keyRing.publish(new OAuthKeyRingSnapshot(key, Map.of(keyId.value(), key)));
        OAuthServerSettings.RuntimePolicyHolder policyHolder = new OAuthServerSettings.RuntimePolicyHolder(OAuthRuntimePolicy.defaults());
        OAuthUriPolicy uriPolicy = new OAuthUriPolicy();
        OAuthAccessTokenCodec codec = new OAuthAccessTokenCodec(JsonMapper.builder().build());

        Map<OAuthFamilyId, Boolean> activeFamilies = new ConcurrentHashMap<>();
        OAuthRepository repo = new MinimalFamilyRepo(activeFamilies);
        Path unusedDir = Path.of("/tmp/unused");
        OAuthServerSettings enabledSettings = new OAuthServerSettings(
            true, true, PUBLIC_URL, "https://admin.example/oauth/authorize", PUBLIC_URL, unusedDir
        );
        OAuthServerSettings disabledSettings = new OAuthServerSettings(
            false, false, PUBLIC_URL, "https://admin.example/oauth/authorize", PUBLIC_URL, unusedDir
        );
        OAuthServerRuntime runtime = new OAuthServerRuntime(
            enabledSettings, policyHolder, keyRing, uriPolicy, Clock.fixed(T0, ZoneOffset.UTC), new SecureRandom()
        );
        AuditLog noopAudit = _ -> {};
        OAuthTokenService tokenService = new OAuthTokenService(runtime, repo, codec, noopAudit, noopTxManager());

        OAuthBearerAuthenticator disabledAuth = new OAuthBearerAuthenticator(
            disabledSettings, keyRing, codec, tokenService, uriPolicy, Clock.fixed(T0, ZoneOffset.UTC)
        );
        assertThat(disabledAuth.authenticate("a.b.c")).isInstanceOf(AuthResult.Invalid.class);

        OAuthBearerAuthenticator auth = new OAuthBearerAuthenticator(
            enabledSettings, keyRing, codec, tokenService, uriPolicy, Clock.fixed(T0, ZoneOffset.UTC)
        );
        assertThat(auth.resourceMetadataUrl()).isEqualTo("https://mcp.example/.well-known/oauth-protected-resource");
        assertThat(auth.authenticate(null)).isInstanceOf(AuthResult.Invalid.class);
        assertThat(auth.authenticate("   ")).isInstanceOf(AuthResult.Invalid.class);
        assertThat(auth.authenticate("opaque-token-without-dots")).isInstanceOf(AuthResult.Invalid.class);
        assertThat(auth.authenticate("bad.jwt.token")).isInstanceOf(AuthResult.Invalid.class);

        OAuthFamilyId activeFam = OAuthFamilyId.random();
        activeFamilies.put(activeFam, true);
        OAuthFamilyId revokedFam = OAuthFamilyId.random();
        activeFamilies.put(revokedFam, false);

        String validToken = codec.sign(new OAuthAccessTokenCodec.AccessTokenIssueRequest(
            key, "https://mcp.example", PUBLIC_URL,
            new OAuthAccessTokenCodec.AccessTokenSubject(new OwnerId("oauth:alice"), new OAuthClientId("oc_client_1"), activeFam, Set.of(OAuthScope.MCP_TOOLS)),
            T0, T0.plusSeconds(300)
        ));
        assertThat(auth.authenticate(validToken))
            .isEqualTo(new AuthResult.Authenticated(new OwnerId("oauth:alice")));

        String revokedToken = codec.sign(new OAuthAccessTokenCodec.AccessTokenIssueRequest(
            key, "https://mcp.example", PUBLIC_URL,
            new OAuthAccessTokenCodec.AccessTokenSubject(new OwnerId("oauth:alice"), new OAuthClientId("oc_client_1"), revokedFam, Set.of(OAuthScope.MCP_TOOLS)),
            T0, T0.plusSeconds(300)
        ));
        assertThat(auth.authenticate(revokedToken)).isInstanceOf(AuthResult.Invalid.class);

        String expiredToken = codec.sign(new OAuthAccessTokenCodec.AccessTokenIssueRequest(
            key, "https://mcp.example", PUBLIC_URL,
            new OAuthAccessTokenCodec.AccessTokenSubject(new OwnerId("oauth:alice"), new OAuthClientId("oc_client_1"), activeFam, Set.of(OAuthScope.MCP_TOOLS)),
            T0.minusSeconds(600), T0.minusSeconds(60)
        ));
        assertThat(auth.authenticate(expiredToken)).isInstanceOf(AuthResult.ExpiredValidSignature.class);

        String missingScopeToken = codec.sign(new OAuthAccessTokenCodec.AccessTokenIssueRequest(
            key, "https://mcp.example", PUBLIC_URL,
            new OAuthAccessTokenCodec.AccessTokenSubject(new OwnerId("oauth:alice"), new OAuthClientId("oc_client_1"), activeFam, Set.of(OAuthScope.OFFLINE_ACCESS)),
            T0, T0.plusSeconds(300)
        ));
        assertThat(auth.authenticate(missingScopeToken)).isInstanceOf(AuthResult.InsufficientScope.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0301")
    @Test
    void oauthHandoffCookieCoversSecureAndLoopbackModesAndReads() {
        WebSecuritySettings httpsSettings = new WebSecuritySettings(
            AdminAuthMode.TOKEN, null, null, "https://admin.example", "", "", null, "", null, "", "", false
        );
        WebSecuritySettings httpSettings = new WebSecuritySettings(
            AdminAuthMode.TOKEN, null, null, "http://127.0.0.1:8080", "", "", null, "", null, "", "", false
        );

        MockHttpServletRequest secureReq = new MockHttpServletRequest();
        secureReq.setSecure(true);
        MockHttpServletRequest plainReq = new MockHttpServletRequest();
        plainReq.setSecure(false);

        assertThat(OAuthHandoffCookie.useSecureCookie(secureReq, httpSettings)).isTrue();
        assertThat(OAuthHandoffCookie.useSecureCookie(plainReq, httpsSettings)).isTrue();
        assertThat(OAuthHandoffCookie.useSecureCookie(plainReq, httpSettings)).isFalse();
        assertThat(OAuthHandoffCookie.useSecureCookie(null, null)).isFalse();

        MockHttpServletResponse res = new MockHttpServletResponse();
        OAuthHandoffCookie secureHelper = new OAuthHandoffCookie(true);
        secureHelper.writeCookie(res, "raw-tok-1", 120);
        secureHelper.clearCookie(res);
        assertThat(res.getHeaders("Set-Cookie")).hasSize(2);
        assertThat(res.getHeaders("Set-Cookie").get(0))
            .contains(OAuthHandoffCookie.HOST_COOKIE_NAME + "=raw-tok-1")
            .contains("Secure")
            .contains("Max-Age=120")
            .contains("Expires=");
        assertThat(res.getHeaders("Set-Cookie").get(1)).contains("Max-Age=0").contains("Expires=");

        MockHttpServletResponse res2 = new MockHttpServletResponse();
        OAuthHandoffCookie loopbackHelper = new OAuthHandoffCookie(false);
        loopbackHelper.writeCookie(res2, "raw-tok-2", 0);
        assertThat(res2.getHeader("Set-Cookie"))
            .contains(OAuthHandoffCookie.LOOPBACK_COOKIE_NAME + "=raw-tok-2")
            .contains("Max-Age=1")
            .contains("Expires=");

        assertThat(OAuthHandoffCookie.read(null, true)).isNull();
        assertThat(OAuthHandoffCookie.read(null, httpSettings)).isNull();
        assertThat(OAuthHandoffCookie.read(plainReq, httpSettings)).isNull();
        plainReq.setCookies(new Cookie("other", "x"), new Cookie(OAuthHandoffCookie.LOOPBACK_COOKIE_NAME, "  "));
        assertThat(OAuthHandoffCookie.read(plainReq, httpSettings)).isNull();
        plainReq.setCookies(new Cookie(OAuthHandoffCookie.LOOPBACK_COOKIE_NAME, "tok-loop"));
        assertThat(OAuthHandoffCookie.read(plainReq, httpSettings)).isEqualTo("tok-loop");
        assertThat(loopbackHelper.readCookie(plainReq)).isEqualTo("tok-loop");

        // HTTPS (either direct TLS or https:// adminOrigin behind proxy) must ignore insecure loopback cookie
        assertThat(OAuthHandoffCookie.read(plainReq, httpsSettings)).isNull();
        secureReq.setCookies(new Cookie(OAuthHandoffCookie.LOOPBACK_COOKIE_NAME, "tossed-loopback"));
        assertThat(OAuthHandoffCookie.read(secureReq, httpSettings)).isNull();
        assertThat(OAuthHandoffCookie.read(secureReq, httpsSettings)).isNull();

        // HTTPS reads only __Host- cookie and ignores an accompanying insecure loopback cookie
        secureReq.setCookies(
            new Cookie(OAuthHandoffCookie.LOOPBACK_COOKIE_NAME, "tossed-loopback"),
            new Cookie(OAuthHandoffCookie.HOST_COOKIE_NAME, "tok-host")
        );
        assertThat(OAuthHandoffCookie.read(secureReq, httpsSettings)).isEqualTo("tok-host");
        assertThat(secureHelper.readCookie(secureReq)).isEqualTo("tok-host");

        // Loopback HTTP must not accept __Host- cookie name
        plainReq.setCookies(new Cookie(OAuthHandoffCookie.HOST_COOKIE_NAME, "tok-host"));
        assertThat(OAuthHandoffCookie.read(plainReq, httpSettings)).isNull();
        assertThat(OAuthHandoffCookie.read(plainReq, httpsSettings)).isEqualTo("tok-host");

        // Duplicate handoff cookies (same expected name) are rejected as ambiguous
        secureReq.setCookies(
            new Cookie(OAuthHandoffCookie.HOST_COOKIE_NAME, "tok-1"),
            new Cookie(OAuthHandoffCookie.HOST_COOKIE_NAME, "tok-2")
        );
        assertThat(OAuthHandoffCookie.read(secureReq, httpsSettings)).isNull();
        secureReq.setCookies(
            new Cookie(OAuthHandoffCookie.HOST_COOKIE_NAME, "tok-1"),
            new Cookie(OAuthHandoffCookie.HOST_COOKIE_NAME, "   ")
        );
        assertThat(OAuthHandoffCookie.read(secureReq, httpsSettings)).isNull();
        plainReq.setCookies(
            new Cookie(OAuthHandoffCookie.LOOPBACK_COOKIE_NAME, "loop-1"),
            new Cookie(OAuthHandoffCookie.LOOPBACK_COOKIE_NAME, "loop-2")
        );
        assertThat(OAuthHandoffCookie.read(plainReq, httpSettings)).isNull();

        // Case-variant cookie name and whitespace-padded values are rejected
        secureReq.setCookies(new Cookie("__host-portal-oauth-handoff", "tok-case"));
        assertThat(OAuthHandoffCookie.read(secureReq, httpsSettings)).isNull();
        secureReq.setCookies(new Cookie(OAuthHandoffCookie.HOST_COOKIE_NAME, " tok-padded "));
        assertThat(OAuthHandoffCookie.read(secureReq, httpsSettings)).isNull();
    }


    @VeridgerCase("SSH_PORTAL-TC-SEC-0302")
    @Test
    void dcrRateLimiterEnforcesWindowLimitsResetsAndEvictsExpiredEntries() {
        AtomicReference<Instant> nowRef = new AtomicReference<>(T0);
        Clock mutableClock = new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return nowRef.get(); }
        };
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new OAuthDcrRateLimiter(mutableClock, 0, 60))
            .isInstanceOf(IllegalArgumentException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new OAuthDcrRateLimiter(mutableClock, 5, 0))
            .isInstanceOf(IllegalArgumentException.class);

        OAuthDcrRateLimiter limiter = new OAuthDcrRateLimiter(mutableClock, 2, 60);
        SourceAddressKey k1 = SourceAddressKey.fromRemoteAddr("203.0.113.1");
        assertThat(limiter.tryAcquire(k1)).isZero();
        assertThat(limiter.tryAcquire(k1)).isZero();
        assertThat(limiter.tryAcquire(k1)).isGreaterThan(0L);

        // Advance past window -> resets cleanly
        nowRef.set(T0.plusSeconds(65));
        assertThat(limiter.tryAcquire(k1)).isZero();

        // Fill up to MAX_ENTRIES distinct sources in one window: map stays hard-capped and unseen 4097th source fails closed
        OAuthDcrRateLimiter capped = new OAuthDcrRateLimiter(mutableClock, 2, 60);
        for (int i = 0; i < OAuthDcrRateLimiter.MAX_ENTRIES; i++) {
            int b3 = (i / 250) % 250;
            int b4 = (i % 250) + 1;
            assertThat(capped.tryAcquire(SourceAddressKey.fromRemoteAddr("198.51." + b3 + "." + b4))).isZero();
        }
        assertThat(capped.trackedEntryCount()).isEqualTo(OAuthDcrRateLimiter.MAX_ENTRIES);
        assertThat(capped.tryAcquire(SourceAddressKey.fromRemoteAddr("198.51.250.1"))).isGreaterThan(0L);
        assertThat(capped.trackedEntryCount()).isEqualTo(OAuthDcrRateLimiter.MAX_ENTRIES);

        // Advance to next window -> evictExpired frees stale buckets and new sources succeed cleanly
        nowRef.set(T0.plusSeconds(180));
        assertThat(capped.tryAcquire(SourceAddressKey.fromRemoteAddr("198.51.250.1"))).isZero();
        assertThat(capped.trackedEntryCount()).isEqualTo(1);
    }

    private static PlatformTransactionManager noopTxManager() {
        return new PlatformTransactionManager() {
            @Override public @NonNull TransactionStatus getTransaction(TransactionDefinition definition) { return new SimpleTransactionStatus(); }
            @Override public void commit(@NonNull TransactionStatus status) {}
            @Override public void rollback(@NonNull TransactionStatus status) {}
        };
    }

    private record MinimalFamilyRepo(Map<OAuthFamilyId, Boolean> activeFamilies) implements OAuthRepository {
        @Override public boolean isTokenFamilyActive(OAuthFamilyId familyId, Instant now) { return Boolean.TRUE.equals(activeFamilies.get(familyId)); }
        @Override public List<SigningKeyRow> listSigningKeys() { return List.of(); }
        @Override public Optional<SigningKeyRow> findSigningKey(OAuthKeyId keyId) { return Optional.empty(); }
        @Override public void insertSigningKey(SigningKeyRow row) {}
        @Override public int markSigningKeyVerifyOnly(OAuthKeyId keyId, Instant retireRequestedAt) { return 0; }
        @Override public int markSigningKeyForceRetired(OAuthKeyId keyId, Instant retiredAt) { return 0; }
        @Override public int markSigningKeyRetired(OAuthKeyId keyId, Instant retiredAt) { return 0; }
        @Override public List<OAuthKeyId> findVerifyOnlyKeysReadyToRetire(Instant threshold, int limit) { return List.of(); }
        @Override public List<ClientRow> listClients() { return List.of(); }
        @Override public Optional<ClientRow> findClient(OAuthClientId clientId) { return Optional.empty(); }
        @Override public long countActiveDcrClients() { return 0; }
        @Override public void insertClient(ClientRow row) {}
        @Override public int updateManualClient(OAuthClientId clientId, String clientName, List<String> redirectUris) { return 0; }
        @Override public int revokeClient(OAuthClientId clientId, Instant revokedAt, String revokedBy) { return 0; }
        @Override public List<String> findPrunableUnusedDcrClientIds(Instant createdBefore, int limit) { return List.of(); }
        @Override public int deleteClientById(String clientId) { return 0; }
        @Override public void insertHandoff(AuthCodeRow row) {}
        @Override public long countPendingHandoffs(Instant now) { return 0; }
        @Override public long countPendingHandoffsByClient(OAuthClientId clientId, Instant now) { return 0; }
        @Override public List<String> findUnusedDcrClientIdsToRevoke(Instant createdBefore, Instant now, int limit) { return List.of(); }
        @Override public boolean existsUnconsumedHandoff(String handoffHash, Instant now) { return false; }
        @Override public Optional<AuthCodeRow> findAuthCodeById(OAuthAuthCodeId id) { return Optional.empty(); }
        @Override public Optional<AuthCodeRow> findAuthCodeByHandoffHash(String handoffHash) { return Optional.empty(); }
        @Override public int consumeHandoffDenied(String handoffHash, Instant handedOffAt, String deniedBy) { return 0; }
        @Override public int consumeHandoffAndIssueCode(String handoffHash, Instant handedOffAt, String codeHash, String ownerId, String approvedBy, Instant codeExpiresAt) { return 0; }
        @Override public Optional<AuthCodeRow> findAuthCodeByCodeHash(String codeHash) { return Optional.empty(); }
        @Override public int consumeAuthCode(OAuthAuthCodeId id, Instant consumedAt, OAuthFamilyId familyId) { return 0; }
        @Override public List<String> findPrunableAuthCodeIds(Instant cutoff, int limit) { return List.of(); }
        @Override public int deleteAuthCodesByIds(List<String> ids) { return 0; }
        @Override public void insertTokenFamily(TokenFamilyRow row) {}
        @Override public Optional<TokenFamilyRow> findTokenFamily(OAuthFamilyId familyId) { return Optional.empty(); }
        @Override public List<TokenFamilyRow> listActiveTokenFamilies(Instant now) { return List.of(); }
        @Override public int updateTokenFamilyRefreshed(OAuthFamilyId familyId, Instant refreshedAt, Instant expiresAt) { return 0; }
        @Override public int revokeTokenFamily(OAuthFamilyId familyId, Instant revokedAt, String revokedBy, OAuthRevocationReason reason) { return 0; }
        @Override public int revokeTokenFamiliesByClient(OAuthClientId clientId, Instant revokedAt, String revokedBy, OAuthRevocationReason reason) { return 0; }
        @Override public int revokeAllTokenFamilies(Instant revokedAt, String revokedBy, OAuthRevocationReason reason) { return 0; }
        @Override public int denyAllPendingHandoffs(Instant now, String deniedBy) { return 0; }
        @Override public List<String> findPrunableTokenFamilyIds(Instant cutoff, int limit) { return List.of(); }
        @Override public int deleteTokenFamiliesByIds(List<String> familyIds) { return 0; }
        @Override public void insertRefreshToken(RefreshTokenRow row) {}
        @Override public Optional<RefreshTokenRow> findRefreshToken(String tokenHash) { return Optional.empty(); }
        @Override public int rotateRefreshTokenIfActive(String tokenHash, Instant rotatedAt) { return 0; }
        @Override public List<String> findPrunableRefreshTokenHashes(Instant cutoff, int limit) { return List.of(); }
        @Override public int deleteRefreshTokensByHashes(List<String> tokenHashes) { return 0; }
    }
}
