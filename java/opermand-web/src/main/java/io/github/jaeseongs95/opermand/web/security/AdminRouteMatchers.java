package io.github.jaeseongs95.opermand.web.security;

import java.util.List;
import java.util.regex.Pattern;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.stereotype.Component;

/**
 * Exact route matchers corresponding to every {@code auth30} category in {@code contract/http/admin-routes.json}
 * (stage 4 design B-1.5, B-2, S4-SE-02, S4-SE-12, S4-DT-02, S4-DT-03).
 */
@Component
public class AdminRouteMatchers {

    private static final String HEX48 = "[a-f0-9]{48}";
    private static final String HEX32 = "[a-f0-9]{32}";
    private static final String UUID_V4 = "[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}";

    private static final List<MethodPathPattern> OWNER_OR_DEVICE_PATTERNS = List.of(
        new MethodPathPattern("GET", Pattern.compile("^/api/targets$")),
        new MethodPathPattern("POST", Pattern.compile("^/api/files/uploads$")),
        new MethodPathPattern("GET", Pattern.compile("^/api/files/uploads/" + HEX48 + "$")),
        new MethodPathPattern("POST", Pattern.compile("^/api/files/uploads/" + HEX48 + "/chunks$")),
        new MethodPathPattern("POST", Pattern.compile("^/api/files/uploads/" + HEX48 + "/finish$")),
        new MethodPathPattern("POST", Pattern.compile("^/api/files/downloads$")),
        new MethodPathPattern("POST", Pattern.compile("^/api/" + HEX48 + "/download$")),
        new MethodPathPattern("GET", Pattern.compile("^/api/operations/by-key$")),
        new MethodPathPattern("GET", Pattern.compile("^/api/" + HEX48 + "$")),
        new MethodPathPattern("POST", Pattern.compile("^/api/artifacts$")),
        new MethodPathPattern("GET", Pattern.compile("^/api/artifacts/" + UUID_V4 + "$")),
        new MethodPathPattern("POST", Pattern.compile("^/api/artifacts/" + UUID_V4 + "/complete$")),
        new MethodPathPattern("PUT", Pattern.compile("^/api/artifacts/" + UUID_V4 + "/chunks/(0|[1-9][0-9]*)$"))
    );

    private static final Pattern DOWNLOAD_CAPABILITY_PATH = Pattern.compile("^/downloads/" + HEX48 + "/" + HEX32 + "$");
    private static final Pattern STATIC_SHELL_PATH = Pattern.compile("^(/|/settings|/bridge|/preferences|/servers|/history|/devices|/reconciliation|/login|/app\\.js|/signed-out)$");
    private static final List<String> ALLOWED_ASSET_EXTENSIONS = List.of(".js", ".css", ".svg", ".png", ".ico", ".woff2", ".json");
    private static final Pattern ASSET_SEGMENT = Pattern.compile("^[A-Za-z0-9_-][A-Za-z0-9._-]*$");
    private static final Pattern MAINTENANCE_PATH = Pattern.compile("^/api/maintenance(?:/.*)?$");

    private static final List<MethodPathPattern> VIEWER_PATTERNS = List.of(
        new MethodPathPattern("GET", Pattern.compile("^/api/version$")),
        new MethodPathPattern("GET", Pattern.compile("^/api/capacity$")),
        new MethodPathPattern("GET", Pattern.compile("^/api/command-policy$")),
        new MethodPathPattern("GET", Pattern.compile("^/api/automation-metrics$")),
        new MethodPathPattern("GET", Pattern.compile("^/api/history$")),
        new MethodPathPattern("GET", Pattern.compile("^/api/pending$")),
        new MethodPathPattern("GET", Pattern.compile("^/api/requests$")),
        new MethodPathPattern("GET", Pattern.compile("^/api/operations/by-key$")),
        new MethodPathPattern("GET", Pattern.compile("^/api/operations/reconciliation$")),
        new MethodPathPattern("GET", Pattern.compile("^/api/" + HEX48 + "$")),
        new MethodPathPattern("GET", Pattern.compile("^/api/" + HEX48 + "/source$")),
        new MethodPathPattern("GET", Pattern.compile("^/api/outputs/" + HEX48 + "$")),
        new MethodPathPattern("GET", Pattern.compile("^/api/targets$")),
        new MethodPathPattern("GET", Pattern.compile("^/api/agent-cli$")),
        new MethodPathPattern("GET", Pattern.compile("^/api/agent-cli/history$")),
        new MethodPathPattern("GET", Pattern.compile("^/api/agent-cli/lookup$")),
        new MethodPathPattern("GET", Pattern.compile("^/api/agent-cli/requests/" + HEX48 + "$")),
        new MethodPathPattern("GET", Pattern.compile("^/api/devices$")),
        new MethodPathPattern("GET", Pattern.compile("^/api/session$")),
        new MethodPathPattern("GET", Pattern.compile("^/api/source-offer$"))
    );

    private static final List<MethodPathPattern> OPERATOR_EXTRA_PATTERNS = List.of(
        new MethodPathPattern("POST", Pattern.compile("^/api/" + HEX48 + "/approve$")),
        new MethodPathPattern("POST", Pattern.compile("^/api/" + HEX48 + "/deny$")),
        new MethodPathPattern("POST", Pattern.compile("^/api/operations/" + HEX48 + "/reconcile$")),
        new MethodPathPattern("POST", Pattern.compile("^/api/desktop/(open|status|observe|input|authenticate|close)$"))
    );

    /** Matches {@code /api/maintenance/**} ({@code auth30: owner-token}). */
    public RequestMatcher maintenance() {
        return request -> MAINTENANCE_PATH.matcher(pathOf(request)).matches();
    }

    /** Matches non-maintenance requests carrying an {@code Authorization: Bearer ...} header. */
    public RequestMatcher bearerApi() {
        return request -> {
            if (MAINTENANCE_PATH.matcher(pathOf(request)).matches()) {
                return false;
            }
            String auth = request.getHeader(HttpHeaders.AUTHORIZATION);
            return auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7);
        };
    }

    /** Matches the 14 {@code auth30: owner-or-device} routes from {@code admin-routes.json}. */
    public RequestMatcher ownerOrDevice() {
        return request -> {
            String method = request.getMethod();
            String path = pathOf(request);
            for (MethodPathPattern pattern : OWNER_OR_DEVICE_PATTERNS) {
                if (pattern.method().equalsIgnoreCase(method) && pattern.path().matcher(path).matches()) {
                    return true;
                }
            }
            return false;
        };
    }

    /** Matches read-only routes allowed for {@code ROLE_VIEWER} (excludes {@code /api/environment} and {@code /api/maintenance/**}). */
    public RequestMatcher viewerAllowed() {
        return request -> matchesAny(request, VIEWER_PATTERNS) || staticResources().matches(request);
    }

    /** Matches operational routes allowed for {@code ROLE_OPERATOR} (read-only routes plus approve/deny/reconcile/desktop). */
    public RequestMatcher operatorAllowed() {
        return request -> viewerAllowed().matches(request) || matchesAny(request, OPERATOR_EXTRA_PATTERNS);
    }

    private boolean matchesAny(HttpServletRequest request, List<MethodPathPattern> patterns) {
        String method = request.getMethod();
        String path = pathOf(request);
        for (MethodPathPattern pattern : patterns) {
            if (pattern.method().equalsIgnoreCase(method) && pattern.path().matcher(path).matches()) {
                return true;
            }
        }
        return false;
    }

    /** Matches {@code GET} and {@code HEAD /downloads/{48hex}/{32hex}} ({@code auth30: download-capability}). */
    public RequestMatcher downloadCapability() {
        return request -> ("GET".equalsIgnoreCase(request.getMethod()) || "HEAD".equalsIgnoreCase(request.getMethod()))
            && DOWNLOAD_CAPABILITY_PATH.matcher(pathOf(request)).matches();
    }

    /** Matches {@code auth30: static} paths (UI shell, {@code /assets/**}, {@code /signed-out}). */
    public RequestMatcher staticResources() {
        return request -> {
            if (!"GET".equalsIgnoreCase(request.getMethod()) && !"HEAD".equalsIgnoreCase(request.getMethod())) {
                return false;
            }
            String path = pathOf(request);
            return STATIC_SHELL_PATH.matcher(path).matches() || isAllowedAssetPath(path);
        };
    }

    private static boolean isAllowedAssetPath(String path) {
        if (path == null || !path.startsWith("/assets/")) {
            return false;
        }
        String relative = path.substring("/assets/".length());
        if (relative.isEmpty()) {
            return false;
        }
        boolean hasExtension = false;
        for (String ext : ALLOWED_ASSET_EXTENSIONS) {
            if (relative.endsWith(ext)) {
                hasExtension = true;
                break;
            }
        }
        if (!hasExtension) {
            return false;
        }
        String[] segments = relative.split("/", -1);
        for (String segment : segments) {
            if (!ASSET_SEGMENT.matcher(segment).matches()) {
                return false;
            }
        }
        return true;
    }

    /** Matches {@code GET /api/session} ({@code auth30: session-probe}) and {@code GET /api/source-offer} (AGPL footer link). */
    public RequestMatcher sessionProbe() {
        return request -> {
            if (!"GET".equalsIgnoreCase(request.getMethod())) {
                return false;
            }
            String path = pathOf(request);
            return "/api/session".equals(path) || "/api/source-offer".equals(path);
        };
    }

    /** Matches {@code auth30: login} endpoints. */
    public RequestMatcher loginEndpoints() {
        return request -> {
            String method = request.getMethod();
            String path = pathOf(request);
            return ("POST".equalsIgnoreCase(method) && TokenLoginFilter.LOGIN_PATH.equals(path))
                || ("GET".equalsIgnoreCase(method) && (OidcAdminAuthMethod.AUTHORIZATION_START_PATH.equals(path) || OidcAdminAuthMethod.CALLBACK_PATH.equals(path)));
        };
    }

    /** Extracts the normalized servlet path without query string. */
    public String pathOf(HttpServletRequest request) {
        String servletPath = request.getServletPath();
        String pathInfo = request.getPathInfo();
        if (pathInfo == null) {
            return servletPath == null ? "" : servletPath;
        }
        return (servletPath == null ? "" : servletPath) + pathInfo;
    }

    private record MethodPathPattern(String method, Pattern path) {
    }
}
