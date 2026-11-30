package io.github.jaeseongs95.opermand.web.security;

import java.util.Objects;
import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;

/**
 * Enforces {@code Origin == BRIDGE_ADMIN_ORIGIN} rules for browser mutations, token login, and Bearer requests carrying an {@code Origin} header,
 * and applies standard admin response headers ({@code Cache-Control: no-store}, {@code X-Content-Type-Options: nosniff})
 * (stage 4 design A.3, B-4, S4-WS-05, S4-SE-08).
 */
@Component
public class AdminRequestPolicy {

    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS");

    private final WebSecuritySettings settings;

    public AdminRequestPolicy(WebSecuritySettings settings) {
        this.settings = Objects.requireNonNull(settings, "settings");
    }

    /** Returns {@code true} if {@code method} is an HTTP state-changing method requiring an exact Origin match in the browser chain. */
    public boolean isUnsafeMethod(String method) {
        return method != null && !SAFE_METHODS.contains(method.toUpperCase(java.util.Locale.ROOT));
    }

    /** Checks whether a mandatory {@code Origin} header is present and strictly equals {@code BRIDGE_ADMIN_ORIGIN}. */
    public boolean hasMatchingRequiredOrigin(HttpServletRequest request) {
        String configured = settings.adminOrigin();
        if (configured.isEmpty()) {
            return false;
        }
        String origin = request.getHeader(HttpHeaders.ORIGIN);
        return origin != null && configured.equals(origin);
    }

    /** Checks whether an optional {@code Origin} header (e.g. on Bearer requests or GETs) is either absent or equals {@code BRIDGE_ADMIN_ORIGIN}. */
    public boolean isOptionalOriginAllowed(HttpServletRequest request) {
        String origin = request.getHeader(HttpHeaders.ORIGIN);
        if (origin == null) {
            return true;
        }
        String configured = settings.adminOrigin();
        return !configured.isEmpty() && configured.equals(origin);
    }

    /** Applies standard non-cacheable, no-sniff headers to every response (S4-WS-05). */
    public void applyStandardHeaders(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
    }
}
