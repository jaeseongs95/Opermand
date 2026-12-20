package io.github.jaeseongs95.opermand.web.admin.oauth;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
import org.springframework.web.bind.annotation.RestController;

import io.github.jaeseongs95.opermand.app.oauth.OAuthConsentService;
import io.github.jaeseongs95.opermand.app.oauth.OAuthConsentService.AuthorizeRequest;
import io.github.jaeseongs95.opermand.app.oauth.OAuthConsentService.HandoffResult;
import io.github.jaeseongs95.opermand.app.oauth.OAuthServerSettings;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthProtocolError;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.web.security.BearerTokenAuthenticationProvider;
import io.github.jaeseongs95.opermand.web.security.McpSecurityConfiguration;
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
    private static final String CSP_NONE = "default-src 'none'; frame-ancestors 'none'";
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
        Authentication authentication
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

        // Parse rawQuery strictly before Tomcat's parameter binding runs, so malformed percent-encoding fails with 400.
        Map<String, List<String>> params;
        try {
            params = readStrictParams(request);
        } catch (McpSecurityConfiguration.MalformedFormBodyException ex) {
            return htmlErrorResponse(
                HttpStatus.BAD_REQUEST,
                "Authorization Request Rejected (" + OAuthProtocolError.INVALID_REQUEST.wire() + ")",
                "Query parameters are malformed or contain disallowed characters.",
                0L
            );
        }

        if (hasDuplicateOrHiddenParam(params)) {
            return htmlErrorResponse(
                HttpStatus.BAD_REQUEST,
                "Authorization Request Rejected (" + OAuthProtocolError.INVALID_REQUEST.wire() + ")",
                "Duplicate or invalid query parameters are not permitted.",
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

    private static Map<String, List<String>> readStrictParams(HttpServletRequest request) {
        String rawQuery = request.getQueryString();
        if (rawQuery != null && !rawQuery.isEmpty()) {
            return McpSecurityConfiguration.parseStrictQueryParameters(rawQuery);
        }
        Map<String, String[]> fallback = request.getParameterMap();
        if (fallback == null || fallback.isEmpty()) {
            return Map.of();
        }
        Map<String, List<String>> copied = new LinkedHashMap<>(fallback.size());
        for (Map.Entry<String, String[]> entry : fallback.entrySet()) {
            copied.put(entry.getKey(), entry.getValue() == null ? List.of() : List.of(entry.getValue()));
        }
        return copied;
    }

    private static boolean hasDuplicateOrHiddenParam(Map<String, List<String>> params) {
        if (params == null || params.isEmpty()) {
            return false;
        }
        for (Map.Entry<String, List<String>> entry : params.entrySet()) {
            String key = entry.getKey();
            if (key == null || Utf8Text.hasInvalidOrHiddenCharacters(key)) {
                return true;
            }
            List<String> values = entry.getValue();
            if (values == null) {
                continue;
            }
            if (values.size() > 1) {
                return true;
            }
            for (String value : values) {
                if (value != null && Utf8Text.hasInvalidOrHiddenCharacters(value)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String firstParam(Map<String, List<String>> params, String name) {
        if (params == null) {
            return null;
        }
        List<String> values = params.get(name);
        return values == null || values.isEmpty() ? null : values.getFirst();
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
