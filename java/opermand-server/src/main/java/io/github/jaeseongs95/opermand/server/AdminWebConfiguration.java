package io.github.jaeseongs95.opermand.server;

import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Arrays;

import jakarta.servlet.http.HttpSessionListener;
import org.jspecify.annotations.NonNull;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration;
import org.springframework.boot.servlet.autoconfigure.HttpEncodingAutoConfiguration;
import org.springframework.boot.servlet.autoconfigure.MultipartAutoConfiguration;
import org.springframework.boot.tomcat.autoconfigure.servlet.TomcatServletWebServerAutoConfiguration;
import org.springframework.boot.validation.autoconfigure.ValidationAutoConfiguration;
import org.springframework.boot.web.server.Cookie;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.boot.web.server.servlet.ConfigurableServletWebServerFactory;
import org.springframework.boot.web.servlet.ServletListenerRegistrationBean;
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.error.ErrorMvcAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.ClientRegistrations;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;

import io.github.jaeseongs95.opermand.app.session.AdminSessionPruneService;
import io.github.jaeseongs95.opermand.app.session.AdminSessionStore;
import io.github.jaeseongs95.opermand.app.session.InMemoryAdminSessionStore;
import io.github.jaeseongs95.opermand.server.config.BridgeProperties;
import io.github.jaeseongs95.opermand.server.lifecycle.PortalReleaseUpdater;
import io.github.jaeseongs95.opermand.server.lifecycle.RestartGate;
import io.github.jaeseongs95.opermand.server.lifecycle.RestartRequester;
import io.github.jaeseongs95.opermand.server.lifecycle.StartupFailureGuard;
import io.github.jaeseongs95.opermand.server.lifecycle.service.SystemdEntry;
import org.springframework.beans.factory.ObjectProvider;
import io.github.jaeseongs95.opermand.app.oauth.OAuthAdminService;
import io.github.jaeseongs95.opermand.app.oauth.OAuthConsentService;
import io.github.jaeseongs95.opermand.app.oauth.OAuthKeyAdminService;
import io.github.jaeseongs95.opermand.app.oauth.OAuthControlService;
import io.github.jaeseongs95.opermand.app.oauth.OAuthServerSettings;
import io.github.jaeseongs95.opermand.server.web.admin.AdminApiAssembly;
import io.github.jaeseongs95.opermand.server.web.admin.AdminSecurityAssembly;
import io.github.jaeseongs95.opermand.server.web.admin.AdminSecurityBeansAssembly;
import io.github.jaeseongs95.opermand.web.admin.AdminRequestHelper;
import io.github.jaeseongs95.opermand.web.admin.oauth.OAuthAdminController;
import io.github.jaeseongs95.opermand.web.admin.oauth.OAuthControlController;
import io.github.jaeseongs95.opermand.web.admin.oauth.OAuthAuthorizeController;
import io.github.jaeseongs95.opermand.web.security.OAuthDcrRateLimiter;
import io.github.jaeseongs95.opermand.web.admin.ReleaseCheckPort;
import io.github.jaeseongs95.opermand.web.admin.ReleaseUpdatePort;
import io.github.jaeseongs95.opermand.web.presentation.AdminExceptionHandler;
import io.github.jaeseongs95.opermand.web.presentation.HttpStatusTable;
import io.github.jaeseongs95.opermand.web.presentation.ResultPresenter;
import io.github.jaeseongs95.opermand.domain.auth.AdminAuthMode;
import io.github.jaeseongs95.opermand.web.security.AdminPersistentSessionService;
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
import io.github.jaeseongs95.opermand.web.security.UiTicketSigner;
import io.github.jaeseongs95.opermand.web.security.WebSecuritySettings;
import io.github.jaeseongs95.opermand.web.ui.WebUiAndReleaseConfiguration;

/**
 * Admin child web context serving the admin API, authentication flows, and static UI on {@code 127.0.0.1:bridge.admin.port}.
 *
 * <p>Uses explicit {@link ImportAutoConfiguration} only — never {@code @EnableAutoConfiguration} — so MCP server endpoints
 * and Actuator {@code /health} never activate on the admin port.
 */
@Configuration(proxyBeanMethods = false)
@ImportAutoConfiguration({
    TomcatServletWebServerAutoConfiguration.class,
    DispatcherServletAutoConfiguration.class,
    WebMvcAutoConfiguration.class,
    ErrorMvcAutoConfiguration.class,
    HttpEncodingAutoConfiguration.class,
    MultipartAutoConfiguration.class,
    JacksonAutoConfiguration.class,
    ValidationAutoConfiguration.class,
    SecurityAutoConfiguration.class,
    ServletWebSecurityAutoConfiguration.class,
    SecurityFilterAutoConfiguration.class
})
@Import({
    HttpStatusTable.class,
    ResultPresenter.class,
    AdminExceptionHandler.class,
    SecurityRefusal.class,
    LoginThrottle.class,
    LoginRefusalRecorder.class,
    PreAuthSessionGuard.class,
    AdminRequestPolicy.class,
    OwnerSubjectPolicy.class,
    UiTicketSigner.class,
    BearerTokenAuthenticationProvider.class,
    AdminRouteMatchers.class,
    AdminSecurityBeansAssembly.class,
    AdminSecurityAssembly.class,
    SessionProbeController.class,
    AdminApiAssembly.class,
    WebUiAndReleaseConfiguration.class
})
public class AdminWebConfiguration {

    public static final String PORT_OVERRIDE_PROPERTY = "opermand.server.admin.port-override";

    @Bean
    public WebServerFactoryCustomizer<ConfigurableServletWebServerFactory> adminWebServerCustomizer(
        BridgeProperties properties,
        Environment environment
    ) {
        return factory -> {
            factory.setAddress(InetAddress.ofLiteral("127.0.0.1"));
            Integer override = environment.getProperty(PORT_OVERRIDE_PROPERTY, Integer.class);
            factory.setPort(override != null ? override : properties.admin().port());
            factory.getSettings().getSession().setTimeout(BrowserSessionAdapter.IDLE_TIMEOUT);
            Cookie cookie = factory.getSettings().getSession().getCookie();
            cookie.setName(BrowserSessionAdapter.PREAUTH_COOKIE_NAME);
            cookie.setHttpOnly(true);
            cookie.setSecure(true);
            cookie.setSameSite(Cookie.SameSite.LAX);
            cookie.setPath("/");
        };
    }

    @Bean
    @ConditionalOnMissingBean(AdminSessionStore.class)
    public AdminSessionStore fallbackAdminSessionStore() {
        return new InMemoryAdminSessionStore();
    }

    @Bean
    @ConditionalOnMissingBean(AdminPersistentSessionService.class)
    public AdminPersistentSessionService adminPersistentSessionService(
        WebSecuritySettings settings,
        ObjectProvider<AdminSessionStore> storeProvider,
        Clock clock,
        ObjectProvider<PlatformTransactionManager> transactionManagerProvider
    ) {
        AdminSessionStore store = storeProvider.getObject();
        PlatformTransactionManager txManager = transactionManagerProvider.getIfAvailable();
        AdminSessionPruneService pruneService = txManager != null ? new AdminSessionPruneService(store, txManager) : null;
        return new AdminPersistentSessionService(settings, store, clock, pruneService);
    }

    @Bean
    @ConditionalOnBean({
        StartupFailureGuard.class,
        RestartRequester.class,
        RestartGate.class,
        SystemdEntry.class,
        TaskScheduler.class
    })
    @ConditionalOnMissingBean(ReleaseUpdatePort.class)
    public ReleaseUpdatePort portalReleaseUpdater(
        ReleaseCheckPort releaseCheck,
        RestartRequester restartRequester,
        RestartGate restartGate,
        StartupFailureGuard failureGuard,
        SystemdEntry systemdEntry,
        Environment environment,
        TaskScheduler taskScheduler,
        Clock clock
    ) {
        return new PortalReleaseUpdater(
            releaseCheck,
            restartRequester,
            restartGate,
            failureGuard,
            systemdEntry,
            environment,
            taskScheduler,
            clock
        );
    }

    @Bean
    public ServletListenerRegistrationBean<HttpSessionListener> preAuthSessionListener(PreAuthSessionGuard guard) {
        return new ServletListenerRegistrationBean<>(guard);
    }

    /**
     * Registers the OIDC client exclusively in {@link AdminAuthMode#OIDC} mode with {@code redirect_uri} pinned to
     * {@code BRIDGE_ADMIN_ORIGIN + "/login/oauth2/code/oidc"} and scope {@code openid} only.
     */
    @Bean
    @Conditional(OidcModeCondition.class)
    @ConditionalOnMissingBean(ClientRegistrationRepository.class)
    public ClientRegistrationRepository oidcClientRegistrationRepository(WebSecuritySettings settings) {
        ClientRegistration.Builder builder = ClientRegistrations.fromIssuerLocation(settings.oidcIssuer())
            .registrationId(OidcAdminAuthMethod.REGISTRATION_ID)
            .clientId(settings.oidcClientId())
            .redirectUri(settings.oidcRedirectUri())
            .scope("openid");
        if (settings.oidcClientSecret() != null && settings.oidcClientSecret().length() > 0) {
            char[] revealed = settings.oidcClientSecret().reveal();
            ByteBuffer buf = null;
            byte[] bytes = null;
            try {
                buf = StandardCharsets.UTF_8.encode(CharBuffer.wrap(revealed));
                bytes = new byte[buf.remaining()];
                buf.get(bytes);
                builder.clientSecret(new String(bytes, StandardCharsets.UTF_8));
            } finally {
                if (bytes != null) {
                    Arrays.fill(bytes, (byte) 0);
                }
                if (buf != null && buf.hasArray()) {
                    Arrays.fill(buf.array(), (byte) 0);
                }
                Arrays.fill(revealed, '\0');
            }
        }
        return new InMemoryClientRegistrationRepository(builder.build());
    }

    static final class OidcModeCondition implements Condition {
        @Override
        public boolean matches(ConditionContext context, @NonNull AnnotatedTypeMetadata metadata) {
            String mode = context.getEnvironment().getProperty("bridge.admin.auth.mode", AdminAuthMode.WIRE_TOKEN);
            return AdminAuthMode.parse(mode) == AdminAuthMode.OIDC;
        }
    }

    @Bean
    @ConditionalOnBean({OAuthServerSettings.class, OAuthConsentService.class})
    public OAuthAuthorizeController oauthAuthorizeController(
        OAuthServerSettings oauthSettings,
        OAuthConsentService consentService,
        WebSecuritySettings securitySettings,
        ObjectProvider<Clock> clockProvider
    ) {
        return new OAuthAuthorizeController(
            oauthSettings,
            consentService,
            securitySettings,
            new OAuthDcrRateLimiter(clockProvider.getIfAvailable(Clock::systemUTC), 30, 60L)
        );
    }

    @Bean
    @ConditionalOnBean({OAuthServerSettings.class, OAuthConsentService.class, OAuthAdminService.class, OAuthKeyAdminService.class})
    public OAuthAdminController oauthAdminController(
        OAuthServerSettings oauthSettings,
        OAuthServerSettings.RuntimePolicyHolder policyHolder,
        OAuthConsentService consentService,
        OAuthAdminService adminService,
        OAuthKeyAdminService keyAdminService,
        AdminRequestHelper helper,
        WebSecuritySettings securitySettings
    ) {
        return new OAuthAdminController(
            oauthSettings,
            policyHolder,
            consentService,
            adminService,
            keyAdminService,
            helper,
            securitySettings
        );
    }

    @Bean
    @ConditionalOnBean(OAuthControlService.class)
    public OAuthControlController oauthControlController(OAuthControlService controlService, AdminRequestHelper helper) {
        return new OAuthControlController(controlService, helper);
    }
}
