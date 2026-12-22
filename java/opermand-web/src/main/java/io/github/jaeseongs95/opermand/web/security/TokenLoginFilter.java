package io.github.jaeseongs95.opermand.web.security;

import io.github.jaeseongs95.opermand.domain.auth.AdminAuthMode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.CharacterCodingException;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.jspecify.annotations.NonNull;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Handles {@code POST /login/token} in {@link AdminAuthMode#TOKEN} mode.
 * Exempt from CSRF because no session exists yet; enforces {@code Origin == BRIDGE_ADMIN_ORIGIN}, per-source throttling,
 * constant-time comparison against {@code BRIDGE_ADMIN_TOKEN}, session fixation rotation, and streak refusal auditing.
 */
public class TokenLoginFilter extends OncePerRequestFilter {

    public static final String LOGIN_PATH = "/login/token";
    private static final int MAX_LOGIN_BODY_BYTES = 4_096;
    private static final int MAX_LOGIN_TOKEN_LENGTH = 2_048;

    private final WebSecuritySettings settings;
    private final AdminRequestPolicy requestPolicy;
    private final LoginThrottle loginThrottle;
    private final LoginRefusalRecorder refusalRecorder;
    private final PreAuthSessionGuard preAuthSessionGuard;
    private final BrowserSessionAdapter sessionAdapter;
    private final SecurityRefusal securityRefusal;
    private final AdminPersistentSessionService persistentSessionService;
    private final HttpSessionSecurityContextRepository securityContextRepository = new HttpSessionSecurityContextRepository();

    public TokenLoginFilter(
        WebSecuritySettings settings,
        AdminRequestPolicy requestPolicy,
        LoginThrottle loginThrottle,
        LoginRefusalRecorder refusalRecorder,
        PreAuthSessionGuard preAuthSessionGuard,
        BrowserSessionAdapter sessionAdapter,
        SecurityRefusal securityRefusal
    ) {
        this(settings, requestPolicy, loginThrottle, refusalRecorder, preAuthSessionGuard, sessionAdapter, securityRefusal, null);
    }

    public TokenLoginFilter(
        WebSecuritySettings settings,
        AdminRequestPolicy requestPolicy,
        LoginThrottle loginThrottle,
        LoginRefusalRecorder refusalRecorder,
        PreAuthSessionGuard preAuthSessionGuard,
        BrowserSessionAdapter sessionAdapter,
        SecurityRefusal securityRefusal,
        AdminPersistentSessionService persistentSessionService
    ) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.requestPolicy = Objects.requireNonNull(requestPolicy, "requestPolicy");
        this.loginThrottle = Objects.requireNonNull(loginThrottle, "loginThrottle");
        this.refusalRecorder = Objects.requireNonNull(refusalRecorder, "refusalRecorder");
        this.preAuthSessionGuard = Objects.requireNonNull(preAuthSessionGuard, "preAuthSessionGuard");
        this.sessionAdapter = Objects.requireNonNull(sessionAdapter, "sessionAdapter");
        this.securityRefusal = Objects.requireNonNull(securityRefusal, "securityRefusal");
        this.persistentSessionService = persistentSessionService;
    }

    @Override
    protected void doFilterInternal(@NonNull HttpServletRequest request, @NonNull HttpServletResponse response, @NonNull FilterChain filterChain)
        throws ServletException, IOException {
        if (!isTokenLoginRequest(request)) {
            filterChain.doFilter(request, response);
            return;
        }
        requestPolicy.applyStandardHeaders(response);
        if (!requestPolicy.hasMatchingRequiredOrigin(request)) {
            securityRefusal.write(response, WebLayerErrorCode.ORIGIN_REJECTED);
            return;
        }
        SourceAddressKey source = SourceAddressKey.fromRequest(request, settings.trustProxy());
        SourceAddressKey throttleKey = source.scoped("login");
        long throttledSeconds = loginThrottle.checkRetryAfterSeconds(throttleKey);
        if (throttledSeconds > 0) {
            refusalRecorder.recordTokenMismatch(source);
            long updatedDelay = loginThrottle.recordFailure(throttleKey);
            securityRefusal.write(response, WebLayerErrorCode.LOGIN_THROTTLED, Math.max(throttledSeconds, updatedDelay));
            return;
        }
        String query = request.getQueryString();
        if (query != null && !query.isEmpty()) {
            recordFailureAndReject(response, source, throttleKey);
            return;
        }
        if (!AdminRequestPolicy.hasAllowedContentEncoding(request)
            || !AdminRequestPolicy.hasMediaType(request, MediaType.APPLICATION_FORM_URLENCODED_VALUE, false)) {
            recordFailureAndReject(response, source, throttleKey);
            return;
        }
        String presentedToken;
        try {
            presentedToken = readLoginToken(request);
        } catch (IllegalArgumentException | McpSecurityConfiguration.MalformedFormBodyException | IOException ex) {
            recordFailureAndReject(response, source, throttleKey);
            return;
        }
        if (settings.matchesAdminToken(presentedToken)) {
            HttpSession existing = request.getSession(false);
            String previousId = existing != null ? existing.getId() : null;
            HttpSession session = request.getSession(true);
            request.changeSessionId();
            preAuthSessionGuard.promoteToAuthenticated(session, previousId);
            sessionAdapter.markAuthenticated(session);

            UsernamePasswordAuthenticationToken auth = UsernamePasswordAuthenticationToken.authenticated(
                new AdminPrincipal.OwnerSession("token-owner"),
                null,
                List.of(new SimpleGrantedAuthority(BearerTokenAuthenticationProvider.ROLE_OWNER))
            );
            SecurityContext context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(auth);
            SecurityContextHolder.setContext(context);
            securityContextRepository.saveContext(context, request, response);
            if (persistentSessionService != null) {
                persistentSessionService.issueSession(request, response, "token-owner", AdminAuthMode.TOKEN, null);
            }

            loginThrottle.recordSuccess(throttleKey);
            refusalRecorder.recordLoginSuccess(source);
            response.setStatus(HttpServletResponse.SC_FOUND);
            response.setHeader(HttpHeaders.LOCATION, "/");
            return;
        }

        recordFailureAndReject(response, source, throttleKey);
    }

    private void recordFailureAndReject(HttpServletResponse response, SourceAddressKey source, SourceAddressKey throttleKey) throws IOException {
        refusalRecorder.recordTokenMismatch(source);
        long retryAfter = loginThrottle.recordFailure(throttleKey);
        if (retryAfter > 0) {
            securityRefusal.write(response, WebLayerErrorCode.LOGIN_THROTTLED, retryAfter);
        } else {
            securityRefusal.write(response, WebLayerErrorCode.UNAUTHENTICATED);
        }
    }

    private static String readLoginToken(HttpServletRequest request) throws IOException {
        byte[] raw = readBoundedBody(request);
        if (raw.length > 0) {
            String decoded;
            try {
                decoded = AdminRequestPolicy.decodeUtf8Strict(raw);
            } catch (CharacterCodingException ex) {
                throw new IllegalArgumentException("Invalid UTF-8 in login form body", ex);
            }
            Map<String, List<String>> parsed = McpSecurityConfiguration.parseStrictQueryParameters(decoded);
            if (parsed.isEmpty()) {
                return null;
            }
            if (parsed.size() != 1 || !parsed.containsKey("token")) {
                throw new IllegalArgumentException("Unexpected login form parameters");
            }
            List<String> values = parsed.get("token");
            if (values == null || values.size() != 1 || values.getFirst().length() > MAX_LOGIN_TOKEN_LENGTH) {
                throw new IllegalArgumentException("Invalid token parameter");
            }
            return values.getFirst();
        }
        Map<String, String[]> params = request.getParameterMap();
        if (params == null || params.isEmpty()) {
            return null;
        }
        if (params.size() != 1 || !params.containsKey("token")) {
            throw new IllegalArgumentException("Unexpected login form parameters");
        }
        String[] values = params.get("token");
        if (values == null || values.length != 1 || values[0] == null || values[0].length() > MAX_LOGIN_TOKEN_LENGTH) {
            throw new IllegalArgumentException("Invalid token parameter");
        }
        return values[0];
    }

    private static byte[] readBoundedBody(HttpServletRequest request) throws IOException {
        long contentLength = request.getContentLengthLong();
        if (contentLength > MAX_LOGIN_BODY_BYTES) {
            throw new IllegalArgumentException("Login form body exceeds limit");
        }
        try (InputStream in = request.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(256);
            byte[] buf = new byte[512];
            int total = 0;
            int read;
            while ((read = in.read(buf)) >= 0) {
                total += read;
                if (total > MAX_LOGIN_BODY_BYTES) {
                    throw new IllegalArgumentException("Login form body exceeds limit");
                }
                out.write(buf, 0, read);
            }
            return out.toByteArray();
        }
    }

    private static boolean isTokenLoginRequest(HttpServletRequest request) {
        return "POST".equalsIgnoreCase(request.getMethod()) && LOGIN_PATH.equals(request.getServletPath());
    }
}
