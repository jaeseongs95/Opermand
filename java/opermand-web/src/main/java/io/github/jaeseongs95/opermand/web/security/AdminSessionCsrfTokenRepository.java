package io.github.jaeseongs95.opermand.web.security;

import java.util.Objects;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.security.web.csrf.DefaultCsrfToken;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;

/**
 * Resolves the {@link CsrfToken} from the persistent session record when present (allowing CSRF checks to work
 * across browser closes and server restarts via the database-backed session family) and delegates to {@link HttpSessionCsrfTokenRepository}
 * for legacy/test {@code HttpSession} requests.
 */
public final class AdminSessionCsrfTokenRepository implements CsrfTokenRepository {

    private final HttpSessionCsrfTokenRepository delegate = new HttpSessionCsrfTokenRepository();

    public AdminSessionCsrfTokenRepository() {
        delegate.setHeaderName(AdminSecurityConfiguration.CSRF_HEADER_NAME);
    }

    @Override
    public @NonNull CsrfToken generateToken(@NonNull HttpServletRequest request) {
        Objects.requireNonNull(request, "request");
        return AdminPersistentSessionService.currentCsrfToken(request)
            .<CsrfToken>map(tok -> new DefaultCsrfToken(AdminSecurityConfiguration.CSRF_HEADER_NAME, "_csrf", tok))
            .orElseGet(() -> delegate.generateToken(request));
    }

    @Override
    public void saveToken(@Nullable CsrfToken token, @NonNull HttpServletRequest request, @NonNull HttpServletResponse response) {
        if (AdminPersistentSessionService.currentCsrfToken(request).isPresent()) {
            return;
        }
        delegate.saveToken(token, request, response);
    }

    @Override
    public @Nullable CsrfToken loadToken(@NonNull HttpServletRequest request) {
        Objects.requireNonNull(request, "request");
        return AdminPersistentSessionService.currentCsrfToken(request)
            .<CsrfToken>map(tok -> new DefaultCsrfToken(AdminSecurityConfiguration.CSRF_HEADER_NAME, "_csrf", tok))
            .orElseGet(() -> delegate.loadToken(request));
    }
}
