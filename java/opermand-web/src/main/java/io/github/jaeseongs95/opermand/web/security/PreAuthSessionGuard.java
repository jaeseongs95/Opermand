package io.github.jaeseongs95.opermand.web.security;

import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpSessionEvent;
import jakarta.servlet.http.HttpSessionListener;
import org.springframework.stereotype.Component;

/**
 * Bounds unauthenticated pre-authentication sessions (created during OIDC authorization starts) to protect memory
 * (stage 4 design B-4a, S4-SE-16). Caps concurrent pre-auth sessions at 256, shortens their max inactive interval
 * to 5 minutes, and promotes them to 30 minutes upon successful login.
 */
@Component
public class PreAuthSessionGuard implements HttpSessionListener {

    public static final int MAX_PRE_AUTH_SESSIONS = 256;
    public static final int PRE_AUTH_MAX_INACTIVE_SECONDS = 300;
    public static final int AUTHENTICATED_MAX_INACTIVE_SECONDS = 1800;
    private static final String PRE_AUTH_ATTRIBUTE = "opermand.session.preAuth";

    private final Set<String> preAuthSessionIds = ConcurrentHashMap.newKeySet();

    /** Returns the current number of active pre-authentication sessions. */
    public int activePreAuthCount() {
        return preAuthSessionIds.size();
    }

    /** Returns {@code true} if the pre-auth session ceiling has been reached. */
    public boolean isSaturated() {
        return preAuthSessionIds.size() >= MAX_PRE_AUTH_SESSIONS;
    }

    /**
     * Checks capacity and marks {@code session} as a pre-authentication session with a 5-minute inactive timeout.
     *
     * @return {@code true} if accepted, {@code false} if the 256-session ceiling is already reached
     */
    public synchronized boolean registerPreAuthSession(HttpSession session) {
        Objects.requireNonNull(session, "session");
        String id = session.getId();
        if (preAuthSessionIds.contains(id)) {
            session.setMaxInactiveInterval(PRE_AUTH_MAX_INACTIVE_SECONDS);
            return true;
        }
        if (preAuthSessionIds.size() >= MAX_PRE_AUTH_SESSIONS) {
            return false;
        }
        preAuthSessionIds.add(id);
        session.setAttribute(PRE_AUTH_ATTRIBUTE, Boolean.TRUE);
        session.setMaxInactiveInterval(PRE_AUTH_MAX_INACTIVE_SECONDS);
        return true;
    }

    /** Promotes a session after successful authentication, freeing its pre-auth slot and raising idle timeout to 30 minutes. */
    public synchronized void promoteToAuthenticated(HttpSession session, String previousSessionId) {
        Objects.requireNonNull(session, "session");
        if (previousSessionId != null) {
            preAuthSessionIds.remove(previousSessionId);
        }
        preAuthSessionIds.remove(session.getId());
        session.removeAttribute(PRE_AUTH_ATTRIBUTE);
        session.setMaxInactiveInterval(AUTHENTICATED_MAX_INACTIVE_SECONDS);
    }

    /** Removes a session from the pre-auth set when it is explicitly invalidated or destroyed. */
    public synchronized void release(String sessionId) {
        if (sessionId != null) {
            preAuthSessionIds.remove(sessionId);
        }
    }

    @Override
    public void sessionDestroyed(HttpSessionEvent se) {
        if (se != null && se.getSession() != null) {
            release(se.getSession().getId());
        }
    }
}
