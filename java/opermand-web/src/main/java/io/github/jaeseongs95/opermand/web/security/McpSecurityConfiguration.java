package io.github.jaeseongs95.opermand.web.security;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.Charset;
import java.nio.charset.IllegalCharsetNameException;
import java.nio.charset.StandardCharsets;
import java.nio.charset.UnsupportedCharsetException;
import java.time.Clock;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.DefaultSecurityFilterChain;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.servletapi.SecurityContextHolderAwareRequestFilter;
import org.springframework.web.filter.OncePerRequestFilter;

import io.github.jaeseongs95.opermand.app.oauth.OAuthServerSettings;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.web.security.OAuthBearerAuthenticator.AuthResult;

/**
 * Stateless security configuration for the MCP child context.
 * Chain 1 ({@code @Order(1)}) handles OAuth 2.1 discovery, JWKS, token, revocation, and DCR endpoints
 * (failing closed with 404 when OAuth or DCR is disabled).
 * Chain 2 ({@code @Order(2)}) permits unauthenticated {@code GET /health} and requires either a static
 * {@code BRIDGE_MCP_TOKEN}/{@code BRIDGE_MCP_AGENT_TOKENS} Bearer token or a verified OAuth 2.1 Ed25519 JWT
 * Bearer token on all other paths.
 */
@Configuration(proxyBeanMethods = false)
@EnableWebSecurity
public class McpSecurityConfiguration {

    public static final String ROLE_MCP = "ROLE_MCP";
    public static final long MAX_MCP_REQUEST_BYTES = 1_048_576L;
    private static final String CACHE_CONTROL_NO_STORE = "no-store";
    private static final String HEADER_CONTENT_TYPE_OPTIONS = "X-Content-Type-Options";
    private static final String VALUE_NOSNIFF = "nosniff";
    private static final String HEADER_SEC_FETCH_SITE = "Sec-Fetch-Site";
    private static final String CONTENT_TYPE_JSON = "application/json";
    private static final String OAUTH_ERROR_INVALID_TOKEN = "invalid_token";

    @Bean
    @Order(1)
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

    SecurityFilterChain mcpSecurityFilterChain(WebSecuritySettings settings, ObjectProvider<Clock> clockProvider) throws ServletException {
        return buildMcpSecurityFilterChain(settings, clockProvider, null, null);
    }

    @Bean
    @Order(2)
    public SecurityFilterChain mcpSecurityFilterChain(
        WebSecuritySettings settings,
        ObjectProvider<Clock> clockProvider,
        ObjectProvider<OAuthServerSettings> oauthSettingsProvider,
        ObjectProvider<OAuthBearerAuthenticator> oauthAuthenticatorProvider
    ) throws ServletException {
        return buildMcpSecurityFilterChain(settings, clockProvider, oauthSettingsProvider, oauthAuthenticatorProvider);
    }

    private static SecurityFilterChain buildMcpSecurityFilterChain(
        WebSecuritySettings settings,
        ObjectProvider<Clock> clockProvider,
        ObjectProvider<OAuthServerSettings> oauthSettingsProvider,
        ObjectProvider<OAuthBearerAuthenticator> oauthAuthenticatorProvider
    ) throws ServletException {
        Clock clock = clockProvider.getIfAvailable(Clock::systemUTC);
        OAuthServerSettings oauthSettings = oauthSettingsProvider != null ? oauthSettingsProvider.getIfAvailable(OAuthServerSettings::disabled) : OAuthServerSettings.disabled();
        OAuthBearerAuthenticator oauthAuthenticator = oauthAuthenticatorProvider != null ? oauthAuthenticatorProvider.getIfAvailable() : null;
        SecurityContextHolderAwareRequestFilter awareFilter = new SecurityContextHolderAwareRequestFilter();
        awareFilter.afterPropertiesSet();
        return new DefaultSecurityFilterChain(
            request -> true,
            new McpBearerFilter(settings, new LoginThrottle(clock), oauthSettings, oauthAuthenticator),
            new McpRequestBodyLimitFilter(MAX_MCP_REQUEST_BYTES),
            awareFilter
        );
    }

    static boolean isOAuthEndpointPath(HttpServletRequest request) {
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

    private static boolean isAllowedHost(HttpServletRequest request, WebSecuritySettings settings, OAuthServerSettings oauthSettings) {
        String rawHost = request.getHeader(HttpHeaders.HOST);
        String host = rawHost != null ? extractHostOnly(rawHost) : normalizeHost(request.getServerName());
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
        String origin = request.getHeader(HttpHeaders.ORIGIN);
        if (origin != null) {
            String configuredOrigin = settings.adminOrigin();
            return configuredOrigin != null && !configuredOrigin.isEmpty() && configuredOrigin.equals(origin);
        }
        String secFetchSite = request.getHeader(HEADER_SEC_FETCH_SITE);
        return secFetchSite == null || !"cross-site".equalsIgnoreCase(secFetchSite.trim());
    }

    private static String extractHostOnly(String rawHost) {
        String trimmed = rawHost.trim();
        if (trimmed.isEmpty() || containsForbiddenHostChars(trimmed)) {
            return null;
        }
        if (trimmed.startsWith("[")) {
            return extractBracketedHost(trimmed);
        }
        return extractUnbracketedHost(trimmed);
    }

    private static boolean containsForbiddenHostChars(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '@' || c == '/' || c == '\\' || Character.isWhitespace(c)) {
                return true;
            }
        }
        return false;
    }

    private static String extractBracketedHost(String trimmed) {
        int close = trimmed.indexOf(']');
        if (close <= 1) {
            return null;
        }
        String rest = trimmed.substring(close + 1);
        if (!rest.isEmpty() && !isValidPortSuffix(rest)) {
            return null;
        }
        return trimmed.substring(1, close).toLowerCase(Locale.ROOT);
    }

    private static String extractUnbracketedHost(String trimmed) {
        int colon = trimmed.indexOf(':');
        if (colon < 0) {
            return trimmed.toLowerCase(Locale.ROOT);
        }
        if (trimmed.indexOf(':', colon + 1) >= 0 || !isValidPortSuffix(trimmed.substring(colon))) {
            return null;
        }
        return trimmed.substring(0, colon).toLowerCase(Locale.ROOT);
    }

    private static boolean isValidPortSuffix(String rest) {
        if (rest.length() < 2 || rest.charAt(0) != ':') {
            return false;
        }
        for (int i = 1; i < rest.length(); i++) {
            if (rest.charAt(i) < '0' || rest.charAt(i) > '9') {
                return false;
            }
        }
        return true;
    }

    private static String normalizeHost(String host) {
        if (host == null) {
            return null;
        }
        String trimmed = host.trim();
        if (trimmed.startsWith("[") && trimmed.endsWith("]") && trimmed.length() > 2) {
            trimmed = trimmed.substring(1, trimmed.length() - 1);
        }
        return trimmed.isEmpty() ? null : trimmed.toLowerCase(Locale.ROOT);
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
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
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
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
            String method = request.getMethod();
            boolean isReadMethod = "GET".equalsIgnoreCase(method)
                || "HEAD".equalsIgnoreCase(method)
                || "OPTIONS".equalsIgnoreCase(method);
            if (!isReadMethod && request.getHeader(HttpHeaders.ORIGIN) != null) {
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
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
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
            String presented = extractBearerToken(request);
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

        private static String extractBearerToken(HttpServletRequest request) {
            String header = request.getHeader(HttpHeaders.AUTHORIZATION);
            if (header == null || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
                return null;
            }
            String token = header.substring(7).trim();
            return token.isEmpty() ? null : token;
        }
    }

    /**
     * Enforces an explicit byte ceiling on MCP request bodies via both {@code Content-Length} pre-check
     * and bounded streaming reads before JSON-RPC deserialization.
     */
    static final class McpRequestBodyLimitFilter extends OncePerRequestFilter {
        private static final int READ_BUFFER_SIZE = 8_192;

        private final long maxBytes;

        McpRequestBodyLimitFilter(long maxBytes) {
            if (maxBytes <= 0L) {
                throw new IllegalArgumentException("maxBytes must be positive");
            }
            this.maxBytes = maxBytes;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
            String method = request.getMethod();
            if ("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method) || "OPTIONS".equalsIgnoreCase(method)) {
                filterChain.doFilter(request, response);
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
            filterChain.doFilter(new BoundedBodyHttpServletRequest(request, bounded), response);
        }

        private boolean exceedsDeclaredContentLength(HttpServletRequest request) {
            long contentLength = request.getContentLengthLong();
            if (contentLength > maxBytes) {
                return true;
            }
            if (contentLength < 0L) {
                String rawHeader = request.getHeader(HttpHeaders.CONTENT_LENGTH);
                if (rawHeader != null && !rawHeader.isBlank()) {
                    try {
                        long parsed = Long.parseLong(rawHeader.trim());
                        return parsed > maxBytes;
                    } catch (NumberFormatException ex) {
                        return isOversizedPositiveDecimal(rawHeader.trim());
                    }
                }
            }
            return false;
        }

        private static boolean isOversizedPositiveDecimal(String value) {
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (c < '0' || c > '9') {
                    return false;
                }
            }
            return true;
        }

        private byte[] readBoundedBody(InputStream in) throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[READ_BUFFER_SIZE];
            long total = 0L;
            int read;
            while ((read = in.read(buf)) != -1) {
                total += read;
                if (total > maxBytes) {
                    return null;
                }
                out.write(buf, 0, read);
            }
            return out.toByteArray();
        }
    }

    private static final class BoundedBodyHttpServletRequest extends HttpServletRequestWrapper {
        private final byte[] body;

        private BoundedBodyHttpServletRequest(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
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

        private Charset resolveCharset() {
            String encoding = getCharacterEncoding();
            if (encoding == null || encoding.isBlank()) {
                return StandardCharsets.UTF_8;
            }
            try {
                return Charset.forName(encoding);
            } catch (IllegalCharsetNameException | UnsupportedCharsetException ex) {
                return StandardCharsets.UTF_8;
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
        public int read(byte[] b, int off, int len) {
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
