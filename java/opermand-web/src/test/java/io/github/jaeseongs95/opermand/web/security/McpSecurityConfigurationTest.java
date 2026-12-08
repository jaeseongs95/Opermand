package io.github.jaeseongs95.opermand.web.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import jakarta.servlet.Filter;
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

    private static Filter mcpFilter(String adminOrigin) throws Exception {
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
        return new McpSecurityConfiguration().mcpSecurityFilterChain(settings, clockProvider).getFilters().getFirst();
    }
}
