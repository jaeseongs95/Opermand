package io.github.jaeseongs95.opermand.server.web.ui;

import io.github.jaeseongs95.opermand.web.ui.StaticPageConfiguration;
import io.github.jaeseongs95.opermand.web.ui.WebUiAndReleaseConfiguration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import jakarta.servlet.Filter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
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
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;

import io.github.jaeseongs95.opermand.app.audit.RefusalStreakKind;
import io.github.jaeseongs95.opermand.app.audit.RefusalStreakLog;
import io.github.jaeseongs95.opermand.app.device.DeviceTokenService;
import io.github.jaeseongs95.opermand.app.device.DeviceTokenStore;
import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.domain.device.DeviceToken;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenId;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenSummary;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.web.mcp.CardResource;
import io.github.jaeseongs95.opermand.web.presentation.SourceOffer;
import io.github.jaeseongs95.opermand.web.release.PortalReleaseChecker;
import io.github.jaeseongs95.opermand.domain.auth.AdminAuthMode;
import io.github.jaeseongs95.opermand.web.security.AdminRequestPolicy;
import io.github.jaeseongs95.opermand.web.security.AdminRouteMatchers;
import io.github.jaeseongs95.opermand.server.web.admin.AdminSecurityBeansAssembly;
import io.github.jaeseongs95.opermand.server.web.admin.AdminSecurityAssembly;
import io.github.jaeseongs95.opermand.web.security.BearerTokenAuthenticationProvider;
import io.github.jaeseongs95.opermand.web.security.BrowserSessionAdapter;
import io.github.jaeseongs95.opermand.web.security.LoginRefusalRecorder;
import io.github.jaeseongs95.opermand.web.security.LoginThrottle;
import io.github.jaeseongs95.opermand.web.security.OwnerSubjectPolicy;
import io.github.jaeseongs95.opermand.web.security.PreAuthSessionGuard;
import io.github.jaeseongs95.opermand.web.security.SecurityRefusal;
import io.github.jaeseongs95.opermand.web.security.SessionProbeController;
import io.github.jaeseongs95.opermand.web.security.WebSecuritySettings;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * {@link StaticPageConfigurationTest}: verifies {@link StaticPageConfiguration}, {@link WebUiAndReleaseConfiguration},
 * static ES module serving, security headers, anonymous vs authenticated access, {@link SourceOffer} exposure,
 * and {@link CardResource} baseline compliance.
 */
@VeridgerKind("INT")
class StaticPageConfigurationTest {

    private static final List<String> SHELL_ROUTES = List.of(
        "/",
        "/settings",
        "/bridge",
        "/updates",
        "/preferences",
        "/servers",
        "/history",
        "/devices",
        "/sessions",
        "/oauth",
        "/reconciliation",
        "/login",
        "/signed-out"
    );

    @VeridgerCase("SSH_PORTAL-TC-INT-1126")
    @Test
    @DisplayName("StaticPageConfiguration serves shell routes, /app.js, and /assets/** with no-store, nosniff, and strict path checks")
    void servesStaticShellAndAssetsWithSecurityHeaders() throws Exception {
        try (AnnotationConfigWebApplicationContext ctx = new AnnotationConfigWebApplicationContext()) {
            ctx.setServletContext(new MockServletContext());
            ctx.register(StandaloneWebConfig.class);
            ctx.refresh();

            MockMvc mvc = MockMvcBuilders.webAppContextSetup(ctx).build();
            for (String route : SHELL_ROUTES) {
                mvc.perform(get(route))
                    .andExpect(status().isOk())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_HTML))
                    .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                    .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                    .andExpect(header().string("Referrer-Policy", "no-referrer"))
                    .andExpect(header().exists("Content-Security-Policy"))
                    .andExpect(header().string("Content-Security-Policy", org.hamcrest.Matchers.containsString("style-src 'self'")))
                    .andExpect(header().string("Content-Security-Policy", org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("'unsafe-inline'"))))
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("/app.js")));
            }

            mvc.perform(get("/app.js"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("probeSession")));

            mvc.perform(get("/assets/styles.css"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"));

            mvc.perform(get("/assets/api.js"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("X-CSRF-TOKEN")));

            mvc.perform(get("/assets/i18n.js"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("detectBrowserLang")));

            mvc.perform(get("/assets/views.js"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"));

            mvc.perform(get("/favicon.ico"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(new MediaType("image", "x-icon")))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"));

            mvc.perform(get("/assets/favicon.svg"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"));

            for (String moduleAsset : List.of(
                "/assets/dom.js",
                "/assets/command-line-import.js",
                "/assets/work-view.js",
                "/assets/command-policy.js",
                "/assets/servers-panels.js",
                "/assets/targets-manage.js",
                "/assets/history-view.js",
                "/assets/bridge-view.js",
                "/assets/updates-view.js",
                "/assets/sessions-view.js",
                "/assets/oauth-view.js"
            )) {
                mvc.perform(get(moduleAsset))
                    .andExpect(status().isOk())
                    .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                    .andExpect(header().string("X-Content-Type-Options", "nosniff"));
            }

            // Disallowed extension and dot-segment under /assets/** must return 404
            mvc.perform(get("/assets/.secret.js")).andExpect(status().isNotFound());
            mvc.perform(get("/assets/readme.txt")).andExpect(status().isNotFound());
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1127")
    @Test
    @DisplayName("Spring Security permits static UI + session-probe anonymously without session, exposes SourceOffer, and protects admin APIs")
    void enforcesSecurityBoundariesForStaticUiAndSessionProbe() throws Exception {
        try (AnnotationConfigWebApplicationContext ctx = new AnnotationConfigWebApplicationContext()) {
            ctx.setServletContext(new MockServletContext());
            ctx.register(SecuredUiTestConfig.class);
            ctx.refresh();

            MockMvc mvc = MockMvcBuilders.webAppContextSetup(ctx)
                .addFilters(ctx.getBean("springSecurityFilterChain", Filter.class))
                .build();

            assertThat(ctx.getBean(PortalReleaseChecker.class)).isNotNull();

            // Pre-auth static resources & /login?error work anonymously without setting a session cookie
            for (String path : List.of("/", "/login?error", "/signed-out", "/devices", "/oauth", "/reconciliation", "/updates", "/favicon.ico", "/app.js", "/assets/api.js", "/assets/i18n.js", "/assets/views.js", "/assets/updates-view.js", "/assets/oauth-view.js", "/assets/favicon.svg", "/assets/styles.css")) {
                mvc.perform(get(path))
                    .andExpect(status().isOk())
                    .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE))
                    .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                    .andExpect(header().string("X-Content-Type-Options", "nosniff"));
            }

            // Anonymous /api/session exposes mode, never csrfToken or session cookie; /api/source-offer exposes SourceOffer
            mvc.perform(get("/api/session"))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE))
                .andExpect(jsonPath("$.mode").value("token"))
                .andExpect(jsonPath("$.authenticated").value(false))
                .andExpect(jsonPath("$.csrfToken").doesNotExist());

            mvc.perform(get("/api/source-offer"))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE))
                .andExpect(jsonPath("$.url").value("https://source.opermand.test/tree/v3.0.0"));

            AdminRouteMatchers matchers = ctx.getBean(AdminRouteMatchers.class);
            org.springframework.mock.web.MockHttpServletRequest postSourceOffer = new org.springframework.mock.web.MockHttpServletRequest("POST", "/api/source-offer");
            postSourceOffer.setServletPath("/api/source-offer");
            assertThat(matchers.sessionProbe().matches(postSourceOffer)).isFalse();

            // Protected API routes refuse anonymous access
            mvc.perform(get("/api/devices"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
            mvc.perform(get("/api/operations/reconciliation"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));

            // Token login establishes session and /api/session returns csrfToken + sourceUrl
            MvcResult loginResult = mvc.perform(post("/login/token")
                    .servletPath("/login/token")
                    .header(HttpHeaders.ORIGIN, "https://admin.opermand.test")
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .param("token", "admin-ui-secret-token"))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "/"))
                .andReturn();

            MockHttpSession session = (MockHttpSession) loginResult.getRequest().getSession(false);
            assertThat(session).isNotNull();
            assertThat(ctx.getBean(BrowserSessionAdapter.class).isAuthenticatedSession(session)).isTrue();

            mvc.perform(get("/api/session").session(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authenticated").value(true))
                .andExpect(jsonPath("$.csrfToken").isNotEmpty());
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1128")
    @Test
    @DisplayName("static UI modules cover all required routes/APIs without inline scripts, and CardResource matches contract")
    void staticAssetsAndCardResourceMatchContract() throws IOException {
        String html = readClasspath("static/index.html");
        String appJs = readClasspath("static/app.js");
        String apiJs = readClasspath("static/assets/api.js");
        String i18nJs = readClasspath("static/assets/i18n.js");
        String viewsJs = readClasspath("static/assets/views.js");
        String workJs = readClasspath("static/assets/work-view.js");
        String policyJs = readClasspath("static/assets/command-policy.js");
        String serversJs = readClasspath("static/assets/servers-panels.js");
        String targetsManageJs = readClasspath("static/assets/targets-manage.js");
        String historyJs = readClasspath("static/assets/history-view.js");
        String bridgeJs = readClasspath("static/assets/bridge-view.js");
        String updatesJs = readClasspath("static/assets/updates-view.js");
        String sessionsJs = readClasspath("static/assets/sessions-view.js");
        String oauthJs = readClasspath("static/assets/oauth-view.js");
        String importJs = readClasspath("static/assets/command-line-import.js");
        String domJs = readClasspath("static/assets/dom.js");
        String stylesCss = readClasspath("static/assets/styles.css");

        assertThat(html).contains("<script type=\"module\" src=\"/app.js\"></script>");
        assertThat(html).contains("Source code (AGPL-3.0-or-later)");
        assertThat(html).contains("id=\"topbar-lang\"").contains("data-i18n=");
        assertThat(html).doesNotContain("<script>");

        assertThat(appJs).contains("./assets/api.js").contains("./assets/i18n.js").contains("./assets/views.js");
        assertThat(appJs).contains("/api/operations/reconciliation").contains("/api/version");

        assertThat(apiJs).contains("/api/session").contains("X-CSRF-TOKEN").contains("/login/token").contains("/logout");
        assertThat(i18nJs).contains("detectBrowserLang").contains("opermand.lang").contains("en:").contains("ko:");
        assertThat(domJs).contains("runLocked").contains("alertBox").contains("isComposingEvent");
        assertThat(importJs).contains("parseCommandImport").contains("windowsCommandLineNames").contains("commandLineNames");
        assertThat(viewsJs)
            .contains("/oauth2/authorization/oidc")
            .contains("/api/devices")
            .contains("/api/operations/reconciliation")
            .contains("/reconcile")
            .contains("./work-view.js")
            .contains("./history-view.js")
            .contains("./servers-panels.js")
            .contains("./bridge-view.js")
            .contains("./updates-view.js")
            .contains("./sessions-view.js");
        assertThat(workJs).contains("/api/pending").contains("/api/targets");
        assertThat(policyJs).contains("/api/command-policy").contains("/api/command-policy/review");
        assertThat(serversJs).contains("/api/capacity").contains("/api/desktop/").doesNotContain("/api/agent-cli")
            .contains("action: 'credential'").contains("action: 'sas'").doesNotContain("action: 'unlock'");
        assertThat(targetsManageJs).contains("/api/targets/manage").contains("renderManagedTargetsPanel");
        assertThat(historyJs).contains("/api/history").contains("/api/automation-metrics").contains("/download");
        assertThat(bridgeJs).contains("/api/environment").doesNotContain("/api/version");
        assertThat(updatesJs).contains("/api/version").contains("/api/version/update");
        assertThat(sessionsJs).contains("/api/session/policy").contains("/api/session/revoke").contains("/api/session/revoke-all");
        assertThat(oauthJs).contains("/api/oauth/policy").contains("/api/oauth/control").contains("/api/oauth/clients");
        assertThat(stylesCss)
            .contains(".banner.saturated")
            .contains(".alert.warn")
            .contains(".field-label")
            .contains(".data-table")
            .contains(".kv-list")
            .contains(".cell-action-multi");

        CardResource card = new CardResource();
        assertThat(card.uri()).matches("^ui://opermand/card-[a-f0-9]{64}\\.html$");
        assertThat(CardResource.CARD_META).containsKey("ui");
    }

    private static String readClasspath(String path) throws IOException {
        try (InputStream in = StaticPageConfigurationTest.class.getClassLoader().getResourceAsStream(path)) {
            assertThat(in).as("classpath resource %s", path).isNotNull();
            return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(in.readAllBytes()))
                .toString();
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration({DispatcherServletAutoConfiguration.class, WebMvcAutoConfiguration.class})
    @Import(StaticPageConfiguration.class)
    static class StandaloneWebConfig {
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
        WebUiAndReleaseConfiguration.class,
        AdminSecurityBeansAssembly.class,
        AdminSecurityAssembly.class,
        AdminRouteMatchers.class,
        AdminRequestPolicy.class,
        SecurityRefusal.class,
        PreAuthSessionGuard.class,
        LoginThrottle.class,
        LoginRefusalRecorder.class,
        OwnerSubjectPolicy.class,
        BearerTokenAuthenticationProvider.class,
        SessionProbeController.class
    })
    static class SecuredUiTestConfig {

        @Bean
        Clock clock() {
            return Clock.fixed(Instant.parse("2026-11-30T10:00:00Z"), ZoneOffset.UTC);
        }

        @Bean
        Digester digester() {
            return new Sha256Digester();
        }

        @Bean
        WebSecuritySettings webSecuritySettings() {
            return new WebSecuritySettings(
                AdminAuthMode.TOKEN,
                SecretValue.of("mcp-ui-secret-token-01"),
                SecretValue.of("admin-ui-secret-token"),
                "https://admin.opermand.test",
                "",
                "",
                null,
                "",
                null,
                "Opermand Test",
                "Prod Node",
                false
            );
        }

        @Bean
        SourceOffer sourceOffer() {
            return SourceOffer.resolve("https://source.opermand.test/tree/v3.0.0", "3.0.0");
        }

        @Bean
        RefusalStreakLog refusalStreakLog() {
            return new RefusalStreakLog() {
                @Override
                public void record(RefusalStreakKind kind, String sourceKey, String subjectKey, Instant at) {
                }

                @Override
                public void closeOpen(RefusalStreakKind kind, String sourceKey, Instant at) {
                }
            };
        }

        @Bean
        DeviceTokenService deviceTokenService(Digester digester, Clock clock) {
            return new DeviceTokenService(
                new DeviceTokenStore() {
                    @Override
                    public void insert(DeviceToken token) {
                    }

                    @Override
                    public Optional<DeviceToken> findById(DeviceTokenId id) {
                        return Optional.empty();
                    }

                    @Override
                    public List<DeviceTokenSummary> listAll() {
                        return List.of();
                    }

                    @Override
                    public boolean appendRevocationIfAbsent(DeviceTokenId id, Instant revokedAt, String revokedBy) {
                        return false;
                    }
                },
                _ -> {
                },
                digester,
                clock,
                new java.security.SecureRandom()
            );
        }
    }
}
