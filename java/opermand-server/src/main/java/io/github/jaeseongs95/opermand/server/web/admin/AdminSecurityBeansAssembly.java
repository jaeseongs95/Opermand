package io.github.jaeseongs95.opermand.server.web.admin;

import io.github.jaeseongs95.opermand.web.security.AdminPersistentSessionService;
import io.github.jaeseongs95.opermand.web.security.AdminRequestPolicy;
import io.github.jaeseongs95.opermand.web.security.BrowserSessionAdapter;
import io.github.jaeseongs95.opermand.web.security.LoginRefusalRecorder;
import io.github.jaeseongs95.opermand.web.security.LoginThrottle;
import io.github.jaeseongs95.opermand.web.security.OidcAdminAuthMethod;
import io.github.jaeseongs95.opermand.web.security.OwnerSubjectPolicy;
import io.github.jaeseongs95.opermand.web.security.PreAuthSessionGuard;
import io.github.jaeseongs95.opermand.web.security.SecurityRefusal;
import io.github.jaeseongs95.opermand.web.security.TokenAdminAuthMethod;
import io.github.jaeseongs95.opermand.web.security.WebSecuritySettings;

import java.time.Clock;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserRequest;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserService;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;

import io.github.jaeseongs95.opermand.app.oauth.OAuthConsentService;
import io.github.jaeseongs95.opermand.app.session.AdminSessionStore;

/** Explicit bean registrations for multi-constructor admin authentication components. */
@Configuration(proxyBeanMethods = false)
public class AdminSecurityBeansAssembly {

    @Bean
    public BrowserSessionAdapter browserSessionAdapter(
        Clock clock,
        ObjectProvider<WebSecuritySettings> settingsProvider,
        ObjectProvider<AdminSessionStore> sessionStoreProvider
    ) {
        return new BrowserSessionAdapter(clock, settingsProvider, sessionStoreProvider);
    }

    @Bean
    public TokenAdminAuthMethod tokenAdminAuthMethod(
        WebSecuritySettings settings,
        AdminRequestPolicy requestPolicy,
        LoginThrottle loginThrottle,
        LoginRefusalRecorder refusalRecorder,
        PreAuthSessionGuard preAuthSessionGuard,
        BrowserSessionAdapter sessionAdapter,
        SecurityRefusal securityRefusal,
        ObjectProvider<AdminPersistentSessionService> persistentSessionServiceProvider
    ) {
        return new TokenAdminAuthMethod(
            settings, requestPolicy, loginThrottle, refusalRecorder, preAuthSessionGuard,
            sessionAdapter, securityRefusal, persistentSessionServiceProvider
        );
    }

    @Bean
    public OidcAdminAuthMethod oidcAdminAuthMethod(
        WebSecuritySettings settings,
        OwnerSubjectPolicy ownerSubjectPolicy,
        AdminRequestPolicy requestPolicy,
        LoginThrottle loginThrottle,
        LoginRefusalRecorder refusalRecorder,
        PreAuthSessionGuard preAuthSessionGuard,
        BrowserSessionAdapter sessionAdapter,
        SecurityRefusal securityRefusal,
        ObjectProvider<ClientRegistrationRepository> clientRegistrations,
        ObjectProvider<OAuth2UserService<OidcUserRequest, OidcUser>> customOidcUserService,
        ObjectProvider<AdminPersistentSessionService> persistentSessionServiceProvider,
        ObjectProvider<OAuthConsentService> oauthConsentServiceProvider
    ) {
        return new OidcAdminAuthMethod(
            settings, ownerSubjectPolicy, requestPolicy, loginThrottle, refusalRecorder, preAuthSessionGuard,
            sessionAdapter, securityRefusal, clientRegistrations, customOidcUserService,
            persistentSessionServiceProvider, oauthConsentServiceProvider
        );
    }
}
