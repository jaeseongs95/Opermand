package io.github.jaeseongs95.opermand.web.security;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

import jakarta.servlet.http.HttpSession;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import io.github.jaeseongs95.opermand.app.session.AdminSessionPolicy;
import io.github.jaeseongs95.opermand.app.session.AdminSessionStore;

/**
 * Enforces browser session lifecycle on {@code __Host-portal-admin} (and servlet pre-auth {@link HttpSession}):
 * {@code Secure}, {@code HttpOnly}, {@code SameSite=Lax}, {@code Path=/}, configurable idle timeout (default 30m)
 * and configurable absolute lifetime (default 12h) measured on the injected {@link Clock}.
 */
@Component
public class BrowserSessionAdapter {

    public static final String COOKIE_NAME = "__Host-portal-admin";
    public static final String PREAUTH_COOKIE_NAME = "__Host-portal-preauth";
    public static final Duration IDLE_TIMEOUT = Duration.ofMinutes(30);
    public static final Duration ABSOLUTE_LIFETIME = Duration.ofHours(12);

    private static final String ATTR_CREATED_AT = "opermand.session.createdAt";
    private static final String ATTR_LAST_ACCESS_AT = "opermand.session.lastAccessAt";
    private static final String ATTR_AUTHENTICATED = "opermand.session.authenticated";
    private static final String ATTR_AUTH_TIME = "opermand.session.authTime";

    private final Clock clock;
    private final WebSecuritySettings settings;
    private final AdminSessionStore sessionStore;

    public BrowserSessionAdapter(Clock clock) {
        this(clock, (WebSecuritySettings) null, (AdminSessionStore) null);
    }

    @Autowired
    public BrowserSessionAdapter(
        Clock clock,
        ObjectProvider<WebSecuritySettings> settingsProvider,
        ObjectProvider<AdminSessionStore> sessionStoreProvider
    ) {
        this(
            clock,
            settingsProvider != null ? settingsProvider.getIfAvailable() : null,
            sessionStoreProvider != null ? sessionStoreProvider.getIfAvailable() : null
        );
    }

    public BrowserSessionAdapter(Clock clock, WebSecuritySettings settings, AdminSessionStore sessionStore) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.settings = settings;
        this.sessionStore = sessionStore;
    }

    public Duration effectiveIdleTimeout() {
        return settings != null ? settings.adminSessionIdleTimeout() : IDLE_TIMEOUT;
    }

    public Duration effectiveMaxLifetime() {
        if (sessionStore != null) {
            AdminSessionPolicy policy = sessionStore.readPolicy().orElse(null);
            if (policy != null) {
                return Duration.ofSeconds(policy.ttlSeconds());
            }
        }
        return settings != null ? settings.adminSessionMaxLifetime() : ABSOLUTE_LIFETIME;
    }

    /** Stamps a newly authenticated browser session with creation and last-access timestamps and 30-minute idle timeout. */
    public void markAuthenticated(HttpSession session) {
        markAuthenticated(session, clock.instant());
    }

    /** Stamps a newly authenticated browser session recording an explicit authentication timestamp for step-up checks. */
    public void markAuthenticated(HttpSession session, Instant authTime) {
        Objects.requireNonNull(session, "session");
        Instant now = clock.instant();
        Instant effectiveAuthTime = authTime != null ? authTime : now;
        session.setAttribute(ATTR_CREATED_AT, now);
        session.setAttribute(ATTR_LAST_ACCESS_AT, now);
        session.setAttribute(ATTR_AUTH_TIME, effectiveAuthTime);
        session.setAttribute(ATTR_AUTHENTICATED, Boolean.TRUE);
        session.setMaxInactiveInterval((int) effectiveIdleTimeout().toSeconds());
    }

    /**
     * Stamps a freshly restored container {@link HttpSession} from a persistent rotating cookie, preserving the
     * family's original step-up {@code authTime} (never refreshing step-up freshness on restore).
     */
    public void markRestored(HttpSession session, Instant authTime) {
        Objects.requireNonNull(session, "session");
        Instant now = clock.instant();
        Instant effectiveAuthTime = authTime != null ? authTime : Instant.EPOCH;
        session.setAttribute(ATTR_CREATED_AT, now);
        session.setAttribute(ATTR_LAST_ACCESS_AT, now);
        session.setAttribute(ATTR_AUTH_TIME, effectiveAuthTime);
        session.setAttribute(ATTR_AUTHENTICATED, Boolean.TRUE);
        session.setMaxInactiveInterval((int) effectiveIdleTimeout().toSeconds());
    }

    /** Refreshes the step-up authentication timestamp after explicit owner re-verification. */
    public void refreshStepUp(HttpSession session) {
        Objects.requireNonNull(session, "session");
        Instant now = clock.instant();
        session.setAttribute(ATTR_AUTH_TIME, now);
        session.setAttribute(ATTR_LAST_ACCESS_AT, now);
    }

    /** Returns {@code true} if the session's last interactive authentication is within {@code window}. */
    public boolean isStepUpFresh(HttpSession session, Duration window) {
        Objects.requireNonNull(window, "window");
        if (!isAuthenticatedSession(session)) {
            return false;
        }
        Object raw = session.getAttribute(ATTR_AUTH_TIME);
        if (!(raw instanceof Instant authTime)) {
            return false;
        }
        return isStepUpFresh(authTime, window);
    }

    /** Returns {@code true} if {@code authTime} falls within {@code window} on the adapter's clock. */
    public boolean isStepUpFresh(Instant authTime, Duration window) {
        Objects.requireNonNull(window, "window");
        if (window.isZero()) {
            return true;
        }
        if (authTime == null) {
            return false;
        }
        Instant now = clock.instant();
        return !Duration.between(authTime, now).minus(window).isPositive();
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
        if (Duration.between(createdAt, now).compareTo(effectiveMaxLifetime()) >= 0) {
            return true;
        }
        if (Duration.between(lastAccessAt, now).compareTo(effectiveIdleTimeout()) >= 0) {
            return true;
        }
        session.setAttribute(ATTR_LAST_ACCESS_AT, now);
        return false;
    }

    /** Returns {@code createdAt} of an authenticated servlet session if available. */
    public Instant createdAt(HttpSession session) {
        if (!isAuthenticatedSession(session)) {
            return null;
        }
        return session.getAttribute(ATTR_CREATED_AT) instanceof Instant createdAt ? createdAt : null;
    }

    /** Returns the current instant from the adapter's injected clock. */
    public Instant now() {
        return clock.instant();
    }

    /** Returns effective expiration timestamp of an authenticated servlet session if available. */
    public Instant expiresAt(HttpSession session) {
        if (!isAuthenticatedSession(session)) {
            return null;
        }
        if (!(session.getAttribute(ATTR_CREATED_AT) instanceof Instant createdAt)
            || !(session.getAttribute(ATTR_LAST_ACCESS_AT) instanceof Instant lastAccessAt)) {
            return null;
        }
        Instant absExp = createdAt.plus(effectiveMaxLifetime());
        Instant idleExp = lastAccessAt.plus(effectiveIdleTimeout());
        return idleExp.isBefore(absExp) ? idleExp : absExp;
    }
}
