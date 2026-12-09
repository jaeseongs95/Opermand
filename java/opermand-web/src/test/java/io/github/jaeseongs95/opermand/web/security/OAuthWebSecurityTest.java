package io.github.jaeseongs95.opermand.web.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Proxy;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

import jakarta.servlet.Filter;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.web.SecurityFilterChain;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.oauth.OAuthAccessTokenCodec;
import io.github.jaeseongs95.opermand.app.oauth.OAuthConsentService;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRepository;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRuntimePolicy;
import io.github.jaeseongs95.opermand.app.oauth.OAuthServerRuntime;
import io.github.jaeseongs95.opermand.app.oauth.OAuthServerSettings;
import io.github.jaeseongs95.opermand.app.oauth.OAuthTokenService;
import io.github.jaeseongs95.opermand.app.oauth.OAuthTokens;
import org.springframework.transaction.PlatformTransactionManager;
import io.github.jaeseongs95.opermand.app.oauth.OAuthUriPolicy;
import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthClientId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthScope;

class OAuthWebSecurityTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-09T12:00:00Z"), ZoneOffset.UTC);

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
    }

    @Test
    void oauthEndpointsFailClosedWith404WhenDisabled() throws Exception {
        WebSecuritySettings webSettings = defaultWebSettings();
        OAuthServerSettings disabledOAuth = OAuthServerSettings.disabled();
        OAuthServerSettings.RuntimePolicyHolder policyHolder = new OAuthServerSettings.RuntimePolicyHolder(OAuthRuntimePolicy.defaults());

        McpSecurityConfiguration cfg = new McpSecurityConfiguration();
        SecurityFilterChain chain = cfg.oauthEndpointsSecurityFilterChain(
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
            runChain(chain, req, res);
            assertThat(res.getStatus()).as("Disabled OAuth must 404 on %s", path).isEqualTo(404);
        }
    }

    @Test
    void oauthPostEndpointsRejectBrowserOriginHeader() throws Exception {
        WebSecuritySettings webSettings = defaultWebSettings();
        OAuthServerSettings enabledOAuth = new OAuthServerSettings(
            true, false, "https://mcp.example/mcp", "https://admin.example/oauth/authorize", "", null
        );
        OAuthServerSettings.RuntimePolicyHolder policyHolder = new OAuthServerSettings.RuntimePolicyHolder(OAuthRuntimePolicy.defaults());

        McpSecurityConfiguration cfg = new McpSecurityConfiguration();
        SecurityFilterChain chain = cfg.oauthEndpointsSecurityFilterChain(
            webSettings,
            providerOf(enabledOAuth),
            providerOf(policyHolder)
        );

        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/oauth/token");
        req.setServletPath("/oauth/token");
        req.addHeader("Host", "mcp.example");
        req.addHeader("Origin", "https://evil.example");
        MockHttpServletResponse res = new MockHttpServletResponse();
        runChain(chain, req, res);
        assertThat(res.getStatus()).isEqualTo(403);
        assertThat(res.getContentAsString()).contains("ORIGIN_REJECTED");
    }

    @Test
    void mcpMissingBearerDiscovery401DoesNotTriggerLoginThrottle() throws Exception {
        WebSecuritySettings webSettings = defaultWebSettings();
        OAuthServerSettings enabledOAuth = new OAuthServerSettings(
            true, false, "https://mcp.example/mcp", "https://admin.example/oauth/authorize", "", null
        );
        OAuthRepository noopRepo = (OAuthRepository) Proxy.newProxyInstance(
            OAuthRepository.class.getClassLoader(),
            new Class<?>[]{OAuthRepository.class},
            (proxy, method, args) -> { throw new UnsupportedOperationException(method.getName()); }
        );
        PlatformTransactionManager noopTx = (PlatformTransactionManager) Proxy.newProxyInstance(
            PlatformTransactionManager.class.getClassLoader(),
            new Class<?>[]{PlatformTransactionManager.class},
            (proxy, method, args) -> null
        );
        OAuthServerSettings.KeyRingHolder keyRingHolder = new OAuthServerSettings.KeyRingHolder();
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
        OAuthTokenService tokenService = new OAuthTokenService(
            runtime,
            noopRepo,
            codec,
            (event) -> {},
            noopTx
        );
        OAuthBearerAuthenticator authenticator = new OAuthBearerAuthenticator(
            enabledOAuth,
            keyRingHolder,
            codec,
            tokenService,
            uriPolicy,
            FIXED_CLOCK
        );

        McpSecurityConfiguration cfg = new McpSecurityConfiguration();
        SecurityFilterChain chain = cfg.mcpSecurityFilterChain(
            webSettings,
            providerOf(FIXED_CLOCK),
            providerOf(enabledOAuth),
            providerOf(authenticator)
        );

        for (int i = 0; i < 15; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/mcp");
            req.setServletPath("/mcp");
            req.addHeader("Host", "mcp.example");
            MockHttpServletResponse res = new MockHttpServletResponse();
            runChain(chain, req, res);
            assertThat(res.getStatus()).as("Attempt %d must remain 401 (never 429)", i).isEqualTo(401);
            assertThat(res.getHeader("WWW-Authenticate"))
                .contains("resource_metadata=\"https://mcp.example/.well-known/oauth-protected-resource\"");
        }
    }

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
            (proxy, method, args) -> {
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
            (proxy, method, args) -> null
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

    private static void runChain(SecurityFilterChain chain, MockHttpServletRequest req, MockHttpServletResponse res) throws Exception {
        List<Filter> filters = chain.getFilters();
        MockFilterChain mockChain = new MockFilterChain();
        invoke(filters, 0, req, res, mockChain);
    }

    private static void invoke(List<Filter> filters, int idx, MockHttpServletRequest req, MockHttpServletResponse res, MockFilterChain tail) throws java.io.IOException, jakarta.servlet.ServletException {
        if (idx >= filters.size()) {
            tail.doFilter(req, res);
            return;
        }
        filters.get(idx).doFilter(req, res, (r, s) -> invoke(filters, idx + 1, (MockHttpServletRequest) r, (MockHttpServletResponse) s, tail));
    }

    private static <T> ObjectProvider<T> providerOf(T value) {
        return new ObjectProvider<>() {
            @Override
            public T getObject(Object... args) throws BeansException {
                return value;
            }

            @Override
            public T getIfAvailable() throws BeansException {
                return value;
            }

            @Override
            public T getIfAvailable(Supplier<T> defaultSupplier) throws BeansException {
                return value != null ? value : defaultSupplier.get();
            }

            @Override
            public T getIfUnique() throws BeansException {
                return value;
            }

            @Override
            public T getObject() throws BeansException {
                return value;
            }
        };
    }
}
