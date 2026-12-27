package io.github.jaeseongs95.opermand.web.security;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;

/**
 * Helper for the browser-bound OAuth 2.1 consent handoff cookie ({@code __Host-portal-oauth-handoff},
 * or {@code portal-oauth-handoff} on loopback HTTP).
 */
public final class OAuthHandoffCookie {

    public static final String HOST_COOKIE_NAME = "__Host-portal-oauth-handoff";
    public static final String LOOPBACK_COOKIE_NAME = "portal-oauth-handoff";

    private final boolean secure;

    public OAuthHandoffCookie(boolean secure) {
        this.secure = secure;
    }

    public void writeCookie(HttpServletResponse response, String rawToken, long ttlSeconds) {
        write(response, rawToken, ttlSeconds, secure);
    }

    public void clearCookie(HttpServletResponse response) {
        clear(response, secure);
    }

    public String readCookie(HttpServletRequest request) {
        return read(request, secure);
    }

    public static boolean useSecureCookie(HttpServletRequest request, WebSecuritySettings settings) {
        if (request != null && request.isSecure()) {
            return true;
        }
        String origin = settings != null ? settings.adminOrigin() : null;
        return origin != null && origin.regionMatches(true, 0, "https://", 0, 8);
    }

    public static String cookieName(boolean secure) {
        return secure ? HOST_COOKIE_NAME : LOOPBACK_COOKIE_NAME;
    }

    public static void write(HttpServletResponse response, String rawToken, long ttlSeconds, boolean secure) {
        ResponseCookie cookie = ResponseCookie.from(cookieName(secure), rawToken)
            .httpOnly(true)
            .secure(secure)
            .sameSite("Lax")
            .path("/")
            .maxAge(Math.max(1L, ttlSeconds))
            .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    public static void clear(HttpServletResponse response, boolean secure) {
        ResponseCookie cookie = ResponseCookie.from(cookieName(secure), "")
            .httpOnly(true)
            .secure(secure)
            .sameSite("Lax")
            .path("/")
            .maxAge(0)
            .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    public static String read(HttpServletRequest request, WebSecuritySettings settings) {
        return read(request, useSecureCookie(request, settings));
    }

    public static String read(HttpServletRequest request, boolean secure) {
        if (request == null) {
            return null;
        }
        Cookie[] cookies = request.getCookies();
        if (cookies == null || cookies.length == 0) {
            return null;
        }
        String expectedName = cookieName(secure);
        String matched = null;
        int seen = 0;
        for (Cookie cookie : cookies) {
            if (cookie == null || !expectedName.equals(cookie.getName())) {
                continue;
            }
            seen++;
            if (seen > 1) {
                return null;
            }
            String value = cookie.getValue();
            if (value == null || value.isBlank() || !value.trim().equals(value)) {
                return null;
            }
            matched = value;
        }
        return matched;
    }
}
