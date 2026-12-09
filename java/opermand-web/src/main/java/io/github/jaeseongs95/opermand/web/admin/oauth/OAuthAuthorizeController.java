package io.github.jaeseongs95.opermand.web.admin.oauth;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import io.github.jaeseongs95.opermand.app.oauth.OAuthConsentService;
import io.github.jaeseongs95.opermand.app.oauth.OAuthConsentService.AuthorizeRequest;
import io.github.jaeseongs95.opermand.app.oauth.OAuthConsentService.HandoffResult;
import io.github.jaeseongs95.opermand.app.oauth.OAuthServerSettings;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError;
import io.github.jaeseongs95.opermand.web.security.BearerTokenAuthenticationProvider;
import io.github.jaeseongs95.opermand.web.security.OAuthDcrRateLimiter;
import io.github.jaeseongs95.opermand.web.security.OAuthHandoffCookie;
import io.github.jaeseongs95.opermand.web.security.SourceAddressKey;
import io.github.jaeseongs95.opermand.web.security.WebSecuritySettings;

/**
 * Admin-port OAuth 2.1 browser authorization entry point ({@code GET /oauth/authorize}).
 * Validates client_id, redirect_uri, PKCE S256, resource, and scope BEFORE creating a single-use
 * browser-bound handoff cookie, then redirects to {@code /oauth} (if owner session is active) or {@code /login}.
 * Never redirects to an unvalidated {@code redirect_uri}.
 */
@RestController
public final class OAuthAuthorizeController {

    private final OAuthServerSettings oauthSettings;
    private final OAuthConsentService consentService;
    private final WebSecuritySettings securitySettings;
    private final OAuthDcrRateLimiter authorizeRateLimiter;

    public OAuthAuthorizeController(
        OAuthServerSettings oauthSettings,
        OAuthConsentService consentService,
        WebSecuritySettings securitySettings,
        OAuthDcrRateLimiter authorizeRateLimiter
    ) {
        this.oauthSettings = Objects.requireNonNull(oauthSettings, "oauthSettings");
        this.consentService = Objects.requireNonNull(consentService, "consentService");
        this.securitySettings = Objects.requireNonNull(securitySettings, "securitySettings");
        this.authorizeRateLimiter = Objects.requireNonNull(authorizeRateLimiter, "authorizeRateLimiter");
    }

    @GetMapping("/oauth/authorize")
    public ResponseEntity<String> authorize(
        HttpServletRequest request,
        HttpServletResponse response,
        Authentication authentication,
        @RequestParam(name = "client_id", required = false) String clientId,
        @RequestParam(name = "redirect_uri", required = false) String redirectUri,
        @RequestParam(name = "response_type", required = false) String responseType,
        @RequestParam(name = "code_challenge", required = false) String codeChallenge,
        @RequestParam(name = "code_challenge_method", required = false) String codeChallengeMethod,
        @RequestParam(name = "resource", required = false) String resource,
        @RequestParam(name = "scope", required = false) String scope,
        @RequestParam(name = "state", required = false) String state
    ) {
        if (!oauthSettings.adminOAuthEnabled()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .cacheControl(CacheControl.noStore())
                .build();
        }
        SourceAddressKey key = SourceAddressKey.fromRequest(request, securitySettings.trustProxy()).scoped("oauth-authorize");
        long retryAfter = authorizeRateLimiter.tryAcquire(key);
        if (retryAfter > 0) {
            return ResponseEntity.status(429)
                .header(HttpHeaders.RETRY_AFTER, Long.toString(retryAfter))
                .cacheControl(CacheControl.noStore())
                .contentType(new MediaType(MediaType.TEXT_HTML, StandardCharsets.UTF_8))
                .header("Content-Security-Policy", "default-src 'none'")
                .body(errorHtml("Too Many Requests", "Rate limit exceeded. Please try again shortly."));
        }

        HandoffResult result = consentService.createHandoff(new AuthorizeRequest(
            clientId, redirectUri, responseType, codeChallenge, codeChallengeMethod, resource, scope, state
        ));
        if (result instanceof HandoffResult.Rejected rejected) {
            HttpStatus status = rejected.error() == OAuthProtocolError.TEMPORARILY_UNAVAILABLE
                ? HttpStatus.SERVICE_UNAVAILABLE
                : HttpStatus.BAD_REQUEST;
            return ResponseEntity.status(status)
                .cacheControl(CacheControl.noStore())
                .contentType(new MediaType(MediaType.TEXT_HTML, StandardCharsets.UTF_8))
                .header("Content-Security-Policy", "default-src 'none'")
                .body(errorHtml("Authorization Request Rejected (" + rejected.error().wire() + ")", rejected.message()));
        }

        HandoffResult.Created created = (HandoffResult.Created) result;
        boolean secure = OAuthHandoffCookie.useSecureCookie(request, securitySettings);
        OAuthHandoffCookie.write(response, created.rawHandoffToken(), created.ttlSeconds(), secure);

        boolean authenticatedOwner = authentication != null
            && authentication.isAuthenticated()
            && authentication.getAuthorities().stream()
                .anyMatch(a -> BearerTokenAuthenticationProvider.ROLE_OWNER.equals(a.getAuthority()));
        String destination = authenticatedOwner ? "/oauth" : "/login";
        return ResponseEntity.status(HttpStatus.FOUND)
            .cacheControl(CacheControl.noStore())
            .header(HttpHeaders.LOCATION, destination)
            .build();
    }

    private static String errorHtml(String title, String detail) {
        return "<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\"><title>Opermand OAuth Error</title></head>"
            + "<body><h1>" + escapeHtml(title) + "</h1><p>" + escapeHtml(detail == null ? "" : detail) + "</p></body></html>";
    }

    private static String escapeHtml(String s) {
        return s.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&#39;");
    }
}
