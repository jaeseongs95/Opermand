package io.github.jaeseongs95.opermand.server.web.admin;

import io.github.jaeseongs95.opermand.web.security.AdminAuthMethod;
import io.github.jaeseongs95.opermand.web.security.AdminPersistentSessionService;
import io.github.jaeseongs95.opermand.web.security.AdminPrincipal;
import io.github.jaeseongs95.opermand.web.security.AdminRequestPolicy;
import io.github.jaeseongs95.opermand.web.security.AdminRouteMatchers;
import io.github.jaeseongs95.opermand.web.security.AdminSessionCsrfTokenRepository;
import io.github.jaeseongs95.opermand.web.security.BearerTokenAuthenticationProvider;
import io.github.jaeseongs95.opermand.web.security.BearerTokenAuthenticationToken;
import io.github.jaeseongs95.opermand.web.security.BrowserSessionAdapter;
import io.github.jaeseongs95.opermand.web.security.LoginThrottle;
import io.github.jaeseongs95.opermand.web.security.PreAuthSessionGuard;
import io.github.jaeseongs95.opermand.web.security.SecurityRefusal;
import io.github.jaeseongs95.opermand.web.security.SourceAddressKey;
import io.github.jaeseongs95.opermand.web.security.WebLayerErrorCode;
import io.github.jaeseongs95.opermand.web.security.WebSecuritySettings;

import io.github.jaeseongs95.opermand.domain.auth.AdminAuthMode;

import java.io.IOException;
import java.util.List;
import java.util.Objects;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.jspecify.annotations.NonNull;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.DefaultSecurityFilterChain;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.security.web.servletapi.SecurityContextHolderAwareRequestFilter;
import org.springframework.web.filter.OncePerRequestFilter;

import io.github.jaeseongs95.opermand.app.session.AdminSessionFamily;

/**
 * Spring Security configuration with three filter chains for the admin child context (stage 4 design A.3, B-2, B-4, B-4a).
 *
 * <ol>
 *   <li>Order 1: {@code /api/maintenance/**} ({@code auth30: owner-token}) — stateless fixed admin Bearer token only; sessions and device tokens receive 401.</li>
 *   <li>Order 2: {@code Authorization: Bearer ...} — stateless admin token ({@code OWNER}) or device token ({@code DEVICE}); optional Origin check; exact 14-route device scope.</li>
 *   <li>Order 3: Browser session chain — {@code __Host-portal-admin} ({@code SameSite=Lax}), 30m idle / 12h absolute lifetime, full CSRF ({@code X-CSRF-TOKEN}), Origin check on unsafe methods, and pluggable {@link AdminAuthMethod}.</li>
 * </ol>
 */
@Configuration(proxyBeanMethods = false)
@EnableWebSecurity
public class AdminSecurityAssembly {


    @Bean
    @Order(1)
    public SecurityFilterChain maintenanceSecurityFilterChain(
        AdminRouteMatchers routes,
        WebSecuritySettings settings,
        BearerTokenAuthenticationProvider bearerProvider,
        AdminRequestPolicy requestPolicy,
        LoginThrottle loginThrottle,
        SecurityRefusal securityRefusal
    ) throws ServletException {
        AuthenticationManager authManager = new ProviderManager(bearerProvider);
        return new DefaultSecurityFilterChain(
            routes.maintenance(),
            new StandardHeadersFilter(requestPolicy),
            new OptionalOriginFilter(requestPolicy, securityRefusal),
            new BearerAuthFilter(authManager, routes, loginThrottle, securityRefusal, true, settings.trustProxy()),
            initializedAwareRequestFilter()
        );
    }

    @Bean
    @Order(2)
    public SecurityFilterChain bearerSecurityFilterChain(
        AdminRouteMatchers routes,
        WebSecuritySettings settings,
        BearerTokenAuthenticationProvider bearerProvider,
        AdminRequestPolicy requestPolicy,
        LoginThrottle loginThrottle,
        SecurityRefusal securityRefusal
    ) throws ServletException {
        AuthenticationManager authManager = new ProviderManager(bearerProvider);
        return new DefaultSecurityFilterChain(
            routes.bearerApi(),
            new StandardHeadersFilter(requestPolicy),
            new OptionalOriginFilter(requestPolicy, securityRefusal),
            new BearerAuthFilter(authManager, routes, loginThrottle, securityRefusal, false, settings.trustProxy()),
            initializedAwareRequestFilter()
        );
    }

    private static SecurityContextHolderAwareRequestFilter initializedAwareRequestFilter() throws ServletException {
        SecurityContextHolderAwareRequestFilter filter = new SecurityContextHolderAwareRequestFilter();
        filter.afterPropertiesSet();
        return filter;
    }

    @Bean
    public BrowserSessionSupport browserSessionSupport(
        BrowserSessionAdapter sessionAdapter,
        PreAuthSessionGuard preAuthSessionGuard,
        SecurityRefusal securityRefusal,
        ObjectProvider<AdminPersistentSessionService> persistentSessionServiceProvider
    ) {
        return new BrowserSessionSupport(
            sessionAdapter,
            preAuthSessionGuard,
            securityRefusal,
            persistentSessionServiceProvider.getIfAvailable()
        );
    }

    @Bean
    @Order(3)
    public SecurityFilterChain browserSecurityFilterChain(
        HttpSecurity http,
        WebSecuritySettings settings,
        List<AdminAuthMethod> authMethods,
        AdminRouteMatchers routes,
        AdminRequestPolicy requestPolicy,
        BrowserSessionSupport sessionSupport
    ) {
        AdminAuthMethod activeMethod = selectAuthMethod(authMethods, settings.authMode());
        BrowserSessionAdapter sessionAdapter = sessionSupport.sessionAdapter();
        PreAuthSessionGuard preAuthSessionGuard = sessionSupport.preAuthSessionGuard();
        SecurityRefusal securityRefusal = sessionSupport.securityRefusal();
        AdminPersistentSessionService persistentSessionService = sessionSupport.persistentSessionService();

        AdminSessionCsrfTokenRepository csrfRepository = new AdminSessionCsrfTokenRepository();
        CsrfTokenRequestAttributeHandler csrfHandler = new CsrfTokenRequestAttributeHandler();

        http
            .httpBasic(AbstractHttpConfigurer::disable)
            .formLogin(AbstractHttpConfigurer::disable)
            .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.NEVER))
            .csrf(csrf -> csrf
                .csrfTokenRepository(csrfRepository)
                .csrfTokenRequestHandler(csrfHandler)
            )
            .addFilterBefore(new StandardHeadersFilter(requestPolicy), CsrfFilter.class)
            .addFilterBefore(new BrowserOriginFilter(requestPolicy, securityRefusal), CsrfFilter.class)
            .addFilterBefore(new BrowserSessionExpiryFilter(sessionAdapter, preAuthSessionGuard, routes, securityRefusal), CsrfFilter.class)
            .addFilterBefore(new PersistentSessionAuthenticationFilter(persistentSessionService, sessionAdapter, preAuthSessionGuard, routes, securityRefusal), CsrfFilter.class)
            .logout(logout -> logout
                .logoutUrl("/logout")
                .addLogoutHandler((req, res, _) -> {
                    if (persistentSessionService != null) {
                        persistentSessionService.revokeCurrentSession(req, res);
                    } else {
                        clearHostCookie(res, BrowserSessionAdapter.COOKIE_NAME);
                        clearHostCookie(res, BrowserSessionAdapter.PREAUTH_COOKIE_NAME);
                    }
                })
                .invalidateHttpSession(true)
                .logoutSuccessHandler((_, res, _) -> {
                    requestPolicy.applyStandardHeaders(res);
                    res.setStatus(HttpServletResponse.SC_FOUND);
                    res.setHeader(HttpHeaders.LOCATION, "/signed-out");
                })
            )
            .authorizeHttpRequests(auth -> auth
                .dispatcherTypeMatchers(DispatcherType.ERROR, DispatcherType.ASYNC).permitAll()
                .requestMatchers(routes.staticResources(), routes.sessionProbe(), routes.downloadCapability(), routes.loginEndpoints(), routes.oauthAuthorize()).permitAll()
                .anyRequest().hasRole("OWNER")
            )
            .exceptionHandling(eh -> eh
                .authenticationEntryPoint((_, res, _) -> securityRefusal.write(res, WebLayerErrorCode.UNAUTHENTICATED))
                .accessDeniedHandler((_, res, ex) -> {
                    if (ex instanceof CsrfException) {
                        securityRefusal.write(res, WebLayerErrorCode.CSRF_REJECTED);
                    } else {
                        securityRefusal.write(res, WebLayerErrorCode.FORBIDDEN);
                    }
                })
            );

        activeMethod.configure(http);
        return http.build();
    }

    private static void clearHostCookie(HttpServletResponse response, String cookieName) {
        ResponseCookie cleared = ResponseCookie.from(cookieName, "")
            .httpOnly(true)
            .secure(true)
            .sameSite("Lax")
            .path("/")
            .maxAge(0)
            .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cleared.toString());
    }

    private AdminAuthMethod selectAuthMethod(List<AdminAuthMethod> methods, AdminAuthMode mode) {
        return methods.stream()
            .filter(m -> m.mode() == mode)
            .findFirst()
            .orElseThrow(() -> new IllegalStateException("No AdminAuthMethod registered for mode " + mode));
    }

    public record BrowserSessionSupport(
        BrowserSessionAdapter sessionAdapter,
        PreAuthSessionGuard preAuthSessionGuard,
        SecurityRefusal securityRefusal,
        AdminPersistentSessionService persistentSessionService
    ) {
        public BrowserSessionSupport {
            Objects.requireNonNull(sessionAdapter, "sessionAdapter");
            Objects.requireNonNull(preAuthSessionGuard, "preAuthSessionGuard");
            Objects.requireNonNull(securityRefusal, "securityRefusal");
        }
    }

    private static final class StandardHeadersFilter extends OncePerRequestFilter {
        private final AdminRequestPolicy requestPolicy;

        private StandardHeadersFilter(AdminRequestPolicy requestPolicy) {
            this.requestPolicy = Objects.requireNonNull(requestPolicy, "requestPolicy");
        }

        @Override
        protected void doFilterInternal(@NonNull HttpServletRequest request, @NonNull HttpServletResponse response, @NonNull FilterChain filterChain)
            throws ServletException, IOException {
            requestPolicy.applyStandardHeaders(response);
            filterChain.doFilter(request, response);
        }
    }

    private static final class OptionalOriginFilter extends OncePerRequestFilter {
        private final AdminRequestPolicy requestPolicy;
        private final SecurityRefusal securityRefusal;

        private OptionalOriginFilter(AdminRequestPolicy requestPolicy, SecurityRefusal securityRefusal) {
            this.requestPolicy = Objects.requireNonNull(requestPolicy, "requestPolicy");
            this.securityRefusal = Objects.requireNonNull(securityRefusal, "securityRefusal");
        }

        @Override
        protected void doFilterInternal(@NonNull HttpServletRequest request, @NonNull HttpServletResponse response, @NonNull FilterChain filterChain)
            throws ServletException, IOException {
            if (!requestPolicy.isOptionalOriginAllowed(request)) {
                securityRefusal.write(response, WebLayerErrorCode.ORIGIN_REJECTED);
                return;
            }
            filterChain.doFilter(request, response);
        }
    }

    private static final class BrowserOriginFilter extends OncePerRequestFilter {
        private final AdminRequestPolicy requestPolicy;
        private final SecurityRefusal securityRefusal;

        private BrowserOriginFilter(AdminRequestPolicy requestPolicy, SecurityRefusal securityRefusal) {
            this.requestPolicy = Objects.requireNonNull(requestPolicy, "requestPolicy");
            this.securityRefusal = Objects.requireNonNull(securityRefusal, "securityRefusal");
        }

        @Override
        protected void doFilterInternal(@NonNull HttpServletRequest request, @NonNull HttpServletResponse response, @NonNull FilterChain filterChain)
            throws ServletException, IOException {
            if (requestPolicy.isUnsafeMethod(request.getMethod())) {
                if (!requestPolicy.hasMatchingRequiredOrigin(request)) {
                    securityRefusal.write(response, WebLayerErrorCode.ORIGIN_REJECTED);
                    return;
                }
            } else if (!requestPolicy.isOptionalOriginAllowed(request)) {
                securityRefusal.write(response, WebLayerErrorCode.ORIGIN_REJECTED);
                return;
            }
            filterChain.doFilter(request, response);
        }
    }

    private static final class PersistentSessionAuthenticationFilter extends OncePerRequestFilter {
        private final AdminPersistentSessionService persistentSessionService;
        private final BrowserSessionAdapter sessionAdapter;
        private final PreAuthSessionGuard preAuthSessionGuard;
        private final AdminRouteMatchers routes;
        private final SecurityRefusal securityRefusal;

        private PersistentSessionAuthenticationFilter(
            AdminPersistentSessionService persistentSessionService,
            BrowserSessionAdapter sessionAdapter,
            PreAuthSessionGuard preAuthSessionGuard,
            AdminRouteMatchers routes,
            SecurityRefusal securityRefusal
        ) {
            this.persistentSessionService = persistentSessionService;
            this.sessionAdapter = Objects.requireNonNull(sessionAdapter, "sessionAdapter");
            this.preAuthSessionGuard = Objects.requireNonNull(preAuthSessionGuard, "preAuthSessionGuard");
            this.routes = Objects.requireNonNull(routes, "routes");
            this.securityRefusal = Objects.requireNonNull(securityRefusal, "securityRefusal");
        }

        @Override
        protected void doFilterInternal(@NonNull HttpServletRequest request, @NonNull HttpServletResponse response, @NonNull FilterChain filterChain)
            throws ServletException, IOException {
            if (persistentSessionService == null || shouldSkipPersistentSessionAuth(request)) {
                filterChain.doFilter(request, response);
                return;
            }
            AdminPersistentSessionService.AuthOutcome outcome = persistentSessionService.authenticate(request, response);
            if (outcome instanceof AdminPersistentSessionService.AuthOutcome.Authenticated(AdminSessionFamily family, boolean cookieRotated)) {
                if (cookieRotated) {
                    HttpSession restored = request.getSession(true);
                    preAuthSessionGuard.promoteToAuthenticated(restored, null);
                    sessionAdapter.markRestored(restored, family.authTime());
                    restored.setAttribute(AdminPersistentSessionService.FAMILY_ID_ATTR, family.familyId());
                }
                Authentication ownerAuth = UsernamePasswordAuthenticationToken.authenticated(
                    new AdminPrincipal.OwnerSession(family.principalSubject()),
                    null,
                    List.of(new SimpleGrantedAuthority(BearerTokenAuthenticationProvider.ROLE_OWNER))
                );
                SecurityContext context = SecurityContextHolder.createEmptyContext();
                context.setAuthentication(ownerAuth);
                SecurityContextHolder.setContext(context);
                try {
                    filterChain.doFilter(request, response);
                } finally {
                    SecurityContextHolder.clearContext();
                }
                return;
            }
            if (outcome instanceof AdminPersistentSessionService.AuthOutcome.Invalid
                || outcome instanceof AdminPersistentSessionService.AuthOutcome.Compromised) {
                SecurityContextHolder.clearContext();
                HttpSession existing = request.getSession(false);
                if (existing != null) {
                    preAuthSessionGuard.release(existing.getId());
                    existing.invalidate();
                }
                if (!routes.sessionProbe().matches(request) && !routes.oauthAuthorize().matches(request)) {
                    securityRefusal.write(response, WebLayerErrorCode.UNAUTHENTICATED);
                    return;
                }
            }
            filterChain.doFilter(request, response);
        }

        private boolean shouldSkipPersistentSessionAuth(HttpServletRequest request) {
            return routes.staticResources().matches(request)
                || routes.downloadCapability().matches(request)
                || routes.loginEndpoints().matches(request)
                || ("GET".equalsIgnoreCase(request.getMethod()) && "/api/source-offer".equals(routes.pathOf(request)));
        }
    }

    private static final class BrowserSessionExpiryFilter extends OncePerRequestFilter {
        private final BrowserSessionAdapter sessionAdapter;
        private final PreAuthSessionGuard preAuthSessionGuard;
        private final AdminRouteMatchers routes;
        private final SecurityRefusal securityRefusal;

        private BrowserSessionExpiryFilter(
            BrowserSessionAdapter sessionAdapter,
            PreAuthSessionGuard preAuthSessionGuard,
            AdminRouteMatchers routes,
            SecurityRefusal securityRefusal
        ) {
            this.sessionAdapter = Objects.requireNonNull(sessionAdapter, "sessionAdapter");
            this.preAuthSessionGuard = Objects.requireNonNull(preAuthSessionGuard, "preAuthSessionGuard");
            this.routes = Objects.requireNonNull(routes, "routes");
            this.securityRefusal = Objects.requireNonNull(securityRefusal, "securityRefusal");
        }

        @Override
        protected void doFilterInternal(@NonNull HttpServletRequest request, @NonNull HttpServletResponse response, @NonNull FilterChain filterChain)
            throws ServletException, IOException {
            HttpSession session = request.getSession(false);
            if (session != null && sessionAdapter.isExpired(session)) {
                preAuthSessionGuard.release(session.getId());
                session.invalidate();
                SecurityContextHolder.clearContext();
                if (!AdminPersistentSessionService.hasSessionCookie(request)
                    && !routes.sessionProbe().matches(request)
                    && !routes.staticResources().matches(request)
                    && !routes.downloadCapability().matches(request)
                    && !routes.loginEndpoints().matches(request)
                    && !routes.oauthAuthorize().matches(request)) {
                    securityRefusal.write(response, WebLayerErrorCode.UNAUTHENTICATED);
                    return;
                }
            }
            filterChain.doFilter(request, response);
        }
    }

    private static final class BearerAuthFilter extends OncePerRequestFilter {
        private final AuthenticationManager authenticationManager;
        private final AdminRouteMatchers routes;
        private final LoginThrottle loginThrottle;
        private final SecurityRefusal securityRefusal;
        private final boolean requireOwnerTokenOnly;
        private final boolean trustProxyHeaders;

        private BearerAuthFilter(
            AuthenticationManager authenticationManager,
            AdminRouteMatchers routes,
            LoginThrottle loginThrottle,
            SecurityRefusal securityRefusal,
            boolean requireOwnerTokenOnly,
            boolean trustProxyHeaders
        ) {
            this.authenticationManager = Objects.requireNonNull(authenticationManager, "authenticationManager");
            this.routes = Objects.requireNonNull(routes, "routes");
            this.loginThrottle = Objects.requireNonNull(loginThrottle, "loginThrottle");
            this.securityRefusal = Objects.requireNonNull(securityRefusal, "securityRefusal");
            this.requireOwnerTokenOnly = requireOwnerTokenOnly;
            this.trustProxyHeaders = trustProxyHeaders;
        }

        @Override
        protected void doFilterInternal(@NonNull HttpServletRequest request, @NonNull HttpServletResponse response, @NonNull FilterChain filterChain)
            throws ServletException, IOException {
            SourceAddressKey clientSource = SourceAddressKey.fromRequest(request, trustProxyHeaders);
            SourceAddressKey throttleKey = clientSource.scoped("bearer");
            long throttledSeconds = loginThrottle.checkRetryAfterSeconds(throttleKey);
            if (throttledSeconds > 0) {
                long updatedDelay = loginThrottle.recordFailure(throttleKey);
                securityRefusal.write(response, WebLayerErrorCode.LOGIN_THROTTLED, Math.max(throttledSeconds, updatedDelay));
                return;
            }
            String rawToken = AdminRequestPolicy.extractBearerToken(request);
            if (rawToken == null) {
                securityRefusal.write(response, WebLayerErrorCode.UNAUTHENTICATED);
                return;
            }
            Authentication auth;
            try {
                auth = authenticationManager.authenticate(
                    BearerTokenAuthenticationToken.unauthenticated(rawToken, clientSource)
                );
            } catch (AuthenticationException ex) {
                SecurityContextHolder.clearContext();
                writeBearerFailure(response, throttleKey);
                return;
            }
            Object principal = auth.getPrincipal();
            if (requireOwnerTokenOnly && !(principal instanceof AdminPrincipal.OwnerToken)) {
                SecurityContextHolder.clearContext();
                writeBearerFailure(response, throttleKey);
                return;
            }
            loginThrottle.recordSuccess(throttleKey);
            if (!requireOwnerTokenOnly && !isPrincipalAllowed(principal, request)) {
                SecurityContextHolder.clearContext();
                securityRefusal.write(response, WebLayerErrorCode.FORBIDDEN);
                return;
            }
            SecurityContext context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(auth);
            SecurityContextHolder.setContext(context);
            try {
                filterChain.doFilter(request, response);
            } finally {
                SecurityContextHolder.clearContext();
            }
        }

        private void writeBearerFailure(HttpServletResponse response, SourceAddressKey throttleKey) throws IOException {
            long delay = loginThrottle.recordFailure(throttleKey);
            if (delay > 0) {
                securityRefusal.write(response, WebLayerErrorCode.LOGIN_THROTTLED, delay);
            } else {
                securityRefusal.write(response, WebLayerErrorCode.UNAUTHENTICATED);
            }
        }

        private boolean isPrincipalAllowed(Object principal, HttpServletRequest request) {
            if (principal instanceof AdminPrincipal.Device) {
                return isAllowedForDevice(request);
            }
            if (principal instanceof AdminPrincipal.ViewerToken) {
                return routes.viewerAllowed().matches(request);
            }
            if (principal instanceof AdminPrincipal.OperatorToken) {
                return routes.operatorAllowed().matches(request);
            }
            if (principal instanceof AdminPrincipal.OwnerToken) {
                String path = routes.pathOf(request);
                return !"/api/oauth".equals(path) && !path.startsWith("/api/oauth/");
            }
            return true;
        }

        private boolean isAllowedForDevice(HttpServletRequest request) {
            return routes.ownerOrDevice().matches(request)
                || routes.downloadCapability().matches(request)
                || routes.staticResources().matches(request)
                || routes.sessionProbe().matches(request);
        }
    }
}
