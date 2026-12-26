package io.github.jaeseongs95.opermand.server.web.security;

import io.github.jaeseongs95.opermand.server.web.admin.AdminSecurityAssembly;

import io.github.jaeseongs95.opermand.web.security.AdminPrincipal;
import io.github.jaeseongs95.opermand.web.security.AdminRequestPolicy;
import io.github.jaeseongs95.opermand.web.security.BrowserSessionAdapter;
import io.github.jaeseongs95.opermand.web.security.LoginRefusalRecorder;
import io.github.jaeseongs95.opermand.web.security.OAuthHandoffCookie;
import io.github.jaeseongs95.opermand.web.security.SessionProbeController;
import io.github.jaeseongs95.opermand.web.security.AdminRouteMatchers;
import io.github.jaeseongs95.opermand.web.security.BearerTokenAuthenticationProvider;
import io.github.jaeseongs95.opermand.web.security.LoginThrottle;
import io.github.jaeseongs95.opermand.web.security.McpSecurityConfiguration;
import io.github.jaeseongs95.opermand.web.security.OAuthBearerAuthenticator;
import io.github.jaeseongs95.opermand.web.security.OAuthDcrRateLimiter;
import io.github.jaeseongs95.opermand.web.security.SecurityRefusal;
import io.github.jaeseongs95.opermand.web.security.WebSecuritySettings;

import io.github.jaeseongs95.opermand.domain.auth.AdminAuthMode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Proxy;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import jakarta.servlet.Filter;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequestWrapper;
import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.Test;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.oauth.LoadedSigningKey;
import io.github.jaeseongs95.opermand.app.oauth.OAuthAccessTokenCodec;
import io.github.jaeseongs95.opermand.app.oauth.OAuthAccessTokenCodec.AccessTokenIssueRequest;
import io.github.jaeseongs95.opermand.app.oauth.OAuthAccessTokenCodec.AccessTokenSubject;
import io.github.jaeseongs95.opermand.app.oauth.OAuthConsentService;
import io.github.jaeseongs95.opermand.app.oauth.OAuthKeyRingSnapshot;
import io.github.jaeseongs95.opermand.app.oauth.OAuthOperatingMode;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRepository;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRuntimePolicy;
import io.github.jaeseongs95.opermand.app.oauth.OAuthServerRuntime;
import io.github.jaeseongs95.opermand.app.oauth.OAuthServerSettings;
import io.github.jaeseongs95.opermand.app.oauth.OAuthTokenService;
import io.github.jaeseongs95.opermand.app.oauth.OAuthTokens;
import io.github.jaeseongs95.opermand.app.oauth.OAuthUriPolicy;
import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthClientId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthFamilyId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthKeyId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthScope;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("SEC")
class OAuthWebSecurityTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-09T12:00:00Z"), ZoneOffset.UTC);

    @VeridgerCase("SSH_PORTAL-TC-SEC-0972")
    @Test
    void mcpAgentTokensRejectOAuthPrefixAndColon() {
        assertThatThrownBy(() -> new WebSecuritySettings(
            AdminAuthMode.TOKEN,
            SecretValue.of("mcp-secret-token-012345"),
            SecretValue.of("admin-secret-token-012345"),
            "https://admin.example",
            "", "", null, "", null,
            "Opermand", "Target", false, false, false,
            null, null, Duration.ofSeconds(900),
            Map.of("oauth:agent", SecretValue.of("agent-secret-token-012345")),
            Duration.ofSeconds(1800), Duration.ofSeconds(86400)
        )).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new WebSecuritySettings(
            AdminAuthMode.TOKEN,
            SecretValue.of("mcp-secret-token-012345"),
            SecretValue.of("admin-secret-token-012345"),
            "https://admin.example",
            "", "", null, "", null,
            "Opermand", "Target", false, false, false,
            null, null, Duration.ofSeconds(900),
            Map.of("team:agent", SecretValue.of("agent-secret-token-012345")),
            Duration.ofSeconds(1800), Duration.ofSeconds(86400)
        )).isInstanceOf(IllegalArgumentException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0973")
    @Test
    void isOAuthEndpointPathMatchesOnlyOAuthEndpointsAndHandlesNullServletPath() {
        HttpServletRequestWrapper nullPathReq = new HttpServletRequestWrapper(new MockHttpServletRequest("GET", "/")) {
            @Override
            public String getServletPath() {
                return null;
            }
        };
        assertThat(McpSecurityConfiguration.isOAuthEndpointPath(nullPathReq)).isFalse();

        for (String match : List.of(
            "/.well-known/oauth-protected-resource",
            "/.well-known/oauth-protected-resource/mcp",
            "/.well-known/oauth-authorization-server",
            "/.well-known/jwks.json",
            "/oauth/token",
            "/oauth/revoke",
            "/oauth/register"
        )) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", match);
            req.setServletPath(match);
            assertThat(McpSecurityConfiguration.isOAuthEndpointPath(req)).as(match).isTrue();
        }

        for (String nonMatch : List.of("/mcp", "/health", "/oauth/authorize", "/api/oauth/policy")) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", nonMatch);
            req.setServletPath(nonMatch);
            assertThat(McpSecurityConfiguration.isOAuthEndpointPath(req)).as(nonMatch).isFalse();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0974")
    @Test
    void oauthEndpointsEnforceHostAllowlistDcrToggleAndCsrfReadWriteRules()
        throws java.io.IOException, jakarta.servlet.ServletException {
        WebSecuritySettings webSettings = defaultWebSettings();
        OAuthServerSettings disabledOAuth = OAuthServerSettings.disabled();
        OAuthRuntimePolicy d = OAuthRuntimePolicy.defaults();
        OAuthServerSettings.RuntimePolicyHolder policyHolder = new OAuthServerSettings.RuntimePolicyHolder(d);

        McpSecurityConfiguration cfg = new McpSecurityConfiguration();
        SecurityFilterChain disabledChain = cfg.oauthEndpointsSecurityFilterChain(
            webSettings,
            providerOf(disabledOAuth),
            providerOf(policyHolder)
        );

        for (String path : List.of(
            "/.well-known/oauth-protected-resource",
            "/.well-known/oauth-authorization-server",
            "/.well-known/jwks.json",
            "/oauth/token",
            "/oauth/revoke",
            "/oauth/register"
        )) {
            MockHttpServletRequest req = new MockHttpServletRequest(path.startsWith("/oauth/") ? "POST" : "GET", path);
            req.setServletPath(path);
            req.addHeader("Host", "127.0.0.1:39124");
            MockHttpServletResponse res = new MockHttpServletResponse();
            runChain(disabledChain, req, res);
            assertThat(res.getStatus()).as("Disabled OAuth must 404 on %s", path).isEqualTo(404);
        }

        OAuthServerSettings enabledOAuth = new OAuthServerSettings(
            true, false, "https://mcp.example/mcp", "https://admin.example/oauth/authorize", "", null
        );
        SecurityFilterChain enabledChain = cfg.oauthEndpointsSecurityFilterChain(
            webSettings,
            providerOf(enabledOAuth),
            providerOf(policyHolder)
        );

        // Disallowed Host header -> 403 ORIGIN_REJECTED
        MockHttpServletRequest badHost = new MockHttpServletRequest("GET", "/.well-known/jwks.json");
        badHost.setServletPath("/.well-known/jwks.json");
        badHost.addHeader("Host", "untrusted.example");
        MockHttpServletResponse badHostRes = new MockHttpServletResponse();
        runChain(enabledChain, badHost, badHostRes);
        assertThat(badHostRes.getStatus()).isEqualTo(403);
        assertThat(badHostRes.getContentAsString()).contains("ORIGIN_REJECTED");

        // DCR disabled by default -> /oauth/register fails closed with 404
        MockHttpServletRequest dcrDisabledReq = new MockHttpServletRequest("POST", "/oauth/register");
        dcrDisabledReq.setServletPath("/oauth/register");
        dcrDisabledReq.addHeader("Host", "mcp.example");
        MockHttpServletResponse dcrDisabledRes = new MockHttpServletResponse();
        runChain(enabledChain, dcrDisabledReq, dcrDisabledRes);
        assertThat(dcrDisabledRes.getStatus()).isEqualTo(404);

        // Enable DCR dynamically -> /oauth/register passes through chain when no Origin header
        policyHolder.update(new OAuthRuntimePolicy(
            d.accessTokenTtl(), d.refreshTokenTtl(), d.authCodeTtl(), d.handoffTtl(),
            true, d.dcrMaxClients(), d.pruneRetention()
        ));
        MockHttpServletRequest dcrEnabledReq = new MockHttpServletRequest("POST", "/oauth/register");
        dcrEnabledReq.setServletPath("/oauth/register");
        dcrEnabledReq.addHeader("Host", "mcp.example");
        MockHttpServletResponse dcrEnabledRes = new MockHttpServletResponse();
        runChain(enabledChain, dcrEnabledReq, dcrEnabledRes);
        assertThat(dcrEnabledRes.getStatus()).isEqualTo(200);

        // Cross-origin POST to /oauth/token is rejected (including multiple or blank Origin headers), while GET/HEAD/OPTIONS with Origin is permitted
        MockHttpServletRequest postWithOrigin = new MockHttpServletRequest("POST", "/oauth/token");
        postWithOrigin.setServletPath("/oauth/token");
        postWithOrigin.addHeader("Host", "mcp.example");
        postWithOrigin.addHeader("Origin", "https://evil.example");
        MockHttpServletResponse postOriginRes = new MockHttpServletResponse();
        runChain(enabledChain, postWithOrigin, postOriginRes);
        assertThat(postOriginRes.getStatus()).isEqualTo(403);
        assertThat(postOriginRes.getContentAsString()).contains("ORIGIN_REJECTED");

        MockHttpServletRequest postWithDualOrigin = new MockHttpServletRequest("POST", "/oauth/token");
        postWithDualOrigin.setServletPath("/oauth/token");
        postWithDualOrigin.addHeader("Host", "mcp.example");
        postWithDualOrigin.addHeader("Origin", "https://admin.example");
        postWithDualOrigin.addHeader("Origin", "https://evil.example");
        MockHttpServletResponse dualOriginRes = new MockHttpServletResponse();
        runChain(enabledChain, postWithDualOrigin, dualOriginRes);
        assertThat(dualOriginRes.getStatus()).isEqualTo(403);
        assertThat(dualOriginRes.getContentAsString()).contains("ORIGIN_REJECTED");

        for (String readMethod : List.of("GET", "HEAD", "OPTIONS")) {
            MockHttpServletRequest readWithOrigin = new MockHttpServletRequest(readMethod, "/.well-known/jwks.json");
            readWithOrigin.setServletPath("/.well-known/jwks.json");
            readWithOrigin.addHeader("Host", "admin.example");
            readWithOrigin.addHeader("Origin", "https://evil.example");
            MockHttpServletResponse readRes = new MockHttpServletResponse();
            runChain(enabledChain, readWithOrigin, readRes);
            assertThat(readRes.getStatus()).as("%s discovery with Origin must pass", readMethod).isEqualTo(200);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0975")
    @Test
    void mcpBearerFilterHandlesValidExpiredInsufficientScopeAndInvalidOAuthTokensPlusPackageHelper() throws Exception {
        WebSecuritySettings webSettings = defaultWebSettings();
        McpSecurityConfiguration cfg = new McpSecurityConfiguration();

        // Package-private 2-arg helper delegates cleanly without @Bean self-invocation
        SecurityFilterChain staticOnlyChain = cfg.mcpSecurityFilterChain(webSettings, providerOf(FIXED_CLOCK));
        MockHttpServletRequest healthReq = new MockHttpServletRequest("GET", "/health");
        healthReq.setServletPath("/health");
        healthReq.addHeader("Host", "127.0.0.1");
        MockHttpServletResponse healthRes = new MockHttpServletResponse();
        runChain(staticOnlyChain, healthReq, healthRes);
        assertThat(healthRes.getStatus()).isEqualTo(200);

        // Full OAuth-enabled MCP security chain
        OAuthServerSettings enabledOAuth = new OAuthServerSettings(
            true, false, "https://mcp.example/mcp", "https://admin.example/oauth/authorize", "", null
        );
        AtomicBoolean familyActive = new AtomicBoolean(true);
        OAuthRepository stubRepo = (OAuthRepository) Proxy.newProxyInstance(
            OAuthRepository.class.getClassLoader(),
            new Class<?>[]{OAuthRepository.class},
            (_, method, _) -> {
                if ("isTokenFamilyActive".equals(method.getName())) {
                    return familyActive.get();
                }
                throw new UnsupportedOperationException(method.getName());
            }
        );
        PlatformTransactionManager noopTx = (PlatformTransactionManager) Proxy.newProxyInstance(
            PlatformTransactionManager.class.getClassLoader(),
            new Class<?>[]{PlatformTransactionManager.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "equals" -> args != null && args.length == 1 && proxy == args[0];
                case "hashCode" -> System.identityHashCode(proxy);
                case "toString" -> "NoopTransactionManager";
                default -> null;
            }
        );
        KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte[] x509 = kp.getPublic().getEncoded();
        byte[] raw32 = new byte[32];
        System.arraycopy(x509, x509.length - 32, raw32, 0, 32);
        OAuthKeyId keyId = new OAuthKeyId("k_sec_test_1");
        LoadedSigningKey signingKey = new LoadedSigningKey(
            keyId, kp.getPrivate(), kp.getPublic(), Base64.getUrlEncoder().withoutPadding().encodeToString(raw32)
        );
        OAuthServerSettings.KeyRingHolder keyRingHolder = new OAuthServerSettings.KeyRingHolder();
        keyRingHolder.publish(new OAuthKeyRingSnapshot(signingKey, Map.of(keyId.value(), signingKey)));

        OAuthAccessTokenCodec codec = new OAuthAccessTokenCodec(JsonMapper.shared());
        OAuthUriPolicy uriPolicy = new OAuthUriPolicy();
        OAuthServerRuntime runtime = new OAuthServerRuntime(
            enabledOAuth,
            new OAuthServerSettings.RuntimePolicyHolder(OAuthRuntimePolicy.defaults()),
            keyRingHolder,
            uriPolicy,
            FIXED_CLOCK,
            new SecureRandom()
        );
        OAuthTokenService tokenService = new OAuthTokenService(runtime, stubRepo, codec, _ -> {}, noopTx);
        OAuthBearerAuthenticator authenticator = new OAuthBearerAuthenticator(
            enabledOAuth, keyRingHolder, codec, tokenService, uriPolicy, FIXED_CLOCK
        );

        SecurityFilterChain chain = cfg.mcpSecurityFilterChain(
            webSettings,
            providerOf(FIXED_CLOCK),
            providerOf(enabledOAuth),
            providerOf(authenticator)
        );

        // 1. Missing Bearer discovery 401 never triggers LoginThrottle
        for (int i = 0; i < 12; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/mcp");
            req.setServletPath("/mcp");
            req.addHeader("Host", "mcp.example");
            MockHttpServletResponse res = new MockHttpServletResponse();
            runChain(chain, req, res);
            assertThat(res.getStatus()).isEqualTo(401);
            assertThat(res.getHeader("WWW-Authenticate"))
                .contains("resource_metadata=\"https://mcp.example/.well-known/oauth-protected-resource\"");
        }

        // 2. Valid Ed25519 JWT with mcp:tools scope -> 200 and SecurityContext principal = OwnerId("oauth:cli-1")
        Instant now = FIXED_CLOCK.instant();
        OAuthClientId clientId = new OAuthClientId("oc_sec_client_1");
        OAuthFamilyId familyId = OAuthFamilyId.random();
        String validJwt = codec.sign(new AccessTokenIssueRequest(
            signingKey,
            "https://mcp.example",
            "https://mcp.example/mcp",
            new AccessTokenSubject(new OwnerId("oauth:cli-1"), clientId, familyId, Set.of(OAuthScope.MCP_TOOLS)),
            now.minusSeconds(10),
            now.plusSeconds(600)
        ));
        AtomicReference<Authentication> capturedAuth = new AtomicReference<>();
        MockHttpServletRequest validReq = new MockHttpServletRequest("POST", "/mcp");
        validReq.setServletPath("/mcp");
        validReq.addHeader("Host", "mcp.example");
        validReq.addHeader("Origin", "https://admin.example");
        validReq.addHeader("Authorization", "Bearer " + validJwt);
        MockHttpServletResponse validRes = new MockHttpServletResponse();
        List<Filter> filters = chain.getFilters();
        MockFilterChain capturingTail = new MockFilterChain() {
            @Override
            public void doFilter(jakarta.servlet.@NonNull ServletRequest request, jakarta.servlet.@NonNull ServletResponse response) {
                capturedAuth.set(SecurityContextHolder.getContext().getAuthentication());
            }
        };
        invoke(filters, 0, validReq, validRes, capturingTail);
        assertThat(validRes.getStatus()).isEqualTo(200);
        assertThat(capturedAuth.get()).isNotNull();
        assertThat(capturedAuth.get().getPrincipal()).isEqualTo(new OwnerId("oauth:cli-1"));

        // 3. Expired JWT with valid signature -> 401 with error_description and excluded from LoginThrottle
        String expiredJwt = codec.sign(new AccessTokenIssueRequest(
            signingKey,
            "https://mcp.example",
            "https://mcp.example/mcp",
            new AccessTokenSubject(new OwnerId("oauth:cli-1"), clientId, familyId, Set.of(OAuthScope.MCP_TOOLS)),
            now.minusSeconds(1200),
            now.minusSeconds(60)
        ));
        MockHttpServletRequest expReq = new MockHttpServletRequest("POST", "/mcp");
        expReq.setServletPath("/mcp");
        expReq.addHeader("Host", "mcp.example");
        expReq.addHeader("Authorization", "Bearer " + expiredJwt);
        MockHttpServletResponse expRes = new MockHttpServletResponse();
        runChain(chain, expReq, expRes);
        assertThat(expRes.getStatus()).isEqualTo(401);
        assertThat(expRes.getHeader("WWW-Authenticate"))
            .contains("error=\"invalid_token\"")
            .contains("error_description=\"The access token expired\"");

        // 4. Valid JWT without mcp:tools scope -> 403 insufficient_scope
        String noScopeJwt = codec.sign(new AccessTokenIssueRequest(
            signingKey,
            "https://mcp.example",
            "https://mcp.example/mcp",
            new AccessTokenSubject(new OwnerId("oauth:cli-1"), clientId, familyId, Set.of(OAuthScope.OFFLINE_ACCESS)),
            now.minusSeconds(5),
            now.plusSeconds(600)
        ));
        MockHttpServletRequest scopeReq = new MockHttpServletRequest("POST", "/mcp");
        scopeReq.setServletPath("/mcp");
        scopeReq.addHeader("Host", "mcp.example");
        scopeReq.addHeader("Authorization", "Bearer " + noScopeJwt);
        MockHttpServletResponse scopeRes = new MockHttpServletResponse();
        runChain(chain, scopeReq, scopeRes);
        assertThat(scopeRes.getStatus()).isEqualTo(403);
        assertThat(scopeRes.getHeader("WWW-Authenticate")).contains("insufficient_scope");

        // 5. Invalid/revoked Bearer token -> 401 invalid_token, escalating to 429 Retry-After after repeated failures
        familyActive.set(false);
        int lastStatus = 0;
        MockHttpServletResponse lastRes = null;
        for (int attempt = 0; attempt < 10; attempt++) {
            MockHttpServletRequest badReq = new MockHttpServletRequest("POST", "/mcp");
            badReq.setServletPath("/mcp");
            badReq.setRemoteAddr("198.51.100.77");
            badReq.addHeader("Host", "mcp.example");
            badReq.addHeader("Authorization", "Bearer " + validJwt);
            lastRes = new MockHttpServletResponse();
            runChain(chain, badReq, lastRes);
            lastStatus = lastRes.getStatus();
            if (lastStatus == 429) {
                break;
            }
            assertThat(lastStatus).isEqualTo(401);
            assertThat(lastRes.getHeader("WWW-Authenticate")).contains("error=\"invalid_token\"");
        }
        assertThat(lastStatus).isEqualTo(429);
        assertThat(lastRes.getHeader("Retry-After")).isNotBlank();

        // 6. Malformed JSON-null JWT header/payload -> 401 invalid_token (never 500) and recorded by LoginThrottle up to 429
        int nullJwtStatus = 0;
        MockHttpServletResponse nullJwtRes = null;
        for (int attempt = 0; attempt < 10; attempt++) {
            MockHttpServletRequest nullJwtReq = new MockHttpServletRequest("POST", "/mcp");
            nullJwtReq.setServletPath("/mcp");
            nullJwtReq.setRemoteAddr("198.51.100.88");
            nullJwtReq.addHeader("Host", "mcp.example");
            nullJwtReq.addHeader("Authorization", "Bearer bnVsbA.bnVsbA.AAAA");
            nullJwtRes = new MockHttpServletResponse();
            runChain(chain, nullJwtReq, nullJwtRes);
            nullJwtStatus = nullJwtRes.getStatus();
            if (nullJwtStatus == 429) {
                break;
            }
            assertThat(nullJwtStatus).isEqualTo(401);
            assertThat(nullJwtRes.getHeader("WWW-Authenticate")).contains("error=\"invalid_token\"");
        }
        assertThat(nullJwtStatus).isEqualTo(429);
        assertThat(nullJwtRes.getHeader("Retry-After")).isNotBlank();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0976")
    @Test
    void publicAddressStaysReachableWhenOAuthIsSwitchedOffAtRuntime() throws Exception {
        WebSecuritySettings webSettings = defaultWebSettings();
        OAuthServerSettings oauth = new OAuthServerSettings(
            new OAuthServerSettings.Snapshot(
                true, true, false,
                "https://mcp.example/mcp", "https://admin.example/oauth/authorize", "https://mcp.example/mcp"
            ),
            null,
            false
        );
        OAuthServerSettings.RuntimePolicyHolder policyHolder = new OAuthServerSettings.RuntimePolicyHolder(OAuthRuntimePolicy.defaults());
        McpSecurityConfiguration cfg = new McpSecurityConfiguration();
        SecurityFilterChain oauthChain = cfg.oauthEndpointsSecurityFilterChain(webSettings, providerOf(oauth), providerOf(policyHolder));
        SecurityFilterChain mcpChain = cfg.mcpSecurityFilterChain(
            webSettings,
            providerOf(FIXED_CLOCK),
            providerOf(oauth),
            providerOf(null)
        );

        for (OAuthOperatingMode mode : List.of(OAuthOperatingMode.OFF, OAuthOperatingMode.PAUSED, OAuthOperatingMode.ON)) {
            oauth.publish(oauth.snapshot().withMode(mode));

            MockHttpServletRequest metadata = new MockHttpServletRequest("GET", "/.well-known/oauth-authorization-server");
            metadata.setServletPath("/.well-known/oauth-authorization-server");
            metadata.addHeader("Host", "mcp.example");
            MockHttpServletResponse metadataRes = new MockHttpServletResponse();
            runChain(oauthChain, metadata, metadataRes);
            assertThat(metadataRes.getStatus()).as("metadata in %s", mode).isEqualTo(mode == OAuthOperatingMode.OFF ? 404 : 200);

            MockHttpServletRequest staticToken = new MockHttpServletRequest("POST", "/mcp");
            staticToken.setServletPath("/mcp");
            staticToken.addHeader("Host", "mcp.example");
            staticToken.addHeader("Authorization", "Bearer mcp-secret-token-012345");
            MockHttpServletResponse staticRes = new MockHttpServletResponse();
            runChain(mcpChain, staticToken, staticRes);
            assertThat(staticRes.getStatus()).as("static token in %s", mode).isEqualTo(200);
        }

        // On a host that is neither the admin origin nor the public address, only static-token calls get through.
        oauth.publish(oauth.snapshot().withMode(OAuthOperatingMode.OFF));
        MockHttpServletRequest otherHostMetadata = new MockHttpServletRequest("GET", "/.well-known/oauth-authorization-server");
        otherHostMetadata.setServletPath("/.well-known/oauth-authorization-server");
        otherHostMetadata.addHeader("Host", "untrusted.example");
        MockHttpServletResponse otherMetadataRes = new MockHttpServletResponse();
        runChain(oauthChain, otherHostMetadata, otherMetadataRes);
        assertThat(otherMetadataRes.getStatus()).isEqualTo(403);
        assertThat(otherMetadataRes.getContentAsString()).contains("ORIGIN_REJECTED");

        MockHttpServletRequest otherHost = new MockHttpServletRequest("POST", "/mcp");
        otherHost.setServletPath("/mcp");
        otherHost.addHeader("Host", "untrusted.example");
        otherHost.addHeader("Authorization", "Bearer mcp-secret-token-012345");
        MockHttpServletResponse otherRes = new MockHttpServletResponse();
        runChain(mcpChain, otherHost, otherRes);
        assertThat(otherRes.getStatus()).isEqualTo(200);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0977")
    @Test
    void sessionProbeHidesPendingOAuthConsentWhenUnauthenticatedAndShowsWhenAuthenticated() {
        WebSecuritySettings webSettings = defaultWebSettings();
        BrowserSessionAdapter adapter = new BrowserSessionAdapter(FIXED_CLOCK, webSettings, null);
        String expectedHash = OAuthTokens.sha256Hex("valid-handoff-cookie");
        OAuthRecords.AuthCodeRow pendingHandoff = new OAuthRecords.AuthCodeRow(
            io.github.jaeseongs95.opermand.domain.oauth.OAuthAuthCodeId.random(),
            expectedHash,
            null,
            new OAuthClientId("oc_test_12345"),
            null,
            null,
            "https://client.example/cb",
            "state-1",
            "challenge1234567890123456789012345678901234",
            "https://mcp.example/mcp",
            "mcp:tools",
            FIXED_CLOCK.instant(),
            FIXED_CLOCK.instant().plusSeconds(300),
            null,
            null,
            null,
            null
        );
        OAuthRepository stubRepo = (OAuthRepository) Proxy.newProxyInstance(
            OAuthRepository.class.getClassLoader(),
            new Class<?>[]{OAuthRepository.class},
            (_, method, args) -> {
                if ("existsUnconsumedHandoff".equals(method.getName()) && args != null && args.length >= 1) {
                    return expectedHash.equals(args[0]);
                }
                if ("findAuthCodeByHandoffHash".equals(method.getName()) && args != null && args.length == 1) {
                    return expectedHash.equals(args[0]) ? Optional.of(pendingHandoff) : Optional.empty();
                }
                throw new UnsupportedOperationException(method.getName());
            }
        );
        OAuthServerSettings enabledOAuth = new OAuthServerSettings(
            false, true, "", "https://admin.example/oauth/authorize", "https://mcp.example/mcp", null
        );
        PlatformTransactionManager noopTx = (PlatformTransactionManager) Proxy.newProxyInstance(
            PlatformTransactionManager.class.getClassLoader(),
            new Class<?>[]{PlatformTransactionManager.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "equals" -> args != null && args.length == 1 && proxy == args[0];
                case "hashCode" -> System.identityHashCode(proxy);
                case "toString" -> "NoopTransactionManager";
                default -> null;
            }
        );
        OAuthServerRuntime consentRuntime = new OAuthServerRuntime(
            enabledOAuth,
            new OAuthServerSettings.RuntimePolicyHolder(OAuthRuntimePolicy.defaults()),
            new OAuthServerSettings.KeyRingHolder(),
            new OAuthUriPolicy(),
            FIXED_CLOCK,
            new SecureRandom()
        );
        OAuthConsentService consentService = new OAuthConsentService(
            consentRuntime,
            stubRepo,
            _ -> {},
            noopTx
        );

        SessionProbeController controller = new SessionProbeController(
            webSettings, adapter, null, null, null, null, providerOf(consentService)
        );

        // Unauthenticated request with valid handoff cookie -> must NOT leak hasPendingOAuthConsent
        MockHttpServletRequest unauthReq = new MockHttpServletRequest("GET", "/api/session");
        unauthReq.setCookies(new Cookie(OAuthHandoffCookie.HOST_COOKIE_NAME, "valid-handoff-cookie"));
        SessionProbeController.SessionProbeResponse unauthRes = controller.probe(unauthReq, null);
        assertThat(unauthRes.authenticated()).isFalse();
        assertThat(unauthRes.hasPendingOAuthConsent()).isNull();

        // Authenticated owner session with valid handoff cookie -> returns true
        MockHttpServletRequest authReq = new MockHttpServletRequest("GET", "/api/session");
        authReq.setCookies(new Cookie(OAuthHandoffCookie.HOST_COOKIE_NAME, "valid-handoff-cookie"));
        MockHttpSession session = new MockHttpSession();
        adapter.markAuthenticated(session, FIXED_CLOCK.instant());
        authReq.setSession(session);
        var auth = UsernamePasswordAuthenticationToken.authenticated(
            new AdminPrincipal.OwnerSession("owner"),
            null,
            List.of(new SimpleGrantedAuthority(BearerTokenAuthenticationProvider.ROLE_OWNER))
        );
        SessionProbeController.SessionProbeResponse authRes = controller.probe(authReq, auth);
        assertThat(authRes.authenticated()).isTrue();
        assertThat(authRes.hasPendingOAuthConsent()).isTrue();

        // Authenticated owner session on HTTPS origin with only an insecure loopback handoff cookie must ignore it
        MockHttpServletRequest tossedReq = new MockHttpServletRequest("GET", "/api/session");
        tossedReq.setCookies(new Cookie(OAuthHandoffCookie.LOOPBACK_COOKIE_NAME, "valid-handoff-cookie"));
        tossedReq.setSession(session);
        SessionProbeController.SessionProbeResponse tossedRes = controller.probe(tossedReq, auth);
        assertThat(tossedRes.authenticated()).isTrue();
        assertThat(tossedRes.hasPendingOAuthConsent()).isNull();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0978")
    @Test
    void adminBearerChainRejectsStaticOwnerTokenOnOAuthApiPaths() throws Exception {
        WebSecuritySettings webSettings = defaultWebSettings();
        AdminRouteMatchers routes = new AdminRouteMatchers();
        AdminRequestPolicy requestPolicy = new AdminRequestPolicy(webSettings);
        LoginThrottle throttle = new LoginThrottle(FIXED_CLOCK);
        SecurityRefusal refusal = new SecurityRefusal(JsonMapper.shared());
        BearerTokenAuthenticationProvider provider = noopBearerProvider(webSettings);
        SecurityFilterChain bearerChain = new AdminSecurityAssembly()
            .bearerSecurityFilterChain(routes, webSettings, provider, requestPolicy, throttle, refusal);

        for (String path : List.of("/api/oauth", "/api/oauth/control", "/api/oauth/policy", "/api/oauth/clients", "/api/oauth/keys", "/api/oauth/connections")) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", path);
            req.setServletPath(path);
            req.addHeader("Authorization", "Bearer admin-secret-token-012345");
            MockHttpServletResponse res = new MockHttpServletResponse();
            runChain(bearerChain, req, res);
            assertThat(res.getStatus()).as("static owner token must be forbidden on %s", path).isEqualTo(403);
            assertThat(res.getContentAsString()).contains("FORBIDDEN");
        }

        MockHttpServletRequest allowedReq = new MockHttpServletRequest("GET", "/api/targets");
        allowedReq.setServletPath("/api/targets");
        allowedReq.addHeader("Authorization", "Bearer admin-secret-token-012345");
        MockHttpServletResponse allowedRes = new MockHttpServletResponse();
        runChain(bearerChain, allowedReq, allowedRes);
        assertThat(allowedRes.getStatus()).isEqualTo(200);
    }

    private static WebSecuritySettings defaultWebSettings() {
        return new WebSecuritySettings(
            AdminAuthMode.TOKEN,
            SecretValue.of("mcp-secret-token-012345"),
            SecretValue.of("admin-secret-token-012345"),
            "https://admin.example",
            "", "", null, "", null,
            "Opermand", "Target", false, false, false,
            null, null, Duration.ofSeconds(900),
            Map.of(),
            Duration.ofSeconds(1800), Duration.ofSeconds(86400)
        );
    }

    private static BearerTokenAuthenticationProvider noopBearerProvider(WebSecuritySettings webSettings) {
        var deviceTokens = new io.github.jaeseongs95.opermand.app.device.DeviceTokenService(
            new io.github.jaeseongs95.opermand.app.device.DeviceTokenStore() {
                @Override public void insert(io.github.jaeseongs95.opermand.domain.device.DeviceToken token) {}
                @Override public Optional<io.github.jaeseongs95.opermand.domain.device.DeviceToken> findById(io.github.jaeseongs95.opermand.domain.device.DeviceTokenId id) { return Optional.empty(); }
                @Override public List<io.github.jaeseongs95.opermand.domain.device.DeviceTokenSummary> listAll() { return List.of(); }
                @Override public boolean appendRevocationIfAbsent(io.github.jaeseongs95.opermand.domain.device.DeviceTokenId id, Instant revokedAt, String revokedBy) { return false; }
            },
            _ -> {},
            new io.github.jaeseongs95.opermand.domain.id.Sha256Digester(),
            FIXED_CLOCK,
            new java.security.SecureRandom()
        );
        var refusalRecorder = new LoginRefusalRecorder(
            new io.github.jaeseongs95.opermand.app.audit.RefusalStreakLog() {
                @Override public void record(io.github.jaeseongs95.opermand.app.audit.RefusalStreakKind kind, String sourceKey, String subjectKey, Instant at) {}
                @Override public void closeOpen(io.github.jaeseongs95.opermand.app.audit.RefusalStreakKind kind, String sourceKey, Instant at) {}
            },
            FIXED_CLOCK
        );
        return new BearerTokenAuthenticationProvider(webSettings, deviceTokens, refusalRecorder);
    }

    private static void runChain(SecurityFilterChain chain, MockHttpServletRequest req, MockHttpServletResponse res)
        throws java.io.IOException, jakarta.servlet.ServletException {
        List<Filter> filters = chain.getFilters();
        MockFilterChain mockChain = new MockFilterChain();
        invoke(filters, 0, req, res, mockChain);
    }

    private static void invoke(List<Filter> filters, int idx, jakarta.servlet.ServletRequest req, jakarta.servlet.ServletResponse res, MockFilterChain tail) throws java.io.IOException, jakarta.servlet.ServletException {
        if (idx >= filters.size()) {
            tail.doFilter(req, res);
            return;
        }
        filters.get(idx).doFilter(req, res, (r, s) -> invoke(filters, idx + 1, r, s, tail));
    }

    private static <T> ObjectProvider<T> providerOf(T value) {
        return new ObjectProvider<>() {
            @Override
            public @NonNull T getObject(Object @NonNull ... args) throws BeansException {
                return value;
            }

            @Override
            public T getIfAvailable() throws BeansException {
                return value;
            }

            @Override
            public @NonNull T getIfAvailable(@NonNull Supplier<T> defaultSupplier) throws BeansException {
                return value != null ? value : defaultSupplier.get();
            }

            @Override
            public T getIfUnique() throws BeansException {
                return value;
            }

            @Override
            public @NonNull T getObject() throws BeansException {
                return value;
            }
        };
    }
}
