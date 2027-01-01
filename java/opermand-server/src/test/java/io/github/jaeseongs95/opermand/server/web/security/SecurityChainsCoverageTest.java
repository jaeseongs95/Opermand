package io.github.jaeseongs95.opermand.server.web.security;

import io.github.jaeseongs95.opermand.server.web.admin.AdminSecurityBeansAssembly;

import io.github.jaeseongs95.opermand.server.web.admin.AdminSecurityAssembly;

import io.github.jaeseongs95.opermand.web.security.SourceAddressKey;
import io.github.jaeseongs95.opermand.web.security.TokenLoginFilter;
import io.github.jaeseongs95.opermand.web.security.AdminPersistentSessionService;
import io.github.jaeseongs95.opermand.web.security.AdminPrincipal;
import io.github.jaeseongs95.opermand.web.security.AdminRequestPolicy;
import io.github.jaeseongs95.opermand.web.security.AdminRouteMatchers;
import io.github.jaeseongs95.opermand.web.security.AdminSessionCsrfTokenRepository;
import io.github.jaeseongs95.opermand.web.security.BearerTokenAuthenticationProvider;
import io.github.jaeseongs95.opermand.web.security.BearerTokenAuthenticationToken;
import io.github.jaeseongs95.opermand.web.security.BrowserSessionAdapter;
import io.github.jaeseongs95.opermand.web.security.LoginRefusalRecorder;
import io.github.jaeseongs95.opermand.web.security.LoginThrottle;
import io.github.jaeseongs95.opermand.web.security.McpSecurityConfiguration;
import io.github.jaeseongs95.opermand.web.security.OidcAdminAuthMethod;
import io.github.jaeseongs95.opermand.web.security.OwnerSubjectPolicy;
import io.github.jaeseongs95.opermand.web.security.PreAuthSessionGuard;
import io.github.jaeseongs95.opermand.web.security.SecurityRefusal;
import io.github.jaeseongs95.opermand.web.security.SessionProbeController;
import io.github.jaeseongs95.opermand.web.security.WebSecuritySettings;

import io.github.jaeseongs95.opermand.domain.auth.AdminAuthMode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;

import io.github.jaeseongs95.opermand.app.audit.RefusalStreakKind;
import io.github.jaeseongs95.opermand.app.audit.RefusalStreakLog;
import io.github.jaeseongs95.opermand.app.device.DeviceTokenService;
import io.github.jaeseongs95.opermand.app.device.DeviceTokenStore;
import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.domain.device.DeviceToken;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenId;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenSummary;
import io.github.jaeseongs95.opermand.domain.device.IssuedDeviceToken;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import org.springframework.security.core.context.SecurityContextHolder;
import org.veridger.adapter.junit5.VeridgerCase;
import org.veridger.adapter.junit5.VeridgerKind;

/**
 * Direct unit and filter-chain tests for {@link AdminSecurityAssembly}, {@link McpSecurityConfiguration},
 * {@link BearerTokenAuthenticationProvider}, and {@link BearerTokenAuthenticationToken}.
 */
@VeridgerKind("SEC")
class SecurityChainsCoverageTest {

    private static final String MCP_TOKEN = "mcp-secret-token-12345678";
    private static final String ADMIN_TOKEN = "admin-secret-token-123456";
    private static final String ORIGIN = "https://admin.opermand.test";

    @VeridgerCase("SSH_PORTAL-TC-SEC-0985")
    @Test
    @DisplayName("McpSecurityConfiguration permits GET /health, requires MCP bearer token, and throttles repeated failures")
    void exercisesMcpSecurityFilterChain() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-01T00:00:00Z"));
        WebSecuritySettings settings = new WebSecuritySettings(
            AdminAuthMode.TOKEN, SecretValue.of(MCP_TOKEN), SecretValue.of(ADMIN_TOKEN),
            ORIGIN, "", "", null, "", null, "", "", false
        );
        McpSecurityConfiguration config = new McpSecurityConfiguration();
        SecurityFilterChain chain = config.mcpSecurityFilterChain(settings, fixedProvider(clock));
        List<Filter> filters = chain.getFilters();
        Filter bearerFilter = filters.getFirst();

        // GET /health allowed unauthenticated
        MockHttpServletRequest healthReq = new MockHttpServletRequest("GET", "/health");
        healthReq.setServletPath("/health");
        MockHttpServletResponse healthResp = new MockHttpServletResponse();
        MockFilterChain healthChain = new MockFilterChain();
        bearerFilter.doFilter(healthReq, healthResp, healthChain);
        assertThat(healthChain.getRequest()).isNotNull();

        // POST /health requires auth
        MockHttpServletRequest postHealth = new MockHttpServletRequest("POST", "/health");
        postHealth.setServletPath("/health");
        MockHttpServletResponse postHealthResp = new MockHttpServletResponse();
        bearerFilter.doFilter(postHealth, postHealthResp, new MockFilterChain());
        assertThat(postHealthResp.getStatus()).isEqualTo(401);

        // Missing header, non-Bearer header, blank Bearer -> always 401 and never consume LoginThrottle
        for (int i = 0; i < 6; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/mcp");
            req.setServletPath("/mcp");
            req.setRemoteAddr("198.51.100.10");
            if (i % 3 == 1) {
                req.addHeader(HttpHeaders.AUTHORIZATION, "Basic abc");
            } else if (i % 3 == 2) {
                req.addHeader(HttpHeaders.AUTHORIZATION, "Bearer    ");
            }
            MockHttpServletResponse resp = new MockHttpServletResponse();
            bearerFilter.doFilter(req, resp, new MockFilterChain());
            assertThat(resp.getStatus()).isEqualTo(401);
        }

        // Wrong Bearer token -> 401 until 5th -> 429, 6th throttled -> 429
        for (int i = 0; i < 6; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/mcp");
            req.setServletPath("/mcp");
            req.setRemoteAddr("198.51.100.10");
            req.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN);
            MockHttpServletResponse resp = new MockHttpServletResponse();
            bearerFilter.doFilter(req, resp, new MockFilterChain());
            assertThat(resp.getStatus()).isEqualTo(i >= 4 ? 429 : 401);
        }

        // Cross-origin & disallowed Host rejected BEFORE LoginThrottle & /health bypass (never increments throttle)
        for (int i = 0; i < 8; i++) {
            MockHttpServletRequest evilOriginMcp = new MockHttpServletRequest("POST", "/mcp");
            evilOriginMcp.setServletPath("/mcp");
            evilOriginMcp.setRemoteAddr("198.51.100.11");
            evilOriginMcp.addHeader(HttpHeaders.ORIGIN, "https://evil.example");
            MockHttpServletResponse evilOriginResp = new MockHttpServletResponse();
            bearerFilter.doFilter(evilOriginMcp, evilOriginResp, new MockFilterChain());
            assertThat(evilOriginResp.getStatus()).isEqualTo(403);
            assertThat(evilOriginResp.getContentAsString()).contains("ORIGIN_REJECTED");

            MockHttpServletRequest evilHostHealth = new MockHttpServletRequest("GET", "/health");
            evilHostHealth.setServletPath("/health");
            evilHostHealth.setRemoteAddr("198.51.100.11");
            evilHostHealth.addHeader(HttpHeaders.HOST, "rebinding.evil.example:39124");
            MockHttpServletResponse evilHostResp = new MockHttpServletResponse();
            bearerFilter.doFilter(evilHostHealth, evilHostResp, new MockFilterChain());
            assertThat(evilHostResp.getStatus()).isEqualTo(403);
            assertThat(evilHostResp.getContentAsString()).contains("ORIGIN_REJECTED");
        }

        // Valid MCP token succeeds and populates ROLE_MCP (proving rejected origins/hosts did NOT poison LoginThrottle)
        MockHttpServletRequest okReq = new MockHttpServletRequest("POST", "/mcp");
        okReq.setServletPath("/mcp");
        okReq.setRemoteAddr("198.51.100.11");
        okReq.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + MCP_TOKEN);
        MockHttpServletResponse okResp = new MockHttpServletResponse();
        MockFilterChain okChain = new MockFilterChain();
        bearerFilter.doFilter(okReq, okResp, okChain);
        assertThat(okChain.getRequest()).isNotNull();

        // Agent-scoped MCP token authenticates as OwnerId("mcp:claude")
        WebSecuritySettings agentSettings = new WebSecuritySettings(
            AdminAuthMode.TOKEN, SecretValue.of(MCP_TOKEN), SecretValue.of(ADMIN_TOKEN),
            ORIGIN, "", "", null, "", null, "", "", false, false, false,
            null, null, Duration.ofMinutes(15), Map.of("claude", SecretValue.of("claude-agent-secret-token-1"))
        );
        Filter agentFilter = config.mcpSecurityFilterChain(agentSettings, fixedProvider(clock)).getFilters().getFirst();
        MockHttpServletRequest agentReq = new MockHttpServletRequest("POST", "/mcp");
        agentReq.setServletPath("/mcp");
        agentReq.setRemoteAddr("198.51.100.12");
        agentReq.addHeader(HttpHeaders.AUTHORIZATION, "Bearer claude-agent-secret-token-1");
        MockHttpServletResponse agentResp = new MockHttpServletResponse();
        final Object[] capturedPrincipal = new Object[1];
        agentFilter.doFilter(agentReq, agentResp, (_, _) -> {
            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            capturedPrincipal[0] = auth != null ? auth.getPrincipal() : null;
        });
        assertThat(capturedPrincipal[0]).isEqualTo(new OwnerId("mcp:claude"));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0986")
    @Test
    @DisplayName("BearerTokenAuthenticationProvider authenticates owner and device tokens and rejects revoked or malformed credentials")
    void exercisesBearerTokenProviderAndToken() {
        Clock clock = Clock.fixed(Instant.parse("2026-12-01T00:00:00Z"), ZoneOffset.UTC);
        WebSecuritySettings settings = new WebSecuritySettings(
            AdminAuthMode.TOKEN, SecretValue.of(MCP_TOKEN), SecretValue.of(ADMIN_TOKEN),
            ORIGIN, "", "", null, "", null, "", "", false
        );
        InMemoryDeviceStore store = new InMemoryDeviceStore();
        DeviceTokenService devices = new DeviceTokenService(store, _ -> { }, new Sha256Digester(), clock, new java.security.SecureRandom());
        LoginRefusalRecorder recorder = new LoginRefusalRecorder(new NoopStreakLog(), clock);
        BearerTokenAuthenticationProvider provider = new BearerTokenAuthenticationProvider(settings, devices, recorder);

        assertThat(provider.supports(BearerTokenAuthenticationToken.class)).isTrue();
        assertThat(provider.supports(UsernamePasswordAuthenticationToken.class)).isFalse();
        assertThat(provider.authenticate(UsernamePasswordAuthenticationToken.unauthenticated("u", "p"))).isNull();

        SourceAddressKey src = SourceAddressKey.fromRemoteAddr("198.51.100.20");
        BearerTokenAuthenticationToken unauthOwner = BearerTokenAuthenticationToken.unauthenticated(ADMIN_TOKEN, src);
        assertThat(unauthOwner.sourceAddress()).isEqualTo(src);
        assertThat(unauthOwner.getCredentials()).isEqualTo(ADMIN_TOKEN);
        assertThat(unauthOwner.getPrincipal()).isNull();

        Authentication ownerAuth = provider.authenticate(unauthOwner);
        assertThat(ownerAuth).isNotNull();
        assertThat(ownerAuth.isAuthenticated()).isTrue();
        assertThat(ownerAuth.getPrincipal()).isInstanceOf(AdminPrincipal.OwnerToken.class);
        assertThat(((BearerTokenAuthenticationToken) ownerAuth).sourceAddress()).isEqualTo(src);
        assertThat(ownerAuth.getCredentials()).isNull();

        IssuedDeviceToken issued = devices.issue("cli-device", "owner");
        Authentication devAuth = provider.authenticate(BearerTokenAuthenticationToken.unauthenticated(issued.token(), src));
        assertThat(devAuth).isNotNull();
        assertThat(devAuth.getPrincipal()).isInstanceOf(AdminPrincipal.Device.class);

        // Secret mismatch
        String wrongSecret = "pdt1." + issued.id().value() + "." + "A".repeat(43);
        assertThatThrownBy(() -> provider.authenticate(BearerTokenAuthenticationToken.unauthenticated(wrongSecret, src)))
            .isInstanceOf(BadCredentialsException.class);

        // Unknown device id
        String unknownDev = "pdt1." + "Z".repeat(22) + "." + "A".repeat(43);
        assertThatThrownBy(() -> provider.authenticate(BearerTokenAuthenticationToken.unauthenticated(unknownDev, src)))
            .isInstanceOf(BadCredentialsException.class);

        // Invalid device token format
        assertThatThrownBy(() -> provider.authenticate(BearerTokenAuthenticationToken.unauthenticated("pdt1.bad", src)))
            .isInstanceOf(BadCredentialsException.class);

        // Revoked device token
        devices.revoke(issued.id(), "owner");
        assertThatThrownBy(() -> provider.authenticate(BearerTokenAuthenticationToken.unauthenticated(issued.token(), src)))
            .isInstanceOf(BadCredentialsException.class);

        // Non-device wrong bearer token & empty token
        assertThatThrownBy(() -> provider.authenticate(BearerTokenAuthenticationToken.unauthenticated("not-valid", src)))
            .isInstanceOf(BadCredentialsException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0987")
    @Test
    @DisplayName("AdminSecurityAssembly enforces maintenance, bearer API, device route scope, Origin, CSRF, session expiry, and logout chains")
    void exercisesAdminSecurityFilterChains() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-01T00:00:00Z"));
        try (AnnotationConfigWebApplicationContext ctx = new AnnotationConfigWebApplicationContext()) {
            ctx.setServletContext(new MockServletContext());
            ctx.addBeanFactoryPostProcessor(bf -> bf.registerSingleton("testClock", clock));
            ctx.register(TokenAdminIntegrationConfig.class);
            ctx.refresh();

            MockMvc mvc = MockMvcBuilders.webAppContextSetup(ctx)
                .addFilters(ctx.getBean("springSecurityFilterChain", Filter.class))
                .build();

            DeviceTokenService devices = ctx.getBean(DeviceTokenService.class);
            IssuedDeviceToken dev = devices.issue("laptop", "owner");
            BrowserSessionAdapter sessionAdapter = ctx.getBean(BrowserSessionAdapter.class);

            // 1. Maintenance chain: owner bearer ok, bad Origin rejected, blank bearer 401, device bearer 401 -> 5th 429 -> 6th 429
            mvc.perform(get("/api/maintenance/status").servletPath("/api/maintenance/status")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk());
            mvc.perform(get("/api/maintenance/status").servletPath("/api/maintenance/status")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                    .header(HttpHeaders.ORIGIN, "https://evil.example"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ORIGIN_REJECTED"));
            mvc.perform(get("/api/maintenance/status").servletPath("/api/maintenance/status"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
            mvc.perform(get("/api/maintenance/status").servletPath("/api/maintenance/status")
                    .header(HttpHeaders.AUTHORIZATION, "Basic dXNlcjpwYXNz"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
            mvc.perform(get("/api/maintenance/status").servletPath("/api/maintenance/status")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer   "))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
            mvc.perform(get("/api/maintenance/status").servletPath("/api/maintenance/status")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer extra-token-00000000"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
            for (int i = 0; i < 6; i++) {
                mvc.perform(get("/api/maintenance/status").servletPath("/api/maintenance/status")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + dev.token())
                        .with(req -> {
                            req.setRemoteAddr("198.51.100.30");
                            return req;
                        }))
                    .andExpect(i >= 4 ? status().isTooManyRequests() : status().isUnauthorized());
            }

            // 2. Bearer API chain: owner token allowed everywhere; device token allowed on ownerOrDevice/static/sessionProbe/downloadCapability, 403 on owner-only
            mvc.perform(get("/api/capacity").servletPath("/api/capacity")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
                .andExpect(status().isOk());
            mvc.perform(get("/api/capacity").servletPath("/api/capacity")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer second-token-00000000"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
            // Direct BearerAuthFilter null-enumeration fallback still extracts single Authorization header
            Filter maintenanceBearerFilter = ctx.getBean("maintenanceSecurityFilterChain", SecurityFilterChain.class).getFilters().get(2);
            HttpServletRequest nullEnumBearerReq = nullEnumAuthorizationRequest();
            MockHttpServletResponse fallbackBearerResp = new MockHttpServletResponse();
            MockFilterChain fallbackBearerChain = new MockFilterChain();
            maintenanceBearerFilter.doFilter(nullEnumBearerReq, fallbackBearerResp, fallbackBearerChain);
            assertThat(fallbackBearerResp.getStatus()).isEqualTo(200);
            assertThat(fallbackBearerChain.getRequest()).isNotNull();
            mvc.perform(get("/api/targets").servletPath("/api/targets")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + dev.token()))
                .andExpect(status().isOk());
            mvc.perform(get("/api/capacity").servletPath("/api/capacity")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + dev.token()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
            mvc.perform(get("/api/session").servletPath("/api/session")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + dev.token()))
                .andExpect(status().isOk());
            mvc.perform(get("/downloads/" + "a".repeat(48) + "/" + "b".repeat(32))
                    .servletPath("/downloads/" + "a".repeat(48) + "/" + "b".repeat(32))
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + dev.token()))
                .andExpect(status().isOk());
            mvc.perform(get("/assets/app.js").servletPath("/assets/app.js")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + dev.token()))
                .andExpect(status().isOk());
            mvc.perform(get("/api/targets").servletPath("/api/targets")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + dev.token())
                    .header(HttpHeaders.ORIGIN, "https://evil.example"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ORIGIN_REJECTED"));

            // 3. Browser chain: Origin checks, login -> session -> CSRF refusal -> expired session (protected vs public routes) -> logout
            mvc.perform(post("/api/capacity").servletPath("/api/capacity"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ORIGIN_REJECTED"));
            mvc.perform(get("/api/session").servletPath("/api/session").header(HttpHeaders.ORIGIN, "https://evil.example"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ORIGIN_REJECTED"));

            MvcResult loginRes = mvc.perform(post(TokenLoginFilter.LOGIN_PATH).servletPath(TokenLoginFilter.LOGIN_PATH)
                    .contentType(org.springframework.http.MediaType.APPLICATION_FORM_URLENCODED)
                    .header(HttpHeaders.ORIGIN, ORIGIN)
                    .param("token", ADMIN_TOKEN))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "/"))
                .andReturn();
            MockHttpSession authedSession = (MockHttpSession) loginRes.getRequest().getSession(false);
            assertThat(authedSession).isNotNull();
            jakarta.servlet.http.Cookie loginCookie = loginRes.getResponse().getCookie(BrowserSessionAdapter.COOKIE_NAME);
            assertThat(loginCookie).isNotNull();

            // Active HttpSession without persistent cookie is rejected (401); valid session + cookie without CSRF -> 403 CSRF_REJECTED
            mvc.perform(post("/api/capacity").servletPath("/api/capacity")
                    .session(authedSession)
                    .header(HttpHeaders.ORIGIN, ORIGIN))
                .andExpect(status().isUnauthorized());
            mvc.perform(post("/api/capacity").servletPath("/api/capacity")
                    .session(authedSession)
                    .cookie(loginCookie)
                    .header(HttpHeaders.ORIGIN, ORIGIN))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("CSRF_REJECTED"));

            // Fetch real CSRF token via GET /api/session
            String probeJson = mvc.perform(get("/api/session").servletPath("/api/session").session(authedSession).cookie(loginCookie))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
            String csrfToken = tools.jackson.databind.json.JsonMapper.builder().build().readTree(probeJson).path("csrfToken").asString();
            assertThat(csrfToken).isNotBlank();

            // Valid CSRF token with missing or mismatched Origin must still be rejected by BrowserOriginFilter with ORIGIN_REJECTED
            MvcResult missingOriginWithCsrf = mvc.perform(post("/api/capacity").servletPath("/api/capacity")
                    .session(authedSession)
                    .cookie(loginCookie)
                    .header(AdminSessionCsrfTokenRepository.CSRF_HEADER_NAME, csrfToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ORIGIN_REJECTED"))
                .andReturn();
            assertThat(missingOriginWithCsrf.getResponse().getHeaders(HttpHeaders.SET_COOKIE)).isEmpty();

            MvcResult evilOriginWithCsrf = mvc.perform(post("/api/capacity").servletPath("/api/capacity")
                    .session(authedSession)
                    .cookie(loginCookie)
                    .header(AdminSessionCsrfTokenRepository.CSRF_HEADER_NAME, csrfToken)
                    .header(HttpHeaders.ORIGIN, "https://evil.example"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ORIGIN_REJECTED"))
                .andReturn();
            assertThat(evilOriginWithCsrf.getResponse().getHeaders(HttpHeaders.SET_COOKIE)).isEmpty();

            var logoutResult = mvc.perform(post("/logout").servletPath("/logout")
                    .secure(false)
                    .session(authedSession)
                    .cookie(loginCookie)
                    .header(AdminSessionCsrfTokenRepository.CSRF_HEADER_NAME, csrfToken)
                    .header(HttpHeaders.ORIGIN, ORIGIN))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "/signed-out"))
                .andReturn();
            List<String> logoutCookies = logoutResult.getResponse().getHeaders(HttpHeaders.SET_COOKIE);
            assertThat(logoutCookies).hasSize(2);
            assertThat(logoutCookies)
                .anySatisfy(h -> assertThat(h).contains(BrowserSessionAdapter.COOKIE_NAME + "=").contains("Max-Age=0").contains("Secure").contains("HttpOnly").contains("SameSite=Lax"))
                .anySatisfy(h -> assertThat(h).contains(BrowserSessionAdapter.PREAUTH_COOKIE_NAME + "=").contains("Max-Age=0").contains("Secure").contains("HttpOnly").contains("SameSite=Lax"));

            // Expired browser session on protected route -> 401 UNAUTHENTICATED; on public routes -> invalidated & allowed through
            MockHttpSession expProtected = new MockHttpSession();
            sessionAdapter.markAuthenticated(expProtected);
            MockHttpSession expProbe = new MockHttpSession();
            sessionAdapter.markAuthenticated(expProbe);
            MockHttpSession expStatic = new MockHttpSession();
            sessionAdapter.markAuthenticated(expStatic);
            MockHttpSession expDownload = new MockHttpSession();
            sessionAdapter.markAuthenticated(expDownload);
            MockHttpSession expLogin = new MockHttpSession();
            sessionAdapter.markAuthenticated(expLogin);
            clock.advance(Duration.ofMinutes(35));

            mvc.perform(get("/api/capacity").servletPath("/api/capacity").session(expProtected))
                .andExpect(status().isUnauthorized());
            mvc.perform(get("/api/session").servletPath("/api/session").session(expProbe))
                .andExpect(status().isOk());
            mvc.perform(get("/assets/app.js").servletPath("/assets/app.js").session(expStatic))
                .andExpect(status().isOk());
            mvc.perform(get("/downloads/" + "a".repeat(48) + "/" + "b".repeat(32))
                    .servletPath("/downloads/" + "a".repeat(48) + "/" + "b".repeat(32))
                    .session(expDownload))
                .andExpect(status().isOk());
            assertThat(expDownload.isInvalid()).isTrue();
            mvc.perform(post(TokenLoginFilter.LOGIN_PATH).servletPath(TokenLoginFilter.LOGIN_PATH)
                    .contentType(org.springframework.http.MediaType.APPLICATION_FORM_URLENCODED)
                    .session(expLogin)
                    .header(HttpHeaders.ORIGIN, ORIGIN)
                    .param("token", ADMIN_TOKEN))
                .andExpect(status().isFound());

            // 4. Role matrix (VIEWER/OPERATOR) + step-up reauth + persistent cookie restore/compromise filters
            mvc.perform(get("/api/targets").servletPath("/api/targets")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer viewer-token-secret-1234"))
                .andExpect(status().isOk());
            mvc.perform(get("/api/environment").servletPath("/api/environment")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer viewer-token-secret-1234"))
                .andExpect(status().isForbidden());
            mvc.perform(post("/api/capacity").servletPath("/api/capacity")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer viewer-token-secret-1234"))
                .andExpect(status().isForbidden());
            mvc.perform(post("/api/" + "a".repeat(48) + "/approve").servletPath("/api/" + "a".repeat(48) + "/approve")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer viewer-token-secret-1234"))
                .andExpect(status().isForbidden());

            mvc.perform(post("/api/" + "a".repeat(48) + "/approve").servletPath("/api/" + "a".repeat(48) + "/approve")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer operator-token-secret-123"))
                .andExpect(status().isOk());
            mvc.perform(post("/api/capacity").servletPath("/api/capacity")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer operator-token-secret-123"))
                .andExpect(status().isForbidden());
            mvc.perform(get("/api/environment").servletPath("/api/environment")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer operator-token-secret-123"))
                .andExpect(status().isForbidden());
            mvc.perform(get("/api/maintenance/status").servletPath("/api/maintenance/status")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer operator-token-secret-123"))
                .andExpect(status().isUnauthorized());

            // Step-up reauth refreshes stale auth time in browser session (idle <30m, step-up >15m)
            MvcResult reauthLogin = mvc.perform(post(TokenLoginFilter.LOGIN_PATH).servletPath(TokenLoginFilter.LOGIN_PATH)
                    .contentType(org.springframework.http.MediaType.APPLICATION_FORM_URLENCODED)
                    .header(HttpHeaders.ORIGIN, ORIGIN)
                    .param("token", ADMIN_TOKEN))
                .andExpect(status().isFound())
                .andReturn();
            MockHttpSession stepUpSession = (MockHttpSession) reauthLogin.getRequest().getSession(false);
            assertThat(stepUpSession).isNotNull();
            jakarta.servlet.http.Cookie stepUpCookie = reauthLogin.getResponse().getCookie(BrowserSessionAdapter.COOKIE_NAME);
            assertThat(stepUpCookie).isNotNull();
            String stepUpProbe1 = mvc.perform(get("/api/session").servletPath("/api/session").session(stepUpSession).cookie(stepUpCookie))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            var stepUpNode1 = tools.jackson.databind.json.JsonMapper.builder().build().readTree(stepUpProbe1);
            assertThat(stepUpNode1.path("stepUpFresh").asBoolean()).isTrue();
            String stepCsrf = stepUpNode1.path("csrfToken").asString();

            clock.advance(Duration.ofMinutes(20));
            String stepUpProbe2 = mvc.perform(get("/api/session").servletPath("/api/session").session(stepUpSession).cookie(stepUpCookie))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            assertThat(tools.jackson.databind.json.JsonMapper.builder().build().readTree(stepUpProbe2).path("stepUpFresh").asBoolean()).isFalse();

            String refreshed = mvc.perform(post("/api/session/reauth").servletPath("/api/session/reauth")
                    .session(stepUpSession)
                    .cookie(stepUpCookie)
                    .header(AdminSessionCsrfTokenRepository.CSRF_HEADER_NAME, stepCsrf)
                    .header(HttpHeaders.ORIGIN, ORIGIN)
                    .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                    .content("{\"token\":\"" + ADMIN_TOKEN + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
            assertThat(tools.jackson.databind.json.JsonMapper.builder().build().readTree(refreshed).path("stepUpFresh").asBoolean()).isTrue();

            // Persistent cookie restores authentication without HttpSession, rotates cookie, and rejects invalid/compromised cookies with 401
            jakarta.servlet.http.Cookie persistentCookie = reauthLogin.getResponse().getCookie(BrowserSessionAdapter.COOKIE_NAME);
            assertThat(persistentCookie).isNotNull();

            // Public static resources, /api/source-offer, download capability, and login endpoints must NOT rotate persistent cookies or destroy pre-auth sessions
            MvcResult staticHit = mvc.perform(get("/assets/app.js").servletPath("/assets/app.js")
                    .cookie(persistentCookie))
                .andExpect(status().isOk())
                .andReturn();
            assertThat(staticHit.getResponse().getHeader(HttpHeaders.SET_COOKIE)).isNull();
            MvcResult sourceOfferHit = mvc.perform(get("/api/source-offer").servletPath("/api/source-offer")
                    .cookie(persistentCookie))
                .andExpect(status().isOk())
                .andReturn();
            assertThat(sourceOfferHit.getResponse().getHeader(HttpHeaders.SET_COOKIE)).isNull();
            MvcResult downloadHit = mvc.perform(get("/downloads/" + "a".repeat(48) + "/" + "b".repeat(32))
                    .servletPath("/downloads/" + "a".repeat(48) + "/" + "b".repeat(32))
                    .cookie(persistentCookie))
                .andExpect(status().isOk())
                .andReturn();
            assertThat(downloadHit.getResponse().getHeader(HttpHeaders.SET_COOKIE)).isNull();

            MockHttpSession preservedOauthPreAuth = new MockHttpSession();
            preservedOauthPreAuth.setAttribute("oauth2.state", "mobile-state-1");
            mvc.perform(get(OidcAdminAuthMethod.CALLBACK_PATH).servletPath(OidcAdminAuthMethod.CALLBACK_PATH)
                    .session(preservedOauthPreAuth)
                    .cookie(new jakarta.servlet.http.Cookie(BrowserSessionAdapter.COOKIE_NAME, "stale-bad-cookie")))
                .andExpect(status().isOk());
            assertThat(preservedOauthPreAuth.isInvalid()).isFalse();
            assertThat(preservedOauthPreAuth.getAttribute("oauth2.state")).isEqualTo("mobile-state-1");

            // Cross-origin POST/PUT/DELETE/GET with a valid persistent cookie must be rejected BEFORE persistent auth:
            // zero Set-Cookie headers, no HttpSession created, no DB token rotation, and no reuse kill-switch after grace window.
            for (var reqBuilder : List.of(
                post("/api/capacity").servletPath("/api/capacity"),
                put("/api/capacity").servletPath("/api/capacity"),
                delete("/api/capacity").servletPath("/api/capacity"),
                get("/api/capacity").servletPath("/api/capacity")
            )) {
                MvcResult crossOriginRes = mvc.perform(reqBuilder
                        .cookie(persistentCookie)
                        .header(HttpHeaders.ORIGIN, "https://evil.example"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("ORIGIN_REJECTED"))
                    .andReturn();
                assertThat(crossOriginRes.getResponse().getHeaders(HttpHeaders.SET_COOKIE)).isEmpty();
                assertThat(crossOriginRes.getRequest().getSession(false)).isNull();
            }

            // Advance well past the 5-second rotation grace window; the unrotated cookie must still authenticate cleanly
            clock.advance(Duration.ofSeconds(35));
            MvcResult cookieRestore = mvc.perform(get("/api/capacity").servletPath("/api/capacity")
                    .cookie(persistentCookie))
                .andExpect(status().isOk())
                .andReturn();
            assertThat(cookieRestore.getResponse().getHeader(HttpHeaders.SET_COOKIE)).contains(BrowserSessionAdapter.COOKIE_NAME + "=");

            clock.advance(Duration.ofSeconds(10));
            MockHttpSession doomedHttpSession = new MockHttpSession();
            mvc.perform(get("/api/capacity").servletPath("/api/capacity")
                    .session(doomedHttpSession)
                    .cookie(persistentCookie))
                .andExpect(status().isUnauthorized());
            assertThat(doomedHttpSession.isInvalid()).isTrue();

            String probeAfterKill = mvc.perform(get("/api/session").servletPath("/api/session")
                    .cookie(new jakarta.servlet.http.Cookie(BrowserSessionAdapter.COOKIE_NAME, "bad")))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
            assertThat(tools.jackson.databind.json.JsonMapper.builder().build().readTree(probeAfterKill).path("authenticated").asBoolean()).isFalse();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-1027")
    @Test
    @DisplayName("BearerAuthFilter does not extend lockout on 1-minute device daemon polls and recovers once original lockout expires")
    void bearerAuthFilterRecoversAfterMaxLockoutDespiteMinutePolls() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2027-01-01T00:00:00Z"));
        try (AnnotationConfigWebApplicationContext ctx = new AnnotationConfigWebApplicationContext()) {
            ctx.setServletContext(new MockServletContext());
            ctx.addBeanFactoryPostProcessor(bf -> bf.registerSingleton("testClock", clock));
            ctx.register(TokenAdminIntegrationConfig.class);
            ctx.refresh();

            LoginThrottle throttle = ctx.getBean(LoginThrottle.class);
            DeviceTokenService deviceTokens = ctx.getBean(DeviceTokenService.class);
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(ctx)
                .addFilters(ctx.getBean("springSecurityFilterChain", Filter.class))
                .build();

            IssuedDeviceToken revoked = deviceTokens.issue("old-daemon", "owner");
            deviceTokens.revoke(revoked.id(), "owner");
            IssuedDeviceToken replacement = deviceTokens.issue("new-daemon", "owner");

            String daemonIp = "203.0.113.42";
            // Escalate through real post-expiry failures with the revoked token until max 15-minute lockout is reached
            long lockoutSeconds = 0L;
            for (int i = 1; i <= LoginThrottle.FAILURE_THRESHOLD; i++) {
                MvcResult res = mvc.perform(get("/api/targets").servletPath("/api/targets")
                        .with(req -> { req.setRemoteAddr(daemonIp); return req; })
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + revoked.token()))
                    .andExpect(status().is(i < LoginThrottle.FAILURE_THRESHOLD ? 401 : 429))
                    .andReturn();
                if (i == LoginThrottle.FAILURE_THRESHOLD) {
                    lockoutSeconds = Long.parseLong(res.getResponse().getHeader(HttpHeaders.RETRY_AFTER));
                }
            }
            while (lockoutSeconds < LoginThrottle.MAX_BACKOFF.toSeconds()) {
                clock.advance(Duration.ofSeconds(lockoutSeconds));
                MvcResult res = mvc.perform(get("/api/targets").servletPath("/api/targets")
                        .with(req -> { req.setRemoteAddr(daemonIp); return req; })
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + revoked.token()))
                    .andExpect(status().isTooManyRequests())
                    .andExpect(jsonPath("$.code").value("LOGIN_THROTTLED"))
                    .andReturn();
                lockoutSeconds = Long.parseLong(res.getResponse().getHeader(HttpHeaders.RETRY_AFTER));
            }
            assertThat(lockoutSeconds).isEqualTo(LoginThrottle.MAX_BACKOFF.toSeconds());

            // Simulate the PC notification daemon polling every 1 minute with the replacement token during the 15-minute lockout.
            // None of these blocked polls may extend blockedUntil; Retry-After must strictly decrease each minute.
            long previousRetryAfter = Long.MAX_VALUE;
            for (int minute = 1; minute <= 14; minute++) {
                clock.advance(Duration.ofMinutes(1));
                MvcResult blocked = mvc.perform(get("/api/targets").servletPath("/api/targets")
                        .with(req -> { req.setRemoteAddr(daemonIp); return req; })
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + replacement.token()))
                    .andExpect(status().isTooManyRequests())
                    .andExpect(jsonPath("$.code").value("LOGIN_THROTTLED"))
                    .andReturn();
                long retryAfter = Long.parseLong(blocked.getResponse().getHeader(HttpHeaders.RETRY_AFTER));
                assertThat(retryAfter)
                    .as("Minute %d Retry-After must decrease instead of resetting to 900s", minute)
                    .isLessThan(previousRetryAfter)
                    .isLessThanOrEqualTo(LoginThrottle.MAX_BACKOFF.toSeconds() - (minute * 60L) + 1L);
                previousRetryAfter = retryAfter;
            }

            // At minute 15 (original lockout expiry), the replacement valid device token must immediately recover without server restart
            clock.advance(Duration.ofMinutes(1));
            mvc.perform(get("/api/targets").servletPath("/api/targets")
                    .with(req -> { req.setRemoteAddr(daemonIp); return req; })
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + replacement.token()))
                .andExpect(status().isOk());
            assertThat(throttle.checkRetryAfterSeconds(SourceAddressKey.fromRemoteAddr(daemonIp).scoped("bearer"))).isZero();
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration({
        DispatcherServletAutoConfiguration.class,
        WebMvcAutoConfiguration.class,
        JacksonAutoConfiguration.class,
        SecurityAutoConfiguration.class,
        ServletWebSecurityAutoConfiguration.class,
        SecurityFilterAutoConfiguration.class
    })
    @Import({
        AdminSecurityBeansAssembly.class,
        AdminSecurityAssembly.class,
        AdminRouteMatchers.class,
        AdminRequestPolicy.class,
        BearerTokenAuthenticationProvider.class,
        LoginRefusalRecorder.class,
        LoginThrottle.class,
        OwnerSubjectPolicy.class,
        PreAuthSessionGuard.class,
        SecurityRefusal.class,
        SessionProbeController.class,
        DummyProtectedController.class
    })
    static class TokenAdminIntegrationConfig {

        @Bean
        WebSecuritySettings webSecuritySettings() {
            return new WebSecuritySettings(
                AdminAuthMode.TOKEN,
                SecretValue.of(MCP_TOKEN),
                SecretValue.of(ADMIN_TOKEN),
                ORIGIN,
                "", "", null, "", null, "", "", false, false, false,
                SecretValue.of("viewer-token-secret-1234"),
                SecretValue.of("operator-token-secret-123"),
                Duration.ofMinutes(15),
                Map.of()
            );
        }

        @Bean
        Digester digester() {
            return new Sha256Digester();
        }

        @Bean
        RefusalStreakLog refusalStreakLog() {
            return new NoopStreakLog();
        }

        @Bean
        DeviceTokenStore deviceTokenStore() {
            return new InMemoryDeviceStore();
        }

        @Bean
        DeviceTokenService deviceTokenService(
            DeviceTokenStore store,
            Digester digester,
            org.springframework.beans.factory.ObjectProvider<Clock> clockProvider
        ) {
            return new DeviceTokenService(store, _ -> { }, digester, clockProvider.getObject(), new java.security.SecureRandom());
        }

        @Bean
        io.github.jaeseongs95.opermand.app.session.InMemoryAdminSessionStore adminSessionStore() {
            return new io.github.jaeseongs95.opermand.app.session.InMemoryAdminSessionStore();
        }

        @Bean
        AdminPersistentSessionService adminPersistentSessionService(
            WebSecuritySettings settings,
            io.github.jaeseongs95.opermand.app.session.InMemoryAdminSessionStore store,
            org.springframework.beans.factory.ObjectProvider<Clock> clockProvider
        ) {
            return new AdminPersistentSessionService(
                settings,
                store,
                clockProvider.getObject(),
                new io.github.jaeseongs95.opermand.app.session.AdminSessionPruneService(store, new org.springframework.transaction.PlatformTransactionManager() {
                    @Override public org.springframework.transaction.@org.jspecify.annotations.NonNull TransactionStatus getTransaction(org.springframework.transaction.TransactionDefinition def) {
                        return new org.springframework.transaction.support.SimpleTransactionStatus();
                    }
                    @Override public void commit(org.springframework.transaction.@org.jspecify.annotations.NonNull TransactionStatus status) { }
                    @Override public void rollback(org.springframework.transaction.@org.jspecify.annotations.NonNull TransactionStatus status) { }
                })
            );
        }
    }

    @RestController
    static class DummyProtectedController {
        @GetMapping({"/api/maintenance/status", "/api/capacity", "/api/targets", "/api/environment", "/api/source-offer", "/assets/app.js", "/login/oauth2/code/oidc"})
        String okGet() {
            return "ok";
        }

        @GetMapping("/downloads/{id}/{nonce}")
        String okDownload(@PathVariable("id") String id, @PathVariable("nonce") String nonce) {
            return id.isBlank() || nonce.isBlank() ? "missing" : "ok";
        }

        @PostMapping("/api/capacity")
        String okPost() {
            return "ok";
        }

        @PostMapping("/api/{id:[a-f0-9]{48}}/approve")
        String okApprove(@PathVariable("id") String id) {
            return id.isBlank() ? "missing" : "ok";
        }

        @PutMapping("/api/capacity")
        String okPut() {
            return "ok";
        }

        @DeleteMapping("/api/capacity")
        String okDelete() {
            return "ok";
        }
    }

    private static HttpServletRequest nullEnumAuthorizationRequest() {
        MockHttpServletRequest fallbackBase = new MockHttpServletRequest("GET", "/api/maintenance/status");
        fallbackBase.setServletPath("/api/maintenance/status");
        return new HttpServletRequestWrapper(fallbackBase) {
            @Override
            public Enumeration<String> getHeaders(String name) {
                return HttpHeaders.AUTHORIZATION.equalsIgnoreCase(name) ? null : super.getHeaders(name);
            }

            @Override
            public String getHeader(String name) {
                return HttpHeaders.AUTHORIZATION.equalsIgnoreCase(name) ? "Bearer " + ADMIN_TOKEN : super.getHeader(name);
            }
        };
    }

    private static <T> ObjectProvider<T> fixedProvider(T value) {
        return new ObjectProvider<>() {
            @Override
            public T getIfAvailable() {
                return value;
            }
        };
    }

    private static final class NoopStreakLog implements RefusalStreakLog {
        @Override
        public void record(RefusalStreakKind kind, String sourceKey, String subjectKey, Instant at) {
        }

        @Override
        public void closeOpen(RefusalStreakKind kind, String sourceKey, Instant at) {
        }
    }

    private static final class InMemoryDeviceStore implements DeviceTokenStore {
        private final Map<DeviceTokenId, DeviceToken> tokens = new LinkedHashMap<>();

        @Override
        public void insert(DeviceToken token) {
            tokens.put(token.id(), token);
        }

        @Override
        public Optional<DeviceToken> findById(DeviceTokenId id) {
            return Optional.ofNullable(tokens.get(id));
        }

        @Override
        public List<DeviceTokenSummary> listAll() {
            return tokens.values().stream()
                .map(t -> new DeviceTokenSummary(t.id(), t.name(), t.createdAt(), t.revokedAt()))
                .toList();
        }

        @Override
        public boolean appendRevocationIfAbsent(DeviceTokenId id, Instant revokedAt, String revokedBy) {
            DeviceToken cur = tokens.get(id);
            if (cur == null || cur.revokedAt() != null) {
                return false;
            }
            tokens.put(id, new DeviceToken(cur.id(), cur.name(), cur.secretSha256(), cur.createdAt(), cur.createdBy(), revokedAt, revokedBy));
            return true;
        }
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        private MutableClock(Instant initial) {
            this.current = initial;
        }

        void advance(Duration delta) {
            this.current = this.current.plus(delta);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}
