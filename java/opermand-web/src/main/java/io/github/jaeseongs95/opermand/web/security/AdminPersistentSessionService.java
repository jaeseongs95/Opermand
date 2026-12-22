package io.github.jaeseongs95.opermand.web.security;

import io.github.jaeseongs95.opermand.domain.auth.AdminAuthMode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;

import io.github.jaeseongs95.opermand.app.session.AdminSessionFamily;
import io.github.jaeseongs95.opermand.app.session.AdminSessionPolicy;
import io.github.jaeseongs95.opermand.app.session.AdminSessionRevocationReason;
import io.github.jaeseongs95.opermand.app.session.AdminSessionPruneService;
import io.github.jaeseongs95.opermand.app.session.AdminSessionStore;
import io.github.jaeseongs95.opermand.app.session.AdminSessionToken;
import io.github.jaeseongs95.opermand.domain.id.StreamDigest;

/**
 * Token-theft-resilient persistent administrator browser session manager:
 * <ul>
 *   <li>Issues 256-bit opaque {@code SecureRandom} tokens solely inside {@code HttpOnly; Secure; SameSite=Lax} {@code __Host-portal-admin} cookies.</li>
 *   <li>Stores only SHA-256 token digests and coarse client fingerprints in {@link AdminSessionStore}.</li>
 *   <li>Performs atomic single-use CAS rotation on every persistent cookie restore with a 5-second concurrent-tab grace window;
 *       replaying a rotated token or presenting a mismatched client fingerprint immediately revokes the entire session family.</li>
 *   <li>Enforces strict absolute expiration (default 24h, configurable 15m..30d) with immediate downward policy capping and zero retroactive extension.</li>
 * </ul>
 */
public class AdminPersistentSessionService {

    public static final String FAMILY_ID_ATTR = "opermand.session.familyId";
    public static final String REQ_ATTR_SESSION = "opermand.persistent.session";
    public static final String REQ_ATTR_CSRF_TOKEN = "opermand.persistent.csrfToken";

    static final Duration ROTATION_GRACE = Duration.ofSeconds(5);
    static final Duration LAST_SEEN_TOUCH_INTERVAL = Duration.ofSeconds(60);
    private static final int TOKEN_BYTES = 32;
    private static final int PRUNE_CADENCE = 64;
    private static final Pattern OPAQUE_TOKEN_SHAPE = Pattern.compile("^[A-Za-z0-9_-]{43}$");
    private static final Logger LOG = LoggerFactory.getLogger(AdminPersistentSessionService.class);

    private final WebSecuritySettings settings;
    private final AdminSessionStore store;
    private final Clock clock;
    private final AdminSessionPruneService pruneService;
    private final SecureRandom random = new SecureRandom();
    private final AtomicLong opsCounter = new AtomicLong();

    public AdminPersistentSessionService(
        WebSecuritySettings settings,
        AdminSessionStore store,
        Clock clock
    ) {
        this(settings, store, clock, null);
    }

    public AdminPersistentSessionService(
        WebSecuritySettings settings,
        AdminSessionStore store,
        Clock clock,
        AdminSessionPruneService pruneService
    ) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.store = Objects.requireNonNull(store, "store");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.pruneService = pruneService;
    }

    /** Returns the active configurable policy (DB override when saved, otherwise configured default TTL in minutes). */
    public AdminSessionPolicy currentPolicy() {
        Instant now = truncatedNow();
        int configuredDefaultMinutes = configuredDefaultTtlMinutes();
        return store.readPolicy().orElseGet(() -> new AdminSessionPolicy(
            configuredDefaultMinutes,
            "system",
            now
        ));
    }

    /** Updates configurable expiration policy ({@code 15..43200} minutes) and persists across restarts. */
    public AdminSessionPolicy updatePolicy(int ttlMinutes, String updatedBy) {
        AdminSessionPolicy.validateTtlMinutes(ttlMinutes);
        AdminSessionPolicy saved = store.savePolicy(ttlMinutes, updatedBy, truncatedNow());
        LOG.info("Updated admin session policy ttlMinutes={} by={}", ttlMinutes, updatedBy);
        return saved;
    }

    /** Issues a fresh session family + opaque 256-bit rotating token cookie after interactive authentication. */
    public AdminSessionFamily issueSession(
        HttpServletRequest request,
        HttpServletResponse response,
        String principalSubject,
        AdminAuthMode mode,
        Instant authTime
    ) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(response, "response");
        Objects.requireNonNull(principalSubject, "principalSubject");
        Objects.requireNonNull(mode, "mode");

        // Defense against session fixation: revoke any stale persistent cookie attached to the login request.
        if (extractCookie(request) instanceof CookieExtraction.Present(String staleValue)) {
            revokeLogoutToken(staleValue);
        }

        Instant now = truncatedNow();
        Instant effectiveAuth = authTime != null ? authTime.truncatedTo(ChronoUnit.SECONDS) : now;
        AdminSessionPolicy policy = currentPolicy();

        String familyId = UUID.randomUUID().toString();
        String rawToken = generateOpaqueToken();
        String tokenHash = sha256Hex(rawToken);
        String csrfToken = randomCsrfTokenHex();
        String clientFamily = ClientFingerprint.classify(request);
        String clientHash = sha256Hex(clientFamily);
        Instant expiresAt = now.plusSeconds(policy.ttlSeconds());

        AdminSessionFamily family = new AdminSessionFamily(
            familyId,
            principalSubject,
            mode.wire(),
            settings.ownerConfigFingerprint(),
            csrfToken,
            clientFamily,
            clientHash,
            now,
            now,
            effectiveAuth,
            expiresAt,
            null,
            null
        );
        store.insertFamily(family);
        store.insertToken(new AdminSessionToken(tokenHash, familyId, now, null));
        maybePruneExpired(now);

        HttpSession session = request.getSession(false);
        if (session != null) {
            session.setAttribute(FAMILY_ID_ATTR, familyId);
        }
        attachRequestAttributes(request, family);
        writeAuthCookie(response, rawToken, policy.ttlSeconds());
        return family;
    }

    /** Validates active HttpSession family OR restores/rotates session from {@code __Host-portal-admin} cookie. */
    public AuthOutcome authenticate(HttpServletRequest request, HttpServletResponse response) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(response, "response");

        Instant now = truncatedNow();
        AdminSessionPolicy policy = currentPolicy();
        String clientFamily = ClientFingerprint.classify(request);
        String presentedClientHash = sha256Hex(clientFamily);

        HttpSession httpSession = request.getSession(false);
        Object rawFamId = httpSession != null ? httpSession.getAttribute(FAMILY_ID_ATTR) : null;
        String sessionFamilyId = rawFamId instanceof String s && !s.isBlank() ? s : null;

        CookieExtraction extracted = extractCookie(request);
        if (extracted instanceof CookieExtraction.Absent) {
            if (sessionFamilyId != null) {
                clearSessionCookie(response);
                return AuthOutcome.INVALID;
            }
            return AuthOutcome.ABSENT;
        }
        if (extracted instanceof CookieExtraction.Ambiguous) {
            clearSessionCookie(response);
            return AuthOutcome.INVALID;
        }
        String rawToken = ((CookieExtraction.Present) extracted).value();
        if (!OPAQUE_TOKEN_SHAPE.matcher(rawToken).matches()) {
            clearSessionCookie(response);
            return AuthOutcome.INVALID;
        }

        String tokenHash = sha256Hex(rawToken);
        AdminSessionToken token = store.findToken(tokenHash).orElse(null);
        if (token == null) {
            clearSessionCookie(response);
            return AuthOutcome.INVALID;
        }
        AdminSessionFamily family = store.findFamily(token.familyId()).orElse(null);
        if (!checkEligibleOrRevoke(family, policy, now)) {
            clearSessionCookie(response);
            return AuthOutcome.INVALID;
        }
        if (!constantTimeHexEquals(family.clientHash(), presentedClientHash)) {
            revokeCompromisedFamily(family, AdminSessionRevocationReason.CLIENT_MISMATCH, now);
            clearSessionCookie(response);
            return AuthOutcome.COMPROMISED;
        }
        if (sessionFamilyId != null && !sessionFamilyId.equals(family.familyId())) {
            clearSessionCookie(response);
            return AuthOutcome.INVALID;
        }

        if (token.rotatedAt() != null) {
            if (!now.isAfter(token.rotatedAt().plus(ROTATION_GRACE))) {
                AdminSessionFamily touched = touchIfStale(family, now);
                if (touched == null) {
                    clearSessionCookie(response);
                    return AuthOutcome.INVALID;
                }
                attachRequestAttributes(request, touched);
                return new AuthOutcome.Authenticated(touched, false);
            }
            revokeCompromisedFamily(family, AdminSessionRevocationReason.REUSE_DETECTED, now);
            clearSessionCookie(response);
            return AuthOutcome.COMPROMISED;
        }

        if (sessionFamilyId != null) {
            AdminSessionFamily touched = touchIfStale(family, now);
            if (touched == null) {
                clearSessionCookie(response);
                return AuthOutcome.INVALID;
            }
            attachRequestAttributes(request, touched);
            return new AuthOutcome.Authenticated(touched, false);
        }

        boolean wonCas = store.markTokenRotated(tokenHash, now);
        if (!wonCas) {
            AdminSessionFamily latestFamily = store.findFamily(family.familyId()).orElse(null);
            if (!checkEligibleOrRevoke(latestFamily, policy, now)) {
                clearSessionCookie(response);
                return AuthOutcome.INVALID;
            }
            AdminSessionToken refreshedToken = store.findToken(tokenHash).orElse(null);
            if (refreshedToken != null && refreshedToken.rotatedAt() != null && !now.isAfter(refreshedToken.rotatedAt().plus(ROTATION_GRACE))) {
                AdminSessionFamily touched = touchIfStale(latestFamily, now);
                if (touched == null) {
                    clearSessionCookie(response);
                    return AuthOutcome.INVALID;
                }
                attachRequestAttributes(request, touched);
                return new AuthOutcome.Authenticated(touched, false);
            }
            revokeCompromisedFamily(latestFamily, AdminSessionRevocationReason.REUSE_DETECTED, now);
            clearSessionCookie(response);
            return AuthOutcome.COMPROMISED;
        }

        if (!store.touchFamily(family.familyId(), now)) {
            clearSessionCookie(response);
            return AuthOutcome.INVALID;
        }
        String nextRawToken = generateOpaqueToken();
        String nextTokenHash = sha256Hex(nextRawToken);
        store.insertToken(new AdminSessionToken(nextTokenHash, family.familyId(), now, null));
        AdminSessionFamily updated = family.withLastSeenAt(now);
        Instant effectiveExp = updated.effectiveExpiresAt(policy.ttlMinutes());
        long remainingSeconds = Math.max(1L, Duration.between(now, effectiveExp).toSeconds());
        writeAuthCookie(response, nextRawToken, remainingSeconds);
        attachRequestAttributes(request, updated);
        return new AuthOutcome.Authenticated(updated, true);
    }

    private AdminSessionFamily touchIfStale(AdminSessionFamily family, Instant now) {
        if (!now.isBefore(family.lastSeenAt().plus(LAST_SEEN_TOUCH_INTERVAL))) {
            if (!store.touchFamily(family.familyId(), now)) {
                return null;
            }
            return family.withLastSeenAt(now);
        }
        return family;
    }

    /** Re-queries the backing store to ensure an already-authenticated session family has not been revoked or expired mid-request. */
    public boolean isFamilyStillActive(AdminSessionFamily session) {
        if (session == null) {
            return false;
        }
        AdminSessionFamily live = store.findFamily(session.familyId()).orElse(null);
        return live != null && isFamilyEligible(live, currentPolicy(), truncatedNow());
    }

    private boolean checkEligibleOrRevoke(AdminSessionFamily family, AdminSessionPolicy policy, Instant now) {
        if (family == null || family.isRevoked()) {
            return false;
        }
        if (hasConfigOrModeMismatch(family)) {
            store.revokeFamily(family.familyId(), now, AdminSessionRevocationReason.CONFIG_CHANGED);
            return false;
        }
        if (!now.isBefore(family.effectiveExpiresAt(policy.ttlMinutes()))) {
            store.revokeFamily(family.familyId(), now, AdminSessionRevocationReason.EXPIRED);
            return false;
        }
        return true;
    }

    private boolean hasConfigOrModeMismatch(AdminSessionFamily family) {
        return !constantTimeHexEquals(family.configFingerprint(), settings.ownerConfigFingerprint())
            || !settings.authMode().wire().equals(family.authMode());
    }

    private boolean isFamilyEligible(AdminSessionFamily family, AdminSessionPolicy policy, Instant now) {
        if (family.isRevoked() || hasConfigOrModeMismatch(family)) {
            return false;
        }
        Instant effectiveExp = family.effectiveExpiresAt(policy.ttlMinutes());
        return now.isBefore(effectiveExp);
    }

    private void revokeCompromisedFamily(AdminSessionFamily family, AdminSessionRevocationReason reason, Instant now) {
        boolean newlyRevoked = store.revokeFamily(family.familyId(), now, reason);
        if (newlyRevoked) {
            LOG.warn("Revoked compromised admin session family {} reason={}", family.shortId(), reason.wire());
        }
    }

    /** Revokes the session family bound to the current request (if any) and clears the browser cookie. */
    public void revokeCurrentSession(HttpServletRequest request, HttpServletResponse response) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(response, "response");
        Instant now = truncatedNow();
        AdminSessionFamily attr = currentRecord(request).orElse(null);
        if (attr != null) {
            store.revokeFamily(attr.familyId(), now, AdminSessionRevocationReason.LOGOUT);
        } else {
            HttpSession session = request.getSession(false);
            Object rawFamId = session != null ? session.getAttribute(FAMILY_ID_ATTR) : null;
            if (rawFamId instanceof String famId && !famId.isBlank()) {
                store.revokeFamily(famId, now, AdminSessionRevocationReason.LOGOUT);
            } else if (extractCookie(request) instanceof CookieExtraction.Present(String presentValue)) {
                revokeLogoutToken(presentValue);
            }
        }
        clearAllSessionCookies(response);
    }

    /** Revokes one specific session family by ID (e.g., from the active sessions table). */
    public boolean revokeFamily(String familyId, String actor) {
        if (familyId == null || familyId.isBlank()) {
            return false;
        }
        Instant now = truncatedNow();
        boolean revoked = store.revokeFamily(familyId.trim(), now, AdminSessionRevocationReason.REVOKED);
        if (revoked) {
            String shortId = familyId.trim().length() >= 8 ? familyId.trim().substring(0, 8) : familyId.trim();
            LOG.info("Revoked admin session family {} by={}", shortId, actor);
        }
        return revoked;
    }

    /** Revokes ALL active admin sessions across all devices/browsers (including caller) and clears cookies. */
    public int revokeAll(HttpServletRequest request, HttpServletResponse response, String actor) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(response, "response");
        Instant now = truncatedNow();
        int count = store.revokeAllLive(now, AdminSessionRevocationReason.REVOKED_ALL);
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.invalidate();
        }
        clearAllSessionCookies(response);
        LOG.info("Revoked all live admin sessions count={} by={}", count, actor);
        return count;
    }

    /** Returns policy + active unrevoked, unexpired sessions for UI administration. */
    public SessionsOverview overview(String currentFamilyId) {
        Instant now = truncatedNow();
        AdminSessionPolicy policy = currentPolicy();
        List<ActiveSessionView> active = store.findLiveFamilies(now).stream()
            .filter(f -> isFamilyEligible(f, policy, now))
            .map(f -> new ActiveSessionView(
                f.familyId(),
                f.shortId(),
                f.authMode(),
                f.clientFamily(),
                f.createdAt(),
                f.lastSeenAt(),
                f.effectiveExpiresAt(policy.ttlMinutes()),
                currentFamilyId != null && currentFamilyId.equals(f.familyId())
            ))
            .toList();
        return new SessionsOverview(policy, active);
    }

    /** Refreshes step-up {@code authTime} for the current session family in DB and request attributes. */
    public Optional<AdminSessionFamily> refreshStepUp(HttpServletRequest request, HttpServletResponse response) {
        Objects.requireNonNull(request, "request");
        AdminSessionFamily rec = currentRecord(request).orElse(null);
        if (rec == null) {
            HttpSession session = request.getSession(false);
            Object rawFamId = session != null ? session.getAttribute(FAMILY_ID_ATTR) : null;
            if (rawFamId instanceof String famId && !famId.isBlank()) {
                rec = store.findFamily(famId).orElse(null);
            }
        }
        Instant now = truncatedNow();
        AdminSessionFamily latest = rec != null ? store.findFamily(rec.familyId()).orElse(null) : null;
        if (!checkEligibleOrRevoke(latest, currentPolicy(), now) || !store.updateAuthTime(latest.familyId(), now, now)) {
            if (response != null) {
                clearSessionCookie(response);
            }
            return Optional.empty();
        }
        AdminSessionFamily updated = latest.withAuthTime(now, now);
        attachRequestAttributes(request, updated);
        return Optional.of(updated);
    }

    public Instant effectiveExpiresAt(AdminSessionFamily family) {
        Objects.requireNonNull(family, "family");
        return family.effectiveExpiresAt(currentPolicy().ttlMinutes());
    }

    public boolean isStepUpFresh(AdminSessionFamily family, Duration window) {
        Objects.requireNonNull(family, "family");
        Objects.requireNonNull(window, "window");
        if (window.isZero()) {
            return true;
        }
        return !Duration.between(family.authTime(), clock.instant()).minus(window).isPositive();
    }

    public void clearSessionCookie(HttpServletResponse response) {
        clearHostCookie(response, BrowserSessionAdapter.COOKIE_NAME);
    }

    /** Emits deletion headers for both {@code __Host-portal-admin} and {@code __Host-portal-preauth} cookies with {@code Secure}. */
    public void clearAllSessionCookies(HttpServletResponse response) {
        clearHostCookie(response, BrowserSessionAdapter.COOKIE_NAME);
        clearHostCookie(response, BrowserSessionAdapter.PREAUTH_COOKIE_NAME);
    }

    private static void clearHostCookie(HttpServletResponse response, String cookieName) {
        ResponseCookie cleared = ResponseCookie.from(cookieName, "")
            .httpOnly(true)
            .secure(true)
            .sameSite("Lax")
            .path("/")
            .maxAge(0)
            .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cleared.toString());
    }

    public static Optional<AdminSessionFamily> currentRecord(HttpServletRequest request) {
        Object attr = request.getAttribute(REQ_ATTR_SESSION);
        return attr instanceof AdminSessionFamily rec ? Optional.of(rec) : Optional.empty();
    }

    public static Optional<String> currentCsrfToken(HttpServletRequest request) {
        Object attr = request.getAttribute(REQ_ATTR_CSRF_TOKEN);
        return attr instanceof String s && !s.isBlank() ? Optional.of(s) : Optional.empty();
    }

    public static boolean hasSessionCookie(HttpServletRequest request) {
        return request != null && extractCookie(request) instanceof CookieExtraction.Present;
    }

    private void revokeLogoutToken(String rawToken) {
        if (rawToken == null || !OPAQUE_TOKEN_SHAPE.matcher(rawToken).matches()) {
            return;
        }
        String hash = sha256Hex(rawToken);
        store.findToken(hash).ifPresent(tok -> store.revokeFamily(tok.familyId(), truncatedNow(), AdminSessionRevocationReason.LOGOUT));
    }

    private void writeAuthCookie(HttpServletResponse response, String rawToken, long maxAgeSeconds) {
        ResponseCookie cookie = ResponseCookie.from(BrowserSessionAdapter.COOKIE_NAME, rawToken)
            .httpOnly(true)
            .secure(true)
            .sameSite("Lax")
            .path("/")
            .maxAge(Math.max(1L, maxAgeSeconds))
            .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    private void attachRequestAttributes(HttpServletRequest request, AdminSessionFamily family) {
        request.setAttribute(REQ_ATTR_SESSION, family);
        request.setAttribute(REQ_ATTR_CSRF_TOKEN, family.csrfToken());
    }

    private void maybePruneExpired(Instant now) {
        if ((opsCounter.incrementAndGet() % PRUNE_CADENCE) == 0L) {
            if (pruneService != null) {
                pruneService.pruneExpired(now);
            } else {
                store.pruneExpired(now);
            }
        }
    }

    private int configuredDefaultTtlMinutes() {
        long seconds = settings.adminSessionMaxLifetime().toSeconds();
        long minutes = Math.clamp(seconds / 60L, AdminSessionPolicy.MIN_TTL_MINUTES, AdminSessionPolicy.MAX_TTL_MINUTES);
        return (int) minutes;
    }

    private Instant truncatedNow() {
        return clock.instant().truncatedTo(ChronoUnit.SECONDS);
    }

    private String generateOpaqueToken() {
        byte[] bytes = new byte[TOKEN_BYTES];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private String randomCsrfTokenHex() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private static String sha256Hex(String input) {
        return StreamDigest.sha256().update(input.getBytes(StandardCharsets.UTF_8)).finishSha256().hex();
    }

    private static boolean constantTimeHexEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.US_ASCII), b.getBytes(StandardCharsets.US_ASCII));
    }

    private static CookieExtraction extractCookie(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null || cookies.length == 0) {
            return CookieExtraction.ABSENT;
        }
        String found = null;
        for (Cookie c : cookies) {
            if (BrowserSessionAdapter.COOKIE_NAME.equals(c.getName())) {
                if (found != null) {
                    return CookieExtraction.AMBIGUOUS;
                }
                String value = c.getValue();
                if (value == null || value.isBlank()) {
                    return CookieExtraction.AMBIGUOUS;
                }
                found = value;
            }
        }
        return found != null ? new CookieExtraction.Present(found) : CookieExtraction.ABSENT;
    }

    public record ActiveSessionView(
        String familyId,
        String shortId,
        String authMode,
        String clientFamily,
        Instant createdAt,
        Instant lastSeenAt,
        Instant effectiveExpiresAt,
        boolean current
    ) {
    }

    public record SessionsOverview(
        AdminSessionPolicy policy,
        List<ActiveSessionView> activeSessions
    ) {
    }

    public sealed interface AuthOutcome permits AuthOutcome.Absent, AuthOutcome.Invalid, AuthOutcome.Compromised, AuthOutcome.Authenticated {
        AuthOutcome ABSENT = new Absent();
        AuthOutcome INVALID = new Invalid();
        AuthOutcome COMPROMISED = new Compromised();

        record Absent() implements AuthOutcome {
        }

        record Invalid() implements AuthOutcome {
        }

        record Compromised() implements AuthOutcome {
        }

        record Authenticated(AdminSessionFamily family, boolean cookieRotated) implements AuthOutcome {
        }
    }

    private sealed interface CookieExtraction permits CookieExtraction.Absent, CookieExtraction.Ambiguous, CookieExtraction.Present {
        CookieExtraction ABSENT = new Absent();
        CookieExtraction AMBIGUOUS = new Ambiguous();

        record Absent() implements CookieExtraction {
        }

        record Ambiguous() implements CookieExtraction {
        }

        record Present(String value) implements CookieExtraction {
        }
    }
}
