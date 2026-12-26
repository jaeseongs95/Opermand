package io.github.jaeseongs95.opermand.server.web.security;

import io.github.jaeseongs95.opermand.server.web.admin.AdminSecurityBeansAssembly;

import io.github.jaeseongs95.opermand.server.web.admin.AdminSecurityAssembly;

import io.github.jaeseongs95.opermand.web.security.AdminPersistentSessionService;
import io.github.jaeseongs95.opermand.web.security.OAuthHandoffCookie;
import io.github.jaeseongs95.opermand.web.security.SourceAddressKey;
import io.github.jaeseongs95.opermand.web.security.AdminPrincipal;
import io.github.jaeseongs95.opermand.web.security.AdminRequestPolicy;
import io.github.jaeseongs95.opermand.web.security.AdminRouteMatchers;
import io.github.jaeseongs95.opermand.web.security.BearerTokenAuthenticationProvider;
import io.github.jaeseongs95.opermand.web.security.BrowserSessionAdapter;
import io.github.jaeseongs95.opermand.web.security.LoginRefusalRecorder;
import io.github.jaeseongs95.opermand.web.security.LoginThrottle;
import io.github.jaeseongs95.opermand.web.security.OidcAdminAuthMethod;
import io.github.jaeseongs95.opermand.web.security.OwnerSubjectPolicy;
import io.github.jaeseongs95.opermand.web.security.PreAuthSessionGuard;
import io.github.jaeseongs95.opermand.web.security.SecurityRefusal;
import io.github.jaeseongs95.opermand.web.security.SessionProbeController;
import io.github.jaeseongs95.opermand.web.security.WebLayerErrorCode;
import io.github.jaeseongs95.opermand.web.security.WebSecuritySettings;

import io.github.jaeseongs95.opermand.domain.auth.AdminAuthMode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.Filter;
import jakarta.servlet.http.Cookie;
import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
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
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserRequest;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserService;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.OidcUserInfo;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.audit.RefusalStreakKind;
import io.github.jaeseongs95.opermand.app.audit.RefusalStreakLog;
import io.github.jaeseongs95.opermand.app.device.DeviceTokenService;
import io.github.jaeseongs95.opermand.app.device.DeviceTokenStore;
import io.github.jaeseongs95.opermand.app.oauth.OAuthConsentService;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRepository;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRuntimePolicy;
import io.github.jaeseongs95.opermand.app.oauth.OAuthServerRuntime;
import io.github.jaeseongs95.opermand.app.oauth.OAuthServerSettings;
import io.github.jaeseongs95.opermand.app.oauth.OAuthUriPolicy;
import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.domain.device.DeviceToken;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenId;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenSummary;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.web.ui.StaticPageConfiguration;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * {@code },: exercises every branch of
 * {@link OidcAdminAuthMethod} lines 101-187 ({@code ownerEnforcingUserService}, {@code onOidcSuccess},
 * {@code onOidcFailure} 403 + session invalidation + throttle streak, and {@code /login?error} redirect).
 */
@VeridgerKind("SEC")
class OidcAdminAuthMethodTest {

    private static final String OWNER_SUB = "owner-sub-42";
    private static final String CLIENT_ID = "opermand-oidc-client";

    private static OAuthConsentService newStubConsentService(Path tempDir, String expectedHash) {
        OAuthRepository stubOAuthRepo = (OAuthRepository) Proxy.newProxyInstance(
            OAuthRepository.class.getClassLoader(),
            new Class<?>[] {OAuthRepository.class},
            (_, method, args) -> {
                if ("existsUnconsumedHandoff".equals(method.getName())) {
                    return expectedHash.equals(args[0]);
                }
                throw new UnsupportedOperationException(method.getName());
            }
        );
        OAuthServerSettings oauthSettings = new OAuthServerSettings(
            true,
            true,
            "https://mcp.opermand.test/mcp",
            "https://admin.opermand.test/oauth/authorize",
            "https://mcp.opermand.test/mcp",
            tempDir.resolve("keys")
        );
        OAuthServerRuntime oauthRuntime = new OAuthServerRuntime(
            oauthSettings,
            new OAuthServerSettings.RuntimePolicyHolder(OAuthRuntimePolicy.defaults()),
            new OAuthServerSettings.KeyRingHolder(),
            new OAuthUriPolicy(),
            Clock.systemUTC(),
            new SecureRandom()
        );
        PlatformTransactionManager noopTx = new PlatformTransactionManager() {
            @Override public @NonNull TransactionStatus getTransaction(TransactionDefinition definition) { return new SimpleTransactionStatus(); }
            @Override public void commit(@NonNull TransactionStatus status) {}
            @Override public void rollback(@NonNull TransactionStatus status) {}
        };
        return new OAuthConsentService(oauthRuntime, stubOAuthRepo, _ -> {}, noopTx);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0979")
    @Test
    @DisplayName("exercises owner acceptance, non-owner 403 + streak + session invalidation, and provider error /login?error")
    void exercisesFullOidcCallbackSuccessAndFailureBranches() throws Exception {
        RSAKey rsaKey = generateRsaKey("test-kid-1");
        String jwksJson = new JWKSet(rsaKey.toPublicJWK()).toString();

        AtomicReference<String> issuerHolder = new AtomicReference<>();
        AtomicReference<String> subjectHolder = new AtomicReference<>(OWNER_SUB);
        AtomicReference<String> nonceHolder = new AtomicReference<>();

        HttpServer idpServer = startStubIdp(jwksJson, rsaKey, issuerHolder, subjectHolder, nonceHolder);
        try {
            String baseUrl = "http://127.0.0.1:" + idpServer.getAddress().getPort();
            issuerHolder.set(baseUrl);

            RecordingStreakLog streakLog = new RecordingStreakLog();
            try (AnnotationConfigWebApplicationContext ctx = new AnnotationConfigWebApplicationContext()) {
                ctx.setServletContext(new MockServletContext());
                ctx.addBeanFactoryPostProcessor(bf -> {
                    bf.registerSingleton("idpBaseUrl", new IdpEndpoint(baseUrl));
                    bf.registerSingleton("recordingStreakLog", streakLog);
                });
                ctx.register(OidcIntegrationConfig.class);
                ctx.refresh();

                MockMvc mvc = MockMvcBuilders.webAppContextSetup(ctx)
                    .addFilters(ctx.getBean("springSecurityFilterChain", Filter.class))
                    .build();

                PreAuthSessionGuard preAuthGuard = ctx.getBean(PreAuthSessionGuard.class);
                BrowserSessionAdapter sessionAdapter = ctx.getBean(BrowserSessionAdapter.class);
                LoginThrottle throttle = ctx.getBean(LoginThrottle.class);

                // 1. Non-owner subject -> OwnerSubjectRejectedException -> onOidcFailure 403 HTML + CSP + session invalidated + streak
                subjectHolder.set("intruder-sub-99");
                StartSession nonOwnerStart = startOidcFlow(mvc, nonceHolder);
                assertThat(preAuthGuard.activePreAuthCount()).isEqualTo(1);

                MvcResult nonOwnerCallback = mvc.perform(get("/login/oauth2/code/oidc")
                        .servletPath("/login/oauth2/code/oidc")
                        .session(nonOwnerStart.session())
                        .param("code", "auth-code-1")
                        .param("state", nonOwnerStart.state()))
                    .andExpect(status().isForbidden())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_HTML))
                    .andExpect(header().string("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'"))
                    .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("403 Forbidden")))
                    .andReturn();

                assertThat(nonOwnerCallback.getRequest().getSession(false)).isNull();
                assertThat(nonOwnerStart.session().isInvalid()).isTrue();
                assertThat(preAuthGuard.activePreAuthCount()).isZero();
                assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
                assertThat(streakLog.recorded).hasSize(1);
                assertThat(streakLog.recorded.getFirst().subjectKey()).contains("intruder-sub-99");

                // 2. Provider error (with active pre-auth session) -> onOidcFailure 302 /login?error
                StartSession errorStart = startOidcFlow(mvc, nonceHolder);
                MvcResult providerErr = mvc.perform(get("/login/oauth2/code/oidc")
                        .servletPath("/login/oauth2/code/oidc")
                        .session(errorStart.session())
                        .param("error", "access_denied")
                        .param("state", errorStart.state()))
                    .andExpect(status().isFound())
                    .andExpect(header().string(HttpHeaders.LOCATION, "/login?error"))
                    .andReturn();
                assertThat(providerErr.getRequest().getSession(false)).isNull();
                assertThat(errorStart.session().isInvalid()).isTrue();

                // Provider callback without existing session (session == null branch in onOidcFailure) -> 302 /login?error
                mvc.perform(get("/login/oauth2/code/oidc")
                        .servletPath("/login/oauth2/code/oidc")
                        .param("error", "access_denied")
                        .param("state", "missing-state"))
                    .andExpect(status().isFound())
                    .andExpect(header().string(HttpHeaders.LOCATION, "/login?error"));

                // 3. Authorized owner -> ownerEnforcingUserService accepts + onOidcSuccess promotes session, closes streak, 302 /
                subjectHolder.set(OWNER_SUB);
                StartSession ownerStart = startOidcFlow(mvc, nonceHolder);
                String preAuthId = ownerStart.session().getId();
                assertThat(preAuthGuard.activePreAuthCount()).isEqualTo(1);

                MvcResult ownerCallback = mvc.perform(get("/login/oauth2/code/oidc")
                        .servletPath("/login/oauth2/code/oidc")
                        .session(ownerStart.session())
                        .param("code", "auth-code-2")
                        .param("state", ownerStart.state()))
                    .andExpect(status().isFound())
                    .andExpect(header().string(HttpHeaders.LOCATION, "/"))
                    .andReturn();

                MockHttpSession authedSession = (MockHttpSession) ownerCallback.getRequest().getSession(false);
                assertThat(authedSession).isNotNull();
                assertThat(authedSession.getId()).isNotEqualTo(preAuthId);
                assertThat(sessionAdapter.isAuthenticatedSession(authedSession)).isTrue();
                assertThat(preAuthGuard.activePreAuthCount()).isZero();
                assertThat(streakLog.closed).containsExactly(RefusalStreakKind.ADMIN_LOGIN_REFUSED);
                assertThat(throttle.checkRetryAfterSeconds(SourceAddressKey.fromRemoteAddr("127.0.0.1").scoped("oidc"))).isZero();

                // 4. Authenticated session re-hitting authorization start passes through filter cleanly
                mvc.perform(get("/oauth2/authorization/oidc")
                        .servletPath("/oauth2/authorization/oidc")
                        .session(authedSession))
                    .andExpect(status().isFound());

                // 5. Saturated PreAuthSessionGuard refuses both sessionless and unauthenticated-session starts with 503 LOGIN_BUSY
                List<MockHttpSession> filler = new ArrayList<>();
                for (int i = 0; i < PreAuthSessionGuard.MAX_PRE_AUTH_SESSIONS; i++) {
                    MockHttpSession s = new MockHttpSession();
                    preAuthGuard.registerPreAuthSession(s);
                    filler.add(s);
                }
                mvc.perform(get("/oauth2/authorization/oidc").servletPath("/oauth2/authorization/oidc"))
                    .andExpect(status().isServiceUnavailable());
                mvc.perform(get("/oauth2/authorization/oidc")
                        .servletPath("/oauth2/authorization/oidc")
                        .session(new MockHttpSession()))
                    .andExpect(status().isServiceUnavailable());
                for (MockHttpSession s : filler) {
                    preAuthGuard.release(s.getId());
                }

                // 6. Throttled source hitting authorization start gets 429 LOGIN_THROTTLED
                SourceAddressKey throttledSrc = SourceAddressKey.fromRemoteAddr("198.51.100.77").scoped("oidc");
                for (int i = 0; i < 5; i++) {
                    throttle.recordFailure(throttledSrc);
                }
                mvc.perform(get("/oauth2/authorization/oidc")
                        .servletPath("/oauth2/authorization/oidc")
                        .with(req -> {
                            req.setRemoteAddr("198.51.100.77");
                            return req;
                        }))
                    .andExpect(status().isTooManyRequests());
            }
        } finally {
            idpServer.stop(0);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0980")
    @Test
    @DisplayName("exercises missing ClientRegistrationRepository refusal and custom OidcUserService null-issuer branch")
    void exercisesMissingRepoAndNullIssuerBranches() throws Exception {
        WebSecuritySettings settings = new WebSecuritySettings(
            AdminAuthMode.OIDC,
            null,
            null,
            "https://admin.opermand.test",
            "https://idp.example",
            CLIENT_ID,
            SecretValue.of("secret"),
            OWNER_SUB,
            null,
            "",
            "",
            false
        );
        Clock clock = Clock.fixed(Instant.parse("2026-11-30T10:00:00Z"), ZoneOffset.UTC);
        OidcAdminAuthMethod missingRepo = new OidcAdminAuthMethod(
            settings,
            new OwnerSubjectPolicy(settings),
            new AdminRequestPolicy(settings),
            new LoginThrottle(clock),
            new LoginRefusalRecorder(new RecordingStreakLog(), clock),
            new PreAuthSessionGuard(),
            new BrowserSessionAdapter(clock),
            new SecurityRefusal(JsonMapper.builder().build()),
            emptyProvider(),
            emptyProvider()
        );
        assertThatThrownBy(() -> missingRepo.configure(null))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("ClientRegistrationRepository");

        // Custom OidcUserService returning user with null issuer in idToken -> rejected via real callback
        RSAKey rsaKey = generateRsaKey("test-kid-2");
        String jwksJson = new JWKSet(rsaKey.toPublicJWK()).toString();
        AtomicReference<String> issuerHolder = new AtomicReference<>();
        AtomicReference<String> subjectHolder = new AtomicReference<>(OWNER_SUB);
        AtomicReference<String> nonceHolder = new AtomicReference<>();

        HttpServer idpServer = startStubIdp(jwksJson, rsaKey, issuerHolder, subjectHolder, nonceHolder);
        try {
            String baseUrl = "http://127.0.0.1:" + idpServer.getAddress().getPort();
            issuerHolder.set(baseUrl);

            OidcUser noIssuerUser = new DefaultOidcUser(
                List.of(),
                new OidcIdToken("tok", Instant.parse("2026-11-30T10:00:00Z"), Instant.parse("2026-11-30T10:05:00Z"), Map.of("sub", OWNER_SUB)),
                new OidcUserInfo(Map.of("sub", OWNER_SUB)),
                "sub"
            );
            OAuth2UserService<OidcUserRequest, OidcUser> customUserService = _ -> noIssuerUser;
            RecordingStreakLog streakLog = new RecordingStreakLog();

            try (AnnotationConfigWebApplicationContext ctx = new AnnotationConfigWebApplicationContext()) {
                ctx.setServletContext(new MockServletContext());
                ctx.addBeanFactoryPostProcessor(bf -> {
                    bf.registerSingleton("idpBaseUrl", new IdpEndpoint(baseUrl));
                    bf.registerSingleton("recordingStreakLog", streakLog);
                    bf.registerSingleton("customOidcUserService", customUserService);
                });
                ctx.register(OidcIntegrationConfig.class);
                ctx.refresh();

                MockMvc mvc = MockMvcBuilders.webAppContextSetup(ctx)
                    .addFilters(ctx.getBean("springSecurityFilterChain", Filter.class))
                    .build();

                StartSession start = startOidcFlow(mvc, nonceHolder);
                mvc.perform(get("/login/oauth2/code/oidc")
                        .servletPath("/login/oauth2/code/oidc")
                        .session(start.session())
                        .param("code", "auth-code-3")
                        .param("state", start.state()))
                    .andExpect(status().isForbidden())
                    .andExpect(header().string("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'"));

                assertThat(streakLog.recorded).hasSize(1);
                assertThat(streakLog.recorded.getFirst().subjectKey()).isEqualTo("OWNER_MISMATCH:|" + OWNER_SUB);
            }
        } finally {
            idpServer.stop(0);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0981")
    @Test
    @DisplayName("isolates OIDC throttle buckets by forwarded client IP when trustProxy is enabled behind loopback")
    void isolatesOidcThrottleBucketsByForwardedClientIpWhenTrustProxyEnabled() throws Exception {
        RSAKey rsaKey = generateRsaKey("test-kid-proxy-on");
        String jwksJson = new JWKSet(rsaKey.toPublicJWK()).toString();
        AtomicReference<String> issuerHolder = new AtomicReference<>();
        AtomicReference<String> subjectHolder = new AtomicReference<>("intruder-sub-99");
        AtomicReference<String> nonceHolder = new AtomicReference<>();

        HttpServer idpServer = startStubIdp(jwksJson, rsaKey, issuerHolder, subjectHolder, nonceHolder);
        try {
            String baseUrl = "http://127.0.0.1:" + idpServer.getAddress().getPort();
            issuerHolder.set(baseUrl);
            RecordingStreakLog streakLog = new RecordingStreakLog();

            try (AnnotationConfigWebApplicationContext ctx = new AnnotationConfigWebApplicationContext()) {
                ctx.setServletContext(new MockServletContext());
                ctx.addBeanFactoryPostProcessor(bf -> {
                    bf.registerSingleton("idpBaseUrl", new IdpEndpoint(baseUrl));
                    bf.registerSingleton("recordingStreakLog", streakLog);
                    bf.registerSingleton("proxyTrust", new ProxyTrust(true));
                });
                ctx.register(OidcIntegrationConfig.class);
                ctx.refresh();

                MockMvc mvc = MockMvcBuilders.webAppContextSetup(ctx)
                    .addFilters(ctx.getBean("springSecurityFilterChain", Filter.class))
                    .build();
                LoginThrottle throttle = ctx.getBean(LoginThrottle.class);
                BrowserSessionAdapter sessionAdapter = ctx.getBean(BrowserSessionAdapter.class);

                String attackerIp = "203.0.113.10";
                String ownerIp = "198.51.100.5";

                // Exhaust the OIDC throttle bucket for attacker IP arriving through loopback reverse proxy.
                for (int i = 0; i < LoginThrottle.FAILURE_THRESHOLD; i++) {
                    StartSession start = startOidcFlow(mvc, nonceHolder, attackerIp);
                    mvc.perform(get(OidcAdminAuthMethod.CALLBACK_PATH)
                            .servletPath(OidcAdminAuthMethod.CALLBACK_PATH)
                            .session(start.session())
                            .with(withPeer("127.0.0.1", attackerIp))
                            .param("code", "attacker-code-" + i)
                            .param("state", start.state()))
                        .andExpect(status().isForbidden());
                }

                // Attacker IP is now throttled on the OIDC authorization start endpoint.
                mvc.perform(get(OidcAdminAuthMethod.AUTHORIZATION_START_PATH)
                        .servletPath(OidcAdminAuthMethod.AUTHORIZATION_START_PATH)
                        .with(withPeer("127.0.0.1", attackerIp)))
                    .andExpect(status().isTooManyRequests())
                    .andExpect(header().exists(HttpHeaders.RETRY_AFTER));

                assertThat(streakLog.recorded)
                    .hasSize(LoginThrottle.FAILURE_THRESHOLD)
                    .extracting(StreakEvent::sourceKey)
                    .containsOnly(attackerIp);
                assertThat(throttle.checkRetryAfterSeconds(SourceAddressKey.fromRemoteAddr(attackerIp).scoped("oidc"))).isPositive();
                assertThat(throttle.checkRetryAfterSeconds(SourceAddressKey.fromRemoteAddr(attackerIp).scoped("login"))).isZero();
                assertThat(throttle.checkRetryAfterSeconds(SourceAddressKey.fromRemoteAddr("127.0.0.1").scoped("oidc"))).isZero();

                // Pre-seed owner IP with failures below threshold so we also prove onOidcSuccess clears the owner's scoped bucket.
                SourceAddressKey ownerOidcKey = SourceAddressKey.fromRemoteAddr(ownerIp).scoped("oidc");
                for (int i = 0; i < LoginThrottle.FAILURE_THRESHOLD - 1; i++) {
                    throttle.recordFailure(ownerOidcKey);
                }

                // Owner IP behind the same loopback proxy is NOT throttled and logs in cleanly.
                subjectHolder.set(OWNER_SUB);
                StartSession ownerStart = startOidcFlow(mvc, nonceHolder, ownerIp);
                MvcResult ownerCallback = mvc.perform(get(OidcAdminAuthMethod.CALLBACK_PATH)
                        .servletPath(OidcAdminAuthMethod.CALLBACK_PATH)
                        .session(ownerStart.session())
                        .with(withPeer("127.0.0.1", ownerIp))
                        .param("code", "owner-code-1")
                        .param("state", ownerStart.state()))
                    .andExpect(status().isFound())
                    .andExpect(header().string(HttpHeaders.LOCATION, "/"))
                    .andReturn();

                MockHttpSession authedSession = (MockHttpSession) ownerCallback.getRequest().getSession(false);
                assertThat(authedSession).isNotNull();
                assertThat(sessionAdapter.isAuthenticatedSession(authedSession)).isTrue();
                assertThat(streakLog.closedSources).containsExactly(ownerIp);
                assertThat(throttle.recordFailure(ownerOidcKey)).isZero();

                // Owner login did not clear the attacker's independent OIDC throttle bucket.
                mvc.perform(get(OidcAdminAuthMethod.AUTHORIZATION_START_PATH)
                        .servletPath(OidcAdminAuthMethod.AUTHORIZATION_START_PATH)
                        .with(withPeer("127.0.0.1", attackerIp)))
                    .andExpect(status().isTooManyRequests());
            }
        } finally {
            idpServer.stop(0);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0982")
    @Test
    @DisplayName("ignores spoofed X-Forwarded-For headers and shares direct peer OIDC throttle bucket when trustProxy is disabled")
    void ignoresSpoofedForwardedHeadersWhenTrustProxyDisabled() throws Exception {
        RSAKey rsaKey = generateRsaKey("test-kid-proxy-off");
        String jwksJson = new JWKSet(rsaKey.toPublicJWK()).toString();
        AtomicReference<String> issuerHolder = new AtomicReference<>();
        AtomicReference<String> subjectHolder = new AtomicReference<>("intruder-sub-99");
        AtomicReference<String> nonceHolder = new AtomicReference<>();

        HttpServer idpServer = startStubIdp(jwksJson, rsaKey, issuerHolder, subjectHolder, nonceHolder);
        try {
            String baseUrl = "http://127.0.0.1:" + idpServer.getAddress().getPort();
            issuerHolder.set(baseUrl);
            RecordingStreakLog streakLog = new RecordingStreakLog();

            try (AnnotationConfigWebApplicationContext ctx = new AnnotationConfigWebApplicationContext()) {
                ctx.setServletContext(new MockServletContext());
                ctx.addBeanFactoryPostProcessor(bf -> {
                    bf.registerSingleton("idpBaseUrl", new IdpEndpoint(baseUrl));
                    bf.registerSingleton("recordingStreakLog", streakLog);
                });
                ctx.register(OidcIntegrationConfig.class);
                ctx.refresh();

                MockMvc mvc = MockMvcBuilders.webAppContextSetup(ctx)
                    .addFilters(ctx.getBean("springSecurityFilterChain", Filter.class))
                    .build();
                LoginThrottle throttle = ctx.getBean(LoginThrottle.class);

                // Rotate spoofed X-Forwarded-For headers on 127.0.0.1; with trustProxy=false all failures share the direct peer bucket.
                for (int i = 0; i < LoginThrottle.FAILURE_THRESHOLD; i++) {
                    String spoofedIp = "203.0.113." + (i + 1);
                    StartSession start = startOidcFlow(mvc, nonceHolder, spoofedIp);
                    mvc.perform(get(OidcAdminAuthMethod.CALLBACK_PATH)
                            .servletPath(OidcAdminAuthMethod.CALLBACK_PATH)
                            .session(start.session())
                            .with(withPeer("127.0.0.1", spoofedIp))
                            .param("code", "spoof-code-" + i)
                            .param("state", start.state()))
                        .andExpect(status().isForbidden());
                }

                // A fresh spoofed header from the same direct peer is still throttled with 429.
                mvc.perform(get(OidcAdminAuthMethod.AUTHORIZATION_START_PATH)
                        .servletPath(OidcAdminAuthMethod.AUTHORIZATION_START_PATH)
                        .with(withPeer("127.0.0.1", "198.51.100.99")))
                    .andExpect(status().isTooManyRequests())
                    .andExpect(header().exists(HttpHeaders.RETRY_AFTER));

                assertThat(streakLog.recorded)
                    .hasSize(LoginThrottle.FAILURE_THRESHOLD)
                    .extracting(StreakEvent::sourceKey)
                    .containsOnly("127.0.0.1");
                assertThat(throttle.checkRetryAfterSeconds(SourceAddressKey.fromRemoteAddr("127.0.0.1").scoped("oidc"))).isPositive();
                assertThat(throttle.checkRetryAfterSeconds(SourceAddressKey.fromRemoteAddr("203.0.113.1").scoped("oidc"))).isZero();
            }
        } finally {
            idpServer.stop(0);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0983")
    @Test
    @DisplayName("Enforces ?stepUp=1 prompt=login & max_age=0, strict auth_time precedence, and iat fallback when auth_time is omitted")
    void stepUpOidcEnforcesPromptLoginAndFreshAuthTime() throws Exception {
        RSAKey rsaKey = generateRsaKey("test-kid-stepup");
        String jwksJson = new JWKSet(rsaKey.toPublicJWK()).toString();
        AtomicReference<String> issuerHolder = new AtomicReference<>();
        AtomicReference<String> subjectHolder = new AtomicReference<>(OWNER_SUB);
        AtomicReference<String> nonceHolder = new AtomicReference<>();
        AtomicReference<Instant> authTimeHolder = new AtomicReference<>(null);
        AtomicReference<Instant> issuedAtHolder = new AtomicReference<>(null);

        HttpServer idpServer = startStubIdp(jwksJson, rsaKey, issuerHolder, subjectHolder, nonceHolder, authTimeHolder, issuedAtHolder);
        try {
            String baseUrl = "http://127.0.0.1:" + idpServer.getAddress().getPort();
            issuerHolder.set(baseUrl);
            try (AnnotationConfigWebApplicationContext ctx = new AnnotationConfigWebApplicationContext()) {
                ctx.setServletContext(new MockServletContext());
                ctx.addBeanFactoryPostProcessor(bf -> {
                    bf.registerSingleton("idpBaseUrl", new IdpEndpoint(baseUrl));
                    bf.registerSingleton("recordingStreakLog", new RecordingStreakLog());
                });
                ctx.register(OidcIntegrationConfig.class);
                ctx.refresh();

                MockMvc mvc = MockMvcBuilders.webAppContextSetup(ctx)
                    .addFilters(ctx.getBean("springSecurityFilterChain", Filter.class))
                    .build();

                // 1. Plain login without auth_time claim (even with fresh iat) -> stepUpFresh=false (iat only proves step-up on server-bound ?stepUp=1)
                authTimeHolder.set(null);
                issuedAtHolder.set(Instant.now());
                StartSession normalStart = startOidcFlow(mvc, nonceHolder, null, null, false);
                MvcResult normalCb = mvc.perform(get(OidcAdminAuthMethod.CALLBACK_PATH)
                        .servletPath(OidcAdminAuthMethod.CALLBACK_PATH)
                        .session(normalStart.session())
                        .param("code", "c-1")
                        .param("state", normalStart.state()))
                    .andExpect(status().isFound())
                    .andReturn();
                MockHttpSession authedSession = (MockHttpSession) normalCb.getRequest().getSession(false);
                assertThat(authedSession).isNotNull();
                String probe1 = mvc.perform(get("/api/session").servletPath("/api/session").session(authedSession))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
                assertThat(JsonMapper.builder().build().readTree(probe1).path("stepUpFresh").asBoolean()).isFalse();

                // 2. Google-style ?stepUp=1 (auth_time omitted, fresh iat) succeeds (302 /) and preserves stepUpFresh=true
                MvcResult googleStepStart = mvc.perform(get(OidcAdminAuthMethod.AUTHORIZATION_START_PATH)
                        .servletPath(OidcAdminAuthMethod.AUTHORIZATION_START_PATH)
                        .queryParam("stepUp", "1")
                        .session(authedSession))
                    .andExpect(status().isFound())
                    .andReturn();
                String googleLoc = googleStepStart.getResponse().getHeader(HttpHeaders.LOCATION);
                assertThat(googleLoc).isNotNull();
                assertThat(extractQueryParam(googleLoc, "prompt")).isEqualTo("login");
                assertThat(extractQueryParam(googleLoc, "max_age")).isEqualTo("0");
                nonceHolder.set(extractQueryParam(googleLoc, "nonce"));
                authTimeHolder.set(null);
                issuedAtHolder.set(Instant.now());
                String googleState = extractQueryParam(googleLoc, "state");
                assertThat(googleState).isNotNull();
                MvcResult googleStepCb = mvc.perform(get(OidcAdminAuthMethod.CALLBACK_PATH)
                        .servletPath(OidcAdminAuthMethod.CALLBACK_PATH)
                        .session(authedSession)
                        .param("code", "c-google-fresh")
                        .param("state", googleState))
                    .andExpect(status().isFound())
                    .andReturn();
                MockHttpSession googleStepSession = (MockHttpSession) googleStepCb.getRequest().getSession(false);
                assertThat(googleStepSession).isNotNull();
                String googleProbe = mvc.perform(get("/api/session").servletPath("/api/session").session(googleStepSession))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
                assertThat(JsonMapper.builder().build().readTree(googleProbe).path("stepUpFresh").asBoolean()).isTrue();

                // 3. Google-style IdP with stale iat and omitted auth_time -> ?stepUp=1 rejected 403 OWNER_REAUTH_REQUIRED
                MvcResult staleIatStart = mvc.perform(get(OidcAdminAuthMethod.AUTHORIZATION_START_PATH)
                        .servletPath(OidcAdminAuthMethod.AUTHORIZATION_START_PATH)
                        .queryParam("stepUp", "1")
                        .session(googleStepSession))
                    .andExpect(status().isFound())
                    .andReturn();
                String staleIatLoc = staleIatStart.getResponse().getHeader(HttpHeaders.LOCATION);
                assertThat(staleIatLoc).isNotNull();
                nonceHolder.set(extractQueryParam(staleIatLoc, "nonce"));
                authTimeHolder.set(null);
                issuedAtHolder.set(Instant.now().minusSeconds(600));
                String staleIatState = extractQueryParam(staleIatLoc, "state");
                assertThat(staleIatState).isNotNull();
                mvc.perform(get(OidcAdminAuthMethod.CALLBACK_PATH)
                        .servletPath(OidcAdminAuthMethod.CALLBACK_PATH)
                        .session(googleStepSession)
                        .param("code", "c-stale-iat")
                        .param("state", staleIatState))
                    .andExpect(status().isForbidden())
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("OWNER_REAUTH_REQUIRED")));

                // 4. Stale explicit auth_time takes strict precedence over fresh iat -> rejected 403 OWNER_REAUTH_REQUIRED
                MvcResult stepStart = mvc.perform(get(OidcAdminAuthMethod.AUTHORIZATION_START_PATH)
                        .servletPath(OidcAdminAuthMethod.AUTHORIZATION_START_PATH)
                        .queryParam("stepUp", "1")
                        .session(googleStepSession))
                    .andExpect(status().isFound())
                    .andReturn();
                String loc = stepStart.getResponse().getHeader(HttpHeaders.LOCATION);
                assertThat(loc).isNotNull();
                assertThat(extractQueryParam(loc, "prompt")).isEqualTo("login");
                assertThat(extractQueryParam(loc, "max_age")).isEqualTo("0");
                nonceHolder.set(extractQueryParam(loc, "nonce"));

                issuedAtHolder.set(Instant.now());
                authTimeHolder.set(Instant.now().minusSeconds(600));
                String stepState = extractQueryParam(loc, "state");
                assertThat(stepState).isNotNull();
                mvc.perform(get(OidcAdminAuthMethod.CALLBACK_PATH)
                        .servletPath(OidcAdminAuthMethod.CALLBACK_PATH)
                        .session(googleStepSession)
                        .param("code", "c-stale")
                        .param("state", stepState))
                    .andExpect(status().isForbidden())
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("OWNER_REAUTH_REQUIRED")));

                // 5. Step-up start with fresh explicit auth_time succeeds and refreshes stepUpFresh=true
                MvcResult stepStart2 = mvc.perform(get(OidcAdminAuthMethod.AUTHORIZATION_START_PATH)
                        .servletPath(OidcAdminAuthMethod.AUTHORIZATION_START_PATH)
                        .queryParam("stepUp", "1")
                        .session(googleStepSession))
                    .andExpect(status().isFound())
                    .andReturn();
                String loc2 = stepStart2.getResponse().getHeader(HttpHeaders.LOCATION);
                assertThat(loc2).isNotNull();
                nonceHolder.set(extractQueryParam(loc2, "nonce"));
                authTimeHolder.set(Instant.now());
                String stepState2 = extractQueryParam(loc2, "state");
                assertThat(stepState2).isNotNull();
                MvcResult freshCb = mvc.perform(get(OidcAdminAuthMethod.CALLBACK_PATH)
                        .servletPath(OidcAdminAuthMethod.CALLBACK_PATH)
                        .session(googleStepSession)
                        .param("code", "c-fresh")
                        .param("state", stepState2))
                    .andExpect(status().isFound())
                    .andReturn();
                MockHttpSession freshSession = (MockHttpSession) freshCb.getRequest().getSession(false);
                assertThat(freshSession).isNotNull();
                String probe2 = mvc.perform(get("/api/session").servletPath("/api/session").session(freshSession))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
                assertThat(JsonMapper.builder().build().readTree(probe2).path("stepUpFresh").asBoolean()).isTrue();

                // 6. Abandoned ?stepUp=true followed by plain /oauth2/authorization/oidc clears STEP_UP_CHALLENGE_ATTR and denies iat fallback
                authTimeHolder.set(null);
                issuedAtHolder.set(Instant.now());
                StartSession s6Start = startOidcFlow(mvc, nonceHolder, null, null, false);
                MvcResult s6InitCb = mvc.perform(get(OidcAdminAuthMethod.CALLBACK_PATH)
                        .servletPath(OidcAdminAuthMethod.CALLBACK_PATH)
                        .session(s6Start.session())
                        .param("code", "c-6-init")
                        .param("state", s6Start.state()))
                    .andExpect(status().isFound())
                    .andReturn();
                MockHttpSession s6Session = (MockHttpSession) s6InitCb.getRequest().getSession(false);
                assertThat(s6Session).isNotNull();

                MvcResult abandonedStepUp = mvc.perform(get(OidcAdminAuthMethod.AUTHORIZATION_START_PATH)
                        .servletPath(OidcAdminAuthMethod.AUTHORIZATION_START_PATH)
                        .queryParam("stepUp", "true")
                        .session(s6Session))
                    .andExpect(status().isFound())
                    .andReturn();
                assertThat(abandonedStepUp.getResponse().getHeader(HttpHeaders.LOCATION)).contains("prompt=login");
                assertThat(s6Session.getAttribute(OidcAdminAuthMethod.STEP_UP_CHALLENGE_ATTR)).isNotNull();

                MvcResult downgradedStart = mvc.perform(get(OidcAdminAuthMethod.AUTHORIZATION_START_PATH)
                        .servletPath(OidcAdminAuthMethod.AUTHORIZATION_START_PATH)
                        .session(s6Session))
                    .andExpect(status().isFound())
                    .andReturn();
                String downgradedLoc = downgradedStart.getResponse().getHeader(HttpHeaders.LOCATION);
                assertThat(downgradedLoc).isNotNull();
                nonceHolder.set(extractQueryParam(downgradedLoc, "nonce"));
                assertThat(s6Session.getAttribute(OidcAdminAuthMethod.STEP_UP_CHALLENGE_ATTR)).isNull();
                authTimeHolder.set(null);
                issuedAtHolder.set(Instant.now());
                String downgradedState = extractQueryParam(downgradedLoc, "state");
                assertThat(downgradedState).isNotNull();
                MvcResult downgradedCb = mvc.perform(get(OidcAdminAuthMethod.CALLBACK_PATH)
                        .servletPath(OidcAdminAuthMethod.CALLBACK_PATH)
                        .session(s6Session)
                        .param("code", "c-downgraded")
                        .param("state", downgradedState))
                    .andExpect(status().isFound())
                    .andReturn();
                MockHttpSession downgradedSession = (MockHttpSession) downgradedCb.getRequest().getSession(false);
                assertThat(downgradedSession).isNotNull();
                String downgradedProbe = mvc.perform(get("/api/session").servletPath("/api/session").session(downgradedSession))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
                assertThat(JsonMapper.builder().build().readTree(downgradedProbe).path("stepUpFresh").asBoolean()).isFalse();

                // 7. Stale auth_time on unauthenticated ?stepUp=1 clears pre-auth session & context
                StartSession unauthStep = startOidcFlow(mvc, nonceHolder, null, null, true);
                authTimeHolder.set(Instant.now().minusSeconds(600));
                mvc.perform(get(OidcAdminAuthMethod.CALLBACK_PATH)
                        .servletPath(OidcAdminAuthMethod.CALLBACK_PATH)
                        .session(unauthStep.session())
                        .param("code", "c-unauth-stale")
                        .param("state", unauthStep.state()))
                    .andExpect(status().isForbidden());
                assertThat(unauthStep.session().isInvalid()).isTrue();
            }
        } finally {
            idpServer.stop(0);
        }

        Instant now = Instant.parse("2026-12-02T09:00:00Z");
        Instant older = now.minusSeconds(120);
        Instant future = now.plusSeconds(120);
        assertThat(OidcAdminAuthMethod.resolveProofTime(older, now, false)).isEqualTo(older);
        assertThat(OidcAdminAuthMethod.resolveProofTime(older, now, true)).isEqualTo(older);
        assertThat(OidcAdminAuthMethod.resolveProofTime(null, now, false)).isNull();
        assertThat(OidcAdminAuthMethod.resolveProofTime(null, now, true)).isEqualTo(now);
        assertThat(OidcAdminAuthMethod.resolveProofTime(null, null, true)).isNull();
        assertThat(OidcAdminAuthMethod.clampEffectiveAuthTime(null, now)).isEqualTo(Instant.EPOCH);
        assertThat(OidcAdminAuthMethod.clampEffectiveAuthTime(future, now)).isEqualTo(now);
        assertThat(OidcAdminAuthMethod.clampEffectiveAuthTime(older, now)).isEqualTo(older);
        assertThat(OidcAdminAuthMethod.resolveMatchingChallengeIssuedAt("not-a-challenge", "s1")).isNull();
        assertThat(OidcAdminAuthMethod.resolveMatchingChallengeIssuedAt(new OidcAdminAuthMethod.StepUpChallenge(null, now), "s1")).isNull();
        assertThat(OidcAdminAuthMethod.resolveMatchingChallengeIssuedAt(new OidcAdminAuthMethod.StepUpChallenge("s1", now), null)).isNull();
        assertThat(OidcAdminAuthMethod.resolveMatchingChallengeIssuedAt(new OidcAdminAuthMethod.StepUpChallenge("s1", now), "s2")).isNull();
        assertThat(OidcAdminAuthMethod.resolveMatchingChallengeIssuedAt(new OidcAdminAuthMethod.StepUpChallenge("s1", now), "s1")).isEqualTo(now);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0984")
    @Test
    @DisplayName("redirects OIDC login success to /oauth only when a valid host-prefixed pending handoff cookie exists")
    void redirectsOidcSuccessToOauthOnlyWhenValidPendingHandoffCookieExists(@TempDir Path tempDir) throws Exception {
        RSAKey rsaKey = generateRsaKey("test-kid-handoff");
        String jwksJson = new JWKSet(rsaKey.toPublicJWK()).toString();
        AtomicReference<String> issuerHolder = new AtomicReference<>();
        AtomicReference<String> subjectHolder = new AtomicReference<>(OWNER_SUB);
        AtomicReference<String> nonceHolder = new AtomicReference<>();

        String validHandoffToken = "pending-handoff-token-value";
        String expectedHash = HexFormat.of().formatHex(
            MessageDigest.getInstance("SHA-256").digest(validHandoffToken.getBytes(StandardCharsets.UTF_8))
        );
        OAuthConsentService consentService = newStubConsentService(tempDir, expectedHash);

        HttpServer idpServer = startStubIdp(jwksJson, rsaKey, issuerHolder, subjectHolder, nonceHolder);
        try {
            String baseUrl = "http://127.0.0.1:" + idpServer.getAddress().getPort();
            issuerHolder.set(baseUrl);

            try (AnnotationConfigWebApplicationContext ctx = new AnnotationConfigWebApplicationContext()) {
                ctx.setServletContext(new MockServletContext());
                ctx.addBeanFactoryPostProcessor(bf -> {
                    bf.registerSingleton("idpBaseUrl", new IdpEndpoint(baseUrl));
                    bf.registerSingleton("recordingStreakLog", new RecordingStreakLog());
                    bf.registerSingleton("oauthConsentService", consentService);
                });
                ctx.register(OidcIntegrationConfig.class);
                ctx.refresh();

                MockMvc mvc = MockMvcBuilders.webAppContextSetup(ctx)
                    .addFilters(ctx.getBean("springSecurityFilterChain", Filter.class))
                    .build();

                // 1. Valid __Host- handoff cookie for an active pending consent -> redirects to /oauth
                StartSession pendingStart = startOidcFlow(mvc, nonceHolder);
                mvc.perform(get(OidcAdminAuthMethod.CALLBACK_PATH)
                        .servletPath(OidcAdminAuthMethod.CALLBACK_PATH)
                        .session(pendingStart.session())
                        .cookie(new Cookie(OAuthHandoffCookie.HOST_COOKIE_NAME, validHandoffToken))
                        .param("code", "code-with-handoff")
                        .param("state", pendingStart.state()))
                    .andExpect(status().isFound())
                    .andExpect(header().string(HttpHeaders.LOCATION, "/oauth"));

                // 2. Unknown __Host- handoff cookie value -> falls back to /
                StartSession unknownStart = startOidcFlow(mvc, nonceHolder);
                mvc.perform(get(OidcAdminAuthMethod.CALLBACK_PATH)
                        .servletPath(OidcAdminAuthMethod.CALLBACK_PATH)
                        .session(unknownStart.session())
                        .cookie(new Cookie(OAuthHandoffCookie.HOST_COOKIE_NAME, "unrecognized-token"))
                        .param("code", "code-unknown-handoff")
                        .param("state", unknownStart.state()))
                    .andExpect(status().isFound())
                    .andExpect(header().string(HttpHeaders.LOCATION, "/"));

                // 3. Insecure loopback cookie name on HTTPS adminOrigin is ignored -> redirects to /
                StartSession loopbackCookieStart = startOidcFlow(mvc, nonceHolder);
                mvc.perform(get(OidcAdminAuthMethod.CALLBACK_PATH)
                        .servletPath(OidcAdminAuthMethod.CALLBACK_PATH)
                        .session(loopbackCookieStart.session())
                        .cookie(new Cookie(OAuthHandoffCookie.LOOPBACK_COOKIE_NAME, validHandoffToken))
                        .param("code", "code-loopback-cookie")
                        .param("state", loopbackCookieStart.state()))
                    .andExpect(status().isFound())
                    .andExpect(header().string(HttpHeaders.LOCATION, "/"));
            }
        } finally {
            idpServer.stop(0);
        }
    }

    private static final KeyPair SHARED_RSA_KEY_PAIR = createRsaKeyPair();

    private static KeyPair createRsaKeyPair() {
        try {
            KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
            gen.initialize(2048);
            return gen.generateKeyPair();
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to generate shared test RSA key pair", ex);
        }
    }

    private static RSAKey generateRsaKey(String kid) {
        return new RSAKey.Builder((RSAPublicKey) SHARED_RSA_KEY_PAIR.getPublic())
            .privateKey((RSAPrivateKey) SHARED_RSA_KEY_PAIR.getPrivate())
            .keyID(kid)
            .build();
    }

    private static RequestPostProcessor withPeer(String remoteAddr, String forwardedFor) {
        return req -> {
            if (remoteAddr != null) {
                req.setRemoteAddr(remoteAddr);
            }
            if (forwardedFor != null) {
                req.addHeader("X-Forwarded-For", forwardedFor);
            }
            return req;
        };
    }

    private static HttpServer startStubIdp(
        String jwksJson,
        RSAKey rsaKey,
        AtomicReference<String> issuerHolder,
        AtomicReference<String> subjectHolder,
        AtomicReference<String> nonceHolder
    ) throws Exception {
        return startStubIdp(jwksJson, rsaKey, issuerHolder, subjectHolder, nonceHolder, null, null);
    }

    private static HttpServer startStubIdp(
        String jwksJson,
        RSAKey rsaKey,
        AtomicReference<String> issuerHolder,
        AtomicReference<String> subjectHolder,
        AtomicReference<String> nonceHolder,
        AtomicReference<Instant> authTimeHolder,
        AtomicReference<Instant> issuedAtHolder
    ) throws Exception {
        HttpServer idpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        idpServer.createContext("/jwks", exchange -> {
            byte[] bytes = jwksJson.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        idpServer.createContext("/token", exchange -> {
            try {
                Instant now = Instant.now();
                Instant iat = issuedAtHolder != null && issuedAtHolder.get() != null ? issuedAtHolder.get() : now;
                JWTClaimsSet.Builder claims = new JWTClaimsSet.Builder()
                    .issuer(issuerHolder.get())
                    .subject(subjectHolder.get())
                    .audience(CLIENT_ID)
                    .issueTime(Date.from(iat))
                    .expirationTime(Date.from(now.plusSeconds(300)));
                if (nonceHolder.get() != null) {
                    claims.claim("nonce", nonceHolder.get());
                }
                if (authTimeHolder != null && authTimeHolder.get() != null) {
                    claims.claim("auth_time", authTimeHolder.get().getEpochSecond());
                }
                SignedJWT jwt = new SignedJWT(
                    new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(rsaKey.getKeyID()).type(JOSEObjectType.JWT).build(),
                    claims.build()
                );
                jwt.sign(new RSASSASigner(rsaKey));
                String tokenBody = "{\"access_token\":\"access-1\",\"token_type\":\"Bearer\",\"expires_in\":300,\"id_token\":\"" + jwt.serialize() + "\"}";
                byte[] bytes = tokenBody.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            } catch (Exception ex) {
                org.slf4j.LoggerFactory.getLogger(OidcAdminAuthMethodTest.class)
                    .warn("Test OIDC IdP token endpoint failed", ex);
                exchange.sendResponseHeaders(500, -1);
            } finally {
                exchange.close();
            }
        });
        idpServer.start();
        return idpServer;
    }

    private static StartSession startOidcFlow(MockMvc mvc, AtomicReference<String> nonceHolder) throws Exception {
        return startOidcFlow(mvc, nonceHolder, null, null, false);
    }

    private static StartSession startOidcFlow(
        MockMvc mvc,
        AtomicReference<String> nonceHolder,
        String forwardedFor
    ) throws Exception {
        return startOidcFlow(mvc, nonceHolder, "127.0.0.1", forwardedFor, false);
    }

    private static StartSession startOidcFlow(
        MockMvc mvc,
        AtomicReference<String> nonceHolder,
        String remoteAddr,
        String forwardedFor,
        boolean stepUp
    ) throws Exception {
        var builder = get(OidcAdminAuthMethod.AUTHORIZATION_START_PATH)
            .servletPath(OidcAdminAuthMethod.AUTHORIZATION_START_PATH)
            .with(withPeer(remoteAddr, forwardedFor));
        if (stepUp) {
            builder.queryParam("stepUp", "1");
        }
        MvcResult start = mvc.perform(builder)
            .andExpect(status().isFound())
            .andReturn();
        String location = start.getResponse().getHeader(HttpHeaders.LOCATION);
        assertThat(location).isNotBlank();
        String state = extractQueryParam(location, "state");
        String nonce = extractQueryParam(location, "nonce");
        nonceHolder.set(nonce);
        MockHttpSession session = (MockHttpSession) start.getRequest().getSession(false);
        assertThat(session).isNotNull();
        return new StartSession(session, state);
    }

    private static String extractQueryParam(String url, String key) {
        int q = url.indexOf('?');
        String query = q >= 0 ? url.substring(q + 1) : "";
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(key)) {
                return URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private static <T> ObjectProvider<T> emptyProvider() {
        return new ObjectProvider<>() {
            @Override
            public @NonNull T getObject() {
                throw new org.springframework.beans.factory.NoSuchBeanDefinitionException("No bean available");
            }

            @Override
            public T getIfAvailable() {
                return null;
            }

            @Override
            public T getIfUnique() {
                return null;
            }
        };
    }

    private record StartSession(MockHttpSession session, String state) {
    }

    private record StreakEvent(RefusalStreakKind kind, String sourceKey, String subjectKey) {
    }

    private record IdpEndpoint(String baseUrl) {
    }

    private record ProxyTrust(boolean enabled) {
    }

    static final class RecordingStreakLog implements RefusalStreakLog {
        final List<StreakEvent> recorded = new ArrayList<>();
        final List<RefusalStreakKind> closed = new ArrayList<>();
        final List<String> closedSources = new ArrayList<>();

        @Override
        public void record(RefusalStreakKind kind, String sourceKey, String subjectKey, Instant at) {
            recorded.add(new StreakEvent(kind, sourceKey, subjectKey));
        }

        @Override
        public void closeOpen(RefusalStreakKind kind, String sourceKey, Instant at) {
            closed.add(kind);
            closedSources.add(sourceKey);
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
        StaticPageConfiguration.class,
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
    static class OidcIntegrationConfig {

        @Bean
        Clock clock() {
            return Clock.systemUTC();
        }

        @Bean
        Digester digester() {
            return new Sha256Digester();
        }

        @Bean
        WebSecuritySettings webSecuritySettings(
            ObjectProvider<IdpEndpoint> idpBaseUrlProvider,
            ObjectProvider<ProxyTrust> proxyTrust
        ) {
            String idpBaseUrl = idpBaseUrlProvider.getObject().baseUrl();
            boolean trustProxy = proxyTrust.getIfAvailable(() -> new ProxyTrust(false)).enabled();
            return new WebSecuritySettings(
                AdminAuthMode.OIDC,
                SecretValue.of("mcp-oidc-test-token-01"),
                SecretValue.of("adm-oidc-test-token-01"),
                "https://admin.opermand.test",
                idpBaseUrl,
                CLIENT_ID,
                SecretValue.of("client-secret"),
                OWNER_SUB,
                null,
                "Opermand",
                "Target",
                false,
                false,
                trustProxy
            );
        }

        @Bean
        ClientRegistrationRepository clientRegistrationRepository(
            WebSecuritySettings settings,
            ObjectProvider<IdpEndpoint> idpBaseUrlProvider
        ) {
            String idpBaseUrl = idpBaseUrlProvider.getObject().baseUrl();
            ClientRegistration reg = ClientRegistration.withRegistrationId(OidcAdminAuthMethod.REGISTRATION_ID)
                .clientId(settings.oidcClientId())
                .clientSecret("client-secret")
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri(settings.oidcRedirectUri())
                .scope("openid")
                .authorizationUri(idpBaseUrl + "/authorize")
                .tokenUri(idpBaseUrl + "/token")
                .jwkSetUri(idpBaseUrl + "/jwks")
                .issuerUri(idpBaseUrl)
                .userNameAttributeName("sub")
                .build();
            return new InMemoryClientRegistrationRepository(reg);
        }

        @Bean
        DeviceTokenService deviceTokenService(Digester digester, Clock clock) {
            return new DeviceTokenService(
                new DeviceTokenStore() {
                    @Override
                    public void insert(DeviceToken token) {
                    }

                    @Override
                    public java.util.Optional<DeviceToken> findById(DeviceTokenId id) {
                        return java.util.Optional.empty();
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
