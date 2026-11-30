package io.github.jaeseongs95.opermand.web.security;

import java.util.Objects;

import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.stereotype.Component;

/**
 * {@link AdminAuthMethod} for {@link AdminAuthMode#TOKEN}: mounts {@link TokenLoginFilter} at {@code POST /login/token}
 * without registering any OAuth2 client endpoints (stage 4 design A.3, S4-SE-03).
 */
@Component
public class TokenAdminAuthMethod implements AdminAuthMethod {

    private final WebSecuritySettings settings;
    private final AdminRequestPolicy requestPolicy;
    private final LoginThrottle loginThrottle;
    private final LoginRefusalRecorder refusalRecorder;
    private final PreAuthSessionGuard preAuthSessionGuard;
    private final BrowserSessionAdapter sessionAdapter;
    private final SecurityRefusal securityRefusal;

    public TokenAdminAuthMethod(
        WebSecuritySettings settings,
        AdminRequestPolicy requestPolicy,
        LoginThrottle loginThrottle,
        LoginRefusalRecorder refusalRecorder,
        PreAuthSessionGuard preAuthSessionGuard,
        BrowserSessionAdapter sessionAdapter,
        SecurityRefusal securityRefusal
    ) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.requestPolicy = Objects.requireNonNull(requestPolicy, "requestPolicy");
        this.loginThrottle = Objects.requireNonNull(loginThrottle, "loginThrottle");
        this.refusalRecorder = Objects.requireNonNull(refusalRecorder, "refusalRecorder");
        this.preAuthSessionGuard = Objects.requireNonNull(preAuthSessionGuard, "preAuthSessionGuard");
        this.sessionAdapter = Objects.requireNonNull(sessionAdapter, "sessionAdapter");
        this.securityRefusal = Objects.requireNonNull(securityRefusal, "securityRefusal");
    }

    @Override
    public AdminAuthMode mode() {
        return AdminAuthMode.TOKEN;
    }

    @Override
    public void configure(HttpSecurity http) {
        TokenLoginFilter filter = new TokenLoginFilter(
            settings,
            requestPolicy,
            loginThrottle,
            refusalRecorder,
            preAuthSessionGuard,
            sessionAdapter,
            securityRefusal
        );
        http.addFilterBefore(filter, CsrfFilter.class);
    }
}
