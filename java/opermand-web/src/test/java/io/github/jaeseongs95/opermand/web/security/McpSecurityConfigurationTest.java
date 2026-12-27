package io.github.jaeseongs95.opermand.web.security;

import io.github.jaeseongs95.opermand.domain.auth.AdminAuthMode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import jakarta.servlet.Filter;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import io.github.jaeseongs95.opermand.app.oauth.OAuthServerSettings;
import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Security boundary tests for {@link McpSecurityConfiguration}'s Host/Origin DNS-rebinding defenses,
 * IPv6 literal parsing, port validation, and configured admin origin matching.
 */
@VeridgerKind("SEC")
class McpSecurityConfigurationTest {

    private static final String MCP_TOKEN = "mcp-secret-token-12345678";
    private static final String ADMIN_TOKEN = "admin-secret-token-123456";
    private static final String ADMIN_ORIGIN = "https://admin.opermand.test";
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-01T00:00:00Z"), ZoneOffset.UTC);

    @VeridgerCase("SSH_PORTAL-TC-SEC-0316")
    @ParameterizedTest
    @DisplayName("permits loopback IPv4/IPv6/localhost and configured admin origin hosts with valid optional ports")
    @ValueSource(strings = {
        "localhost",
        "localhost:39124",
        "127.0.0.1",
        "127.0.0.1:39124",
        "[::1]",
        "[::1]:39124",
        "admin.opermand.test",
        "admin.opermand.test:443"
    })
    void permitsLoopbackAndConfiguredOriginHosts(String hostHeader) throws Exception {
        Filter filter = mcpFilter(ADMIN_ORIGIN);
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/health");
        req.setServletPath("/health");
        req.addHeader(HttpHeaders.HOST, hostHeader);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, resp, chain);

        assertThat(chain.getRequest()).isNotNull();
        assertThat(resp.getStatus()).isEqualTo(200);
        assertThat(resp.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(resp.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0317")
    @ParameterizedTest
    @DisplayName("rejects malformed Host headers, credentials, path separators, whitespace, and invalid IPv6 or port suffixes with 403 ORIGIN_REJECTED")
    @ValueSource(strings = {
        "   ",
        "user@localhost",
        "localhost/evil",
        "localhost\\evil",
        "local host",
        "[::1",
        "[]",
        "[::1]extra",
        "[::1]:",
        "[::1]:80a",
        "[::1]:-1",
        "127.0.0.1:80:90",
        "127.0.0.1:",
        "127.0.0.1:0",
        "127.0.0.1:080",
        "127.0.0.1:65536",
        "127.0.0.1:999999999999",
        "[::1]:0",
        "[::1]:65536",
        "127.0.0.1:abc",
        "127.0.0.1:-1",
        "evil.example",
        "evil.example:39124"
    })
    void rejectsMalformedOrDisallowedHostHeaders(String hostHeader) throws Exception {
        Filter filter = mcpFilter(ADMIN_ORIGIN);
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/health");
        req.setServletPath("/health");
        req.addHeader(HttpHeaders.HOST, hostHeader);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, resp, chain);

        assertThat(chain.getRequest()).isNull();
        assertThat(resp.getStatus()).isEqualTo(403);
        assertThat(resp.getContentAsString()).isEqualTo("{\"code\":\"ORIGIN_REJECTED\"}");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0318")
    @Test
    @DisplayName("validates Origin header against configured adminOrigin and rejects Origin when adminOrigin is empty")
    void validatesOriginAgainstConfiguredAdminOrigin() throws Exception {
        Filter withOrigin = mcpFilter(ADMIN_ORIGIN);
        MockHttpServletRequest matching = new MockHttpServletRequest("GET", "/health");
        matching.setServletPath("/health");
        matching.addHeader(HttpHeaders.HOST, "admin.opermand.test:443");
        matching.addHeader(HttpHeaders.ORIGIN, ADMIN_ORIGIN);
        MockFilterChain matchingChain = new MockFilterChain();
        withOrigin.doFilter(matching, new MockHttpServletResponse(), matchingChain);
        assertThat(matchingChain.getRequest()).isNotNull();

        Filter withoutOrigin = mcpFilter("");
        MockHttpServletRequest originWithEmptyConfig = new MockHttpServletRequest("GET", "/health");
        originWithEmptyConfig.setServletPath("/health");
        originWithEmptyConfig.addHeader(HttpHeaders.HOST, "localhost");
        originWithEmptyConfig.addHeader(HttpHeaders.ORIGIN, ADMIN_ORIGIN);
        MockHttpServletResponse emptyConfigResp = new MockHttpServletResponse();
        MockFilterChain emptyConfigChain = new MockFilterChain();
        withoutOrigin.doFilter(originWithEmptyConfig, emptyConfigResp, emptyConfigChain);
        assertThat(emptyConfigChain.getRequest()).isNull();
        assertThat(emptyConfigResp.getStatus()).isEqualTo(403);
        assertThat(emptyConfigResp.getContentAsString()).isEqualTo("{\"code\":\"ORIGIN_REJECTED\"}");
        assertThat(emptyConfigResp.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(emptyConfigResp.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");

        MockHttpServletRequest nonLoopbackWithoutOrigin = new MockHttpServletRequest("GET", "/health");
        nonLoopbackWithoutOrigin.setServletPath("/health");
        nonLoopbackWithoutOrigin.addHeader(HttpHeaders.HOST, "admin.opermand.test");
        MockHttpServletResponse nonLoopbackResp = new MockHttpServletResponse();
        MockFilterChain nonLoopbackChain = new MockFilterChain();
        withoutOrigin.doFilter(nonLoopbackWithoutOrigin, nonLoopbackResp, nonLoopbackChain);
        assertThat(nonLoopbackChain.getRequest()).isNull();
        assertThat(nonLoopbackResp.getStatus()).isEqualTo(403);
        assertThat(nonLoopbackResp.getContentAsString()).isEqualTo("{\"code\":\"ORIGIN_REJECTED\"}");
        assertThat(nonLoopbackResp.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(nonLoopbackResp.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0319")
    @Test
    @DisplayName("accepts a valid static MCP token on unlisted Host without disallowed Origin, while rejecting disallowed Origin even with valid static token")
    void staticTokenCallersKeepWorkingOnOtherHosts() throws Exception {
        Filter filter = mcpFilter(ADMIN_ORIGIN);

        MockHttpServletRequest proxied = new MockHttpServletRequest("POST", "/mcp");
        proxied.setServletPath("/mcp");
        proxied.addHeader(HttpHeaders.HOST, "mcp.public.test");
        proxied.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + MCP_TOKEN);
        MockFilterChain proxiedChain = new MockFilterChain();
        filter.doFilter(proxied, new MockHttpServletResponse(), proxiedChain);
        assertThat(proxiedChain.getRequest()).isNotNull();

        MockHttpServletRequest allowedOriginClient = new MockHttpServletRequest("POST", "/mcp");
        allowedOriginClient.setServletPath("/mcp");
        allowedOriginClient.addHeader(HttpHeaders.HOST, "mcp.public.test");
        allowedOriginClient.addHeader(HttpHeaders.ORIGIN, ADMIN_ORIGIN);
        allowedOriginClient.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + MCP_TOKEN);
        MockFilterChain allowedOriginChain = new MockFilterChain();
        filter.doFilter(allowedOriginClient, new MockHttpServletResponse(), allowedOriginChain);
        assertThat(allowedOriginChain.getRequest()).isNotNull();

        MockHttpServletRequest browserClient = new MockHttpServletRequest("POST", "/mcp");
        browserClient.setServletPath("/mcp");
        browserClient.addHeader(HttpHeaders.HOST, "mcp.public.test");
        browserClient.addHeader(HttpHeaders.ORIGIN, "https://inspector.example");
        browserClient.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + MCP_TOKEN);
        MockHttpServletResponse browserResp = new MockHttpServletResponse();
        MockFilterChain browserChain = new MockFilterChain();
        filter.doFilter(browserClient, browserResp, browserChain);
        assertThat(browserChain.getRequest()).isNull();
        assertThat(browserResp.getStatus()).isEqualTo(403);
        assertThat(browserResp.getContentAsString()).isEqualTo("{\"code\":\"ORIGIN_REJECTED\"}");

        MockHttpServletRequest wrongToken = new MockHttpServletRequest("POST", "/mcp");
        wrongToken.setServletPath("/mcp");
        wrongToken.addHeader(HttpHeaders.HOST, "mcp.public.test");
        wrongToken.addHeader(HttpHeaders.AUTHORIZATION, "Bearer wrong-token-0000000000");
        MockHttpServletResponse wrongResp = new MockHttpServletResponse();
        MockFilterChain wrongChain = new MockFilterChain();
        filter.doFilter(wrongToken, wrongResp, wrongChain);
        assertThat(wrongChain.getRequest()).isNull();
        assertThat(wrongResp.getStatus()).isEqualTo(403);
        assertThat(wrongResp.getContentAsString()).isEqualTo("{\"code\":\"ORIGIN_REJECTED\"}");

        MockHttpServletRequest health = new MockHttpServletRequest("GET", "/health");
        health.setServletPath("/health");
        health.addHeader(HttpHeaders.HOST, "mcp.public.test");
        MockHttpServletResponse healthResp = new MockHttpServletResponse();
        MockFilterChain healthChain = new MockFilterChain();
        filter.doFilter(health, healthResp, healthChain);
        assertThat(healthChain.getRequest()).isNull();
        assertThat(healthResp.getStatus()).isEqualTo(403);
        assertThat(healthResp.getContentAsString()).isEqualTo("{\"code\":\"ORIGIN_REJECTED\"}");
        assertThat(healthResp.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(healthResp.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0320")
    @Test
    @DisplayName("isolates unlisted-host auth failures from allowed-host MCP callers on the same source address")
    void unlistedHostAuthFailuresDoNotLockOutAllowedHostCallers() throws Exception {
        Filter filter = mcpFilter(ADMIN_ORIGIN);
        boolean sawThrottleOnUnlisted = false;
        for (int i = 0; i < 11; i++) {
            MockHttpServletRequest rebindReq = new MockHttpServletRequest("POST", "/mcp");
            rebindReq.setServletPath("/mcp");
            rebindReq.setRemoteAddr("127.0.0.1");
            rebindReq.addHeader(HttpHeaders.HOST, "rebind.evil.example:39124");
            rebindReq.addHeader(HttpHeaders.AUTHORIZATION, "Bearer dummy-invalid-token-000");
            MockHttpServletResponse rebindResp = new MockHttpServletResponse();
            MockFilterChain rebindChain = new MockFilterChain();
            filter.doFilter(rebindReq, rebindResp, rebindChain);
            assertThat(rebindChain.getRequest()).isNull();
            assertThat(rebindResp.getStatus()).isIn(403, 429);
            if (rebindResp.getStatus() == 429) {
                sawThrottleOnUnlisted = true;
            }
        }
        assertThat(sawThrottleOnUnlisted).isTrue();

        MockHttpServletRequest validLocal = new MockHttpServletRequest("POST", "/mcp");
        validLocal.setServletPath("/mcp");
        validLocal.setRemoteAddr("127.0.0.1");
        validLocal.addHeader(HttpHeaders.HOST, "127.0.0.1:39124");
        validLocal.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + MCP_TOKEN);
        MockHttpServletResponse validResp = new MockHttpServletResponse();
        MockFilterChain validChain = new MockFilterChain();
        filter.doFilter(validLocal, validResp, validChain);
        assertThat(validResp.getStatus()).isEqualTo(200);
        assertThat(validChain.getRequest()).isNotNull();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0321")
    @Test
    @DisplayName("does not throttle unauthenticated or cross-site requests when OAuth is off so valid local callers stay reachable")
    void unauthenticatedAndCrossSiteFloodsDoNotLockOutValidMcpCallers() throws Exception {
        Filter filter = mcpFilter(ADMIN_ORIGIN);

        for (int i = 0; i < 11; i++) {
            MockHttpServletRequest crossSite = new MockHttpServletRequest("POST", "/mcp");
            crossSite.setServletPath("/mcp");
            crossSite.setRemoteAddr("127.0.0.1");
            crossSite.addHeader(HttpHeaders.HOST, "127.0.0.1:39124");
            crossSite.addHeader("Sec-Fetch-Site", "cross-site");
            MockHttpServletResponse resp = new MockHttpServletResponse();
            MockFilterChain crossChain = new MockFilterChain();
            filter.doFilter(crossSite, resp, crossChain);
            assertThat(crossChain.getRequest()).isNull();
            assertThat(resp.getStatus()).isEqualTo(403);
            assertThat(resp.getContentAsString()).isEqualTo("{\"code\":\"ORIGIN_REJECTED\"}");
            assertThat(resp.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
            assertThat(resp.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        }

        for (int i = 0; i < 11; i++) {
            MockHttpServletRequest noAuth = new MockHttpServletRequest("POST", "/mcp");
            noAuth.setServletPath("/mcp");
            noAuth.setRemoteAddr("127.0.0.1");
            noAuth.addHeader(HttpHeaders.HOST, "127.0.0.1:39124");
            MockHttpServletResponse resp = new MockHttpServletResponse();
            MockFilterChain noAuthChain = new MockFilterChain();
            filter.doFilter(noAuth, resp, noAuthChain);
            assertThat(noAuthChain.getRequest()).isNull();
            assertThat(resp.getStatus()).isEqualTo(401);
            assertThat(resp.getContentAsString()).isEmpty();
            assertThat(resp.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
            assertThat(resp.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        }

        MockHttpServletRequest validLocal = new MockHttpServletRequest("POST", "/mcp");
        validLocal.setServletPath("/mcp");
        validLocal.setRemoteAddr("127.0.0.1");
        validLocal.addHeader(HttpHeaders.HOST, "127.0.0.1:39124");
        validLocal.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + MCP_TOKEN);
        MockHttpServletResponse validResp = new MockHttpServletResponse();
        MockFilterChain validChain = new MockFilterChain();
        filter.doFilter(validLocal, validResp, validChain);
        assertThat(validResp.getStatus()).isEqualTo(200);
        assertThat(validChain.getRequest()).isNotNull();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0322")
    @Test
    @DisplayName("rejects disallowed Origin and cross-site Sec-Fetch-Site even with valid static MCP token without recording throttle failures")
    void disallowedOriginOrCrossSiteFetchWithValidStaticTokenIsRejectedWithoutThrottling() throws Exception {
        Filter filter = mcpFilter(ADMIN_ORIGIN);

        for (int i = 0; i < 11; i++) {
            MockHttpServletRequest badOrigin = new MockHttpServletRequest("POST", "/mcp");
            badOrigin.setServletPath("/mcp");
            badOrigin.setRemoteAddr("127.0.0.1");
            badOrigin.addHeader(HttpHeaders.HOST, "127.0.0.1:39124");
            badOrigin.addHeader(HttpHeaders.ORIGIN, "https://evil.example");
            badOrigin.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + MCP_TOKEN);
            MockHttpServletResponse resp = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();
            filter.doFilter(badOrigin, resp, chain);
            assertThat(chain.getRequest()).isNull();
            assertThat(resp.getStatus()).isEqualTo(403);
            assertThat(resp.getContentAsString()).isEqualTo("{\"code\":\"ORIGIN_REJECTED\"}");
        }

        MockHttpServletRequest crossSiteWithToken = new MockHttpServletRequest("POST", "/mcp");
        crossSiteWithToken.setServletPath("/mcp");
        crossSiteWithToken.setRemoteAddr("127.0.0.1");
        crossSiteWithToken.addHeader(HttpHeaders.HOST, "127.0.0.1:39124");
        crossSiteWithToken.addHeader("Sec-Fetch-Site", "cross-site");
        crossSiteWithToken.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + MCP_TOKEN);
        MockHttpServletResponse crossResp = new MockHttpServletResponse();
        MockFilterChain crossChain = new MockFilterChain();
        filter.doFilter(crossSiteWithToken, crossResp, crossChain);
        assertThat(crossChain.getRequest()).isNull();
        assertThat(crossResp.getStatus()).isEqualTo(403);
        assertThat(crossResp.getContentAsString()).isEqualTo("{\"code\":\"ORIGIN_REJECTED\"}");

        MockHttpServletRequest sameOriginWithToken = mcpPostRequest();
        sameOriginWithToken.addHeader("Sec-Fetch-Site", "same-origin");
        MockHttpServletResponse okResp = new MockHttpServletResponse();
        MockFilterChain okChain = new MockFilterChain();
        filter.doFilter(sameOriginWithToken, okResp, okChain);
        assertThat(okResp.getStatus()).isEqualTo(200);
        assertThat(okChain.getRequest()).isNotNull();

        MockHttpServletRequest dualOriginWithToken = mcpPostRequest();
        dualOriginWithToken.addHeader(HttpHeaders.ORIGIN, ADMIN_ORIGIN);
        dualOriginWithToken.addHeader(HttpHeaders.ORIGIN, "https://evil.example");
        MockHttpServletResponse dualOriginResp = new MockHttpServletResponse();
        MockFilterChain dualOriginChain = new MockFilterChain();
        filter.doFilter(dualOriginWithToken, dualOriginResp, dualOriginChain);
        assertThat(dualOriginChain.getRequest()).isNull();
        assertThat(dualOriginResp.getStatus()).isEqualTo(403);
        assertThat(dualOriginResp.getContentAsString()).isEqualTo("{\"code\":\"ORIGIN_REJECTED\"}");

        MockHttpServletRequest commaOriginWithToken = mcpPostRequest();
        commaOriginWithToken.addHeader(HttpHeaders.ORIGIN, ADMIN_ORIGIN + ", https://evil.example");
        MockHttpServletResponse commaOriginResp = new MockHttpServletResponse();
        MockFilterChain commaOriginChain = new MockFilterChain();
        filter.doFilter(commaOriginWithToken, commaOriginResp, commaOriginChain);
        assertThat(commaOriginChain.getRequest()).isNull();
        assertThat(commaOriginResp.getStatus()).isEqualTo(403);
        assertThat(commaOriginResp.getContentAsString()).isEqualTo("{\"code\":\"ORIGIN_REJECTED\"}");

        MockHttpServletRequest dualSecFetch = mcpPostRequest();
        dualSecFetch.addHeader("Sec-Fetch-Site", "same-origin");
        dualSecFetch.addHeader("Sec-Fetch-Site", "cross-site");
        MockHttpServletResponse dualSecFetchResp = new MockHttpServletResponse();
        MockFilterChain dualSecFetchChain = new MockFilterChain();
        filter.doFilter(dualSecFetch, dualSecFetchResp, dualSecFetchChain);
        assertThat(dualSecFetchChain.getRequest()).isNull();
        assertThat(dualSecFetchResp.getStatus()).isEqualTo(403);
        assertThat(dualSecFetchResp.getContentAsString()).isEqualTo("{\"code\":\"ORIGIN_REJECTED\"}");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0323")
    @ParameterizedTest
    @DisplayName("permits single valid non-cross-site Sec-Fetch-Site tokens on /health and /mcp")
    @ValueSource(strings = {"same-origin", "same-site", "none", "SAME-ORIGIN", " same-site "})
    void permitsAllowedSecFetchSiteTokens(String secFetchSite) throws Exception {
        Filter filter = mcpFilter(ADMIN_ORIGIN);

        MockHttpServletRequest healthReq = new MockHttpServletRequest("GET", "/health");
        healthReq.setServletPath("/health");
        healthReq.addHeader(HttpHeaders.HOST, "127.0.0.1:39124");
        healthReq.addHeader("Sec-Fetch-Site", secFetchSite);
        MockHttpServletResponse healthResp = new MockHttpServletResponse();
        MockFilterChain healthChain = new MockFilterChain();
        filter.doFilter(healthReq, healthResp, healthChain);
        assertThat(healthResp.getStatus()).isEqualTo(200);
        assertThat(healthChain.getRequest()).isNotNull();

        MockHttpServletRequest mcpReq = new MockHttpServletRequest("POST", "/mcp");
        mcpReq.setServletPath("/mcp");
        mcpReq.addHeader(HttpHeaders.HOST, "127.0.0.1:39124");
        mcpReq.addHeader("Sec-Fetch-Site", secFetchSite);
        mcpReq.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + MCP_TOKEN);
        MockHttpServletResponse mcpResp = new MockHttpServletResponse();
        MockFilterChain mcpChain = new MockFilterChain();
        filter.doFilter(mcpReq, mcpResp, mcpChain);
        assertThat(mcpResp.getStatus()).isEqualTo(200);
        assertThat(mcpChain.getRequest()).isNotNull();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0324")
    @ParameterizedTest
    @DisplayName("rejects comma-combined, blank, whitespace-containing, control-char, or unknown Sec-Fetch-Site values with 403 ORIGIN_REJECTED")
    @ValueSource(strings = {
        "cross-site",
        "same-origin, cross-site",
        "cross-site, same-origin",
        "",
        "   ",
        "same-origin cross-site",
        "unknown",
        "\u0000same-origin",
        "same-origin\n"
    })
    void rejectsMalformedOrCombinedSecFetchSiteHeaderValues(String secFetchSite) throws Exception {
        Filter filter = mcpFilter(ADMIN_ORIGIN);

        MockHttpServletRequest healthReq = new MockHttpServletRequest("GET", "/health");
        healthReq.setServletPath("/health");
        healthReq.addHeader(HttpHeaders.HOST, "127.0.0.1:39124");
        healthReq.addHeader("Sec-Fetch-Site", secFetchSite);
        MockHttpServletResponse healthResp = new MockHttpServletResponse();
        MockFilterChain healthChain = new MockFilterChain();
        filter.doFilter(healthReq, healthResp, healthChain);
        assertThat(healthChain.getRequest()).isNull();
        assertThat(healthResp.getStatus()).isEqualTo(403);
        assertThat(healthResp.getContentAsString()).isEqualTo("{\"code\":\"ORIGIN_REJECTED\"}");

        MockHttpServletRequest mcpReq = new MockHttpServletRequest("POST", "/mcp");
        mcpReq.setServletPath("/mcp");
        mcpReq.addHeader(HttpHeaders.HOST, "127.0.0.1:39124");
        mcpReq.addHeader("Sec-Fetch-Site", secFetchSite);
        mcpReq.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + MCP_TOKEN);
        MockHttpServletResponse mcpResp = new MockHttpServletResponse();
        MockFilterChain mcpChain = new MockFilterChain();
        filter.doFilter(mcpReq, mcpResp, mcpChain);
        assertThat(mcpChain.getRequest()).isNull();
        assertThat(mcpResp.getStatus()).isEqualTo(403);
        assertThat(mcpResp.getContentAsString()).isEqualTo("{\"code\":\"ORIGIN_REJECTED\"}");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0325")
    @Test
    @DisplayName("validates Sec-Fetch-Site, Host, and Authorization headers fail-closed on duplicate headers and null enumeration fallbacks")
    void validatesMultiHeaderEnumerationAndNullEnumerationFallbacks() throws Exception {
        Filter filter = mcpFilter(ADMIN_ORIGIN);

        // Sec-Fetch-Site: getHeaders returns null fallback validates combined value and allows valid/absent value
        MockHttpServletRequest baseSecFetch = new MockHttpServletRequest("GET", "/health");
        baseSecFetch.setServletPath("/health");
        baseSecFetch.addHeader(HttpHeaders.HOST, "127.0.0.1:39124");
        HttpServletRequest nullEnumBadSecFetch = withNullHeaderEnumeration(baseSecFetch, "Sec-Fetch-Site", "same-origin, cross-site");
        MockHttpServletResponse badFallbackResp = new MockHttpServletResponse();
        MockFilterChain badFallbackChain = new MockFilterChain();
        filter.doFilter(nullEnumBadSecFetch, badFallbackResp, badFallbackChain);
        assertThat(badFallbackChain.getRequest()).isNull();
        assertThat(badFallbackResp.getStatus()).isEqualTo(403);
        assertThat(badFallbackResp.getContentAsString()).isEqualTo("{\"code\":\"ORIGIN_REJECTED\"}");

        HttpServletRequest nullEnumGoodSecFetch = withNullHeaderEnumeration(baseSecFetch, "Sec-Fetch-Site", "same-origin");
        MockFilterChain goodFallbackChain = new MockFilterChain();
        filter.doFilter(nullEnumGoodSecFetch, new MockHttpServletResponse(), goodFallbackChain);
        assertThat(goodFallbackChain.getRequest()).isNotNull();

        HttpServletRequest nullEnumAbsentSecFetch = withNullHeaderEnumeration(baseSecFetch, "Sec-Fetch-Site", null);
        MockFilterChain absentFallbackChain = new MockFilterChain();
        filter.doFilter(nullEnumAbsentSecFetch, new MockHttpServletResponse(), absentFallbackChain);
        assertThat(absentFallbackChain.getRequest()).isNotNull();

        HttpServletRequest singleNullElemSecFetch = withSingleNullHeaderElement(baseSecFetch, "Sec-Fetch-Site");
        MockHttpServletResponse singleNullSecResp = new MockHttpServletResponse();
        MockFilterChain singleNullSecChain = new MockFilterChain();
        filter.doFilter(singleNullElemSecFetch, singleNullSecResp, singleNullSecChain);
        assertThat(singleNullSecChain.getRequest()).isNull();
        assertThat(singleNullSecResp.getStatus()).isEqualTo(403);
        assertThat(singleNullSecResp.getContentAsString()).isEqualTo("{\"code\":\"ORIGIN_REJECTED\"}");

        // Duplicate Host headers (both distinct and identical) and comma-combined Host are rejected fail-closed
        MockHttpServletRequest dupHostReq = new MockHttpServletRequest("GET", "/health");
        dupHostReq.setServletPath("/health");
        dupHostReq.addHeader(HttpHeaders.HOST, "localhost");
        dupHostReq.addHeader(HttpHeaders.HOST, "evil.example");
        MockHttpServletResponse dupHostResp = new MockHttpServletResponse();
        MockFilterChain dupHostChain = new MockFilterChain();
        filter.doFilter(dupHostReq, dupHostResp, dupHostChain);
        assertThat(dupHostChain.getRequest()).isNull();
        assertThat(dupHostResp.getStatus()).isEqualTo(403);
        assertThat(dupHostResp.getContentAsString()).isEqualTo("{\"code\":\"ORIGIN_REJECTED\"}");

        MockHttpServletRequest dupIdenticalHostReq = new MockHttpServletRequest("GET", "/health");
        dupIdenticalHostReq.setServletPath("/health");
        dupIdenticalHostReq.addHeader(HttpHeaders.HOST, "localhost");
        dupIdenticalHostReq.addHeader(HttpHeaders.HOST, "localhost");
        MockHttpServletResponse dupIdenticalHostResp = new MockHttpServletResponse();
        filter.doFilter(dupIdenticalHostReq, dupIdenticalHostResp, new MockFilterChain());
        assertThat(dupIdenticalHostResp.getStatus()).isEqualTo(403);
        assertThat(dupIdenticalHostResp.getContentAsString()).isEqualTo("{\"code\":\"ORIGIN_REJECTED\"}");

        MockHttpServletRequest commaHostReq = new MockHttpServletRequest("GET", "/health");
        commaHostReq.setServletPath("/health");
        commaHostReq.addHeader(HttpHeaders.HOST, "localhost,evil.example");
        MockHttpServletResponse commaHostResp = new MockHttpServletResponse();
        filter.doFilter(commaHostReq, commaHostResp, new MockFilterChain());
        assertThat(commaHostResp.getStatus()).isEqualTo(403);
        assertThat(commaHostResp.getContentAsString()).isEqualTo("{\"code\":\"ORIGIN_REJECTED\"}");

        MockHttpServletRequest baseHostReq = new MockHttpServletRequest("GET", "/health");
        baseHostReq.setServletPath("/health");
        baseHostReq.setServerName("localhost");
        HttpServletRequest nullEnumHost = withNullHeaderEnumeration(baseHostReq, HttpHeaders.HOST, "127.0.0.1:39124");
        MockFilterChain nullEnumHostChain = new MockFilterChain();
        filter.doFilter(nullEnumHost, new MockHttpServletResponse(), nullEnumHostChain);
        assertThat(nullEnumHostChain.getRequest()).isNotNull();

        HttpServletRequest nullEnumAbsentHost = withNullHeaderEnumeration(baseHostReq, HttpHeaders.HOST, null);
        MockFilterChain nullEnumAbsentHostChain = new MockFilterChain();
        filter.doFilter(nullEnumAbsentHost, new MockHttpServletResponse(), nullEnumAbsentHostChain);
        assertThat(nullEnumAbsentHostChain.getRequest()).isNotNull();

        HttpServletRequest singleNullHost = withSingleNullHeaderElement(baseHostReq, HttpHeaders.HOST);
        MockHttpServletResponse singleNullHostResp = new MockHttpServletResponse();
        MockFilterChain singleNullHostChain = new MockFilterChain();
        filter.doFilter(singleNullHost, singleNullHostResp, singleNullHostChain);
        assertThat(singleNullHostChain.getRequest()).isNull();
        assertThat(singleNullHostResp.getStatus()).isEqualTo(403);
        assertThat(singleNullHostResp.getContentAsString()).isEqualTo("{\"code\":\"ORIGIN_REJECTED\"}");
        assertThat(singleNullHostResp.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(singleNullHostResp.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");

        // Duplicate Authorization headers on /mcp are rejected fail-closed with 401
        MockHttpServletRequest dupAuthReq = new MockHttpServletRequest("POST", "/mcp");
        dupAuthReq.setServletPath("/mcp");
        dupAuthReq.addHeader(HttpHeaders.HOST, "127.0.0.1:39124");
        dupAuthReq.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + MCP_TOKEN);
        dupAuthReq.addHeader(HttpHeaders.AUTHORIZATION, "Bearer second-token-000000000");
        MockHttpServletResponse dupAuthResp = new MockHttpServletResponse();
        MockFilterChain dupAuthChain = new MockFilterChain();
        filter.doFilter(dupAuthReq, dupAuthResp, dupAuthChain);
        assertThat(dupAuthChain.getRequest()).isNull();
        assertThat(dupAuthResp.getStatus()).isEqualTo(401);
        assertThat(dupAuthResp.getContentAsString()).isEmpty();
        assertThat(dupAuthResp.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(dupAuthResp.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");

        MockHttpServletRequest baseAuthReq = new MockHttpServletRequest("POST", "/mcp");
        baseAuthReq.setServletPath("/mcp");
        baseAuthReq.addHeader(HttpHeaders.HOST, "127.0.0.1:39124");
        HttpServletRequest nullEnumAuth = withNullHeaderEnumeration(baseAuthReq, HttpHeaders.AUTHORIZATION, "Bearer " + MCP_TOKEN);
        MockFilterChain nullEnumAuthChain = new MockFilterChain();
        filter.doFilter(nullEnumAuth, new MockHttpServletResponse(), nullEnumAuthChain);
        assertThat(nullEnumAuthChain.getRequest()).isNotNull();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0326")
    @Test
    @DisplayName("McpRequestBodyLimitFilter enforces parameter count, duplicate key, Content-Encoding, and Content-Length bounds")
    void bodyLimitFilterEnforcesFormLimitsEncodingAndContentLength() throws Exception {
        Filter bodyLimitFilter = new McpSecurityConfiguration.McpRequestBodyLimitFilter(McpSecurityConfiguration.MAX_MCP_REQUEST_BYTES);

        // 1MB form body with ~500,000 'a' parameters fails closed with 400 invalid_request
        String hugeForm = "a&".repeat(499_999) + "a";
        MockHttpServletRequest hugeReq = new MockHttpServletRequest("POST", "/oauth/token");
        hugeReq.setServletPath("/oauth/token");
        hugeReq.setContentType("application/x-www-form-urlencoded");
        hugeReq.setContent(hugeForm.getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse hugeResp = new MockHttpServletResponse();
        MockFilterChain hugeChain = new MockFilterChain();
        bodyLimitFilter.doFilter(hugeReq, hugeResp, hugeChain);
        assertThat(hugeChain.getRequest()).isNull();
        assertThat(hugeResp.getStatus()).isEqualTo(400);
        assertThat(hugeResp.getContentAsString()).isEqualTo("{\"error\":\"invalid_request\"}");
        assertRefusalNoCacheHeaders(hugeResp);

        // > MAX_DUPLICATE_KEY_VALUES occurrences of a single key -> 400 invalid_request
        MockHttpServletRequest dupKeyReq = new MockHttpServletRequest("POST", "/oauth/token");
        dupKeyReq.setServletPath("/oauth/token");
        dupKeyReq.setContentType("application/x-www-form-urlencoded");
        dupKeyReq.setContent(("a=1&".repeat(McpSecurityConfiguration.MAX_DUPLICATE_KEY_VALUES) + "a=2").getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse dupKeyResp = new MockHttpServletResponse();
        MockFilterChain dupKeyChain = new MockFilterChain();
        bodyLimitFilter.doFilter(dupKeyReq, dupKeyResp, dupKeyChain);
        assertThat(dupKeyChain.getRequest()).isNull();
        assertThat(dupKeyResp.getStatus()).isEqualTo(400);
        assertThat(dupKeyResp.getContentAsString()).isEqualTo("{\"error\":\"invalid_request\"}");
        assertRefusalNoCacheHeaders(dupKeyResp);

        // Query + form combined exceeding MAX_FORM_PARAMETERS -> 400 invalid_request
        StringBuilder query = new StringBuilder();
        for (int i = 0; i < McpSecurityConfiguration.MAX_FORM_PARAMETERS; i++) {
            if (i > 0) {
                query.append('&');
            }
            query.append('q').append(i).append("=1");
        }
        MockHttpServletRequest combinedReq = new MockHttpServletRequest("POST", "/oauth/token");
        combinedReq.setServletPath("/oauth/token");
        combinedReq.setQueryString(query.toString());
        combinedReq.setContentType("application/x-www-form-urlencoded");
        combinedReq.setContent("extra=1".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse combinedResp = new MockHttpServletResponse();
        MockFilterChain combinedChain = new MockFilterChain();
        bodyLimitFilter.doFilter(combinedReq, combinedResp, combinedChain);
        assertThat(combinedChain.getRequest()).isNull();
        assertThat(combinedResp.getStatus()).isEqualTo(400);
        assertThat(combinedResp.getContentAsString()).isEqualTo("{\"error\":\"invalid_request\"}");
        assertRefusalNoCacheHeaders(combinedResp);

        // Compressed Content-Encoding on OAuth POST -> 415
        MockHttpServletRequest gzipReq = new MockHttpServletRequest("POST", "/oauth/token");
        gzipReq.setServletPath("/oauth/token");
        gzipReq.addHeader(HttpHeaders.CONTENT_ENCODING, "gzip");
        gzipReq.setContentType("application/x-www-form-urlencoded");
        gzipReq.setContent("grant_type=authorization_code".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse gzipResp = new MockHttpServletResponse();
        MockFilterChain gzipChain = new MockFilterChain();
        bodyLimitFilter.doFilter(gzipReq, gzipResp, gzipChain);
        assertThat(gzipChain.getRequest()).isNull();
        assertThat(gzipResp.getStatus()).isEqualTo(415);
        assertThat(gzipResp.getContentAsString()).isEqualTo("{\"error\":\"invalid_request\"}");
        assertRefusalNoCacheHeaders(gzipResp);

        // Duplicate Content-Length or leading '+' oversized value -> 413
        MockHttpServletRequest plusClReq = new MockHttpServletRequest("POST", "/oauth/token");
        plusClReq.setServletPath("/oauth/token");
        plusClReq.addHeader(HttpHeaders.CONTENT_LENGTH, "+9999999999999999999999999");
        MockHttpServletResponse plusClResp = new MockHttpServletResponse();
        MockFilterChain plusClChain = new MockFilterChain();
        bodyLimitFilter.doFilter(plusClReq, plusClResp, plusClChain);
        assertThat(plusClChain.getRequest()).isNull();
        assertThat(plusClResp.getStatus()).isEqualTo(413);
        assertThat(plusClResp.getContentAsString()).isEqualTo("{\"code\":\"PAYLOAD_TOO_LARGE\"}");
        assertThat(plusClResp.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(plusClResp.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");

        MockHttpServletRequest dupClReq = new MockHttpServletRequest("POST", "/oauth/token");
        dupClReq.setServletPath("/oauth/token");
        dupClReq.addHeader(HttpHeaders.CONTENT_LENGTH, "10");
        dupClReq.addHeader(HttpHeaders.CONTENT_LENGTH, "999999999999");
        MockHttpServletResponse dupClResp = new MockHttpServletResponse();
        MockFilterChain dupClChain = new MockFilterChain();
        bodyLimitFilter.doFilter(dupClReq, dupClResp, dupClChain);
        assertThat(dupClChain.getRequest()).isNull();
        assertThat(dupClResp.getStatus()).isEqualTo(413);
        assertThat(dupClResp.getContentAsString()).isEqualTo("{\"code\":\"PAYLOAD_TOO_LARGE\"}");
        assertThat(dupClResp.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(dupClResp.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0327")
    @Test
    @DisplayName("extractBearerToken rejects control, hidden Unicode, and internal whitespace, and fallback serverName rejects hidden chars")
    void rejectsHiddenAndWhitespaceBearerTokensAndHiddenServerNames() throws Exception {
        for (String badAuth : List.of(
            "Bearer abc\r\n",
            "Bearer abc\u0000",
            "Bearer abc\u200B",
            "Bearer a b",
            "Bearer   tok   ",
            "Bearer \u00A0tok",
            "Bearer   "
        )) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/mcp");
            req.addHeader(HttpHeaders.AUTHORIZATION, badAuth);
            assertThat(AdminRequestPolicy.extractBearerToken(req)).isNull();
        }
        MockHttpServletRequest validBearer = new MockHttpServletRequest("POST", "/mcp");
        validBearer.addHeader(HttpHeaders.AUTHORIZATION, "Bearer valid-token-123");
        assertThat(AdminRequestPolicy.extractBearerToken(validBearer)).isEqualTo("valid-token-123");

        Filter filter = mcpFilter(ADMIN_ORIGIN);
        for (String badServerName : List.of("localhost\u200B", "127.0.0.1\u0000")) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", "/health");
            req.setServletPath("/health");
            req.setServerName(badServerName);
            MockHttpServletResponse resp = new MockHttpServletResponse();
            MockFilterChain badServerChain = new MockFilterChain();
            filter.doFilter(req, resp, badServerChain);
            assertThat(badServerChain.getRequest()).isNull();
            assertThat(resp.getStatus()).isEqualTo(403);
            assertThat(resp.getContentAsString()).isEqualTo("{\"code\":\"ORIGIN_REJECTED\"}");
            assertThat(resp.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
            assertThat(resp.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0328")
    @Test
    @DisplayName("McpRequestBodyLimitFilter exposes valid form-urlencoded parameters from cached body without losing duplicate values or mutating internal arrays")
    void bodyLimitFilterPreservesFormUrlEncodedParametersFromCachedBody() throws Exception {
        Filter bodyLimitFilter = new McpSecurityConfiguration.McpRequestBodyLimitFilter(McpSecurityConfiguration.MAX_MCP_REQUEST_BYTES);
        MockHttpServletRequest formReq = new MockHttpServletRequest("POST", "/oauth/token");
        formReq.setServletPath("/oauth/token");
        formReq.setContentType("application/x-www-form-urlencoded; charset=UTF-8");
        formReq.setContent(
            "grant_type=authorization_code&code=abc+123%20+def%2f%2F%EC%95%88&grant_type=refresh_token&empty".getBytes(StandardCharsets.UTF_8)
        );
        MockHttpServletResponse resp = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        bodyLimitFilter.doFilter(formReq, resp, chain);

        assertThat(resp.getStatus()).isEqualTo(200);
        HttpServletRequest wrapped = (HttpServletRequest) chain.getRequest();
        assertThat(wrapped).isNotNull();
        assertThat(wrapped.getParameter("grant_type")).isEqualTo("authorization_code");
        assertThat(wrapped.getParameterValues("grant_type")).containsExactly("authorization_code", "refresh_token");
        assertThat(wrapped.getParameter("code")).isEqualTo("abc 123  def//안");
        assertThat(wrapped.getParameter("empty")).isEqualTo("");
        assertThat(wrapped.getParameter("missing")).isNull();
        assertThat(wrapped.getParameterValues("missing")).isNull();
        assertThat(Collections.list(wrapped.getParameterNames())).containsExactly("grant_type", "code", "empty");

        // Returned map is unmodifiable and arrays are defensively cloned
        java.util.Map<String, String[]> paramMap = wrapped.getParameterMap();
        assertThatThrownBy(() -> paramMap.put("x", new String[] {"1"})).isInstanceOf(UnsupportedOperationException.class);
        paramMap.get("code")[0] = "tampered";
        assertThat(wrapped.getParameter("code")).isEqualTo("abc 123  def//안");

        // Non-form content type does not parse JSON body as form parameters
        MockHttpServletRequest jsonReq = new MockHttpServletRequest("POST", "/oauth/register");
        jsonReq.setServletPath("/oauth/register");
        jsonReq.setContentType("application/json");
        jsonReq.setContent("{\"client_name\":\"demo\"}".getBytes(StandardCharsets.UTF_8));
        MockFilterChain jsonChain = new MockFilterChain();
        bodyLimitFilter.doFilter(jsonReq, new MockHttpServletResponse(), jsonChain);
        HttpServletRequest wrappedJson = (HttpServletRequest) jsonChain.getRequest();
        assertThat(wrappedJson).isNotNull();
        assertThat(wrappedJson.getParameterMap()).isEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0329")
    @ParameterizedTest
    @DisplayName("McpRequestBodyLimitFilter rejects malformed percent-encoding and invalid UTF-8 in OAuth form bodies fail-closed with 400 invalid_request")
    @ValueSource(strings = {
        "grant_type=authorization_code&grant_type=bad%GG",
        "grant_type=authorization_code&grant_type=x%2",
        "grant_type=x%",
        "grant_type=%FF",
        "grant_type=%C3%28",
        "bad%GG=value",
        "token=bad%ZZ",
        "grant_type=a%2G",
        "grant_type=%/0",
        "grant_type=%:0",
        "grant_type=%g0"
    })
    void bodyLimitFilterRejectsMalformedFormUrlEncodedOAuthBodyFailClosed(String malformedBody) throws Exception {
        Filter bodyLimitFilter = new McpSecurityConfiguration.McpRequestBodyLimitFilter(McpSecurityConfiguration.MAX_MCP_REQUEST_BYTES);
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/oauth/token");
        req.setServletPath("/oauth/token");
        req.setContentType("application/x-www-form-urlencoded; charset=UTF-8");
        req.setContent(malformedBody.getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse resp = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        bodyLimitFilter.doFilter(req, resp, chain);

        assertThat(chain.getRequest()).isNull();
        assertThat(resp.getStatus()).isEqualTo(400);
        assertThat(resp.getContentType()).startsWith("application/json");
        assertThat(resp.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(resp.getHeader(HttpHeaders.PRAGMA)).isEqualTo("no-cache");
        assertThat(resp.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(resp.getContentAsString()).isEqualTo("{\"error\":\"invalid_request\"}");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0330")
    @Test
    @DisplayName("McpRequestBodyLimitFilter rejects raw invalid UTF-8 bytes, non-OAuth malformed forms, and direct BoundedBodyHttpServletRequest construction")
    void bodyLimitFilterRejectsRawInvalidUtf8AndNonOAuthMalformedFormBodies() throws Exception {
        Filter bodyLimitFilter = new McpSecurityConfiguration.McpRequestBodyLimitFilter(McpSecurityConfiguration.MAX_MCP_REQUEST_BYTES);

        // Raw invalid UTF-8 byte sequence in OAuth form body -> 400 invalid_request
        MockHttpServletRequest rawUtf8Req = new MockHttpServletRequest("POST", "/oauth/revoke");
        rawUtf8Req.setServletPath("/oauth/revoke");
        rawUtf8Req.setContentType("application/x-www-form-urlencoded");
        rawUtf8Req.setContent(new byte[] {'t', 'o', 'k', 'e', 'n', '=', (byte) 0xFF, (byte) 0xFE});
        MockHttpServletResponse rawUtf8Resp = new MockHttpServletResponse();
        MockFilterChain rawUtf8Chain = new MockFilterChain();
        bodyLimitFilter.doFilter(rawUtf8Req, rawUtf8Resp, rawUtf8Chain);
        assertThat(rawUtf8Chain.getRequest()).isNull();
        assertThat(rawUtf8Resp.getStatus()).isEqualTo(400);
        assertThat(rawUtf8Resp.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(rawUtf8Resp.getHeader(HttpHeaders.PRAGMA)).isEqualTo("no-cache");
        assertThat(rawUtf8Resp.getContentAsString()).isEqualTo("{\"error\":\"invalid_request\"}");

        // Non-OAuth path with malformed form body -> 400 INVALID_REQUEST
        MockHttpServletRequest nonOAuthReq = new MockHttpServletRequest("POST", "/mcp");
        nonOAuthReq.setServletPath("/mcp");
        nonOAuthReq.setContentType("application/x-www-form-urlencoded");
        nonOAuthReq.setContent("bad=%ZZ".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse nonOAuthResp = new MockHttpServletResponse();
        MockFilterChain nonOAuthChain = new MockFilterChain();
        bodyLimitFilter.doFilter(nonOAuthReq, nonOAuthResp, nonOAuthChain);
        assertThat(nonOAuthChain.getRequest()).isNull();
        assertThat(nonOAuthResp.getStatus()).isEqualTo(400);
        assertThat(nonOAuthResp.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(nonOAuthResp.getHeader(HttpHeaders.PRAGMA)).isEqualTo("no-cache");
        assertThat(nonOAuthResp.getContentAsString()).isEqualTo("{\"code\":\"INVALID_REQUEST\"}");

        // Direct BoundedBodyHttpServletRequest construction fails closed with MalformedFormBodyException
        MockHttpServletRequest directReq = new MockHttpServletRequest("POST", "/oauth/token");
        directReq.setContentType("application/x-www-form-urlencoded");
        byte[] badBytes = "grant_type=authorization_code&grant_type=bad%GG".getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> new McpSecurityConfiguration.BoundedBodyHttpServletRequest(directReq, badBytes))
            .isInstanceOf(McpSecurityConfiguration.MalformedFormBodyException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0331")
    @Test
    @DisplayName("fails closed when configured adminOrigin has invalid URI syntax or no host component")
    void failsClosedOnInvalidOrHostlessAdminOrigin() throws Exception {
        Filter malformedOriginFilter = mcpFilter("https://bad host/path");
        MockHttpServletRequest req1 = new MockHttpServletRequest("GET", "/health");
        req1.setServletPath("/health");
        req1.addHeader(HttpHeaders.HOST, "other.example");
        MockHttpServletResponse resp1 = new MockHttpServletResponse();
        MockFilterChain chain1 = new MockFilterChain();
        malformedOriginFilter.doFilter(req1, resp1, chain1);
        assertThat(chain1.getRequest()).isNull();
        assertThat(resp1.getStatus()).isEqualTo(403);
        assertThat(resp1.getContentAsString()).isEqualTo("{\"code\":\"ORIGIN_REJECTED\"}");
        assertThat(resp1.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(resp1.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");

        Filter hostlessOriginFilter = mcpFilter("urn:opermand:no-host");
        MockHttpServletRequest req2 = new MockHttpServletRequest("GET", "/health");
        req2.setServletPath("/health");
        req2.addHeader(HttpHeaders.HOST, "other.example");
        MockHttpServletResponse resp2 = new MockHttpServletResponse();
        MockFilterChain chain2 = new MockFilterChain();
        hostlessOriginFilter.doFilter(req2, resp2, chain2);
        assertThat(chain2.getRequest()).isNull();
        assertThat(resp2.getStatus()).isEqualTo(403);
        assertThat(resp2.getContentAsString()).isEqualTo("{\"code\":\"ORIGIN_REJECTED\"}");
        assertThat(resp2.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(resp2.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0332")
    @Test
    @DisplayName("normalizes fallback serverName when Host header is absent, accepting bracketed ::1 and rejecting blank, null, or malformed names")
    void normalizesFallbackServerNameWhenHostHeaderAbsent() throws Exception {
        Filter filter = mcpFilter(ADMIN_ORIGIN);

        MockHttpServletRequest ipv6ServerName = new MockHttpServletRequest("GET", "/health");
        ipv6ServerName.setServletPath("/health");
        ipv6ServerName.setServerName("[::1]");
        MockFilterChain ipv6Chain = new MockFilterChain();
        filter.doFilter(ipv6ServerName, new MockHttpServletResponse(), ipv6Chain);
        assertThat(ipv6Chain.getRequest()).isNotNull();

        for (String badServerName : new String[] {"   ", "[]", "[::1"}) {
            MockHttpServletRequest badReq = new MockHttpServletRequest("GET", "/health");
            badReq.setServletPath("/health");
            badReq.setServerName(badServerName);
            MockHttpServletResponse badResp = new MockHttpServletResponse();
            MockFilterChain badChain = new MockFilterChain();
            filter.doFilter(badReq, badResp, badChain);
            assertThat(badChain.getRequest()).isNull();
            assertThat(badResp.getStatus()).isEqualTo(403);
            assertThat(badResp.getContentAsString()).isEqualTo("{\"code\":\"ORIGIN_REJECTED\"}");
            assertThat(badResp.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
            assertThat(badResp.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        }

        MockHttpServletRequest baseReq = new MockHttpServletRequest("GET", "/health");
        baseReq.setServletPath("/health");
        HttpServletRequestWrapper nullServerNameReq = new HttpServletRequestWrapper(baseReq) {
            @Override
            public String getServerName() {
                return null;
            }
        };
        MockHttpServletResponse nullResp = new MockHttpServletResponse();
        MockFilterChain nullChain = new MockFilterChain();
        filter.doFilter(nullServerNameReq, nullResp, nullChain);
        assertThat(nullChain.getRequest()).isNull();
        assertThat(nullResp.getStatus()).isEqualTo(403);
        assertThat(nullResp.getContentAsString()).isEqualTo("{\"code\":\"ORIGIN_REJECTED\"}");
        assertThat(nullResp.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(nullResp.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0333")
    @Test
    @DisplayName("enforces MCP POST /mcp body byte limit on declared Content-Length and chunked streams while passing valid payloads")
    void enforcesMcpRequestBodyByteLimit() throws Exception {
        List<Filter> filters = mcpFilters(ADMIN_ORIGIN);
        assertThat(filters).hasSizeGreaterThanOrEqualTo(2);
        Filter bodyLimitFilter = filters.get(1);

        // 1. Valid JSON-RPC payload (including ~350 KiB base64 chunk) passes with exact bytes via getInputStream and getReader
        String validPayload = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"artifact-chunk\",\"arguments\":{\"data\":\""
            + "A".repeat(350_000) + "\"}}}";
        byte[] validBytes = validPayload.getBytes(StandardCharsets.UTF_8);
        MockHttpServletRequest validReq = new MockHttpServletRequest("POST", "/mcp");
        validReq.setServletPath("/mcp");
        validReq.setCharacterEncoding("UTF-8");
        validReq.setContent(validBytes);
        MockHttpServletResponse validResp = new MockHttpServletResponse();
        MockFilterChain validChain = new MockFilterChain();

        bodyLimitFilter.doFilter(validReq, validResp, validChain);

        assertThat(validResp.getStatus()).isEqualTo(200);
        HttpServletRequest wrapped = (HttpServletRequest) validChain.getRequest();
        assertThat(wrapped).isNotNull();
        assertThat(wrapped.getContentLength()).isEqualTo(validBytes.length);
        assertThat(wrapped.getContentLengthLong()).isEqualTo(validBytes.length);
        ServletInputStream sis = wrapped.getInputStream();
        assertThat(sis.isReady()).isTrue();
        assertThat(sis.isFinished()).isFalse();
        assertThat(sis.read()).isEqualTo('{');
        byte[] remaining = sis.readAllBytes();
        assertThat(remaining.length).isEqualTo(validBytes.length - 1);
        assertThat(sis.isFinished()).isTrue();
        assertThatThrownBy(() -> sis.setReadListener(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> sis.setReadListener(new ReadListener() {
            @Override
            public void onDataAvailable() {
            }

            @Override
            public void onAllDataRead() {
            }

            @Override
            public void onError(Throwable t) {
            }
        })).isInstanceOf(IllegalStateException.class);
        assertThat(wrapped.getReader().readLine()).isEqualTo(validPayload);

        // 2. GET /mcp, HEAD /mcp, and OPTIONS /mcp pass through without buffering
        for (String safeMethod : List.of("GET", "HEAD", "OPTIONS")) {
            MockHttpServletRequest safeReq = new MockHttpServletRequest(safeMethod, "/mcp");
            MockFilterChain safeChain = new MockFilterChain();
            bodyLimitFilter.doFilter(safeReq, new MockHttpServletResponse(), safeChain);
            assertThat(safeChain.getRequest()).isSameAs(safeReq);
        }

        // 3. Oversized Content-Length pre-check rejects with 413 without reading a single byte from the stream
        AtomicLong precheckBytesRead = new AtomicLong();
        HttpServletRequest declaredHuge = streamingPostRequest(
            McpSecurityConfiguration.MAX_MCP_REQUEST_BYTES + 1L,
            null,
            10_000_000L,
            precheckBytesRead
        );
        MockHttpServletResponse precheckResp = new MockHttpServletResponse();
        MockFilterChain precheckChain = new MockFilterChain();
        bodyLimitFilter.doFilter(declaredHuge, precheckResp, precheckChain);
        assertThat(precheckResp.getStatus()).isEqualTo(413);
        assertThat(precheckResp.getContentAsString()).isEqualTo("{\"code\":\"PAYLOAD_TOO_LARGE\"}");
        assertThat(precheckResp.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(precheckResp.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(precheckChain.getRequest()).isNull();
        assertThat(precheckBytesRead.get()).isZero();

        // 4. Content-Length header edge cases when getContentLengthLong() returns -1:
        //    huge decimal (> Long.MAX_VALUE) and > maxBytes reject with 413; small/blank/non-numeric fall through to stream counting
        AtomicLong overflowHeaderReads = new AtomicLong();
        HttpServletRequest overflowHeaderReq = streamingPostRequest(
            -1L,
            "99999999999999999999999999",
            10_000_000L,
            overflowHeaderReads
        );
        MockHttpServletResponse overflowHeaderResp = new MockHttpServletResponse();
        MockFilterChain overflowHeaderChain = new MockFilterChain();
        bodyLimitFilter.doFilter(overflowHeaderReq, overflowHeaderResp, overflowHeaderChain);
        assertThat(overflowHeaderChain.getRequest()).isNull();
        assertThat(overflowHeaderResp.getStatus()).isEqualTo(413);
        assertThat(overflowHeaderResp.getContentAsString()).isEqualTo("{\"code\":\"PAYLOAD_TOO_LARGE\"}");
        assertThat(overflowHeaderResp.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(overflowHeaderResp.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(overflowHeaderReads.get()).isZero();

        AtomicLong numericExceedHeaderReads = new AtomicLong();
        HttpServletRequest numericExceedReq = streamingPostRequest(
            -1L,
            Long.toString(McpSecurityConfiguration.MAX_MCP_REQUEST_BYTES + 10L),
            10_000_000L,
            numericExceedHeaderReads
        );
        MockHttpServletResponse numericExceedResp = new MockHttpServletResponse();
        MockFilterChain numericExceedChain = new MockFilterChain();
        bodyLimitFilter.doFilter(numericExceedReq, numericExceedResp, numericExceedChain);
        assertThat(numericExceedChain.getRequest()).isNull();
        assertThat(numericExceedResp.getStatus()).isEqualTo(413);
        assertThat(numericExceedResp.getContentAsString()).isEqualTo("{\"code\":\"PAYLOAD_TOO_LARGE\"}");
        assertThat(numericExceedResp.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(numericExceedResp.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(numericExceedHeaderReads.get()).isZero();

        for (String fallbackHeader : List.of("10", "   ", "not-a-number")) {
            AtomicLong smallReads = new AtomicLong();
            HttpServletRequest smallReq = streamingPostRequest(-1L, fallbackHeader, 4L, smallReads);
            MockHttpServletResponse smallResp = new MockHttpServletResponse();
            MockFilterChain smallChain = new MockFilterChain();
            bodyLimitFilter.doFilter(smallReq, smallResp, smallChain);
            assertThat(smallResp.getStatus()).isEqualTo(200);
            assertThat(smallReads.get()).isEqualTo(4L);
            assertThat(smallChain.getRequest()).isNotNull();
        }

        // 5. Chunked/streaming body (Content-Length == -1) stops promptly once exceeding MAX_MCP_REQUEST_BYTES without buffering 10 MiB
        AtomicLong chunkedBytesRead = new AtomicLong();
        HttpServletRequest chunkedHuge = streamingPostRequest(-1L, null, 10_485_760L, chunkedBytesRead);
        MockHttpServletResponse chunkedResp = new MockHttpServletResponse();
        MockFilterChain chunkedChain = new MockFilterChain();
        bodyLimitFilter.doFilter(chunkedHuge, chunkedResp, chunkedChain);
        assertThat(chunkedResp.getStatus()).isEqualTo(413);
        assertThat(chunkedResp.getContentAsString()).isEqualTo("{\"code\":\"PAYLOAD_TOO_LARGE\"}");
        assertThat(chunkedChain.getRequest()).isNull();
        assertThat(chunkedBytesRead.get())
            .isGreaterThan(McpSecurityConfiguration.MAX_MCP_REQUEST_BYTES)
            .isLessThanOrEqualTo(McpSecurityConfiguration.MAX_MCP_REQUEST_BYTES + 8_192L);

        // 6. Lied small Content-Length with oversized stream is also caught by streaming byte counter
        AtomicLong liedBytesRead = new AtomicLong();
        HttpServletRequest liedLengthReq = streamingPostRequest(16L, "16", 10_485_760L, liedBytesRead);
        MockHttpServletResponse liedResp = new MockHttpServletResponse();
        MockFilterChain liedChain = new MockFilterChain();
        bodyLimitFilter.doFilter(liedLengthReq, liedResp, liedChain);
        assertThat(liedChain.getRequest()).isNull();
        assertThat(liedResp.getStatus()).isEqualTo(413);
        assertThat(liedResp.getContentAsString()).isEqualTo("{\"code\":\"PAYLOAD_TOO_LARGE\"}");
        assertThat(liedResp.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(liedResp.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(liedBytesRead.get()).isLessThanOrEqualTo(McpSecurityConfiguration.MAX_MCP_REQUEST_BYTES + 8_192L);

        // 7. Null, blank, and UTF-8 charsets pass on getReader(), while invalid/non-UTF-8 charsets and unsupported media types fail closed
        for (String encoding : new String[] {null, "   ", "UTF-8"}) {
            MockHttpServletRequest charsetReq = new MockHttpServletRequest("POST", "/mcp");
            charsetReq.setCharacterEncoding(encoding);
            charsetReq.setContent("{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
            MockFilterChain charsetChain = new MockFilterChain();
            bodyLimitFilter.doFilter(charsetReq, new MockHttpServletResponse(), charsetChain);
            assertThat(charsetChain.getRequest()).isNotNull();
            assertThat(charsetChain.getRequest().getReader().readLine()).isEqualTo("{\"ok\":true}");
        }
        assertRejectsUnsupportedCharsetsAndMediaTypes(bodyLimitFilter);

        assertThatThrownBy(() -> new McpSecurityConfiguration.McpRequestBodyLimitFilter(0L))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0334")
    @Test
    @DisplayName("OAuthEndpointCsrfFilter rejects Sec-Fetch-Site cross-site without Origin, extractHostOnly rejects control chars before trim, and malformed OAuth query params return RFC 6749 invalid_request")
    void oauthCsrfHostControlAndMalformedQueryDefenses() throws Exception {
        List<Filter> oauthFilters = enabledOAuthFilters();
        Filter hostFilter = oauthFilters.get(0);
        Filter csrfFilter = oauthFilters.get(1);
        Filter bodyFilter = oauthFilters.get(2);

        // 1. OAuthEndpointCsrfFilter rejects Sec-Fetch-Site: cross-site even when Origin is absent
        MockHttpServletRequest crossSitePost = new MockHttpServletRequest("POST", "/oauth/token");
        crossSitePost.setServletPath("/oauth/token");
        crossSitePost.addHeader("Sec-Fetch-Site", "cross-site");
        MockHttpServletResponse crossSiteResp = new MockHttpServletResponse();
        MockFilterChain crossSiteChain = new MockFilterChain();
        csrfFilter.doFilter(crossSitePost, crossSiteResp, crossSiteChain);
        assertThat(crossSiteChain.getRequest()).isNull();
        assertThat(crossSiteResp.getStatus()).isEqualTo(403);
        assertThat(crossSiteResp.getContentAsString()).isEqualTo("{\"code\":\"ORIGIN_REJECTED\"}");
        assertThat(crossSiteResp.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(crossSiteResp.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");

        // 2. extractHostOnly rejects leading/trailing control characters before trim()
        for (String ctrlHost : List.of("\nlocalhost", "localhost\r", "\t127.0.0.1", "\u202Elocalhost")) {
            MockHttpServletRequest ctrlHostReq = new MockHttpServletRequest("POST", "/oauth/token");
            ctrlHostReq.setServletPath("/oauth/token");
            ctrlHostReq.addHeader(HttpHeaders.HOST, ctrlHost);
            MockHttpServletResponse ctrlHostResp = new MockHttpServletResponse();
            MockFilterChain ctrlHostChain = new MockFilterChain();
            hostFilter.doFilter(ctrlHostReq, ctrlHostResp, ctrlHostChain);
            assertThat(ctrlHostChain.getRequest()).isNull();
            assertThat(ctrlHostResp.getStatus()).as("host=%s", ctrlHost).isEqualTo(403);
            assertThat(ctrlHostResp.getContentAsString()).isEqualTo("{\"code\":\"ORIGIN_REJECTED\"}");
            assertThat(ctrlHostResp.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
            assertThat(ctrlHostResp.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        }

        // 3. Malformed percent-encoding in OAuth query string returns RFC 6749 400 invalid_request on both POST and GET
        for (String method : List.of("POST", "GET")) {
            MockHttpServletRequest badQueryReq = new MockHttpServletRequest(method, "/oauth/token");
            badQueryReq.setServletPath("/oauth/token");
            badQueryReq.setQueryString("grant_type=bad%GG");
            MockHttpServletResponse badQueryResp = new MockHttpServletResponse();
            MockFilterChain badQueryChain = new MockFilterChain();
            bodyFilter.doFilter(badQueryReq, badQueryResp, badQueryChain);
            assertThat(badQueryChain.getRequest()).isNull();
            assertThat(badQueryResp.getStatus()).isEqualTo(400);
            assertThat(badQueryResp.getContentType()).startsWith("application/json");
            assertThat(badQueryResp.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
            assertThat(badQueryResp.getHeader(HttpHeaders.PRAGMA)).isEqualTo("no-cache");
            assertThat(badQueryResp.getContentAsString()).isEqualTo("{\"error\":\"invalid_request\"}");
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0335")
    @Test
    @DisplayName("McpRequestBodyLimitFilter blocks combined query+body duplicate keys (including %6B/%6b), empty pairs, oversized components, control chars, /mcp Content-Encoding, and duplicate/non-UTF-8 Content-Type")
    void bodyLimitFilterBlocksCombinedDuplicatesEmptyPairsControlCharsAndMcpEncoding() throws Exception {
        Filter bodyFilter = new McpSecurityConfiguration.McpRequestBodyLimitFilter(McpSecurityConfiguration.MAX_MCP_REQUEST_BYTES);

        // 1. Combined query + body duplicate key (k=1..8 + body k=9) and percent-decoded (%6B + %6b) -> 400 invalid_request
        for (String[] pair : List.of(
            new String[] {"k=1&k=2&k=3&k=4&k=5&k=6&k=7&k=8", "k=9"},
            new String[] {"k=1&k=2&k=3&k=4&k=5&k=6&k=7&%6B=8", "%6b=9"}
        )) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/oauth/token");
            req.setServletPath("/oauth/token");
            req.setQueryString(pair[0]);
            req.setContentType("application/x-www-form-urlencoded");
            req.setContent(pair[1].getBytes(StandardCharsets.UTF_8));
            MockHttpServletResponse resp = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();
            bodyFilter.doFilter(req, resp, chain);
            assertThat(chain.getRequest()).isNull();
            assertThat(resp.getStatus()).isEqualTo(400);
            assertThat(resp.getContentAsString()).isEqualTo("{\"error\":\"invalid_request\"}");
            assertRefusalNoCacheHeaders(resp);
        }

        // 2. Empty pairs, oversized key/value, and %00/%0D/%0A/hidden chars -> 400 invalid_request
        for (String badForm : List.of(
            "&&",
            "a=1&",
            "&a=1",
            "a=1&&b=2",
            "&".repeat(500_000),
            "a=" + "x".repeat(McpSecurityConfiguration.MAX_FORM_VALUE_LENGTH + 1),
            "k".repeat(McpSecurityConfiguration.MAX_FORM_KEY_LENGTH + 1) + "=1",
            "a=%00",
            "a=%0D%0A",
            "a=%E2%80%8B"
        )) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/oauth/token");
            req.setServletPath("/oauth/token");
            req.setContentType("application/x-www-form-urlencoded");
            req.setContent(badForm.getBytes(StandardCharsets.UTF_8));
            MockHttpServletResponse resp = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();
            bodyFilter.doFilter(req, resp, chain);
            assertThat(chain.getRequest()).isNull();
            assertThat(resp.getStatus()).as("badForm len=%d", badForm.length()).isEqualTo(400);
            assertThat(resp.getContentAsString()).isEqualTo("{\"error\":\"invalid_request\"}");
            assertRefusalNoCacheHeaders(resp);
        }

        // 3. /mcp compressed Content-Encoding -> 415
        MockHttpServletRequest mcpGzip = new MockHttpServletRequest("POST", "/mcp");
        mcpGzip.setServletPath("/mcp");
        mcpGzip.addHeader(HttpHeaders.CONTENT_ENCODING, "gzip");
        mcpGzip.addHeader(HttpHeaders.CONTENT_TYPE, "application/json");
        mcpGzip.setContent("{}".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse mcpGzipResp = new MockHttpServletResponse();
        MockFilterChain mcpGzipChain = new MockFilterChain();
        bodyFilter.doFilter(mcpGzip, mcpGzipResp, mcpGzipChain);
        assertThat(mcpGzipChain.getRequest()).isNull();
        assertThat(mcpGzipResp.getStatus()).isEqualTo(415);
        assertThat(mcpGzipResp.getContentAsString()).isEqualTo("{\"code\":\"UNSUPPORTED_MEDIA_TYPE\"}");
        assertRefusalNoCacheHeaders(mcpGzipResp);

        // 4. Duplicate Content-Type header (via wrapper since MockHttpServletRequest.addHeader overwrites Content-Type),
        // non-UTF-8 charset, and arbitrary extra params -> 415 on both /oauth/token and /mcp
        for (String[] dupCase : List.of(
            new String[] {"/oauth/token", "application/x-www-form-urlencoded", "text/plain", "grant_type=refresh_token", "{\"error\":\"invalid_request\"}"},
            new String[] {"/oauth/token", "application/x-www-form-urlencoded", "application/x-www-form-urlencoded", "grant_type=refresh_token", "{\"error\":\"invalid_request\"}"},
            new String[] {"/mcp", "application/json", "text/plain", "{}", "{\"code\":\"UNSUPPORTED_MEDIA_TYPE\"}"},
            new String[] {"/mcp", "application/json", "application/json", "{}", "{\"code\":\"UNSUPPORTED_MEDIA_TYPE\"}"}
        )) {
            MockHttpServletRequest dupCtBase = new MockHttpServletRequest("POST", dupCase[0]);
            dupCtBase.setServletPath(dupCase[0]);
            dupCtBase.setContentType(dupCase[1]);
            dupCtBase.setContent(dupCase[3].getBytes(StandardCharsets.UTF_8));
            List<String> values = List.of(dupCase[1], dupCase[2]);
            HttpServletRequest dupCt = new HttpServletRequestWrapper(dupCtBase) {
                @Override
                public Enumeration<String> getHeaders(String name) {
                    if (HttpHeaders.CONTENT_TYPE.equalsIgnoreCase(name)) {
                        return Collections.enumeration(values);
                    }
                    return super.getHeaders(name);
                }
            };
            assertThat(Collections.list(dupCt.getHeaders(HttpHeaders.CONTENT_TYPE))).hasSize(2);
            MockHttpServletResponse dupCtResp = new MockHttpServletResponse();
            MockFilterChain dupCtChain = new MockFilterChain();
            bodyFilter.doFilter(dupCt, dupCtResp, dupCtChain);
            assertThat(dupCtChain.getRequest()).as("dupCt %s %s", dupCase[0], values).isNull();
            assertThat(dupCtResp.getStatus()).as("dupCt %s %s", dupCase[0], values).isEqualTo(415);
            assertThat(dupCtResp.getContentAsString()).isEqualTo(dupCase[4]);
            assertRefusalNoCacheHeaders(dupCtResp);
        }

        for (String badCt : List.of(
            "application/x-www-form-urlencoded; charset=iso-8859-1",
            "application/x-www-form-urlencoded; foo=bar",
            "application/x-www-form-urlencoded; charset=utf-8; foo=bar",
            "application/json; charset=iso-8859-1",
            "application/json; foo=bar",
            "application/json; charset=utf-8; foo=bar"
        )) {
            boolean isJson = badCt.startsWith("application/json");
            String path = isJson ? "/mcp" : "/oauth/token";
            MockHttpServletRequest badCtReq = new MockHttpServletRequest("POST", path);
            badCtReq.setServletPath(path);
            badCtReq.addHeader(HttpHeaders.CONTENT_TYPE, badCt);
            badCtReq.setContent((isJson ? "{}" : "a=1").getBytes(StandardCharsets.UTF_8));
            MockHttpServletResponse badCtResp = new MockHttpServletResponse();
            MockFilterChain badCtChain = new MockFilterChain();
            bodyFilter.doFilter(badCtReq, badCtResp, badCtChain);
            assertThat(badCtChain.getRequest()).as("badCt=%s", badCt).isNull();
            assertThat(badCtResp.getStatus()).as("badCt=%s", badCt).isEqualTo(415);
            assertThat(badCtResp.getContentAsString())
                .isEqualTo(isJson ? "{\"code\":\"UNSUPPORTED_MEDIA_TYPE\"}" : "{\"error\":\"invalid_request\"}");
            assertRefusalNoCacheHeaders(badCtResp);
        }

        // 4b. /mcp oversized query string is also rejected uniformly with 400 INVALID_REQUEST
        MockHttpServletRequest mcpHugeQuery = new MockHttpServletRequest("POST", "/mcp");
        mcpHugeQuery.setServletPath("/mcp");
        mcpHugeQuery.setContentType("application/json");
        mcpHugeQuery.setQueryString("a=" + "x".repeat(500_000));
        mcpHugeQuery.setContent("{}".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse mcpHugeQueryResp = new MockHttpServletResponse();
        MockFilterChain mcpHugeQueryChain = new MockFilterChain();
        bodyFilter.doFilter(mcpHugeQuery, mcpHugeQueryResp, mcpHugeQueryChain);
        assertThat(mcpHugeQueryChain.getRequest()).isNull();
        assertThat(mcpHugeQueryResp.getStatus()).isEqualTo(400);
        assertThat(mcpHugeQueryResp.getContentAsString()).isEqualTo("{\"code\":\"INVALID_REQUEST\"}");
        assertRefusalNoCacheHeaders(mcpHugeQueryResp);

        StringBuilder multiParamHuge = new StringBuilder();
        for (int i = 0; i < 62; i++) {
            if (i > 0) {
                multiParamHuge.append('&');
            }
            multiParamHuge.append('p').append(i).append('=').append("a".repeat(8_192));
        }
        MockHttpServletRequest mcpMultiHugeQuery = new MockHttpServletRequest("POST", "/mcp");
        mcpMultiHugeQuery.setServletPath("/mcp");
        mcpMultiHugeQuery.setQueryString(multiParamHuge.toString());
        mcpMultiHugeQuery.addHeader(HttpHeaders.CONTENT_TYPE, "application/json");
        mcpMultiHugeQuery.setContent("{}".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse mcpMultiHugeQueryResp = new MockHttpServletResponse();
        MockFilterChain mcpMultiHugeQueryChain = new MockFilterChain();
        bodyFilter.doFilter(mcpMultiHugeQuery, mcpMultiHugeQueryResp, mcpMultiHugeQueryChain);
        assertThat(mcpMultiHugeQueryChain.getRequest()).isNull();
        assertThat(mcpMultiHugeQueryResp.getStatus()).isEqualTo(400);
        assertThat(mcpMultiHugeQueryResp.getContentAsString()).isEqualTo("{\"code\":\"INVALID_REQUEST\"}");
        assertRefusalNoCacheHeaders(mcpMultiHugeQueryResp);
        assertThatThrownBy(() -> McpSecurityConfiguration.parseStrictQueryParameters(multiParamHuge.toString()))
            .isInstanceOf(McpSecurityConfiguration.MalformedFormBodyException.class);

        // 5. MalformedFormBodyException thrown inside downstream filterChain is translated to 400 (never 500)
        MockHttpServletRequest downstreamReq = new MockHttpServletRequest("POST", "/oauth/token");
        downstreamReq.setServletPath("/oauth/token");
        downstreamReq.setContentType("application/x-www-form-urlencoded");
        downstreamReq.setContent("grant_type=authorization_code".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse downstreamResp = new MockHttpServletResponse();
        bodyFilter.doFilter(downstreamReq, downstreamResp, (_, _) -> McpSecurityConfiguration.parseStrictQueryParameters("a=%GG"));
        assertThat(downstreamResp.getStatus()).isEqualTo(400);
        assertThat(downstreamResp.getContentAsString()).isEqualTo("{\"error\":\"invalid_request\"}");
        assertRefusalNoCacheHeaders(downstreamResp);

        // 6. Bracketed non-IPv6, zone-ID IPv6, forbidden ?/#/; chars, and padded Host headers -> 403
        Filter hostFilter = enabledOAuthFilters().getFirst();
        for (String badHost : List.of(
            "[localhost]",
            "[127.0.0.1]",
            "[::1%25eth0]",
            "localhost?x",
            "localhost#x",
            "localhost;x",
            " localhost "
        )) {
            MockHttpServletRequest hostReq = new MockHttpServletRequest("POST", "/oauth/token");
            hostReq.setServletPath("/oauth/token");
            hostReq.addHeader(HttpHeaders.HOST, badHost);
            MockHttpServletResponse hostResp = new MockHttpServletResponse();
            MockFilterChain hostChain = new MockFilterChain();
            hostFilter.doFilter(hostReq, hostResp, hostChain);
            assertThat(hostChain.getRequest()).as("host=%s", badHost).isNull();
            assertThat(hostResp.getStatus()).as("host=%s", badHost).isEqualTo(403);
            assertThat(hostResp.getContentAsString()).isEqualTo("{\"code\":\"ORIGIN_REJECTED\"}");
            assertThat(hostResp.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
            assertThat(hostResp.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        }
    }

    private static void assertRefusalNoCacheHeaders(MockHttpServletResponse response) {
        assertThat(response.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(response.getHeader(HttpHeaders.PRAGMA)).isEqualTo("no-cache");
        assertThat(response.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
    }

    private static MockHttpServletRequest mcpPostRequest() {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/mcp");
        req.setServletPath("/mcp");
        req.setRemoteAddr("127.0.0.1");
        req.addHeader(HttpHeaders.HOST, "127.0.0.1:39124");
        req.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + MCP_TOKEN);
        return req;
    }

    private static List<Filter> enabledOAuthFilters() {
        WebSecuritySettings settings = new WebSecuritySettings(
            AdminAuthMode.TOKEN,
            SecretValue.of(MCP_TOKEN),
            SecretValue.of(ADMIN_TOKEN),
            ADMIN_ORIGIN,
            "", "", null, "", null, "", "", false
        );
        ObjectProvider<OAuthServerSettings> oauthProvider = enabledOAuthProvider();
        ObjectProvider<OAuthServerSettings.RuntimePolicyHolder> policyProvider = new ObjectProvider<>() {
            @Override
            public OAuthServerSettings.@Nullable RuntimePolicyHolder getIfAvailable() {
                return null;
            }
        };
        return new McpSecurityConfiguration()
            .oauthEndpointsSecurityFilterChain(settings, oauthProvider, policyProvider)
            .getFilters();
    }

    private static ObjectProvider<OAuthServerSettings> enabledOAuthProvider() {
        OAuthServerSettings enabledOAuth = new OAuthServerSettings(
            true,
            false,
            "https://mcp.opermand.test",
            "https://admin.opermand.test",
            "https://mcp.opermand.test",
            null
        );
        return new ObjectProvider<>() {
            @Override
            public @NonNull OAuthServerSettings getIfAvailable(@NonNull Supplier<OAuthServerSettings> defaultSupplier) {
                return enabledOAuth;
            }
        };
    }

    private static HttpServletRequest streamingPostRequest(
        long contentLengthLong,
        String rawContentLengthHeader,
        long streamTotalBytes,
        AtomicLong bytesReadCounter
    ) {
        MockHttpServletRequest base = new MockHttpServletRequest("POST", "/mcp");
        base.setServletPath("/mcp");
        if (rawContentLengthHeader != null) {
            base.addHeader(HttpHeaders.CONTENT_LENGTH, rawContentLengthHeader);
        }
        return new HttpServletRequestWrapper(base) {
            @Override
            public int getContentLength() {
                return contentLengthLong > Integer.MAX_VALUE ? -1 : (int) contentLengthLong;
            }

            @Override
            public long getContentLengthLong() {
                return contentLengthLong;
            }

            @Override
            public ServletInputStream getInputStream() {
                return new ServletInputStream() {
                    private long remaining = streamTotalBytes;

                    @Override
                    public int read() {
                        if (remaining <= 0L) {
                            return -1;
                        }
                        remaining--;
                        bytesReadCounter.incrementAndGet();
                        return 'a';
                    }

                    @Override
                    public int read(byte @org.jspecify.annotations.NonNull [] b, int off, int len) {
                        if (remaining <= 0L) {
                            return -1;
                        }
                        int chunk = (int) Math.min(len, remaining);
                        java.util.Arrays.fill(b, off, off + chunk, (byte) 'a');
                        remaining -= chunk;
                        bytesReadCounter.addAndGet(chunk);
                        return chunk;
                    }

                    @Override
                    public boolean isFinished() {
                        return remaining <= 0L;
                    }

                    @Override
                    public boolean isReady() {
                        return true;
                    }

                    @Override
                    public void setReadListener(ReadListener readListener) {
                    }
                };
            }
        };
    }

    private static HttpServletRequest withNullHeaderEnumeration(
        HttpServletRequest base,
        String targetHeader,
        String fallbackSingleValue
    ) {
        return new HttpServletRequestWrapper(base) {
            @Override
            public Enumeration<String> getHeaders(String name) {
                if (targetHeader.equalsIgnoreCase(name)) {
                    return null;
                }
                return super.getHeaders(name);
            }

            @Override
            public String getHeader(String name) {
                if (targetHeader.equalsIgnoreCase(name)) {
                    return fallbackSingleValue;
                }
                return super.getHeader(name);
            }
        };
    }

    private static HttpServletRequest withSingleNullHeaderElement(HttpServletRequest base, String targetHeader) {
        return new HttpServletRequestWrapper(base) {
            @Override
            public Enumeration<String> getHeaders(String name) {
                if (targetHeader.equalsIgnoreCase(name)) {
                    return Collections.enumeration(Collections.singletonList(null));
                }
                return super.getHeaders(name);
            }
        };
    }

    private static Filter mcpFilter(String adminOrigin) throws Exception {
        return mcpFilters(adminOrigin).getFirst();
    }

    private static List<Filter> mcpFilters(String adminOrigin) throws Exception {
        WebSecuritySettings settings = new WebSecuritySettings(
            AdminAuthMode.TOKEN,
            SecretValue.of(MCP_TOKEN),
            SecretValue.of(ADMIN_TOKEN),
            adminOrigin,
            "", "", null, "", null, "", "", false
        );
        ObjectProvider<Clock> clockProvider = new ObjectProvider<>() {
            @Override
            public Clock getIfAvailable() {
                return FIXED_CLOCK;
            }
        };
        return new McpSecurityConfiguration().mcpSecurityFilterChain(settings, clockProvider).getFilters();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-1021")
    @Test
    @DisplayName("McpRequestBodyLimitFilter and BoundedBodyHttpServletRequest reject invalid/non-UTF-8 charsets and unsupported media types")
    void rejectsUnsupportedCharsetsAndMediaTypes() throws Exception {
        Filter bodyLimitFilter = new McpSecurityConfiguration.McpRequestBodyLimitFilter(McpSecurityConfiguration.MAX_MCP_REQUEST_BYTES);
        assertRejectsUnsupportedCharsetsAndMediaTypes(bodyLimitFilter);
    }

    private static void assertRejectsUnsupportedCharsetsAndMediaTypes(Filter bodyLimitFilter) throws Exception {
        for (String encoding : List.of("NO-SUCH-CHARSET-999", "ISO-8859-1", "UTF-16")) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/mcp");
            req.setServletPath("/mcp");
            req.setCharacterEncoding(encoding);
            req.setContent("{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
            MockHttpServletResponse resp = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();
            bodyLimitFilter.doFilter(req, resp, chain);
            assertThat(chain.getRequest()).as("encoding=%s", encoding).isNull();
            assertThat(resp.getStatus()).as("encoding=%s", encoding).isEqualTo(415);
            assertThat(resp.getContentAsString()).isEqualTo("{\"code\":\"UNSUPPORTED_MEDIA_TYPE\"}");
            assertRefusalNoCacheHeaders(resp);

            MockHttpServletRequest directReq = new MockHttpServletRequest("POST", "/mcp");
            directReq.setCharacterEncoding(encoding);
            McpSecurityConfiguration.BoundedBodyHttpServletRequest wrapped =
                new McpSecurityConfiguration.BoundedBodyHttpServletRequest(directReq, "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
            assertThatThrownBy(wrapped::getReader)
                .as("direct getReader encoding=%s", encoding)
                .isInstanceOf(McpSecurityConfiguration.MalformedFormBodyException.class);
        }
        for (String badMediaType : List.of("text/plain", "application/xml", "multipart/form-data")) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/mcp");
            req.setServletPath("/mcp");
            req.setContentType(badMediaType);
            req.setContent("payload".getBytes(StandardCharsets.UTF_8));
            MockHttpServletResponse resp = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();
            bodyLimitFilter.doFilter(req, resp, chain);
            assertThat(chain.getRequest()).as("mediaType=%s", badMediaType).isNull();
            assertThat(resp.getStatus()).as("mediaType=%s", badMediaType).isEqualTo(415);
            assertThat(resp.getContentAsString()).isEqualTo("{\"code\":\"UNSUPPORTED_MEDIA_TYPE\"}");
            assertRefusalNoCacheHeaders(resp);
        }
    }
}
