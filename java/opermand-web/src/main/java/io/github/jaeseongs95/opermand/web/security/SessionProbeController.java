package io.github.jaeseongs95.opermand.web.security;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.json.JsonFactory;

/**
 * {@code GET /api/session} ({@code auth30: session-probe}) and {@code POST /api/session/reauth}
 * (step-up re-authentication for high-risk approvals).
 */
@RestController
public class SessionProbeController {

    private static final int MAX_REAUTH_BODY_BYTES = 4096;
    private static final JsonFactory JSON = new JsonFactory();

    private final WebSecuritySettings settings;
    private final BrowserSessionAdapter sessionAdapter;

    public SessionProbeController(WebSecuritySettings settings, BrowserSessionAdapter sessionAdapter) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.sessionAdapter = Objects.requireNonNull(sessionAdapter, "sessionAdapter");
    }

    @GetMapping("/api/session")
    public SessionProbeResponse probe(HttpServletRequest request, Authentication authentication) {
        HttpSession session = request.getSession(false);
        boolean validSession = session != null
            && sessionAdapter.isAuthenticatedSession(session)
            && !sessionAdapter.isExpired(session)
            && authentication != null
            && authentication.isAuthenticated();
        if (!validSession) {
            return new SessionProbeResponse(
                settings.authMode().wire(),
                false,
                settings.bridgeDisplayName(),
                settings.targetDisplayName(),
                null,
                null
            );
        }
        CsrfToken csrf = (CsrfToken) request.getAttribute(CsrfToken.class.getName());
        String csrfTokenValue = csrf != null ? csrf.getToken() : null;
        boolean stepUpFresh = sessionAdapter.isStepUpFresh(session, settings.stepUpWindow());
        long windowSeconds = settings.stepUpWindow().toSeconds();
        return new SessionProbeResponse(
            settings.authMode().wire(),
            true,
            settings.bridgeDisplayName(),
            settings.targetDisplayName(),
            settings.multiTarget(),
            csrfTokenValue,
            stepUpFresh,
            windowSeconds
        );
    }

    @PostMapping("/api/session/reauth")
    public ResponseEntity<Object> reauth(HttpServletRequest request, Authentication authentication) throws IOException {
        HttpSession session = request.getSession(false);
        boolean validSession = session != null
            && sessionAdapter.isAuthenticatedSession(session)
            && !sessionAdapter.isExpired(session)
            && authentication != null
            && authentication.isAuthenticated();
        if (!validSession) {
            return refusal(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        }
        if (settings.authMode() == AdminAuthMode.OIDC) {
            if (!sessionAdapter.isStepUpFresh(session, settings.stepUpWindow())) {
                return refusal(HttpStatus.FORBIDDEN, "OWNER_REAUTH_REQUIRED");
            }
            return ResponseEntity.ok(probe(request, authentication));
        }
        ParsedToken parsed = readPresentedToken(request);
        if (parsed instanceof ParsedToken.Error err) {
            return refusal(HttpStatus.BAD_REQUEST, err.code());
        }
        String presentedToken = ((ParsedToken.Found) parsed).token();
        if (!settings.matchesAdminToken(presentedToken)) {
            return refusal(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        }
        sessionAdapter.refreshStepUp(session);
        return ResponseEntity.ok(probe(request, authentication));
    }

    private static ResponseEntity<Object> refusal(HttpStatus status, String code) {
        ProblemDetail problem = ProblemDetail.forStatus(status);
        problem.setType(URI.create("urn:opermand:error:" + code));
        problem.setTitle(code);
        problem.setProperty("code", code);
        problem.setProperty("retryable", Boolean.FALSE);
        problem.setProperty("executionAttempted", Boolean.FALSE);
        return ResponseEntity.status(status)
            .contentType(MediaType.APPLICATION_PROBLEM_JSON)
            .body(problem);
    }

    private static ParsedToken readPresentedToken(HttpServletRequest request) throws IOException {
        String param = request.getParameter("token");
        if (param != null) {
            return new ParsedToken.Found(param);
        }
        byte[] bytes = readBoundedBody(request);
        if (bytes == null) {
            return new ParsedToken.Error("INVALID_OPERATION_INPUT");
        }
        if (bytes.length == 0) {
            return new ParsedToken.Found(null);
        }
        String body = new String(bytes, StandardCharsets.UTF_8);
        try (JsonParser parser = JSON.createParser(ObjectReadContext.empty(), body)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                return new ParsedToken.Error("INVALID_JSON");
            }
            String tokenValue = null;
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                String field = parser.currentName();
                JsonToken token = parser.nextToken();
                if ("token".equals(field)) {
                    if (token != JsonToken.VALUE_STRING) {
                        return new ParsedToken.Error("INVALID_OPERATION_INPUT");
                    }
                    tokenValue = parser.getString();
                } else {
                    return new ParsedToken.Error("INVALID_OPERATION_INPUT");
                }
            }
            return new ParsedToken.Found(tokenValue);
        } catch (JacksonException ex) {
            return new ParsedToken.Error("INVALID_JSON");
        }
    }

    private static byte[] readBoundedBody(HttpServletRequest request) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[512];
        try (InputStream in = request.getInputStream()) {
            int n;
            while ((n = in.read(buf)) != -1) {
                if (out.size() + n > MAX_REAUTH_BODY_BYTES) {
                    return null;
                }
                out.write(buf, 0, n);
            }
        }
        return out.toByteArray();
    }

    private sealed interface ParsedToken permits ParsedToken.Found, ParsedToken.Error {
        record Found(String token) implements ParsedToken { }
        record Error(String code) implements ParsedToken { }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SessionProbeResponse(
        String mode,
        boolean authenticated,
        String bridgeDisplayName,
        String targetDisplayName,
        Boolean multiTarget,
        String csrfToken,
        Boolean stepUpFresh,
        Long stepUpWindowSeconds
    ) {
        public SessionProbeResponse(
            String mode,
            boolean authenticated,
            String bridgeDisplayName,
            String targetDisplayName,
            Boolean multiTarget,
            String csrfToken
        ) {
            this(mode, authenticated, bridgeDisplayName, targetDisplayName, multiTarget, csrfToken, null, null);
        }
    }
}
