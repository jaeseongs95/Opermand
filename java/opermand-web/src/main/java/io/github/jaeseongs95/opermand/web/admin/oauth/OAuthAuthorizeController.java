package io.github.jaeseongs95.opermand.web.admin.oauth;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.util.MultiValueMap;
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

    private static final String HEADER_CSP = "Content-Security-Policy";
    private static final String CSP_NONE = "default-src 'none'";
    private static final MediaType HTML_UTF8 = new MediaType(MediaType.TEXT_HTML, StandardCharsets.UTF_8);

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
        @RequestParam(required = false) MultiValueMap<String, String> params
    ) {
        if (!oauthSettings.adminOAuthEnabled()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .cacheControl(CacheControl.noStore())
                .build();
        }
        SourceAddressKey key = SourceAddressKey.fromRequest(request, securitySettings.trustProxy()).scoped("oauth-authorize");
        long retryAfter = authorizeRateLimiter.tryAcquire(key);
        if (retryAfter > 0) {
            return htmlErrorResponse(
                HttpStatus.TOO_MANY_REQUESTS,
                "Too Many Requests",
                "Rate limit exceeded. Please try again shortly.",
                retryAfter
            );
        }

        if (hasDuplicateParam(params)) {
            return htmlErrorResponse(
                HttpStatus.BAD_REQUEST,
                "Authorization Request Rejected (" + OAuthProtocolError.INVALID_REQUEST.wire() + ")",
                "Duplicate query parameters are not permitted.",
                0L
            );
        }

        HandoffResult result = consentService.createHandoff(new AuthorizeRequest(
            firstParam(params, "client_id"),
            firstParam(params, "redirect_uri"),
            firstParam(params, "response_type"),
            firstParam(params, "code_challenge"),
            firstParam(params, "code_challenge_method"),
            firstParam(params, "resource"),
            firstParam(params, "scope"),
            firstParam(params, "state")
        ));
        if (result instanceof HandoffResult.Rejected rejected) {
            HttpStatus status = rejected.error() == OAuthProtocolError.TEMPORARILY_UNAVAILABLE
                ? HttpStatus.SERVICE_UNAVAILABLE
                : HttpStatus.BAD_REQUEST;
            return htmlErrorResponse(status, "Authorization Request Rejected (" + rejected.error().wire() + ")", rejected.message(), 0L);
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

    private static ResponseEntity<String> htmlErrorResponse(HttpStatus status, String title, String detail, long retryAfterSeconds) {
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(status)
            .cacheControl(CacheControl.noStore())
            .contentType(HTML_UTF8)
            .header(HEADER_CSP, CSP_NONE);
        if (retryAfterSeconds > 0) {
            builder.header(HttpHeaders.RETRY_AFTER, Long.toString(retryAfterSeconds));
        }
        return builder.body(errorHtml(title, detail));
    }

    private static boolean hasDuplicateParam(MultiValueMap<String, String> params) {
        if (params == null || params.isEmpty()) {
            return false;
        }
        for (List<String> values : params.values()) {
            if (values != null && values.size() > 1) {
                return true;
            }
        }
        return false;
    }

    private static String firstParam(MultiValueMap<String, String> params, String name) {
        return params == null ? null : params.getFirst(name);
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
