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

/**
 * Stateless security configuration for the MCP child context.
 * Permits unauthenticated {@code GET /health} and requires {@code Authorization: Bearer <BRIDGE_MCP_TOKEN>} on all other paths,
 * rejecting admin tokens and device tokens with a bare 401 response body (and 429 + Retry-After on brute-force attempts).
 */
@Configuration(proxyBeanMethods = false)
@EnableWebSecurity
public class McpSecurityConfiguration {

    public static final String ROLE_MCP = "ROLE_MCP";
    public static final long MAX_MCP_REQUEST_BYTES = 1_048_576L;

    @Bean
    public SecurityFilterChain mcpSecurityFilterChain(WebSecuritySettings settings, ObjectProvider<Clock> clockProvider) throws ServletException {
        Clock clock = clockProvider.getIfAvailable(Clock::systemUTC);
        SecurityContextHolderAwareRequestFilter awareFilter = new SecurityContextHolderAwareRequestFilter();
        awareFilter.afterPropertiesSet();
        return new DefaultSecurityFilterChain(
            request -> true,
            new McpBearerFilter(settings, new LoginThrottle(clock)),
            new McpRequestBodyLimitFilter(MAX_MCP_REQUEST_BYTES),
            awareFilter
        );
    }

    private static void sendBareUnauthorized(HttpServletResponse response) {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setContentLength(0);
    }

    private static void sendBareThrottled(HttpServletResponse response, long retryAfterSeconds) {
        response.setStatus(429);
        response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(Math.max(1L, retryAfterSeconds)));
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setContentLength(0);
    }

    private static void sendOriginRejected(HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.getWriter().write("{\"code\":\"ORIGIN_REJECTED\"}");
    }

    private static void sendPayloadTooLarge(HttpServletResponse response) throws IOException {
        response.setStatus(HttpStatus.CONTENT_TOO_LARGE.value());
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.getWriter().write("{\"code\":\"PAYLOAD_TOO_LARGE\"}");
    }

    private static boolean isAllowedHostAndOrigin(HttpServletRequest request, WebSecuritySettings settings) {
        String configuredOrigin = settings.adminOrigin();
        String origin = request.getHeader(HttpHeaders.ORIGIN);
        if (origin != null) {
            if (configuredOrigin == null || configuredOrigin.isEmpty() || !configuredOrigin.equals(origin)) {
                return false;
            }
        }
        String rawHost = request.getHeader(HttpHeaders.HOST);
        String host = rawHost != null ? extractHostOnly(rawHost) : normalizeHost(request.getServerName());
        if (host == null || host.isEmpty()) {
            return false;
        }
        if ("localhost".equals(host) || "127.0.0.1".equals(host) || "::1".equals(host)) {
            return true;
        }
        if (configuredOrigin != null && !configuredOrigin.isEmpty()) {
            try {
                String allowedHost = normalizeHost(URI.create(configuredOrigin).getHost());
                return allowedHost != null && allowedHost.equals(host);
            } catch (IllegalArgumentException ex) {
                return false;
            }
        }
        return false;
    }

    private static String extractHostOnly(String rawHost) {
        String trimmed = rawHost.trim();
        if (trimmed.isEmpty() || trimmed.indexOf('@') >= 0 || trimmed.indexOf('/') >= 0 || trimmed.indexOf('\\') >= 0) {
            return null;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            if (Character.isWhitespace(trimmed.charAt(i))) {
                return null;
            }
        }
        if (trimmed.startsWith("[")) {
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
        int colon = trimmed.indexOf(':');
        if (colon >= 0) {
            if (trimmed.indexOf(':', colon + 1) >= 0 || !isValidPortSuffix(trimmed.substring(colon))) {
                return null;
            }
            return trimmed.substring(0, colon).toLowerCase(Locale.ROOT);
        }
        return trimmed.toLowerCase(Locale.ROOT);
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

    private static final class McpBearerFilter extends OncePerRequestFilter {
        private final WebSecuritySettings settings;
        private final LoginThrottle throttle;

        private McpBearerFilter(WebSecuritySettings settings, LoginThrottle throttle) {
            this.settings = Objects.requireNonNull(settings, "settings");
            this.throttle = Objects.requireNonNull(throttle, "throttle");
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
            response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
            response.setHeader("X-Content-Type-Options", "nosniff");
            if (!isAllowedHostAndOrigin(request, settings)) {
                sendOriginRejected(response);
                return;
            }
            if ("GET".equalsIgnoreCase(request.getMethod()) && "/health".equals(request.getServletPath())) {
                filterChain.doFilter(request, response);
                return;
            }
            SourceAddressKey throttleKey = SourceAddressKey.fromRequest(request, settings.trustProxy()).scoped("mcp");
            long throttledSeconds = throttle.checkRetryAfterSeconds(throttleKey);
            if (throttledSeconds > 0) {
                long updatedDelay = throttle.recordFailure(throttleKey);
                sendBareThrottled(response, Math.max(throttledSeconds, updatedDelay));
                return;
            }
            String presented = extractBearerToken(request);
            java.util.Optional<io.github.jaeseongs95.opermand.domain.id.OwnerId> caller = presented == null
                ? java.util.Optional.empty()
                : settings.authenticateMcpCaller(presented);
            if (caller.isEmpty()) {
                long delay = throttle.recordFailure(throttleKey);
                if (delay > 0) {
                    sendBareThrottled(response, delay);
                } else {
                    sendBareUnauthorized(response);
                }
                return;
            }
            throttle.recordSuccess(throttleKey);
            UsernamePasswordAuthenticationToken auth = UsernamePasswordAuthenticationToken.authenticated(
                caller.orElseThrow(),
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
