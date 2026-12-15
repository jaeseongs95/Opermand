package io.github.jaeseongs95.opermand.web.security;

import io.github.jaeseongs95.opermand.domain.auth.AdminAuthMode;

import java.io.IOException;
import java.io.Serializable;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserRequest;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserService;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserService;
import org.springframework.security.oauth2.client.web.DefaultOAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestRedirectFilter;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import io.github.jaeseongs95.opermand.app.oauth.OAuthConsentService;

/**
 * {@link AdminAuthMethod} for {@link AdminAuthMode#OIDC} using Spring Security OAuth2 Login (stage 4 design §0.3, A.3, B-4a, B-8a).
 *
 * <p>Enforces:
 * <ul>
 * <li>Single-account owner matching on {@code iss} and {@code sub} via {@link OwnerSubjectPolicy}.</li>
 *   <li>Fixed {@code redirect_uri = BRIDGE_ADMIN_ORIGIN + "/login/oauth2/code/oidc"} independent of {@code Host}/{@code X-Forwarded-*} headers (B-8a).</li>
 * <li>Pre-authentication session cap (256, 5-minute timeout, {@code 503 LOGIN_BUSY}) via {@link PreAuthSessionGuard}.</li>
 * <li>403 forbidden HTML page without session for non-owner accounts and {@code 302 /login?error} without session for other OIDC flow errors.</li>
 * </ul>
 */
@Component
public class OidcAdminAuthMethod implements AdminAuthMethod {

    public static final String REGISTRATION_ID = "oidc";
    public static final String AUTHORIZATION_START_PATH = "/oauth2/authorization/" + REGISTRATION_ID;
    public static final String CALLBACK_PATH = "/login/oauth2/code/" + REGISTRATION_ID;
    public static final String STEP_UP_CHALLENGE_ATTR = "opermand.oidc.stepUpChallengeAt";
    private static final long STEP_UP_CLOCK_SKEW_SECONDS = 5L;
    private static final String THROTTLE_SCOPE = "oidc";

    private static final String FORBIDDEN_HTML = """
        <!doctype html>
        <html lang="en">
        <head>
          <meta charset="utf-8">
          <title>Opermand — Access Forbidden</title>
        </head>
        <body>
          <h1>403 Forbidden</h1>
          <p>This account is not authorized to access Opermand.</p>
        </body>
        </html>
        """;

    private final WebSecuritySettings settings;
    private final OwnerSubjectPolicy ownerSubjectPolicy;
    private final AdminRequestPolicy requestPolicy;
    private final LoginThrottle loginThrottle;
    private final LoginRefusalRecorder refusalRecorder;
    private final PreAuthSessionGuard preAuthSessionGuard;
    private final BrowserSessionAdapter sessionAdapter;
    private final SecurityRefusal securityRefusal;
    private final ObjectProvider<ClientRegistrationRepository> clientRegistrations;
    private final ObjectProvider<OAuth2UserService<OidcUserRequest, OidcUser>> customOidcUserService;
    private final AdminPersistentSessionService persistentSessionService;
    private final OAuthConsentService oauthConsentService;

    public OidcAdminAuthMethod(
        WebSecuritySettings settings,
        OwnerSubjectPolicy ownerSubjectPolicy,
        AdminRequestPolicy requestPolicy,
        LoginThrottle loginThrottle,
        LoginRefusalRecorder refusalRecorder,
        PreAuthSessionGuard preAuthSessionGuard,
        BrowserSessionAdapter sessionAdapter,
        SecurityRefusal securityRefusal,
        ObjectProvider<ClientRegistrationRepository> clientRegistrations,
        ObjectProvider<OAuth2UserService<OidcUserRequest, OidcUser>> customOidcUserService
    ) {
        this(
            settings, ownerSubjectPolicy, requestPolicy, loginThrottle, refusalRecorder, preAuthSessionGuard,
            sessionAdapter, securityRefusal, clientRegistrations, customOidcUserService, null
        );
    }

    public OidcAdminAuthMethod(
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
        ObjectProvider<AdminPersistentSessionService> persistentSessionServiceProvider
    ) {
        this(
            settings, ownerSubjectPolicy, requestPolicy, loginThrottle, refusalRecorder, preAuthSessionGuard,
            sessionAdapter, securityRefusal, clientRegistrations, customOidcUserService, persistentSessionServiceProvider, null
        );
    }

    @Autowired
    public OidcAdminAuthMethod(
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
        this.settings = Objects.requireNonNull(settings, "settings");
        this.ownerSubjectPolicy = Objects.requireNonNull(ownerSubjectPolicy, "ownerSubjectPolicy");
        this.requestPolicy = Objects.requireNonNull(requestPolicy, "requestPolicy");
        this.loginThrottle = Objects.requireNonNull(loginThrottle, "loginThrottle");
        this.refusalRecorder = Objects.requireNonNull(refusalRecorder, "refusalRecorder");
        this.preAuthSessionGuard = Objects.requireNonNull(preAuthSessionGuard, "preAuthSessionGuard");
        this.sessionAdapter = Objects.requireNonNull(sessionAdapter, "sessionAdapter");
        this.securityRefusal = Objects.requireNonNull(securityRefusal, "securityRefusal");
        this.clientRegistrations = Objects.requireNonNull(clientRegistrations, "clientRegistrations");
        this.customOidcUserService = Objects.requireNonNull(customOidcUserService, "customOidcUserService");
        this.persistentSessionService = persistentSessionServiceProvider != null ? persistentSessionServiceProvider.getIfAvailable() : null;
        this.oauthConsentService = oauthConsentServiceProvider != null ? oauthConsentServiceProvider.getIfAvailable() : null;
    }

    @Override
    public AdminAuthMode mode() {
        return AdminAuthMode.OIDC;
    }

    @Override
    public void configure(HttpSecurity http) throws Exception {
        ClientRegistrationRepository repo = clientRegistrations.getIfAvailable();
        if (repo == null) {
            throw new IllegalStateException("ClientRegistrationRepository bean is required when BRIDGE_ADMIN_AUTH_MODE=oidc");
        }
        OAuth2AuthorizationRequestResolver authRequestResolver = new StepUpAuthorizationRequestResolver(
            new DefaultOAuth2AuthorizationRequestResolver(repo, OAuth2AuthorizationRequestRedirectFilter.DEFAULT_AUTHORIZATION_REQUEST_BASE_URI)
        );
        OAuth2UserService<OidcUserRequest, OidcUser> delegate = customOidcUserService.getIfAvailable(OidcUserService::new);
        OAuth2UserService<OidcUserRequest, OidcUser> ownerEnforcingUserService = request -> {
            OidcUser loaded = delegate.loadUser(request);
            String issuer = loaded.getIdToken() != null && loaded.getIdToken().getIssuer() != null
                ? loaded.getIdToken().getIssuer().toString()
                : "";
            String subject = loaded.getSubject();
            if (!ownerSubjectPolicy.isAllowedOwner(issuer, subject)) {
                throw new OwnerSubjectRejectedException(issuer, subject);
            }
            return new DefaultOidcUser(
                List.of(new SimpleGrantedAuthority(BearerTokenAuthenticationProvider.ROLE_OWNER)),
                loaded.getIdToken(),
                loaded.getUserInfo(),
                "sub"
            );
        };

        http.addFilterBefore(new PreAuthOidcStartFilter(), OAuth2AuthorizationRequestRedirectFilter.class);
        http.oauth2Login(oauth2 -> oauth2
            .clientRegistrationRepository(repo)
            .loginPage("/login")
            .authorizationEndpoint(authz -> authz.authorizationRequestResolver(authRequestResolver))
            .userInfoEndpoint(userInfo -> userInfo.oidcUserService(ownerEnforcingUserService))
            .successHandler(this::onOidcSuccess)
            .failureHandler(this::onOidcFailure)
        );
    }

    private void onOidcSuccess(HttpServletRequest request, HttpServletResponse response, Authentication authentication) throws IOException {
        requestPolicy.applyStandardHeaders(response);
        HttpSession existing = request.getSession(false);
        Instant stepUpChallengeAt = null;
        if (existing != null) {
            Object rawChallenge = existing.getAttribute(STEP_UP_CHALLENGE_ATTR);
            existing.removeAttribute(STEP_UP_CHALLENGE_ATTR);
            stepUpChallengeAt = resolveMatchingChallengeIssuedAt(rawChallenge, request.getParameter("state"));
        }

        Instant claimedAuthTime = null;
        Instant issuedAt = null;
        String subject = "oidc-owner";
        if (authentication != null && authentication.getPrincipal() instanceof OidcUser oidcUser) {
            if (oidcUser.getSubject() != null && !oidcUser.getSubject().isBlank()) {
                subject = oidcUser.getSubject().trim();
            }
            if (oidcUser.getIdToken() != null) {
                claimedAuthTime = oidcUser.getIdToken().getAuthenticatedAt();
                issuedAt = oidcUser.getIdToken().getIssuedAt();
            }
        }

        Instant now = sessionAdapter.now();
        Instant proofTime = resolveProofTime(claimedAuthTime, issuedAt, stepUpChallengeAt != null);
        if (stepUpChallengeAt != null) {
            boolean freshProof = proofTime != null && !proofTime.isBefore(stepUpChallengeAt.minusSeconds(STEP_UP_CLOCK_SKEW_SECONDS));
            if (!freshProof) {
                boolean wasAuthenticated = existing != null && sessionAdapter.isAuthenticatedSession(existing);
                if (!wasAuthenticated) {
                    if (existing != null) {
                        preAuthSessionGuard.release(existing.getId());
                        existing.invalidate();
                    }
                    SecurityContextHolder.clearContext();
                }
                writeStepUpRefusal(response);
                return;
            }
        }

        String prevId = existing != null ? existing.getId() : null;
        HttpSession session = request.getSession(true);
        request.changeSessionId();
        preAuthSessionGuard.promoteToAuthenticated(session, prevId);
        Instant effectiveAuthTime = clampEffectiveAuthTime(proofTime, now);
        sessionAdapter.markAuthenticated(session, effectiveAuthTime);
        if (persistentSessionService != null) {
            persistentSessionService.issueSession(request, response, subject, AdminAuthMode.OIDC, effectiveAuthTime);
        }

        SourceAddressKey source = SourceAddressKey.fromRequest(request, settings.trustProxy());
        loginThrottle.recordSuccess(source.scoped(THROTTLE_SCOPE));
        refusalRecorder.recordLoginSuccess(source);

        String destination = (oauthConsentService != null
            && oauthConsentService.hasPendingHandoff(OAuthHandoffCookie.read(request, settings)))
            ? "/oauth"
            : "/";
        response.setStatus(HttpServletResponse.SC_FOUND);
        response.setHeader(HttpHeaders.LOCATION, destination);
    }

    /**
     * Prefers explicit OIDC {@code auth_time}; falls back to ID token {@code iat} only during a server-bound step-up
     * challenge ({@code stepUp=true}, for providers that omit {@code auth_time} even on fresh re-authentication).
     * Plain login callbacks without {@code auth_time} must not treat {@code iat} as step-up proof.
     */
    static Instant resolveProofTime(Instant claimedAuthTime, Instant issuedAt, boolean serverBoundStepUpChallenge) {
        if (claimedAuthTime != null) {
            return claimedAuthTime;
        }
        return serverBoundStepUpChallenge ? issuedAt : null;
    }

    static Instant resolveMatchingChallengeIssuedAt(Object rawChallenge, String callbackState) {
        if (!(rawChallenge instanceof StepUpChallenge challenge)) {
            return null;
        }
        String expectedState = challenge.state();
        if (expectedState == null || callbackState == null) {
            return null;
        }
        boolean matched = MessageDigest.isEqual(
            expectedState.getBytes(StandardCharsets.UTF_8),
            callbackState.getBytes(StandardCharsets.UTF_8)
        );
        return matched ? challenge.issuedAt() : null;
    }

    /** Clamps future ID token timestamps to {@code now} so upstream clock skew cannot extend step-up windows. */
    static Instant clampEffectiveAuthTime(Instant proofTime, Instant now) {
        if (proofTime == null) {
            return Instant.EPOCH;
        }
        return proofTime.isAfter(now) ? now : proofTime;
    }

    private static void writeStepUpRefusal(HttpServletResponse response) throws IOException {
        String body = "{\"type\":\"" + URI.create("urn:opermand:error:OWNER_REAUTH_REQUIRED")
            + "\",\"title\":\"OWNER_REAUTH_REQUIRED\",\"status\":403,\"code\":\"OWNER_REAUTH_REQUIRED\","
            + "\"retryable\":false,\"executionAttempted\":false}";
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentLength(bytes.length);
        response.getOutputStream().write(bytes);
    }

    private final class StepUpAuthorizationRequestResolver implements OAuth2AuthorizationRequestResolver {
        private final DefaultOAuth2AuthorizationRequestResolver delegate;

        private StepUpAuthorizationRequestResolver(DefaultOAuth2AuthorizationRequestResolver delegate) {
            this.delegate = delegate;
        }

        @Override
        public OAuth2AuthorizationRequest resolve(HttpServletRequest request) {
            return applyStepUpParameters(request, delegate.resolve(request));
        }

        @Override
        public OAuth2AuthorizationRequest resolve(HttpServletRequest request, String clientRegistrationId) {
            return applyStepUpParameters(request, delegate.resolve(request, clientRegistrationId));
        }

        private OAuth2AuthorizationRequest applyStepUpParameters(HttpServletRequest request, OAuth2AuthorizationRequest base) {
            if (base == null) {
                return null;
            }
            HttpSession session = request.getSession(false);
            String stepUp = request.getParameter("stepUp");
            if (!"1".equals(stepUp) && !"true".equalsIgnoreCase(stepUp)) {
                if (session != null) {
                    session.removeAttribute(STEP_UP_CHALLENGE_ATTR);
                }
                return base;
            }
            if (session != null) {
                session.setAttribute(STEP_UP_CHALLENGE_ATTR, new StepUpChallenge(base.getState(), sessionAdapter.now()));
            }
            return OAuth2AuthorizationRequest.from(base)
                .additionalParameters(params -> {
                    params.put("prompt", "login");
                    params.put("max_age", "0");
                })
                .build();
        }
    }

    record StepUpChallenge(String state, Instant issuedAt) implements Serializable {
    }

    private void onOidcFailure(HttpServletRequest request, HttpServletResponse response, AuthenticationException exception) throws IOException {
        requestPolicy.applyStandardHeaders(response);
        HttpSession session = request.getSession(false);
        if (session != null) {
            preAuthSessionGuard.release(session.getId());
            session.invalidate();
        }
        SecurityContextHolder.clearContext();

        SourceAddressKey source = SourceAddressKey.fromRequest(request, settings.trustProxy());
        OwnerSubjectRejectedException ownerRejected = findOwnerRejected(exception);
        if (ownerRejected != null) {
            refusalRecorder.recordOwnerMismatch(source, ownerRejected.issuer(), ownerRejected.subject());
            loginThrottle.recordFailure(source.scoped(THROTTLE_SCOPE));
            byte[] body = FORBIDDEN_HTML.getBytes(StandardCharsets.UTF_8);
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.setContentType(MediaType.TEXT_HTML_VALUE);
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.setHeader("Content-Security-Policy", "default-src 'none'");
            response.setContentLength(body.length);
            response.getOutputStream().write(body);
            return;
        }
        response.setStatus(HttpServletResponse.SC_FOUND);
        response.setHeader(HttpHeaders.LOCATION, "/login?error");
    }

    private static OwnerSubjectRejectedException findOwnerRejected(Throwable ex) {
        Throwable cursor = ex;
        while (cursor != null) {
            if (cursor instanceof OwnerSubjectRejectedException rejected) {
                return rejected;
            }
            cursor = cursor.getCause();
        }
        return null;
    }

    private final class PreAuthOidcStartFilter extends OncePerRequestFilter {

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
            if (!"GET".equalsIgnoreCase(request.getMethod()) || !AUTHORIZATION_START_PATH.equals(request.getServletPath())) {
                filterChain.doFilter(request, response);
                return;
            }
            requestPolicy.applyStandardHeaders(response);
            SourceAddressKey throttleKey = SourceAddressKey.fromRequest(request, settings.trustProxy()).scoped(THROTTLE_SCOPE);
            long retryAfter = loginThrottle.checkRetryAfterSeconds(throttleKey);
            if (retryAfter > 0) {
                securityRefusal.write(response, WebLayerErrorCode.LOGIN_THROTTLED, retryAfter);
                return;
            }
            HttpSession existing = request.getSession(false);
            if (existing == null) {
                if (preAuthSessionGuard.isSaturated()) {
                    securityRefusal.write(response, WebLayerErrorCode.LOGIN_BUSY);
                    return;
                }
                HttpSession created = request.getSession(true);
                if (!preAuthSessionGuard.registerPreAuthSession(created)) {
                    created.invalidate();
                    securityRefusal.write(response, WebLayerErrorCode.LOGIN_BUSY);
                    return;
                }
            } else if (!sessionAdapter.isAuthenticatedSession(existing)) {
                if (!preAuthSessionGuard.registerPreAuthSession(existing)) {
                    securityRefusal.write(response, WebLayerErrorCode.LOGIN_BUSY);
                    return;
                }
            }
            filterChain.doFilter(request, response);
        }
    }
}
