package io.github.jaeseongs95.opermand.web.security;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

import jakarta.servlet.http.HttpSession;
import org.springframework.stereotype.Component;

/**
 * Enforces the 3.0.0 browser session lifecycle on the servlet container's in-memory {@link HttpSession}
 * (stage 4 design B-4, S4-SE-10, S4-SE-11): cookie {@code __Host-portal-admin} ({@code Secure}, {@code HttpOnly},
 * {@code SameSite=Lax}, {@code Path=/}), 30-minute idle timeout, and 12-hour absolute lifetime measured on the injected {@link Clock}.
 */
@Component
public class BrowserSessionAdapter {

    public static final String COOKIE_NAME = "__Host-portal-admin";
    public static final Duration IDLE_TIMEOUT = Duration.ofMinutes(30);
    public static final Duration ABSOLUTE_LIFETIME = Duration.ofHours(12);

    private static final String ATTR_CREATED_AT = "opermand.session.createdAt";
    private static final String ATTR_LAST_ACCESS_AT = "opermand.session.lastAccessAt";
    private static final String ATTR_AUTHENTICATED = "opermand.session.authenticated";

    private final Clock clock;

    public BrowserSessionAdapter(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** Stamps a newly authenticated browser session with creation and last-access timestamps and 30-minute idle timeout. */
    public void markAuthenticated(HttpSession session) {
        Objects.requireNonNull(session, "session");
        Instant now = clock.instant();
        session.setAttribute(ATTR_CREATED_AT, now);
        session.setAttribute(ATTR_LAST_ACCESS_AT, now);
        session.setAttribute(ATTR_AUTHENTICATED, Boolean.TRUE);
        session.setMaxInactiveInterval((int) IDLE_TIMEOUT.toSeconds());
    }

    /** Returns {@code true} if the session was stamped as authenticated by Opermand. */
    public boolean isAuthenticatedSession(HttpSession session) {
        return session != null && Boolean.TRUE.equals(session.getAttribute(ATTR_AUTHENTICATED));
    }

    /**
     * Evaluates whether an authenticated session has exceeded its 30-minute idle timeout or 12-hour absolute lifetime.
     * Touches {@code lastAccessAt} when still valid.
     */
    public boolean isExpired(HttpSession session) {
        Objects.requireNonNull(session, "session");
        if (!isAuthenticatedSession(session)) {
            return false;
        }
        Instant now = clock.instant();
        Object createdObj = session.getAttribute(ATTR_CREATED_AT);
        Object lastObj = session.getAttribute(ATTR_LAST_ACCESS_AT);
        if (!(createdObj instanceof Instant createdAt) || !(lastObj instanceof Instant lastAccessAt)) {
            return true;
        }
        if (Duration.between(createdAt, now).compareTo(ABSOLUTE_LIFETIME) >= 0) {
            return true;
        }
        if (Duration.between(lastAccessAt, now).compareTo(IDLE_TIMEOUT) >= 0) {
            return true;
        }
        session.setAttribute(ATTR_LAST_ACCESS_AT, now);
        return false;
    }
}
