package io.github.jaeseongs95.opermand.web.security;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Serial;
import java.net.URI;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.IllegalCharsetNameException;
import java.nio.charset.StandardCharsets;
import java.nio.charset.UnsupportedCharsetException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.jspecify.annotations.NonNull;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.DefaultSecurityFilterChain;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.servletapi.SecurityContextHolderAwareRequestFilter;
import org.springframework.web.filter.OncePerRequestFilter;

import io.github.jaeseongs95.opermand.app.oauth.OAuthServerSettings;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.web.security.OAuthBearerAuthenticator.AuthResult;

/**
 * Stateless security configuration for the MCP child context.
 * Chain 1 ({@code @Order(1)}) handles OAuth 2.1 discovery, JWKS, token, revocation, and DCR endpoints
 * (failing closed with 404 when OAuth or DCR is disabled).
 * Chain 2 ({@code @Order(2)}) permits unauthenticated {@code GET /health} and requires either a static
 * {@code BRIDGE_MCP_TOKEN}/{@code BRIDGE_MCP_AGENT_TOKENS} Bearer token or a verified OAuth 2.1 Ed25519 JWT
 * Bearer token on all other paths.
 */
public final class McpSecurityConfiguration {

    public McpSecurityConfiguration() {
    }


    public static final String ROLE_MCP = "ROLE_MCP";
    public static final long MAX_MCP_REQUEST_BYTES = 1_048_576L;
    static final int MAX_FORM_PARAMETERS = 128;
    static final int MAX_DUPLICATE_KEY_VALUES = 8;
    static final int MAX_FORM_KEY_LENGTH = 256;
    static final int MAX_FORM_VALUE_LENGTH = 8_192;
    static final int MAX_RAW_QUERY_LENGTH = 16_384;
    private static final String CACHE_CONTROL_NO_STORE = "no-store";
    private static final String HEADER_PRAGMA_NO_CACHE = "no-cache";
    private static final String HEADER_CONTENT_TYPE_OPTIONS = "X-Content-Type-Options";
    private static final String VALUE_NOSNIFF = "nosniff";
    private static final String HEADER_SEC_FETCH_SITE = "Sec-Fetch-Site";
    private static final String CONTENT_TYPE_JSON = "application/json";
    private static final String OAUTH_ERROR_INVALID_TOKEN = "invalid_token";

    public SecurityFilterChain oauthEndpointsSecurityFilterChain(
        WebSecuritySettings settings,
        ObjectProvider<OAuthServerSettings> oauthSettingsProvider,
        ObjectProvider<OAuthServerSettings.RuntimePolicyHolder> policyHolderProvider
    ) {
        OAuthServerSettings oauthSettings = oauthSettingsProvider.getIfAvailable(OAuthServerSettings::disabled);
        OAuthServerSettings.RuntimePolicyHolder policyHolder = policyHolderProvider.getIfAvailable();
        return new DefaultSecurityFilterChain(
            McpSecurityConfiguration::isOAuthEndpointPath,
            new OAuthDisabledNotFoundFilter(settings, oauthSettings, policyHolder),
            new OAuthEndpointCsrfFilter(),
            new McpRequestBodyLimitFilter(MAX_MCP_REQUEST_BYTES)
        );
    }

    public SecurityFilterChain mcpSecurityFilterChain(WebSecuritySettings settings, ObjectProvider<Clock> clockProvider) throws ServletException {
        return buildMcpSecurityFilterChain(settings, clockProvider, null, null, null);
    }

    public SecurityFilterChain mcpSecurityFilterChain(
        WebSecuritySettings settings,
        ObjectProvider<Clock> clockProvider,
        ObjectProvider<OAuthServerSettings> oauthSettingsProvider,
        ObjectProvider<OAuthBearerAuthenticator> oauthAuthenticatorProvider
    ) throws ServletException {
        return buildMcpSecurityFilterChain(settings, clockProvider, oauthSettingsProvider, oauthAuthenticatorProvider, null);
    }

    public SecurityFilterChain mcpSecurityFilterChain(
        WebSecuritySettings settings,
        ObjectProvider<Clock> clockProvider,
        ObjectProvider<OAuthServerSettings> oauthSettingsProvider,
        ObjectProvider<OAuthBearerAuthenticator> oauthAuthenticatorProvider,
        ObjectProvider<LoginThrottle> loginThrottleProvider
    ) throws ServletException {
        return buildMcpSecurityFilterChain(settings, clockProvider, oauthSettingsProvider, oauthAuthenticatorProvider, loginThrottleProvider);
    }

    private static SecurityFilterChain buildMcpSecurityFilterChain(
        WebSecuritySettings settings,
        ObjectProvider<Clock> clockProvider,
        ObjectProvider<OAuthServerSettings> oauthSettingsProvider,
        ObjectProvider<OAuthBearerAuthenticator> oauthAuthenticatorProvider,
        ObjectProvider<LoginThrottle> loginThrottleProvider
    ) throws ServletException {
        Clock clock = clockProvider.getIfAvailable(Clock::systemUTC);
        LoginThrottle loginThrottle = loginThrottleProvider != null
            ? loginThrottleProvider.getIfAvailable(() -> new LoginThrottle(clock))
            : new LoginThrottle(clock);
        OAuthServerSettings oauthSettings = oauthSettingsProvider != null ? oauthSettingsProvider.getIfAvailable(OAuthServerSettings::disabled) : OAuthServerSettings.disabled();
        OAuthBearerAuthenticator oauthAuthenticator = oauthAuthenticatorProvider != null ? oauthAuthenticatorProvider.getIfAvailable() : null;
        SecurityContextHolderAwareRequestFilter awareFilter = new SecurityContextHolderAwareRequestFilter();
        awareFilter.afterPropertiesSet();
        return new DefaultSecurityFilterChain(
            _ -> true,
            new McpBearerFilter(settings, loginThrottle, oauthSettings, oauthAuthenticator),
            new McpRequestBodyLimitFilter(MAX_MCP_REQUEST_BYTES),
            awareFilter
        );
    }

    public static boolean isOAuthEndpointPath(HttpServletRequest request) {
        String path = request.getServletPath();
        if (path == null) {
            return false;
        }
        return "/.well-known/oauth-protected-resource".equals(path)
            || path.startsWith("/.well-known/oauth-protected-resource/")
            || "/.well-known/oauth-authorization-server".equals(path)
            || "/.well-known/jwks.json".equals(path)
            || "/oauth/token".equals(path)
            || "/oauth/revoke".equals(path)
            || "/oauth/register".equals(path);
    }

    private static void applySecurityHeaders(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, CACHE_CONTROL_NO_STORE);
        response.setHeader(HEADER_CONTENT_TYPE_OPTIONS, VALUE_NOSNIFF);
    }

    private static void sendBareNotFound(HttpServletResponse response) {
        response.setStatus(HttpServletResponse.SC_NOT_FOUND);
        applySecurityHeaders(response);
        response.setContentLength(0);
    }

    private static void sendBareUnauthorized(HttpServletResponse response, String wwwAuthenticate) {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        if (wwwAuthenticate != null && !wwwAuthenticate.isBlank()) {
            response.setHeader(HttpHeaders.WWW_AUTHENTICATE, wwwAuthenticate);
        }
        applySecurityHeaders(response);
        response.setContentLength(0);
    }

    private static void sendInsufficientScope(HttpServletResponse response) {
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer error=\"insufficient_scope\", scope=\"mcp:tools\"");
        applySecurityHeaders(response);
        response.setContentLength(0);
    }

    private static void sendBareThrottled(HttpServletResponse response, long retryAfterSeconds) {
        response.setStatus(429);
        response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(Math.max(1L, retryAfterSeconds)));
        applySecurityHeaders(response);
        response.setContentLength(0);
    }

    private static void sendOriginRejected(HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setContentType(CONTENT_TYPE_JSON);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        applySecurityHeaders(response);
        response.getWriter().write("{\"code\":\"ORIGIN_REJECTED\"}");
    }

    private static void sendPayloadTooLarge(HttpServletResponse response) throws IOException {
        response.setStatus(HttpStatus.CONTENT_TOO_LARGE.value());
        response.setContentType(CONTENT_TYPE_JSON);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        applySecurityHeaders(response);
        response.getWriter().write("{\"code\":\"PAYLOAD_TOO_LARGE\"}");
    }

    /**
     * Parses a raw URL query string strictly using UTF-8 percent-decoding and the shared parameter count limits.
     * Throws {@link MalformedFormBodyException} on malformed percent-encoding, invalid UTF-8, or limit overflow.
     */
    public static Map<String, List<String>> parseStrictQueryParameters(String rawQuery) {
        Map<String, List<String>> parsed = new LinkedHashMap<>();
        if (rawQuery != null && !rawQuery.isEmpty()) {
            if (rawQuery.length() > MAX_RAW_QUERY_LENGTH) {
                throw new MalformedFormBodyException("Query string exceeds maximum length");
            }
            BoundedBodyHttpServletRequest.parseFormBody(rawQuery, parsed);
        }
        return parsed;
    }

    private static void sendUnsupportedMediaType(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_UNSUPPORTED_MEDIA_TYPE);
        response.setContentType(CONTENT_TYPE_JSON);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        applySecurityHeaders(response);
        response.setHeader(HttpHeaders.PRAGMA, HEADER_PRAGMA_NO_CACHE);
        if (isOAuthEndpointPath(request)) {
            response.getWriter().write("{\"error\":\"invalid_request\"}");
        } else {
            response.getWriter().write("{\"code\":\"UNSUPPORTED_MEDIA_TYPE\"}");
        }
    }

    private static void sendMalformedFormBody(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
        response.setContentType(CONTENT_TYPE_JSON);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        applySecurityHeaders(response);
        response.setHeader(HttpHeaders.PRAGMA, HEADER_PRAGMA_NO_CACHE);
        if (isOAuthEndpointPath(request)) {
            response.getWriter().write("{\"error\":\"invalid_request\"}");
        } else {
            response.getWriter().write("{\"code\":\"INVALID_REQUEST\"}");
        }
    }

    private static boolean isAllowedHost(HttpServletRequest request, WebSecuritySettings settings, OAuthServerSettings oauthSettings) {
        String host = switch (AdminRequestPolicy.readHeaderValue(request, HttpHeaders.HOST)) {
            case AdminRequestPolicy.HeaderValue.Absent ignored -> normalizeHost(request.getServerName());
            case AdminRequestPolicy.HeaderValue.Duplicate ignored -> null;
            case AdminRequestPolicy.HeaderValue.Single(String rawHost) -> extractHostOnly(rawHost);
        };
        if (host == null || host.isEmpty()) {
            return false;
        }
        if ("localhost".equals(host) || "127.0.0.1".equals(host) || "::1".equals(host)) {
            return true;
        }
        String configuredOrigin = settings.adminOrigin();
        if (configuredOrigin != null && !configuredOrigin.isEmpty() && hostMatchesUri(host, configuredOrigin)) {
            return true;
        }
        // The public MCP address is an operator-declared name of this server, so it stays allowed in every OAuth mode.
        // Gating it on the OAuth switch made OFF refuse the whole address, static-token clients included, instead of
        // answering 404 on the OAuth endpoints only.
        if (oauthSettings != null && oauthSettings.publicUrl() != null && !oauthSettings.publicUrl().isEmpty()) {
            return hostMatchesUri(host, oauthSettings.publicUrl());
        }
        return false;
    }

    private static boolean hostMatchesUri(String host, String uriText) {
        try {
            String allowedHost = normalizeHost(URI.create(uriText).getHost());
            return allowedHost != null && allowedHost.equals(host);
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private static boolean isAllowedOrigin(HttpServletRequest request, WebSecuritySettings settings) {
        return switch (AdminRequestPolicy.readOriginHeader(request)) {
            case AdminRequestPolicy.OriginHeader.Invalid ignored -> false;
            case AdminRequestPolicy.OriginHeader.Single single -> {
                String configuredOrigin = settings.adminOrigin();
                yield configuredOrigin != null && !configuredOrigin.isEmpty() && configuredOrigin.equals(single.value());
            }
            case AdminRequestPolicy.OriginHeader.Absent ignored -> !isCrossSiteFetch(request);
        };
    }

    private static boolean isCrossSiteFetch(HttpServletRequest request) {
        return switch (AdminRequestPolicy.readHeaderValue(request, HEADER_SEC_FETCH_SITE)) {
            case AdminRequestPolicy.HeaderValue.Absent ignored -> false;
            case AdminRequestPolicy.HeaderValue.Duplicate ignored -> true;
            case AdminRequestPolicy.HeaderValue.Single(String value) -> !isAllowedSecFetchSiteValue(value);
        };
    }

    /**
     * Allows {@code same-origin}, {@code same-site}, and {@code none} for direct/sibling-subdomain callers;
     * rejects {@code cross-site}, blank, malformed, hidden/control, and unknown tokens.
     * State-changing OAuth requests additionally reject any present {@code Origin} header, and MCP Bearer
     * requests require any present {@code Origin} header to match {@code BRIDGE_ADMIN_ORIGIN}.
     */
    private static boolean isAllowedSecFetchSiteValue(String value) {
        if (value == null || Utf8Text.hasInvalidOrHiddenCharacters(value)) {
            return false;
        }
        String trimmed = value.trim();
        return "same-origin".equalsIgnoreCase(trimmed)
            || "same-site".equalsIgnoreCase(trimmed)
            || "none".equalsIgnoreCase(trimmed);
    }

    private static String extractHostOnly(String rawHost) {
        if (Utf8Text.hasInvalidOrHiddenCharacters(rawHost) || rawHost.isEmpty() || containsForbiddenHostChars(rawHost)) {
            return null;
        }
        if (rawHost.startsWith("[")) {
            return extractBracketedHost(rawHost);
        }
        return extractUnbracketedHost(rawHost);
    }

    private static boolean containsForbiddenHostChars(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '@' || c == '/' || c == '\\' || c == ',' || c == '?' || c == '#' || c == ';'
                || Character.isWhitespace(c) || Character.isSpaceChar(c)) {
                return true;
            }
        }
        return false;
    }

    private static String extractBracketedHost(String rawHost) {
        int close = rawHost.indexOf(']');
        if (close <= 1 || rawHost.indexOf('[', 1) >= 0 || rawHost.indexOf(']', close + 1) >= 0) {
            return null;
        }
        String inner = rawHost.substring(1, close);
        if (!isValidIpv6Literal(inner)) {
            return null;
        }
        String rest = rawHost.substring(close + 1);
        if (!rest.isEmpty() && isInvalidPortSuffix(rest)) {
            return null;
        }
        return inner.toLowerCase(Locale.ROOT);
    }

    private static String extractUnbracketedHost(String rawHost) {
        if (rawHost.indexOf('[') >= 0 || rawHost.indexOf(']') >= 0) {
            return null;
        }
        int colon = rawHost.indexOf(':');
        if (colon < 0) {
            return rawHost.toLowerCase(Locale.ROOT);
        }
        if (rawHost.indexOf(':', colon + 1) >= 0 || isInvalidPortSuffix(rawHost.substring(colon))) {
            return null;
        }
        return rawHost.substring(0, colon).toLowerCase(Locale.ROOT);
    }

    private static boolean isValidIpv6Literal(String value) {
        if (value.isEmpty() || value.indexOf(':') < 0) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            boolean isHex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!isHex && c != ':') {
                return false;
            }
        }
        int doubleColon = value.indexOf("::");
        if (doubleColon < 0) {
            String[] groups = value.split(":", -1);
            if (groups.length != 8) {
                return false;
            }
            for (String group : groups) {
                if (group.isEmpty() || group.length() > 4) {
                    return false;
                }
            }
            return true;
        }
        if (value.indexOf("::", doubleColon + 2) >= 0) {
            return false;
        }
        String left = value.substring(0, doubleColon);
        String right = value.substring(doubleColon + 2);
        int leftCount = countValidIpv6SideGroups(left);
        int rightCount = countValidIpv6SideGroups(right);
        return leftCount >= 0 && rightCount >= 0 && (leftCount + rightCount) < 8;
    }

    private static int countValidIpv6SideGroups(String side) {
        if (side.isEmpty()) {
            return 0;
        }
        String[] groups = side.split(":", -1);
        for (String group : groups) {
            if (group.isEmpty() || group.length() > 4) {
                return -1;
            }
        }
        return groups.length;
    }

    private static boolean isInvalidPortSuffix(String rest) {
        if (rest.length() < 2 || rest.length() > 6 || rest.charAt(0) != ':' || rest.charAt(1) == '0') {
            return true;
        }
        int port = 0;
        for (int i = 1; i < rest.length(); i++) {
            char c = rest.charAt(i);
            if (c < '0' || c > '9') {
                return true;
            }
            port = (port * 10) + (c - '0');
        }
        return port < 1 || port > 65_535;
    }

    private static String normalizeHost(String host) {
        if (host == null || host.isEmpty() || Utf8Text.hasInvalidOrHiddenCharacters(host) || containsForbiddenHostChars(host)) {
            return null;
        }
        if (host.startsWith("[") && host.endsWith("]") && host.length() > 2) {
            String inner = host.substring(1, host.length() - 1);
            return isValidIpv6Literal(inner) ? inner.toLowerCase(Locale.ROOT) : null;
        }
        if (host.indexOf('[') >= 0 || host.indexOf(']') >= 0) {
            return null;
        }
        if (host.indexOf(':') >= 0) {
            return isValidIpv6Literal(host) ? host.toLowerCase(Locale.ROOT) : null;
        }
        return host.toLowerCase(Locale.ROOT);
    }

    /**
     * Fails closed with 404 for all OAuth MCP endpoints when {@code BRIDGE_OAUTH_ENABLED=false},
     * and for {@code /oauth/register} when {@code BRIDGE_OAUTH_DCR_ENABLED=false}.
     */
    private static final class OAuthDisabledNotFoundFilter extends OncePerRequestFilter {
        private final WebSecuritySettings settings;
        private final OAuthServerSettings oauthSettings;
        private final OAuthServerSettings.RuntimePolicyHolder policyHolder;

        private OAuthDisabledNotFoundFilter(
            WebSecuritySettings settings,
            OAuthServerSettings oauthSettings,
            OAuthServerSettings.RuntimePolicyHolder policyHolder
        ) {
            this.settings = Objects.requireNonNull(settings, "settings");
            this.oauthSettings = Objects.requireNonNull(oauthSettings, "oauthSettings");
            this.policyHolder = policyHolder;
        }

        @Override
        protected void doFilterInternal(@NonNull HttpServletRequest request, @NonNull HttpServletResponse response, @NonNull FilterChain filterChain)
            throws ServletException, IOException {
            applySecurityHeaders(response);
            if (!isAllowedHost(request, settings, oauthSettings)) {
                sendOriginRejected(response);
                return;
            }
            if (!oauthSettings.mcpOAuthEnabled()) {
                sendBareNotFound(response);
                return;
            }
            if ("/oauth/register".equals(request.getServletPath())) {
                boolean dcrEnabled = policyHolder != null && policyHolder.current().dcrEnabled();
                if (!dcrEnabled) {
                    sendBareNotFound(response);
                    return;
                }
            }
            filterChain.doFilter(request, response);
        }
    }

    /** Rejects browser cross-origin POST requests to server-to-server OAuth endpoints. */
    private static final class OAuthEndpointCsrfFilter extends OncePerRequestFilter {
        @Override
        protected void doFilterInternal(@NonNull HttpServletRequest request, @NonNull HttpServletResponse response, @NonNull FilterChain filterChain)
            throws ServletException, IOException {
            String method = request.getMethod();
            boolean isReadMethod = "GET".equalsIgnoreCase(method)
                || "HEAD".equalsIgnoreCase(method)
                || "OPTIONS".equalsIgnoreCase(method);
            if (!isReadMethod
                && (!(AdminRequestPolicy.readOriginHeader(request) instanceof AdminRequestPolicy.OriginHeader.Absent)
                    || isCrossSiteFetch(request))) {
                sendOriginRejected(response);
                return;
            }
            filterChain.doFilter(request, response);
        }
    }

    private static final class McpBearerFilter extends OncePerRequestFilter {
        private final WebSecuritySettings settings;
        private final LoginThrottle throttle;
        private final OAuthServerSettings oauthSettings;
        private final OAuthBearerAuthenticator oauthAuthenticator;

        private McpBearerFilter(
            WebSecuritySettings settings,
            LoginThrottle throttle,
            OAuthServerSettings oauthSettings,
            OAuthBearerAuthenticator oauthAuthenticator
        ) {
            this.settings = Objects.requireNonNull(settings, "settings");
            this.throttle = Objects.requireNonNull(throttle, "throttle");
            this.oauthSettings = Objects.requireNonNull(oauthSettings, "oauthSettings");
            this.oauthAuthenticator = oauthAuthenticator;
        }

        @Override
        protected void doFilterInternal(@NonNull HttpServletRequest request, @NonNull HttpServletResponse response, @NonNull FilterChain filterChain)
            throws ServletException, IOException {
            applySecurityHeaders(response);
            if (!isAllowedOrigin(request, settings)) {
                sendOriginRejected(response);
                return;
            }
            boolean hostAllowed = isAllowedHost(request, settings, oauthSettings);
            if (hostAllowed && isHealthGet(request)) {
                filterChain.doFilter(request, response);
                return;
            }
            boolean oauthActive = oauthSettings.mcpOAuthEnabled() && oauthAuthenticator != null;
            String presented = AdminRequestPolicy.extractBearerToken(request);
            if (presented == null) {
                rejectMissingBearer(response, hostAllowed, oauthActive);
                return;
            }
            SourceAddressKey throttleKey = SourceAddressKey.fromRequest(request, settings.trustProxy())
                .scoped(hostAllowed ? "mcp" : "mcp-unlisted-host");
            if (rejectIfAlreadyThrottled(response, throttleKey)) {
                return;
            }
            OwnerId caller = authenticatePresented(response, presented, hostAllowed, oauthActive, throttleKey);
            if (caller == null) {
                return;
            }
            throttle.recordSuccess(throttleKey);
            proceedAuthenticated(request, response, filterChain, caller);
        }

        private static boolean isHealthGet(HttpServletRequest request) {
            return "GET".equalsIgnoreCase(request.getMethod()) && "/health".equals(request.getServletPath());
        }

        private void rejectMissingBearer(HttpServletResponse response, boolean hostAllowed, boolean oauthActive) throws IOException {
            if (!hostAllowed) {
                sendOriginRejected(response);
                return;
            }
            String challenge = oauthActive ? discoveryChallenge(null, null) : null;
            sendBareUnauthorized(response, challenge);
        }

        private boolean rejectIfAlreadyThrottled(HttpServletResponse response, SourceAddressKey throttleKey) {
            long throttledSeconds = throttle.checkRetryAfterSeconds(throttleKey);
            if (throttledSeconds <= 0) {
                return false;
            }
            long updatedDelay = throttle.recordFailure(throttleKey);
            sendBareThrottled(response, Math.max(throttledSeconds, updatedDelay));
            return true;
        }

        private OwnerId authenticatePresented(
            HttpServletResponse response,
            String presented,
            boolean hostAllowed,
            boolean oauthActive,
            SourceAddressKey throttleKey
        ) throws IOException {
            Optional<OwnerId> staticCaller = settings.authenticateMcpCaller(presented);
            if (staticCaller.isPresent()) {
                return staticCaller.orElseThrow();
            }
            if (!hostAllowed) {
                recordFailureOrOriginReject(response, throttleKey);
                return null;
            }
            if (oauthActive) {
                return authenticateOAuth(response, presented, throttleKey);
            }
            recordFailureOrUnauthorized(response, throttleKey, null);
            return null;
        }

        private OwnerId authenticateOAuth(HttpServletResponse response, String presented, SourceAddressKey throttleKey) {
            AuthResult oauthResult = oauthAuthenticator.authenticate(presented);
            return switch (oauthResult) {
                case AuthResult.Authenticated authenticated -> authenticated.ownerId();
                case AuthResult.ExpiredValidSignature ignored -> {
                    sendBareUnauthorized(response, discoveryChallenge(OAUTH_ERROR_INVALID_TOKEN, "The access token expired"));
                    yield null;
                }
                case AuthResult.InsufficientScope ignored -> {
                    sendInsufficientScope(response);
                    yield null;
                }
                case AuthResult.Invalid ignored -> {
                    recordFailureOrUnauthorized(response, throttleKey, discoveryChallenge(OAUTH_ERROR_INVALID_TOKEN, null));
                    yield null;
                }
            };
        }

        private void recordFailureOrOriginReject(HttpServletResponse response, SourceAddressKey throttleKey) throws IOException {
            long delay = throttle.recordFailure(throttleKey);
            if (delay > 0) {
                sendBareThrottled(response, delay);
            } else {
                sendOriginRejected(response);
            }
        }

        private void recordFailureOrUnauthorized(HttpServletResponse response, SourceAddressKey throttleKey, String challenge) {
            long delay = throttle.recordFailure(throttleKey);
            if (delay > 0) {
                sendBareThrottled(response, delay);
            } else {
                sendBareUnauthorized(response, challenge);
            }
        }

        private static void proceedAuthenticated(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain,
            OwnerId caller
        ) throws ServletException, IOException {
            UsernamePasswordAuthenticationToken auth = UsernamePasswordAuthenticationToken.authenticated(
                caller,
                null,
                List.of(new SimpleGrantedAuthority(ROLE_MCP))
            );
            SecurityContext context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(auth);
            SecurityContextHolder.setContext(context);
            try {
                filterChain.doFilter(request, response);
            } finally {
                SecurityContextHolder.clearContext();
            }
        }

        private String discoveryChallenge(String error, String description) {
            String metadataUrl = oauthAuthenticator.resourceMetadataUrl();
            StringBuilder sb = new StringBuilder("Bearer resource_metadata=\"").append(metadataUrl).append("\"");
            if (error != null) {
                sb.append(", error=\"").append(error).append("\"");
            }
            if (description != null) {
                sb.append(", error_description=\"").append(description).append("\"");
            }
            return sb.toString();
        }
    }

    /**
     * Enforces an explicit byte ceiling on MCP request bodies via both {@code Content-Length} pre-check
     * and bounded streaming reads before JSON-RPC deserialization.
     */
    static final class McpRequestBodyLimitFilter extends OncePerRequestFilter {
        private final long maxBytes;

        McpRequestBodyLimitFilter(long maxBytes) {
            if (maxBytes <= 0L) {
                throw new IllegalArgumentException("maxBytes must be positive");
            }
            this.maxBytes = maxBytes;
        }

        @Override
        protected void doFilterInternal(@NonNull HttpServletRequest request, @NonNull HttpServletResponse response, @NonNull FilterChain filterChain)
            throws ServletException, IOException {
            if (!isValidStrictQueryString(request)) {
                sendMalformedFormBody(request, response);
                return;
            }
            String method = request.getMethod();
            if ("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method) || "OPTIONS".equalsIgnoreCase(method)) {
                filterChain.doFilter(request, response);
                return;
            }
            if (!AdminRequestPolicy.hasAllowedContentEncoding(request) || !hasAllowedContentType(request)) {
                sendUnsupportedMediaType(request, response);
                return;
            }
            if (exceedsDeclaredContentLength(request)) {
                sendPayloadTooLarge(response);
                return;
            }
            byte[] bounded = readBoundedBody(request.getInputStream());
            if (bounded == null) {
                sendPayloadTooLarge(response);
                return;
            }
            BoundedBodyHttpServletRequest wrapped;
            try {
                wrapped = new BoundedBodyHttpServletRequest(request, bounded);
            } catch (MalformedFormBodyException ex) {
                sendMalformedFormBody(request, response);
                return;
            }
            try {
                filterChain.doFilter(wrapped, response);
            } catch (MalformedFormBodyException ex) {
                if (response.isCommitted()) {
                    throw ex;
                }
                sendMalformedFormBody(request, response);
            }
        }

        private static boolean hasAllowedCharacterEncoding(HttpServletRequest request) {
            String encoding = request.getCharacterEncoding();
            if (encoding == null || encoding.isBlank()) {
                return true;
            }
            try {
                return StandardCharsets.UTF_8.equals(Charset.forName(encoding.trim()));
            } catch (IllegalCharsetNameException | UnsupportedCharsetException ex) {
                return false;
            }
        }

        private static boolean hasAllowedContentType(HttpServletRequest request) {
            if (!hasAllowedCharacterEncoding(request)) {
                return false;
            }
            return switch (AdminRequestPolicy.readHeaderValue(request, HttpHeaders.CONTENT_TYPE)) {
                case AdminRequestPolicy.HeaderValue.Absent ignored -> true;
                case AdminRequestPolicy.HeaderValue.Duplicate ignored -> false;
                case AdminRequestPolicy.HeaderValue.Single(String raw) -> {
                    if (Utf8Text.hasInvalidOrHiddenCharacters(raw)) {
                        yield false;
                    }
                    int semi = raw.indexOf(';');
                    String base = (semi >= 0 ? raw.substring(0, semi) : raw).trim().toLowerCase(Locale.ROOT);
                    if (BoundedBodyHttpServletRequest.FORM_URLENCODED.equals(base) || CONTENT_TYPE_JSON.equals(base)) {
                        yield AdminRequestPolicy.hasMediaType(request, base, false);
                    }
                    yield false;
                }
            };
        }

        private static boolean isValidStrictQueryString(HttpServletRequest request) {
            String rawQuery = request.getQueryString();
            if (rawQuery == null || rawQuery.isEmpty()) {
                return true;
            }
            if (rawQuery.length() > MAX_RAW_QUERY_LENGTH) {
                return false;
            }
            try {
                BoundedBodyHttpServletRequest.parseFormBody(rawQuery, new LinkedHashMap<>());
                return true;
            } catch (MalformedFormBodyException ex) {
                return false;
            }
        }

        private boolean exceedsDeclaredContentLength(HttpServletRequest request) {
            long contentLength = request.getContentLengthLong();
            if (contentLength > maxBytes) {
                return true;
            }
            Enumeration<String> headers = request.getHeaders(HttpHeaders.CONTENT_LENGTH);
            if (headers == null) {
                return exceedsSingleContentLengthHeader(request.getHeader(HttpHeaders.CONTENT_LENGTH));
            }
            while (headers.hasMoreElements()) {
                if (exceedsSingleContentLengthHeader(headers.nextElement())) {
                    return true;
                }
            }
            return false;
        }

        private boolean exceedsSingleContentLengthHeader(String rawHeader) {
            if (rawHeader == null || rawHeader.isBlank()) {
                return false;
            }
            String trimmed = rawHeader.trim();
            try {
                return Long.parseLong(trimmed) > maxBytes;
            } catch (NumberFormatException ex) {
                return isOversizedPositiveDecimal(trimmed);
            }
        }

        private static boolean isOversizedPositiveDecimal(String value) {
            int start = (!value.isEmpty() && value.charAt(0) == '+') ? 1 : 0;
            if (start >= value.length()) {
                return false;
            }
            for (int i = start; i < value.length(); i++) {
                char c = value.charAt(i);
                if (c < '0' || c > '9') {
                    return false;
                }
            }
            return true;
        }

        private byte[] readBoundedBody(InputStream in) throws IOException {
            return AdminRequestPolicy.readBoundedBytes(in, maxBytes);
        }
    }

    public static final class MalformedFormBodyException extends RuntimeException {
        @Serial
        private static final long serialVersionUID = 1L;

        private MalformedFormBodyException(String message) {
            super(message);
        }

        private MalformedFormBodyException(Throwable cause) {
            super("Invalid UTF-8 byte sequence in form body", cause);
        }
    }

    static final class BoundedBodyHttpServletRequest extends HttpServletRequestWrapper {
        private static final String FORM_URLENCODED = "application/x-www-form-urlencoded";

        private final byte[] body;
        private final Map<String, List<String>> formParameters;
        private Map<String, String[]> cachedParameters;

        BoundedBodyHttpServletRequest(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
            if (body.length > 0 && AdminRequestPolicy.hasMediaType(request, FORM_URLENCODED, false)) {
                String encoded = decodeStrictUtf8(body);
                Map<String, List<String>> queryParams = new LinkedHashMap<>();
                String rawQuery = request.getQueryString();
                int queryCount = 0;
                Map<String, Integer> queryKeyCounts = new LinkedHashMap<>();
                if (rawQuery != null && !rawQuery.isEmpty()) {
                    if (rawQuery.length() > MAX_RAW_QUERY_LENGTH) {
                        throw new MalformedFormBodyException("Query string exceeds maximum length");
                    }
                    parseFormBody(rawQuery, queryParams);
                    for (Map.Entry<String, List<String>> entry : queryParams.entrySet()) {
                        int size = entry.getValue().size();
                        queryKeyCounts.put(entry.getKey(), size);
                        queryCount += size;
                    }
                }
                Map<String, List<String>> parsed = new LinkedHashMap<>();
                parseFormBody(encoded, parsed, queryKeyCounts, queryCount);
                this.formParameters = parsed;
            } else {
                this.formParameters = Collections.emptyMap();
            }
        }

        @Override
        public int getContentLength() {
            return body.length;
        }

        @Override
        public long getContentLengthLong() {
            return body.length;
        }

        @Override
        public ServletInputStream getInputStream() {
            return new ByteArrayServletInputStream(body);
        }

        @Override
        public BufferedReader getReader() {
            return new BufferedReader(new InputStreamReader(getInputStream(), resolveCharset()));
        }

        @Override
        public String getParameter(String name) {
            String[] values = parameters().get(name);
            return values != null && values.length > 0 ? values[0] : null;
        }

        @Override
        public String[] getParameterValues(String name) {
            String[] values = parameters().get(name);
            return values != null ? values.clone() : null;
        }

        @Override
        public Enumeration<String> getParameterNames() {
            return Collections.enumeration(parameters().keySet());
        }

        @Override
        public Map<String, String[]> getParameterMap() {
            Map<String, String[]> params = parameters();
            Map<String, String[]> copy = new LinkedHashMap<>(params.size());
            for (Map.Entry<String, String[]> entry : params.entrySet()) {
                copy.put(entry.getKey(), entry.getValue().clone());
            }
            return Collections.unmodifiableMap(copy);
        }

        private Map<String, String[]> parameters() {
            if (cachedParameters != null) {
                return cachedParameters;
            }
            Map<String, List<String>> merged = new LinkedHashMap<>();
            int totalCount = 0;
            Map<String, String[]> parentParams = super.getParameterMap();
            if (parentParams != null) {
                for (Map.Entry<String, String[]> entry : parentParams.entrySet()) {
                    if (entry.getKey() != null && entry.getValue() != null) {
                        totalCount = appendBoundedParams(merged, totalCount, entry.getKey(), Arrays.asList(entry.getValue()));
                    }
                }
            }
            for (Map.Entry<String, List<String>> entry : formParameters.entrySet()) {
                totalCount = appendBoundedParams(merged, totalCount, entry.getKey(), entry.getValue());
            }
            Map<String, String[]> built = new LinkedHashMap<>(merged.size());
            for (Map.Entry<String, List<String>> entry : merged.entrySet()) {
                built.put(entry.getKey(), entry.getValue().toArray(String[]::new));
            }
            cachedParameters = Collections.unmodifiableMap(built);
            return cachedParameters;
        }

        private static int appendBoundedParams(
            Map<String, List<String>> merged,
            int totalCount,
            String key,
            List<String> values
        ) {
            List<String> list = merged.computeIfAbsent(key, _ -> new ArrayList<>());
            int updatedCount = totalCount;
            for (String value : values) {
                updatedCount++;
                if (updatedCount > MAX_FORM_PARAMETERS || list.size() >= MAX_DUPLICATE_KEY_VALUES) {
                    throw new MalformedFormBodyException("Too many request parameters");
                }
                list.add(value);
            }
            return updatedCount;
        }

        private static void parseFormBody(String encoded, Map<String, List<String>> target) {
            parseFormBody(encoded, target, Collections.emptyMap(), 0);
        }

        private static void parseFormBody(
            String encoded,
            Map<String, List<String>> target,
            Map<String, Integer> existingKeyCounts,
            int initialCount
        ) {
            if (encoded.isEmpty()) {
                return;
            }
            int start = 0;
            int len = encoded.length();
            int totalCount = initialCount;
            while (start <= len) {
                int amp = encoded.indexOf('&', start);
                String pair = amp >= 0 ? encoded.substring(start, amp) : encoded.substring(start);
                if (pair.isEmpty()) {
                    throw new MalformedFormBodyException("Empty parameter pair in form body");
                }
                totalCount++;
                if (totalCount > MAX_FORM_PARAMETERS) {
                    throw new MalformedFormBodyException("Too many parameters in form body");
                }
                int eq = pair.indexOf('=');
                String rawKey = eq >= 0 ? pair.substring(0, eq) : pair;
                String rawVal = eq >= 0 ? pair.substring(eq + 1) : "";
                if (rawKey.length() > MAX_FORM_KEY_LENGTH * 3 || rawVal.length() > MAX_FORM_VALUE_LENGTH * 3) {
                    throw new MalformedFormBodyException("Parameter component exceeds length limit");
                }
                String key = decodeFormComponent(rawKey);
                String val = decodeFormComponent(rawVal);
                if (key.length() > MAX_FORM_KEY_LENGTH || val.length() > MAX_FORM_VALUE_LENGTH) {
                    throw new MalformedFormBodyException("Decoded parameter component exceeds length limit");
                }
                if (Utf8Text.hasInvalidOrHiddenCharacters(key) || Utf8Text.hasInvalidOrHiddenCharacters(val)) {
                    throw new MalformedFormBodyException("Parameter contains disallowed control or hidden characters");
                }
                List<String> values = target.computeIfAbsent(key, _ -> new ArrayList<>());
                int priorCount = existingKeyCounts.getOrDefault(key, 0);
                if (priorCount + values.size() >= MAX_DUPLICATE_KEY_VALUES) {
                    throw new MalformedFormBodyException("Too many duplicate parameter values in form body");
                }
                values.add(val);
                if (amp < 0) {
                    break;
                }
                start = amp + 1;
            }
        }

        private static String decodeFormComponent(String raw) {
            int len = raw.length();
            StringBuilder out = null;
            ByteArrayOutputStream pctBytes = null;
            int i = 0;
            while (i < len) {
                char c = raw.charAt(i);
                if (c == '+') {
                    if (out == null) {
                        out = new StringBuilder(len);
                        out.append(raw, 0, i);
                    }
                    out.append(' ');
                    i++;
                } else if (c == '%') {
                    if (out == null) {
                        out = new StringBuilder(len);
                        out.append(raw, 0, i);
                    }
                    if (pctBytes == null) {
                        pctBytes = new ByteArrayOutputStream();
                    } else {
                        pctBytes.reset();
                    }
                    while (i < len && raw.charAt(i) == '%') {
                        if (i + 2 >= len) {
                            throw new MalformedFormBodyException("Incomplete percent-encoding in form body");
                        }
                        int hi = hexDigit(raw.charAt(i + 1));
                        int lo = hexDigit(raw.charAt(i + 2));
                        if (hi < 0 || lo < 0) {
                            throw new MalformedFormBodyException("Invalid hex digit in percent-encoding");
                        }
                        pctBytes.write((hi << 4) | lo);
                        i += 3;
                    }
                    out.append(decodeStrictUtf8(pctBytes.toByteArray()));
                } else {
                    if (out != null) {
                        out.append(c);
                    }
                    i++;
                }
            }
            return out != null ? out.toString() : raw;
        }

        private static int hexDigit(char c) {
            if (c >= '0' && c <= '9') {
                return c - '0';
            }
            if (c >= 'a' && c <= 'f') {
                return c - 'a' + 10;
            }
            if (c >= 'A' && c <= 'F') {
                return c - 'A' + 10;
            }
            return -1;
        }

        private static String decodeStrictUtf8(byte[] bytes) {
            try {
                return AdminRequestPolicy.decodeUtf8Strict(bytes);
            } catch (CharacterCodingException ex) {
                throw new MalformedFormBodyException(ex);
            }
        }

        private Charset resolveCharset() {
            String encoding = getCharacterEncoding();
            if (encoding == null || encoding.isBlank()) {
                return StandardCharsets.UTF_8;
            }
            try {
                Charset charset = Charset.forName(encoding.trim());
                if (!StandardCharsets.UTF_8.equals(charset)) {
                    throw new MalformedFormBodyException("Unsupported character encoding");
                }
                return charset;
            } catch (IllegalCharsetNameException | UnsupportedCharsetException ex) {
                throw new MalformedFormBodyException("Unsupported character encoding");
            }
        }
    }

    private static final class ByteArrayServletInputStream extends ServletInputStream {
        private final ByteArrayInputStream delegate;

        private ByteArrayServletInputStream(byte[] body) {
            this.delegate = new ByteArrayInputStream(body);
        }

        @Override
        public int read() {
            return delegate.read();
        }

        @Override
        public int read(byte @NonNull [] b, int off, int len) {
            return delegate.read(b, off, len);
        }

        @Override
        public boolean isFinished() {
            return delegate.available() == 0;
        }

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public void setReadListener(ReadListener readListener) {
            Objects.requireNonNull(readListener, "readListener");
            throw new IllegalStateException("Async read listeners are only supported when async mode is started");
        }
    }
}
