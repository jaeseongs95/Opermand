package io.github.jaeseongs95.opermand.web.security;

import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code GET /api/session} ({@code auth30: session-probe}) (stage 4 design B-4, S4-SE-14, review N15).
 * Uses {@code request.getSession(false)} exclusively so anonymous probes never create a session and never receive a CSRF token.
 */
@RestController
public class SessionProbeController {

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
        return new SessionProbeResponse(
            settings.authMode().wire(),
            true,
            settings.bridgeDisplayName(),
            settings.targetDisplayName(),
            settings.multiTarget(),
            csrfTokenValue
        );
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SessionProbeResponse(
        String mode,
        boolean authenticated,
        String bridgeDisplayName,
        String targetDisplayName,
        Boolean multiTarget,
        String csrfToken
    ) {
    }
}
