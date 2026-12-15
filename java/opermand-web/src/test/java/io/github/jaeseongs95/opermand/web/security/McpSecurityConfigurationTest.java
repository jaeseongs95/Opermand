package io.github.jaeseongs95.opermand.web.security;

import io.github.jaeseongs95.opermand.domain.auth.AdminAuthMode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import jakarta.servlet.Filter;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import io.github.jaeseongs95.opermand.app.remote.SecretValue;

/**
 * Security boundary tests for {@link McpSecurityConfiguration}'s Host/Origin DNS-rebinding defenses,
 * IPv6 literal parsing, port validation, and configured admin origin matching.
 */
class McpSecurityConfigurationTest {

    private static final String MCP_TOKEN = "mcp-secret-token-12345678";
    private static final String ADMIN_TOKEN = "admin-secret-token-123456";
    private static final String ADMIN_ORIGIN = "https://admin.opermand.test";
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-01T00:00:00Z"), ZoneOffset.UTC);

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
        withoutOrigin.doFilter(originWithEmptyConfig, emptyConfigResp, new MockFilterChain());
        assertThat(emptyConfigResp.getStatus()).isEqualTo(403);
        assertThat(emptyConfigResp.getContentAsString()).isEqualTo("{\"code\":\"ORIGIN_REJECTED\"}");

        MockHttpServletRequest nonLoopbackWithoutOrigin = new MockHttpServletRequest("GET", "/health");
        nonLoopbackWithoutOrigin.setServletPath("/health");
        nonLoopbackWithoutOrigin.addHeader(HttpHeaders.HOST, "admin.opermand.test");
        MockHttpServletResponse nonLoopbackResp = new MockHttpServletResponse();
        withoutOrigin.doFilter(nonLoopbackWithoutOrigin, nonLoopbackResp, new MockFilterChain());
        assertThat(nonLoopbackResp.getStatus()).isEqualTo(403);
    }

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
        filter.doFilter(health, healthResp, new MockFilterChain());
        assertThat(healthResp.getStatus()).isEqualTo(403);
    }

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
            filter.doFilter(crossSite, resp, new MockFilterChain());
            assertThat(resp.getStatus()).isEqualTo(403);
            assertThat(resp.getContentAsString()).isEqualTo("{\"code\":\"ORIGIN_REJECTED\"}");
        }

        for (int i = 0; i < 11; i++) {
            MockHttpServletRequest noAuth = new MockHttpServletRequest("POST", "/mcp");
            noAuth.setServletPath("/mcp");
            noAuth.setRemoteAddr("127.0.0.1");
            noAuth.addHeader(HttpHeaders.HOST, "127.0.0.1:39124");
            MockHttpServletResponse resp = new MockHttpServletResponse();
            filter.doFilter(noAuth, resp, new MockFilterChain());
            assertThat(resp.getStatus()).isEqualTo(401);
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

        MockHttpServletRequest sameOriginWithToken = new MockHttpServletRequest("POST", "/mcp");
        sameOriginWithToken.setServletPath("/mcp");
        sameOriginWithToken.setRemoteAddr("127.0.0.1");
        sameOriginWithToken.addHeader(HttpHeaders.HOST, "127.0.0.1:39124");
        sameOriginWithToken.addHeader("Sec-Fetch-Site", "same-origin");
        sameOriginWithToken.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + MCP_TOKEN);
        MockHttpServletResponse okResp = new MockHttpServletResponse();
        MockFilterChain okChain = new MockFilterChain();
        filter.doFilter(sameOriginWithToken, okResp, okChain);
        assertThat(okResp.getStatus()).isEqualTo(200);
        assertThat(okChain.getRequest()).isNotNull();

        MockHttpServletRequest dualOriginWithToken = new MockHttpServletRequest("POST", "/mcp");
        dualOriginWithToken.setServletPath("/mcp");
        dualOriginWithToken.setRemoteAddr("127.0.0.1");
        dualOriginWithToken.addHeader(HttpHeaders.HOST, "127.0.0.1:39124");
        dualOriginWithToken.addHeader(HttpHeaders.ORIGIN, ADMIN_ORIGIN);
        dualOriginWithToken.addHeader(HttpHeaders.ORIGIN, "https://evil.example");
        dualOriginWithToken.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + MCP_TOKEN);
        MockHttpServletResponse dualOriginResp = new MockHttpServletResponse();
        MockFilterChain dualOriginChain = new MockFilterChain();
        filter.doFilter(dualOriginWithToken, dualOriginResp, dualOriginChain);
        assertThat(dualOriginChain.getRequest()).isNull();
        assertThat(dualOriginResp.getStatus()).isEqualTo(403);
        assertThat(dualOriginResp.getContentAsString()).isEqualTo("{\"code\":\"ORIGIN_REJECTED\"}");

        MockHttpServletRequest commaOriginWithToken = new MockHttpServletRequest("POST", "/mcp");
        commaOriginWithToken.setServletPath("/mcp");
        commaOriginWithToken.setRemoteAddr("127.0.0.1");
        commaOriginWithToken.addHeader(HttpHeaders.HOST, "127.0.0.1:39124");
        commaOriginWithToken.addHeader(HttpHeaders.ORIGIN, ADMIN_ORIGIN + ", https://evil.example");
        commaOriginWithToken.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + MCP_TOKEN);
        MockHttpServletResponse commaOriginResp = new MockHttpServletResponse();
        MockFilterChain commaOriginChain = new MockFilterChain();
        filter.doFilter(commaOriginWithToken, commaOriginResp, commaOriginChain);
        assertThat(commaOriginChain.getRequest()).isNull();
        assertThat(commaOriginResp.getStatus()).isEqualTo(403);
        assertThat(commaOriginResp.getContentAsString()).isEqualTo("{\"code\":\"ORIGIN_REJECTED\"}");

        MockHttpServletRequest dualSecFetch = new MockHttpServletRequest("POST", "/mcp");
        dualSecFetch.setServletPath("/mcp");
        dualSecFetch.setRemoteAddr("127.0.0.1");
        dualSecFetch.addHeader(HttpHeaders.HOST, "127.0.0.1:39124");
        dualSecFetch.addHeader("Sec-Fetch-Site", "same-origin");
        dualSecFetch.addHeader("Sec-Fetch-Site", "cross-site");
        dualSecFetch.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + MCP_TOKEN);
        MockHttpServletResponse dualSecFetchResp = new MockHttpServletResponse();
        MockFilterChain dualSecFetchChain = new MockFilterChain();
        filter.doFilter(dualSecFetch, dualSecFetchResp, dualSecFetchChain);
        assertThat(dualSecFetchChain.getRequest()).isNull();
        assertThat(dualSecFetchResp.getStatus()).isEqualTo(403);
        assertThat(dualSecFetchResp.getContentAsString()).isEqualTo("{\"code\":\"ORIGIN_REJECTED\"}");
    }

    @Test
    @DisplayName("McpRequestBodyLimitFilter exposes form-urlencoded parameters from cached body without losing duplicate values or mutating internal arrays")
    void bodyLimitFilterPreservesFormUrlEncodedParametersFromCachedBody() throws Exception {
        Filter bodyLimitFilter = new McpSecurityConfiguration.McpRequestBodyLimitFilter(McpSecurityConfiguration.MAX_MCP_REQUEST_BYTES);
        MockHttpServletRequest formReq = new MockHttpServletRequest("POST", "/oauth/token");
        formReq.setServletPath("/oauth/token");
        formReq.setContentType("application/x-www-form-urlencoded; charset=UTF-8");
        formReq.setContent("grant_type=authorization_code&code=abc+123%20def&grant_type=refresh_token&empty&bad=%ZZ&".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse resp = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        bodyLimitFilter.doFilter(formReq, resp, chain);

        assertThat(resp.getStatus()).isEqualTo(200);
        HttpServletRequest wrapped = (HttpServletRequest) chain.getRequest();
        assertThat(wrapped).isNotNull();
        assertThat(wrapped.getParameter("grant_type")).isEqualTo("authorization_code");
        assertThat(wrapped.getParameterValues("grant_type")).containsExactly("authorization_code", "refresh_token");
        assertThat(wrapped.getParameter("code")).isEqualTo("abc 123 def");
        assertThat(wrapped.getParameter("empty")).isEqualTo("");
        assertThat(wrapped.getParameter("bad")).isNull();
        assertThat(wrapped.getParameter("missing")).isNull();
        assertThat(wrapped.getParameterValues("missing")).isNull();
        assertThat(java.util.Collections.list(wrapped.getParameterNames())).containsExactly("grant_type", "code", "empty");

        // Returned map is unmodifiable and arrays are defensively cloned
        java.util.Map<String, String[]> paramMap = wrapped.getParameterMap();
        assertThatThrownBy(() -> paramMap.put("x", new String[] {"1"})).isInstanceOf(UnsupportedOperationException.class);
        paramMap.get("code")[0] = "tampered";
        assertThat(wrapped.getParameter("code")).isEqualTo("abc 123 def");

        // Non-form content type does not parse JSON body as form parameters
        MockHttpServletRequest jsonReq = new MockHttpServletRequest("POST", "/oauth/register");
        jsonReq.setServletPath("/oauth/register");
        jsonReq.setContentType("application/json");
        jsonReq.setContent("{\"client_name\":\"demo\"}".getBytes(StandardCharsets.UTF_8));
        MockFilterChain jsonChain = new MockFilterChain();
        bodyLimitFilter.doFilter(jsonReq, new MockHttpServletResponse(), jsonChain);
        HttpServletRequest wrappedJson = (HttpServletRequest) jsonChain.getRequest();
        assertThat(wrappedJson.getParameterMap()).isEmpty();
    }

    @Test
    @DisplayName("fails closed when configured adminOrigin has invalid URI syntax or no host component")
    void failsClosedOnInvalidOrHostlessAdminOrigin() throws Exception {
        Filter malformedOriginFilter = mcpFilter("https://bad host/path");
        MockHttpServletRequest req1 = new MockHttpServletRequest("GET", "/health");
        req1.setServletPath("/health");
        req1.addHeader(HttpHeaders.HOST, "other.example");
        MockHttpServletResponse resp1 = new MockHttpServletResponse();
        malformedOriginFilter.doFilter(req1, resp1, new MockFilterChain());
        assertThat(resp1.getStatus()).isEqualTo(403);

        Filter hostlessOriginFilter = mcpFilter("urn:opermand:no-host");
        MockHttpServletRequest req2 = new MockHttpServletRequest("GET", "/health");
        req2.setServletPath("/health");
        req2.addHeader(HttpHeaders.HOST, "other.example");
        MockHttpServletResponse resp2 = new MockHttpServletResponse();
        hostlessOriginFilter.doFilter(req2, resp2, new MockFilterChain());
        assertThat(resp2.getStatus()).isEqualTo(403);
    }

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
            filter.doFilter(badReq, badResp, new MockFilterChain());
            assertThat(badResp.getStatus()).isEqualTo(403);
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
        filter.doFilter(nullServerNameReq, nullResp, new MockFilterChain());
        assertThat(nullResp.getStatus()).isEqualTo(403);
    }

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
        bodyLimitFilter.doFilter(overflowHeaderReq, overflowHeaderResp, new MockFilterChain());
        assertThat(overflowHeaderResp.getStatus()).isEqualTo(413);
        assertThat(overflowHeaderReads.get()).isZero();

        AtomicLong numericExceedHeaderReads = new AtomicLong();
        HttpServletRequest numericExceedReq = streamingPostRequest(
            -1L,
            Long.toString(McpSecurityConfiguration.MAX_MCP_REQUEST_BYTES + 10L),
            10_000_000L,
            numericExceedHeaderReads
        );
        MockHttpServletResponse numericExceedResp = new MockHttpServletResponse();
        bodyLimitFilter.doFilter(numericExceedReq, numericExceedResp, new MockFilterChain());
        assertThat(numericExceedResp.getStatus()).isEqualTo(413);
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
        bodyLimitFilter.doFilter(liedLengthReq, liedResp, new MockFilterChain());
        assertThat(liedResp.getStatus()).isEqualTo(413);
        assertThat(liedBytesRead.get()).isLessThanOrEqualTo(McpSecurityConfiguration.MAX_MCP_REQUEST_BYTES + 8_192L);

        // 7. Null, blank, and unknown charsets fall back to UTF-8 on getReader(), and non-positive maxBytes is rejected
        for (String encoding : new String[] {null, "   ", "NO-SUCH-CHARSET-999"}) {
            MockHttpServletRequest charsetReq = new MockHttpServletRequest("POST", "/mcp");
            charsetReq.setCharacterEncoding(encoding);
            charsetReq.setContent("{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
            MockFilterChain charsetChain = new MockFilterChain();
            bodyLimitFilter.doFilter(charsetReq, new MockHttpServletResponse(), charsetChain);
            assertThat(((HttpServletRequest) charsetChain.getRequest()).getReader().readLine()).isEqualTo("{\"ok\":true}");
        }

        assertThatThrownBy(() -> new McpSecurityConfiguration.McpRequestBodyLimitFilter(0L))
            .isInstanceOf(IllegalArgumentException.class);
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
                    public int read() throws IOException {
                        if (remaining <= 0L) {
                            return -1;
                        }
                        remaining--;
                        bytesReadCounter.incrementAndGet();
                        return 'a';
                    }

                    @Override
                    public int read(byte[] b, int off, int len) throws IOException {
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
}
