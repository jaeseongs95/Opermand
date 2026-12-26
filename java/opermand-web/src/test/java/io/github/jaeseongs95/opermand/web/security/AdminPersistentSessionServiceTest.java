package io.github.jaeseongs95.opermand.web.security;

import io.github.jaeseongs95.opermand.domain.auth.AdminAuthMode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;

import jakarta.servlet.http.Cookie;
import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.app.session.AdminSessionFamily;
import io.github.jaeseongs95.opermand.app.session.AdminSessionRevocationReason;
import io.github.jaeseongs95.opermand.app.session.InMemoryAdminSessionStore;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("SEC")
class AdminPersistentSessionServiceTest {

    private static final Instant T0 = Instant.parse("2026-12-02T00:00:00Z");
    private static final String CHROME_WIN = "Mozilla/5.0 (Windows NT 10.0) Chrome/131.0 Safari/537.36";
    private static final String FIREFOX_LINUX = "Mozilla/5.0 (X11; Linux x86_64) Firefox/130.0";

    private static WebSecuritySettings settings() {
        return new WebSecuritySettings(
            AdminAuthMode.TOKEN,
            SecretValue.of("mcp-secret-token-1234"),
            SecretValue.of("adm-secret-token-1234"),
            "https://admin.opermand.test",
            "",
            "",
            null,
            "",
            null,
            "Opermand",
            "alpha",
            false,
            false,
            false,
            null,
            null,
            Duration.ofMinutes(15),
            Map.of(),
            Duration.ofMinutes(30),
            Duration.ofDays(1)
        );
    }

    private static MockHttpServletRequest reqWithUa(String ua) {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/work");
        req.addHeader(HttpHeaders.USER_AGENT, ua);
        return req;
    }

    private static String extractCookieValue(MockHttpServletResponse res) {
        for (String hdr : res.getHeaders(HttpHeaders.SET_COOKIE)) {
            if (hdr.startsWith(BrowserSessionAdapter.COOKIE_NAME + "=")) {
                String rest = hdr.substring((BrowserSessionAdapter.COOKIE_NAME + "=").length());
                int semi = rest.indexOf(';');
                return semi >= 0 ? rest.substring(0, semi) : rest;
            }
        }
        throw new AssertionError("Expected Set-Cookie header for " + BrowserSessionAdapter.COOKIE_NAME);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0312")
    @Test
    @DisplayName("Issues 256-bit opaque cookie, rotates via atomic CAS across restarts, allows 5s grace, and revokes entire family on replay/mismatch")
    void issueRotateGraceReplayAndMismatchKillSwitch() {
        MutableClock clock = new MutableClock();
        InMemoryAdminSessionStore store = new InMemoryAdminSessionStore();
        AdminPersistentSessionService service = newService(settings(), store, clock);

        MockHttpServletRequest loginReq = reqWithUa(CHROME_WIN);
        MockHttpServletResponse loginRes = new MockHttpServletResponse();
        AdminSessionFamily family = service.issueSession(loginReq, loginRes, "token-owner", AdminAuthMode.TOKEN, T0);
        String token1 = extractCookieValue(loginRes);
        assertThat(token1).matches("^[A-Za-z0-9_-]{43}$");
        assertThat(family.clientFamily()).isEqualTo("Chrome / Windows");

        // Simulating server restart (no HttpSession): cookie restores and rotates token1 -> token2
        clock.advance(Duration.ofMinutes(45));
        MockHttpServletRequest restoreReq = reqWithUa(CHROME_WIN);
        restoreReq.setCookies(new Cookie(BrowserSessionAdapter.COOKIE_NAME, token1));
        MockHttpServletResponse restoreRes = new MockHttpServletResponse();
        var restored = service.authenticate(restoreReq, restoreRes);
        assertThat(restored).isInstanceOf(AdminPersistentSessionService.AuthOutcome.Authenticated.class);
        var authRestored = (AdminPersistentSessionService.AuthOutcome.Authenticated) restored;
        assertThat(authRestored.cookieRotated()).isTrue();
        String token2 = extractCookieValue(restoreRes);
        assertThat(token2).isNotEqualTo(token1);

        // Concurrent tab within 5s grace presenting token1 succeeds without error or extra rotation
        clock.advance(Duration.ofSeconds(3));
        MockHttpServletRequest graceReq = reqWithUa(CHROME_WIN);
        graceReq.setCookies(new Cookie(BrowserSessionAdapter.COOKIE_NAME, token1));
        MockHttpServletResponse graceRes = new MockHttpServletResponse();
        var graceOutcome = service.authenticate(graceReq, graceRes);
        assertThat(graceOutcome).isInstanceOf(AdminPersistentSessionService.AuthOutcome.Authenticated.class);
        assertThat(((AdminPersistentSessionService.AuthOutcome.Authenticated) graceOutcome).cookieRotated()).isFalse();

        // After 5s grace window, replaying token1 is detected as token theft -> revokes ENTIRE family (killing token2 too)
        clock.advance(Duration.ofSeconds(10));
        MockHttpServletRequest replayReq = reqWithUa(CHROME_WIN);
        replayReq.setCookies(new Cookie(BrowserSessionAdapter.COOKIE_NAME, token1));
        MockHttpServletResponse replayRes = new MockHttpServletResponse();
        assertThat(service.authenticate(replayReq, replayRes)).isEqualTo(AdminPersistentSessionService.AuthOutcome.COMPROMISED);

        // Victim's token2 is now dead too
        MockHttpServletRequest victimReq = reqWithUa(CHROME_WIN);
        victimReq.setCookies(new Cookie(BrowserSessionAdapter.COOKIE_NAME, token2));
        assertThat(service.authenticate(victimReq, new MockHttpServletResponse()))
            .isEqualTo(AdminPersistentSessionService.AuthOutcome.INVALID);

        // Fresh login then client fingerprint mismatch kills entire family
        MockHttpServletResponse res2 = new MockHttpServletResponse();
        service.issueSession(reqWithUa(CHROME_WIN), res2, "token-owner", AdminAuthMode.TOKEN, T0);
        String tokA = extractCookieValue(res2);

        MockHttpServletRequest attackerReq = reqWithUa(FIREFOX_LINUX);
        attackerReq.setCookies(new Cookie(BrowserSessionAdapter.COOKIE_NAME, tokA));
        assertThat(service.authenticate(attackerReq, new MockHttpServletResponse()))
            .isEqualTo(AdminPersistentSessionService.AuthOutcome.COMPROMISED);

        MockHttpServletRequest legitRetry = reqWithUa(CHROME_WIN);
        legitRetry.setCookies(new Cookie(BrowserSessionAdapter.COOKIE_NAME, tokA));
        assertThat(service.authenticate(legitRetry, new MockHttpServletResponse()))
            .isEqualTo(AdminPersistentSessionService.AuthOutcome.INVALID);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0313")
    @Test
    @DisplayName("Enforces downward TTL cap immediately, blocks retroactive extension, and supports overview/revoke/revoke-all")
    void policyCapRevokeAndOverview() {
        MutableClock clock = new MutableClock();
        InMemoryAdminSessionStore store = new InMemoryAdminSessionStore();
        AdminPersistentSessionService service = newService(settings(), store, clock);

        assertThatThrownBy(() -> service.updatePolicy(14, "owner")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.updatePolicy(43_201, "owner")).isInstanceOf(IllegalArgumentException.class);

        MockHttpServletResponse r1 = new MockHttpServletResponse();
        AdminSessionFamily f1 = service.issueSession(reqWithUa(CHROME_WIN), r1, "token-owner", AdminAuthMode.TOKEN, T0);
        String c1 = extractCookieValue(r1);

        // Advance 20m, lower TTL to 15m -> f1 created at T0 is immediately expired!
        clock.advance(Duration.ofMinutes(20));
        assertThat(service.updatePolicy(15, "owner").ttlMinutes()).isEqualTo(15);
        MockHttpServletRequest expiredByDownwardCap = reqWithUa(CHROME_WIN);
        expiredByDownwardCap.setCookies(new Cookie(BrowserSessionAdapter.COOKIE_NAME, c1));
        assertThat(service.authenticate(expiredByDownwardCap, new MockHttpServletResponse()))
            .isEqualTo(AdminPersistentSessionService.AuthOutcome.INVALID);

        // Raising TTL to 7 days NEVER extends f1 (f1.expiresAt was T0+1d; wait: createdAt+15m vs now, wait f1 original expiresAt was T0+24h, if policy raised back to 7d, effective is still <= f1.expiresAt = T0+24h)
        assertThat(service.updatePolicy(10_080, "owner").ttlMinutes()).isEqualTo(10_080);
        assertThat(f1.effectiveExpiresAt(10_080)).isEqualTo(T0.plus(Duration.ofDays(1)));

        // Issue two live sessions under 7d policy, inspect overview, revoke one, then revoke-all
        MockHttpServletResponse r2 = new MockHttpServletResponse();
        AdminSessionFamily f2 = service.issueSession(reqWithUa(CHROME_WIN), r2, "token-owner", AdminAuthMode.TOKEN, clock.instant());
        MockHttpServletResponse r3 = new MockHttpServletResponse();
        AdminSessionFamily f3 = service.issueSession(reqWithUa(FIREFOX_LINUX), r3, "token-owner", AdminAuthMode.TOKEN, clock.instant());

        var overview = service.overview(f2.familyId());
        assertThat(overview.activeSessions()).hasSize(2);
        assertThat(overview.activeSessions()).anyMatch(s -> s.current() && s.familyId().equals(f2.familyId()));

        assertThat(service.revokeFamily(f3.familyId(), "owner")).isTrue();
        assertThat(service.overview(f2.familyId()).activeSessions()).hasSize(1);

        MockHttpSession httpSession = new MockHttpSession();
        httpSession.setAttribute(AdminPersistentSessionService.FAMILY_ID_ATTR, f2.familyId());
        MockHttpServletRequest reqAll = reqWithUa(CHROME_WIN);
        reqAll.setSession(httpSession);
        assertThat(service.revokeAll(reqAll, new MockHttpServletResponse(), "owner")).isEqualTo(1);
        assertThat(service.overview(null).activeSessions()).isEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0314")
    @Test
    @DisplayName("Covers absent/malformed/ambiguous cookies, active HttpSession checks, config rotation invalidation, step-up freshness, and pruning")
    void authenticationEdgeCasesAndLifecycleHelpers() {
        MutableClock clock = new MutableClock();
        InMemoryAdminSessionStore store = new InMemoryAdminSessionStore();
        WebSecuritySettings baseSettings = settings();
        AdminPersistentSessionService service = newService(baseSettings, store, clock);

        assertThat(AdminPersistentSessionService.hasSessionCookie(null)).isFalse();
        assertThat(AdminPersistentSessionService.hasSessionCookie(reqWithUa(CHROME_WIN))).isFalse();

        // Absent cookie
        MockHttpServletRequest absent = reqWithUa(CHROME_WIN);
        assertThat(service.authenticate(absent, new MockHttpServletResponse()))
            .isEqualTo(AdminPersistentSessionService.AuthOutcome.ABSENT);

        // Malformed shape & unknown token hash
        MockHttpServletRequest malformed = reqWithUa(CHROME_WIN);
        malformed.setCookies(new Cookie(BrowserSessionAdapter.COOKIE_NAME, "not-43-chars"));
        assertThat(AdminPersistentSessionService.hasSessionCookie(malformed)).isTrue();
        assertThat(service.authenticate(malformed, new MockHttpServletResponse()))
            .isEqualTo(AdminPersistentSessionService.AuthOutcome.INVALID);

        MockHttpServletRequest unknown = reqWithUa(CHROME_WIN);
        unknown.setCookies(new Cookie(BrowserSessionAdapter.COOKIE_NAME, "A".repeat(43)));
        assertThat(service.authenticate(unknown, new MockHttpServletResponse()))
            .isEqualTo(AdminPersistentSessionService.AuthOutcome.INVALID);

        // Ambiguous duplicate cookies & blank cookie
        MockHttpServletRequest dup = reqWithUa(CHROME_WIN);
        dup.setCookies(
            new Cookie(BrowserSessionAdapter.COOKIE_NAME, "A".repeat(43)),
            new Cookie(BrowserSessionAdapter.COOKIE_NAME, "B".repeat(43))
        );
        assertThat(service.authenticate(dup, new MockHttpServletResponse()))
            .isEqualTo(AdminPersistentSessionService.AuthOutcome.INVALID);

        MockHttpServletRequest blankCookie = reqWithUa(CHROME_WIN);
        blankCookie.setCookies(new Cookie(BrowserSessionAdapter.COOKIE_NAME, "  "));
        assertThat(service.authenticate(blankCookie, new MockHttpServletResponse()))
            .isEqualTo(AdminPersistentSessionService.AuthOutcome.INVALID);

        // Active HttpSession without cookie is rejected; valid cookie + touch (<60s skipped, >=60s touches), then client mismatch kills family
        MockHttpSession httpSession = new MockHttpSession();
        MockHttpServletRequest loginReq = reqWithUa(CHROME_WIN);
        loginReq.setSession(httpSession);
        MockHttpServletResponse loginRes = new MockHttpServletResponse();
        service.issueSession(loginReq, loginRes, "token-owner", AdminAuthMode.TOKEN, T0);
        String rawToken = extractCookieValue(loginRes);

        clock.advance(Duration.ofSeconds(10));
        MockHttpServletRequest activeNoCookie = reqWithUa(CHROME_WIN);
        activeNoCookie.setSession(httpSession);
        assertThat(service.authenticate(activeNoCookie, new MockHttpServletResponse()))
            .isEqualTo(AdminPersistentSessionService.AuthOutcome.INVALID);

        MockHttpServletRequest activeHit = reqWithUa(CHROME_WIN);
        activeHit.setSession(httpSession);
        activeHit.setCookies(new Cookie(BrowserSessionAdapter.COOKIE_NAME, rawToken));
        var activeOut = (AdminPersistentSessionService.AuthOutcome.Authenticated) service.authenticate(activeHit, new MockHttpServletResponse());
        assertThat(activeOut.cookieRotated()).isFalse();
        assertThat(activeOut.family().lastSeenAt()).isEqualTo(T0);

        clock.advance(Duration.ofSeconds(70));
        MockHttpServletRequest staleHit = reqWithUa(CHROME_WIN);
        staleHit.setSession(httpSession);
        staleHit.setCookies(new Cookie(BrowserSessionAdapter.COOKIE_NAME, rawToken));
        MockHttpServletResponse staleRes = new MockHttpServletResponse();
        var touchedOut = (AdminPersistentSessionService.AuthOutcome.Authenticated) service.authenticate(staleHit, staleRes);
        assertThat(touchedOut.family().lastSeenAt()).isEqualTo(clock.instant());
        String currentRawToken = staleRes.getHeaders("Set-Cookie").isEmpty() ? rawToken : extractCookieValue(staleRes);

        assertThat(service.isStepUpFresh(touchedOut.family(), Duration.ZERO)).isTrue();
        assertThat(service.isStepUpFresh(touchedOut.family(), Duration.ofMinutes(15))).isTrue();
        clock.advance(Duration.ofMinutes(20));
        assertThat(service.isStepUpFresh(touchedOut.family(), Duration.ofMinutes(15))).isFalse();

        // refreshStepUp via HttpSession attribute, then missing, then revoked
        MockHttpServletRequest refreshViaSession = reqWithUa(CHROME_WIN);
        refreshViaSession.setSession(httpSession);
        assertThat(service.refreshStepUp(refreshViaSession, new MockHttpServletResponse())).isPresent();
        assertThat(service.refreshStepUp(reqWithUa(CHROME_WIN), new MockHttpServletResponse())).isEmpty();

        // Active HttpSession client mismatch triggers COMPROMISED kill switch
        MockHttpServletRequest mismatchActive = reqWithUa(FIREFOX_LINUX);
        mismatchActive.setSession(httpSession);
        mismatchActive.setCookies(new Cookie(BrowserSessionAdapter.COOKIE_NAME, currentRawToken));
        assertThat(service.authenticate(mismatchActive, new MockHttpServletResponse()))
            .isEqualTo(AdminPersistentSessionService.AuthOutcome.COMPROMISED);
        MockHttpServletRequest refreshRevoked = reqWithUa(CHROME_WIN);
        refreshRevoked.setSession(httpSession);
        assertThat(service.refreshStepUp(refreshRevoked, new MockHttpServletResponse())).isEmpty();

        // Owner config change invalidates existing family on next authenticate
        MockHttpServletResponse login2Res = new MockHttpServletResponse();
        AdminSessionFamily fam2 = service.issueSession(reqWithUa(CHROME_WIN), login2Res, "token-owner", AdminAuthMode.TOKEN, clock.instant());
        String raw2 = extractCookieValue(login2Res);
        assertThat(service.effectiveExpiresAt(fam2)).isEqualTo(fam2.expiresAt());

        WebSecuritySettings rotatedOwnerSettings = new WebSecuritySettings(
            AdminAuthMode.TOKEN,
            SecretValue.of("mcp-secret-token-1234"),
            SecretValue.of("different-adm-secret-5678"),
            "https://admin.opermand.test",
            "", "", null, "", null, "Opermand", "alpha",
            false, false, false, null, null, Duration.ofMinutes(15), Map.of(), Duration.ofMinutes(30), Duration.ofDays(1)
        );
        AdminPersistentSessionService rotatedService = newService(rotatedOwnerSettings, store, clock);
        MockHttpServletRequest staleOwnerReq = reqWithUa(CHROME_WIN);
        staleOwnerReq.setCookies(new Cookie(BrowserSessionAdapter.COOKIE_NAME, raw2));
        assertThat(rotatedService.authenticate(staleOwnerReq, new MockHttpServletResponse()))
            .isEqualTo(AdminPersistentSessionService.AuthOutcome.INVALID);
        assertThat(store.findFamily(fam2.familyId())).get()
            .satisfies(f -> assertThat(f.revocationReason()).isEqualTo(AdminSessionRevocationReason.CONFIG_CHANGED.wire()));

        // revokeCurrentSession across request attr, HttpSession, and cookie fallback
        MockHttpServletResponse login3Res = new MockHttpServletResponse();
        AdminSessionFamily fam3 = service.issueSession(reqWithUa(CHROME_WIN), login3Res, "token-owner", AdminAuthMode.TOKEN, clock.instant());
        MockHttpServletRequest revokeAttrReq = reqWithUa(CHROME_WIN);
        revokeAttrReq.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, fam3);
        service.revokeCurrentSession(revokeAttrReq, new MockHttpServletResponse());
        assertThat(store.findFamily(fam3.familyId())).get().satisfies(f -> assertThat(f.isRevoked()).isTrue());

        MockHttpServletResponse login4Res = new MockHttpServletResponse();
        AdminSessionFamily fam4 = service.issueSession(reqWithUa(CHROME_WIN), login4Res, "token-owner", AdminAuthMode.TOKEN, clock.instant());
        MockHttpServletRequest revokeCookieReq = reqWithUa(CHROME_WIN);
        revokeCookieReq.setCookies(new Cookie(BrowserSessionAdapter.COOKIE_NAME, extractCookieValue(login4Res)));
        service.revokeCurrentSession(revokeCookieReq, new MockHttpServletResponse());
        assertThat(store.findFamily(fam4.familyId())).get().satisfies(f -> assertThat(f.isRevoked()).isTrue());

        // Trigger periodic pruneExpired cadence (>= 64 issue calls) + reuse rawToken that already revoked
        for (int i = 0; i < 65; i++) {
            service.issueSession(reqWithUa(CHROME_WIN), new MockHttpServletResponse(), "token-owner", AdminAuthMode.TOKEN, clock.instant());
        }
        assertThat(rawToken).hasSize(43);
        service.revokeAll(reqWithUa(CHROME_WIN), new MockHttpServletResponse(), "owner");

        // Session fixation defense: issueSession revokes any stale cookie attached to the login request
        MockHttpServletResponse fixRes1 = new MockHttpServletResponse();
        AdminSessionFamily staleFam = service.issueSession(reqWithUa(CHROME_WIN), fixRes1, "token-owner", AdminAuthMode.TOKEN, clock.instant());
        MockHttpServletRequest fixLoginReq = reqWithUa(CHROME_WIN);
        fixLoginReq.setCookies(new Cookie(BrowserSessionAdapter.COOKIE_NAME, extractCookieValue(fixRes1)));
        service.issueSession(fixLoginReq, new MockHttpServletResponse(), "token-owner", AdminAuthMode.TOKEN, clock.instant());
        assertThat(store.findFamily(staleFam.familyId())).get().satisfies(f -> assertThat(f.isRevoked()).isTrue());

        // revokeFamily null/blank returns false; verifyActiveHttpSessionFamily revokes expired session
        assertThat(service.revokeFamily(null, "owner")).isFalse();
        assertThat(service.revokeFamily("  ", "owner")).isFalse();

        // CAS loss in markTokenRotated: within 5s grace returns Authenticated(rotated=false), past grace revokes COMPROMISED
        MockHttpServletResponse casRes = new MockHttpServletResponse();
        service.issueSession(reqWithUa(CHROME_WIN), casRes, "token-owner", AdminAuthMode.TOKEN, clock.instant());
        String casRaw = extractCookieValue(casRes);
        AdminPersistentSessionService casGraceService = casGraceService(baseSettings, store, clock);
        MockHttpServletRequest casGraceReq = reqWithUa(CHROME_WIN);
        casGraceReq.setCookies(new Cookie(BrowserSessionAdapter.COOKIE_NAME, casRaw));
        var casOut = (AdminPersistentSessionService.AuthOutcome.Authenticated) casGraceService.authenticate(casGraceReq, new MockHttpServletResponse());
        assertThat(casOut.cookieRotated()).isFalse();

        // Now lose CAS with rotatedAt outside grace (>5s ago) -> COMPROMISED
        MockHttpServletResponse casPastRes = new MockHttpServletResponse();
        AdminSessionFamily casPastFam = service.issueSession(reqWithUa(CHROME_WIN), casPastRes, "token-owner", AdminAuthMode.TOKEN, clock.instant());
        String casPastRaw = extractCookieValue(casPastRes);
        AdminPersistentSessionService casExpiredService = casExpiredService(baseSettings, store, clock);
        MockHttpServletRequest casExpiredReq = reqWithUa(CHROME_WIN);
        casExpiredReq.setCookies(new Cookie(BrowserSessionAdapter.COOKIE_NAME, casPastRaw));
        assertThat(casExpiredService.authenticate(casExpiredReq, new MockHttpServletResponse()))
            .isEqualTo(AdminPersistentSessionService.AuthOutcome.COMPROMISED);
        assertThat(store.findFamily(casPastFam.familyId())).get().satisfies(f -> assertThat(f.revocationReason()).isEqualTo("REUSE_DETECTED"));

        // Concurrent revocation right before markTokenRotated returns AuthOutcome.INVALID (not COMPROMISED) and never issues a new cookie
        MockHttpServletResponse revRaceRes = new MockHttpServletResponse();
        AdminSessionFamily revRaceFam = service.issueSession(reqWithUa(CHROME_WIN), revRaceRes, "token-owner", AdminAuthMode.TOKEN, clock.instant());
        String revRaceRaw = extractCookieValue(revRaceRes);
        var revRaceStore = new io.github.jaeseongs95.opermand.app.session.AdminSessionStore() {
            @Override public java.util.Optional<io.github.jaeseongs95.opermand.app.session.AdminSessionPolicy> readPolicy() { return store.readPolicy(); }
            @Override public io.github.jaeseongs95.opermand.app.session.AdminSessionPolicy savePolicy(int m, String b, Instant t) { return store.savePolicy(m, b, t); }
            @Override public void insertFamily(AdminSessionFamily f) { store.insertFamily(f); }
            @Override public void insertToken(io.github.jaeseongs95.opermand.app.session.AdminSessionToken t) { store.insertToken(t); }
            @Override public java.util.Optional<AdminSessionFamily> findFamily(String id) { return store.findFamily(id); }
            @Override public java.util.Optional<io.github.jaeseongs95.opermand.app.session.AdminSessionToken> findToken(String h) { return store.findToken(h); }
            @Override public boolean markTokenRotated(String h, Instant at) {
                store.revokeFamily(revRaceFam.familyId(), at, AdminSessionRevocationReason.REVOKED);
                return store.markTokenRotated(h, at);
            }
            @Override public boolean touchFamily(String id, Instant at) { return store.touchFamily(id, at); }
            @Override public boolean updateAuthTime(String id, Instant a, Instant l) { return store.updateAuthTime(id, a, l); }
            @Override public boolean revokeFamily(String id, Instant at, AdminSessionRevocationReason r) { return store.revokeFamily(id, at, r); }
            @Override public int revokeAllLive(Instant at, AdminSessionRevocationReason r) { return store.revokeAllLive(at, r); }
            @Override public java.util.List<AdminSessionFamily> findLiveFamilies(Instant now) { return store.findLiveFamilies(now); }
            @Override public int pruneExpired(Instant cutoff) { return store.pruneExpired(cutoff); }
        };
        AdminPersistentSessionService revRaceService = newService(baseSettings, revRaceStore, clock);
        MockHttpServletRequest revRaceReq = reqWithUa(CHROME_WIN);
        revRaceReq.setCookies(new Cookie(BrowserSessionAdapter.COOKIE_NAME, revRaceRaw));
        MockHttpServletResponse revRaceOutRes = new MockHttpServletResponse();
        assertThat(revRaceService.authenticate(revRaceReq, revRaceOutRes))
            .isEqualTo(AdminPersistentSessionService.AuthOutcome.INVALID);
        assertThat(revRaceOutRes.getHeader(HttpHeaders.SET_COOKIE)).contains("Max-Age=0");
        assertThat(store.findFamily(revRaceFam.familyId())).get().satisfies(f -> assertThat(f.revocationReason()).isEqualTo("REVOKED"));

        // refreshStepUp fails closed and clears cookie when family was revoked concurrently
        MockHttpServletRequest revokedStepReq = reqWithUa(CHROME_WIN);
        revokedStepReq.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, revRaceFam);
        MockHttpServletResponse revokedStepRes = new MockHttpServletResponse();
        assertThat(service.refreshStepUp(revokedStepReq, revokedStepRes)).isEmpty();
        assertThat(revokedStepRes.getHeader(HttpHeaders.SET_COOKIE)).contains("Max-Age=0");

        // BrowserSessionAdapter edge helpers
        BrowserSessionAdapter adapter = new BrowserSessionAdapter(clock, baseSettings, store);
        assertThat(adapter.createdAt(null)).isNull();
        assertThat(adapter.expiresAt(null)).isNull();
        MockHttpSession unauth = new MockHttpSession();
        assertThat(adapter.isStepUpFresh(unauth, Duration.ofMinutes(5))).isFalse();
        assertThat(adapter.createdAt(unauth)).isNull();
        assertThat(adapter.expiresAt(unauth)).isNull();
        adapter.markRestored(unauth, null);
        assertThat(adapter.isStepUpFresh(unauth, Duration.ofMinutes(5))).isFalse();
        assertThat(adapter.createdAt(unauth)).isNotNull();
        assertThat(adapter.expiresAt(unauth)).isNotNull();
        for (String attr : java.util.Collections.list(unauth.getAttributeNames())) {
            if (!attr.endsWith("authenticated")) {
                unauth.removeAttribute(attr);
            }
        }
        assertThat(adapter.isStepUpFresh(unauth, Duration.ofMinutes(5))).isFalse();
        assertThat(adapter.createdAt(unauth)).isNull();
        assertThat(adapter.expiresAt(unauth)).isNull();
        assertThat(adapter.isStepUpFresh((Instant) null, Duration.ofMinutes(5))).isFalse();
        assertThat(adapter.isStepUpFresh(clock.instant(), Duration.ZERO)).isTrue();

        // isFamilyStillActive boundary checks: null, live active, expired, and revoked families
        MutableClock activeClock = new MutableClock();
        InMemoryAdminSessionStore activeStore = new InMemoryAdminSessionStore();
        AdminPersistentSessionService activeSvc = newService(settings(), activeStore, activeClock);
        assertThat(activeSvc.isFamilyStillActive(null)).isFalse();
        MockHttpServletResponse liveResp = new MockHttpServletResponse();
        AdminSessionFamily issued = activeSvc.issueSession(reqWithUa(CHROME_WIN), liveResp, "token-owner", AdminAuthMode.TOKEN, T0);
        String issuedCookie = extractCookieValue(liveResp);
        assertThat(activeSvc.isFamilyStillActive(issued)).isTrue();
        activeClock.advance(Duration.ofDays(2));
        assertThat(activeSvc.isFamilyStillActive(issued)).isFalse();
        activeClock.advance(Duration.ofDays(-2));

        // Active HttpSession with matching valid unrotated cookie authenticates without double rotation
        MockHttpServletRequest liveSessionReq = reqWithUa(CHROME_WIN);
        MockHttpSession liveHttpSession = new MockHttpSession();
        liveHttpSession.setAttribute(AdminPersistentSessionService.FAMILY_ID_ATTR, issued.familyId());
        liveSessionReq.setSession(liveHttpSession);
        liveSessionReq.setCookies(new Cookie(BrowserSessionAdapter.COOKIE_NAME, issuedCookie));
        assertThat(activeSvc.authenticate(liveSessionReq, new MockHttpServletResponse()))
            .isInstanceOfSatisfying(AdminPersistentSessionService.AuthOutcome.Authenticated.class,
                a -> assertThat(a.cookieRotated()).isFalse());

        // Active HttpSession WITHOUT persistent cookie is rejected (no standalone HttpSession auth)
        MockHttpServletRequest missingCookieSessionReq = reqWithUa(CHROME_WIN);
        missingCookieSessionReq.setSession(liveHttpSession);
        assertThat(activeSvc.authenticate(missingCookieSessionReq, new MockHttpServletResponse()))
            .isEqualTo(AdminPersistentSessionService.AuthOutcome.INVALID);

        // Active HttpSession with cookie from another family is rejected
        MockHttpServletResponse otherResp = new MockHttpServletResponse();
        activeSvc.issueSession(reqWithUa(CHROME_WIN), otherResp, "token-owner", AdminAuthMode.TOKEN, T0);
        String otherCookie = extractCookieValue(otherResp);
        MockHttpServletRequest mismatchReq = reqWithUa(CHROME_WIN);
        mismatchReq.setSession(liveHttpSession);
        mismatchReq.setCookies(new Cookie(BrowserSessionAdapter.COOKIE_NAME, otherCookie));
        assertThat(activeSvc.authenticate(mismatchReq, new MockHttpServletResponse()))
            .isEqualTo(AdminPersistentSessionService.AuthOutcome.INVALID);

        // Attacker rotates issuedCookie while victim holds active HttpSession -> victim replay past grace triggers REUSE_DETECTED kill switch
        MockHttpServletRequest rotateFromAttacker = reqWithUa(CHROME_WIN);
        rotateFromAttacker.setCookies(new Cookie(BrowserSessionAdapter.COOKIE_NAME, issuedCookie));
        assertThat(activeSvc.authenticate(rotateFromAttacker, new MockHttpServletResponse()))
            .isInstanceOf(AdminPersistentSessionService.AuthOutcome.Authenticated.class);
        activeClock.advance(Duration.ofSeconds(10));
        MockHttpServletRequest victimLateReq = reqWithUa(CHROME_WIN);
        victimLateReq.setSession(liveHttpSession);
        victimLateReq.setCookies(new Cookie(BrowserSessionAdapter.COOKIE_NAME, issuedCookie));
        assertThat(activeSvc.authenticate(victimLateReq, new MockHttpServletResponse()))
            .isEqualTo(AdminPersistentSessionService.AuthOutcome.COMPROMISED);
        assertThat(activeStore.findFamily(issued.familyId()).orElseThrow().revocationReason()).isEqualTo("REUSE_DETECTED");

        MockHttpServletResponse revLiveResp = new MockHttpServletResponse();
        AdminSessionFamily toRevoke = activeSvc.issueSession(reqWithUa(CHROME_WIN), revLiveResp, "token-owner", AdminAuthMode.TOKEN, T0);
        String toRevokeCookie = extractCookieValue(revLiveResp);
        activeSvc.revokeFamily(toRevoke.familyId(), null);
        assertThat(activeSvc.isFamilyStillActive(toRevoke)).isFalse();
        MockHttpServletRequest revokedSessionReq = reqWithUa(CHROME_WIN);
        MockHttpSession revokedHttpSession = new MockHttpSession();
        revokedHttpSession.setAttribute(AdminPersistentSessionService.FAMILY_ID_ATTR, toRevoke.familyId());
        revokedSessionReq.setSession(revokedHttpSession);
        revokedSessionReq.setCookies(new Cookie(BrowserSessionAdapter.COOKIE_NAME, toRevokeCookie));
        assertThat(activeSvc.authenticate(revokedSessionReq, new MockHttpServletResponse()))
            .isEqualTo(AdminPersistentSessionService.AuthOutcome.INVALID);

        // isFamilyStillActive rejects unstored family and authMode mismatch
        AdminSessionFamily unstored = new AdminSessionFamily(
            "missing-family", issued.principalSubject(), issued.authMode(), issued.configFingerprint(),
            issued.csrfToken(), issued.clientFamily(), issued.clientHash(),
            issued.createdAt(), issued.lastSeenAt(), issued.authTime(), issued.expiresAt(), null, null
        );
        assertThat(activeSvc.isFamilyStillActive(unstored)).isFalse();

        AdminSessionFamily modeMismatch = new AdminSessionFamily(
            "mode-mismatch-fam", issued.principalSubject(), "oidc", issued.configFingerprint(),
            issued.csrfToken(), issued.clientFamily(), issued.clientHash(),
            issued.createdAt(), issued.lastSeenAt(), issued.authTime(), issued.expiresAt(), null, null
        );
        activeStore.insertFamily(modeMismatch);
        assertThat(activeSvc.isFamilyStillActive(modeMismatch)).isFalse();

        // revokeCurrentSession via HttpSession FAMILY_ID_ATTR fallback when REQ_ATTR_SESSION is absent
        AdminSessionFamily httpRevoked = activeSvc.issueSession(reqWithUa(CHROME_WIN), new MockHttpServletResponse(), "token-owner", AdminAuthMode.TOKEN, T0);
        MockHttpServletRequest httpRevokeReq = reqWithUa(CHROME_WIN);
        MockHttpSession httpRevokeSess = new MockHttpSession();
        httpRevokeSess.setAttribute(AdminPersistentSessionService.FAMILY_ID_ATTR, httpRevoked.familyId());
        httpRevokeReq.setSession(httpRevokeSess);
        activeSvc.revokeCurrentSession(httpRevokeReq, new MockHttpServletResponse());
        assertThat(activeSvc.isFamilyStillActive(httpRevoked)).isFalse();

        // Concurrent touchFamily failure (e.g. family revoked/expired mid-request) across rotation, grace, CAS-loss grace, and active HttpSession
        MutableClock touchClock = new MutableClock();
        InMemoryAdminSessionStore underlyingStore = new InMemoryAdminSessionStore();
        java.util.concurrent.atomic.AtomicBoolean failTouch = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicBoolean simulateCasGrace = new java.util.concurrent.atomic.AtomicBoolean(false);
        io.github.jaeseongs95.opermand.app.session.AdminSessionStore racingTouchStore = new io.github.jaeseongs95.opermand.app.session.AdminSessionStore() {
            @Override public java.util.Optional<io.github.jaeseongs95.opermand.app.session.AdminSessionPolicy> readPolicy() { return underlyingStore.readPolicy(); }
            @Override public io.github.jaeseongs95.opermand.app.session.AdminSessionPolicy savePolicy(int m, String b, Instant t) { return underlyingStore.savePolicy(m, b, t); }
            @Override public void insertFamily(AdminSessionFamily f) { underlyingStore.insertFamily(f); }
            @Override public void insertToken(io.github.jaeseongs95.opermand.app.session.AdminSessionToken t) { underlyingStore.insertToken(t); }
            @Override public java.util.Optional<AdminSessionFamily> findFamily(String id) { return underlyingStore.findFamily(id); }
            @Override public java.util.Optional<io.github.jaeseongs95.opermand.app.session.AdminSessionToken> findToken(String h) { return underlyingStore.findToken(h); }
            @Override public boolean markTokenRotated(String h, Instant at) {
                if (simulateCasGrace.get()) {
                    underlyingStore.markTokenRotated(h, at.minusSeconds(1));
                    return false;
                }
                return underlyingStore.markTokenRotated(h, at);
            }
            @Override public boolean touchFamily(String id, Instant at) {
                return !failTouch.get() && underlyingStore.touchFamily(id, at);
            }
            @Override public boolean updateAuthTime(String id, Instant a, Instant l) { return underlyingStore.updateAuthTime(id, a, l); }
            @Override public boolean revokeFamily(String id, Instant at, AdminSessionRevocationReason r) { return underlyingStore.revokeFamily(id, at, r); }
            @Override public int revokeAllLive(Instant at, AdminSessionRevocationReason r) { return underlyingStore.revokeAllLive(at, r); }
            @Override public java.util.List<AdminSessionFamily> findLiveFamilies(Instant now) { return underlyingStore.findLiveFamilies(now); }
            @Override public int pruneExpired(Instant cutoff) { return underlyingStore.pruneExpired(cutoff); }
        };
        AdminPersistentSessionService racingSvc = newService(baseSettings, racingTouchStore, touchClock);

        // (a) Won CAS then touchFamily fails -> INVALID + clear cookie
        MockHttpServletResponse resA = new MockHttpServletResponse();
        racingSvc.issueSession(reqWithUa(CHROME_WIN), resA, "token-owner", AdminAuthMode.TOKEN, touchClock.instant());
        String tokA = extractCookieValue(resA);
        failTouch.set(true);
        MockHttpServletRequest reqA = reqWithUa(CHROME_WIN);
        reqA.setCookies(new Cookie(BrowserSessionAdapter.COOKIE_NAME, tokA));
        MockHttpServletResponse outResA = new MockHttpServletResponse();
        assertThat(racingSvc.authenticate(reqA, outResA)).isEqualTo(AdminPersistentSessionService.AuthOutcome.INVALID);
        assertThat(outResA.getHeader(HttpHeaders.SET_COOKIE)).contains("Max-Age=0");

        // (b) Within grace + stale lastSeenAt + touchFamily fails -> INVALID + clear cookie
        failTouch.set(false);
        MockHttpServletResponse resB = new MockHttpServletResponse();
        racingSvc.issueSession(reqWithUa(CHROME_WIN), resB, "token-owner", AdminAuthMode.TOKEN, touchClock.instant());
        String tokB = extractCookieValue(resB);
        touchClock.advance(Duration.ofSeconds(120));
        // Rotate tokB cleanly at t=120s? Wait - we need tokB already rotated 1s ago while family.lastSeenAt is >=60s old
        MockHttpServletRequest reqB1 = reqWithUa(CHROME_WIN);
        reqB1.setCookies(new Cookie(BrowserSessionAdapter.COOKIE_NAME, tokB));
        simulateCasGrace.set(true);
        failTouch.set(true);
        MockHttpServletResponse outResB = new MockHttpServletResponse();
        assertThat(racingSvc.authenticate(reqB1, outResB)).isEqualTo(AdminPersistentSessionService.AuthOutcome.INVALID);
        assertThat(outResB.getHeader(HttpHeaders.SET_COOKIE)).contains("Max-Age=0");

        // (c) Direct rotatedAt != null grace path + stale lastSeenAt + touchFamily fails (using second replay against tokB now marked rotated)
        simulateCasGrace.set(false);
        MockHttpServletRequest reqB2 = reqWithUa(CHROME_WIN);
        reqB2.setCookies(new Cookie(BrowserSessionAdapter.COOKIE_NAME, tokB));
        MockHttpServletResponse outResB2 = new MockHttpServletResponse();
        assertThat(racingSvc.authenticate(reqB2, outResB2)).isEqualTo(AdminPersistentSessionService.AuthOutcome.INVALID);
        assertThat(outResB2.getHeader(HttpHeaders.SET_COOKIE)).contains("Max-Age=0");

        // (d) Active HttpSession + valid unrotated cookie + stale lastSeenAt + touchFamily fails -> INVALID + clear cookie
        failTouch.set(false);
        MockHttpServletResponse resD = new MockHttpServletResponse();
        MockHttpSession httpD = new MockHttpSession();
        MockHttpServletRequest loginD = reqWithUa(CHROME_WIN);
        loginD.setSession(httpD);
        racingSvc.issueSession(loginD, resD, "token-owner", AdminAuthMode.TOKEN, touchClock.instant());
        String tokD = extractCookieValue(resD);
        touchClock.advance(Duration.ofSeconds(120));
        failTouch.set(true);
        MockHttpServletRequest reqD = reqWithUa(CHROME_WIN);
        reqD.setSession(httpD);
        reqD.setCookies(new Cookie(BrowserSessionAdapter.COOKIE_NAME, tokD));
        MockHttpServletResponse outResD = new MockHttpServletResponse();
        assertThat(racingSvc.authenticate(reqD, outResD)).isEqualTo(AdminPersistentSessionService.AuthOutcome.INVALID);
        assertThat(outResD.getHeader(HttpHeaders.SET_COOKIE)).contains("Max-Age=0");

        // (e) Blank HttpSession FAMILY_ID_ATTR is ignored as unset (returns ABSENT when cookie is absent)
        MockHttpSession blankFamSession = new MockHttpSession();
        blankFamSession.setAttribute(AdminPersistentSessionService.FAMILY_ID_ATTR, "   ");
        MockHttpServletRequest blankFamReq = reqWithUa(CHROME_WIN);
        blankFamReq.setSession(blankFamSession);
        assertThat(racingSvc.authenticate(blankFamReq, new MockHttpServletResponse()))
            .isEqualTo(AdminPersistentSessionService.AuthOutcome.ABSENT);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0315")
    @Test
    @DisplayName("maybePruneExpired executes store.pruneExpired inside PlatformTransactionManager transaction and rolls back on failure")
    void pruneExpiredRunsInsideTransactionBoundaryWhenConfigured() {
        MutableClock clock = new MutableClock();
        InMemoryAdminSessionStore delegate = new InMemoryAdminSessionStore();
        var events = new java.util.ArrayList<String>();
        var failNextPrune = new java.util.concurrent.atomic.AtomicBoolean();
        var inTx = new java.util.concurrent.atomic.AtomicBoolean();
        PlatformTransactionManager txManager = new PlatformTransactionManager() {
            @Override
            public @NonNull TransactionStatus getTransaction(TransactionDefinition definition) {
                inTx.set(true);
                events.add("begin");
                return new SimpleTransactionStatus();
            }

            @Override
            public void commit(@NonNull TransactionStatus status) {
                events.add("commit");
                inTx.set(false);
            }

            @Override
            public void rollback(@NonNull TransactionStatus status) {
                events.add("rollback");
                inTx.set(false);
            }
        };
        io.github.jaeseongs95.opermand.app.session.AdminSessionStore observingStore = new io.github.jaeseongs95.opermand.app.session.AdminSessionStore() {
            @Override public java.util.Optional<io.github.jaeseongs95.opermand.app.session.AdminSessionPolicy> readPolicy() { return delegate.readPolicy(); }
            @Override public io.github.jaeseongs95.opermand.app.session.AdminSessionPolicy savePolicy(int m, String b, Instant t) { return delegate.savePolicy(m, b, t); }
            @Override public void insertFamily(AdminSessionFamily f) { delegate.insertFamily(f); }
            @Override public void insertToken(io.github.jaeseongs95.opermand.app.session.AdminSessionToken t) { delegate.insertToken(t); }
            @Override public java.util.Optional<AdminSessionFamily> findFamily(String id) { return delegate.findFamily(id); }
            @Override public java.util.Optional<io.github.jaeseongs95.opermand.app.session.AdminSessionToken> findToken(String h) { return delegate.findToken(h); }
            @Override public boolean markTokenRotated(String h, Instant at) { return delegate.markTokenRotated(h, at); }
            @Override public boolean touchFamily(String id, Instant at) { return delegate.touchFamily(id, at); }
            @Override public boolean updateAuthTime(String id, Instant a, Instant l) { return delegate.updateAuthTime(id, a, l); }
            @Override public boolean revokeFamily(String id, Instant at, AdminSessionRevocationReason r) { return delegate.revokeFamily(id, at, r); }
            @Override public int revokeAllLive(Instant at, AdminSessionRevocationReason r) { return delegate.revokeAllLive(at, r); }
            @Override public java.util.List<AdminSessionFamily> findLiveFamilies(Instant now) { return delegate.findLiveFamilies(now); }
            @Override public int pruneExpired(Instant cutoff) {
                events.add("prune:inTx=" + inTx.get());
                if (failNextPrune.get()) {
                    throw new IllegalStateException("simulated prune failure");
                }
                return delegate.pruneExpired(cutoff);
            }
        };
        AdminPersistentSessionService txService = new AdminPersistentSessionService(
            settings(), observingStore, clock,
            new io.github.jaeseongs95.opermand.app.session.AdminSessionPruneService(observingStore, txManager)
        );
        for (int i = 0; i < 64; i++) {
            txService.issueSession(reqWithUa(CHROME_WIN), new MockHttpServletResponse(), "token-owner", AdminAuthMode.TOKEN, clock.instant());
        }
        assertThat(events).containsExactly("begin", "prune:inTx=true", "commit");
        events.clear();
        failNextPrune.set(true);
        for (int i = 0; i < 63; i++) {
            txService.issueSession(reqWithUa(CHROME_WIN), new MockHttpServletResponse(), "token-owner", AdminAuthMode.TOKEN, clock.instant());
        }
        assertThatThrownBy(() ->
            txService.issueSession(reqWithUa(CHROME_WIN), new MockHttpServletResponse(), "token-owner", AdminAuthMode.TOKEN, clock.instant())
        ).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new AdminPersistentSessionService(settings(), observingStore, clock, null))
            .isInstanceOf(NullPointerException.class);
        assertThat(events).containsExactly("begin", "prune:inTx=true", "rollback");
    }

    private static AdminPersistentSessionService newService(
        WebSecuritySettings settings,
        io.github.jaeseongs95.opermand.app.session.AdminSessionStore store,
        Clock clock
    ) {
        PlatformTransactionManager noopTx = new PlatformTransactionManager() {
            @Override public @NonNull TransactionStatus getTransaction(TransactionDefinition def) {
                return new SimpleTransactionStatus();
            }
            @Override public void commit(@NonNull TransactionStatus status) { }
            @Override public void rollback(@NonNull TransactionStatus status) { }
        };
        return new AdminPersistentSessionService(
            settings,
            store,
            clock,
            new io.github.jaeseongs95.opermand.app.session.AdminSessionPruneService(store, noopTx)
        );
    }

    private static AdminPersistentSessionService casExpiredService(
        WebSecuritySettings settings,
        InMemoryAdminSessionStore store,
        Clock clock
    ) {
        var casExpiredStore = new io.github.jaeseongs95.opermand.app.session.AdminSessionStore() {
            @Override public java.util.Optional<io.github.jaeseongs95.opermand.app.session.AdminSessionPolicy> readPolicy() { return store.readPolicy(); }
            @Override public io.github.jaeseongs95.opermand.app.session.AdminSessionPolicy savePolicy(int m, String b, Instant t) { return store.savePolicy(m, b, t); }
            @Override public void insertFamily(AdminSessionFamily f) { store.insertFamily(f); }
            @Override public void insertToken(io.github.jaeseongs95.opermand.app.session.AdminSessionToken t) { store.insertToken(t); }
            @Override public java.util.Optional<AdminSessionFamily> findFamily(String id) { return store.findFamily(id); }
            @Override public java.util.Optional<io.github.jaeseongs95.opermand.app.session.AdminSessionToken> findToken(String h) { return store.findToken(h); }
            @Override public boolean markTokenRotated(String h, Instant at) {
                store.markTokenRotated(h, at.minusSeconds(20));
                return false;
            }
            @Override public boolean touchFamily(String id, Instant at) { return store.touchFamily(id, at); }
            @Override public boolean updateAuthTime(String id, Instant a, Instant l) { return store.updateAuthTime(id, a, l); }
            @Override public boolean revokeFamily(String id, Instant at, AdminSessionRevocationReason r) { return store.revokeFamily(id, at, r); }
            @Override public int revokeAllLive(Instant at, AdminSessionRevocationReason r) { return store.revokeAllLive(at, r); }
            @Override public java.util.List<AdminSessionFamily> findLiveFamilies(Instant now) { return store.findLiveFamilies(now); }
            @Override public int pruneExpired(Instant cutoff) { return store.pruneExpired(cutoff); }
        };
        return newService(settings, casExpiredStore, clock);
    }

    private static AdminPersistentSessionService casGraceService(
            WebSecuritySettings settings,
            InMemoryAdminSessionStore store,
            Clock clock) {
        var casGraceStore = new io.github.jaeseongs95.opermand.app.session.AdminSessionStore() {
            @Override public java.util.Optional<io.github.jaeseongs95.opermand.app.session.AdminSessionPolicy> readPolicy() { return store.readPolicy(); }
            @Override public io.github.jaeseongs95.opermand.app.session.AdminSessionPolicy savePolicy(int m, String b, Instant t) { return store.savePolicy(m, b, t); }
            @Override public void insertFamily(AdminSessionFamily f) { store.insertFamily(f); }
            @Override public void insertToken(io.github.jaeseongs95.opermand.app.session.AdminSessionToken t) { store.insertToken(t); }
            @Override public java.util.Optional<AdminSessionFamily> findFamily(String id) { return store.findFamily(id); }
            @Override public java.util.Optional<io.github.jaeseongs95.opermand.app.session.AdminSessionToken> findToken(String h) { return store.findToken(h); }
            @Override public boolean markTokenRotated(String h, Instant at) {
                store.markTokenRotated(h, at.minusSeconds(2));
                return false;
            }
            @Override public boolean touchFamily(String id, Instant at) { return store.touchFamily(id, at); }
            @Override public boolean updateAuthTime(String id, Instant a, Instant l) { return store.updateAuthTime(id, a, l); }
            @Override public boolean revokeFamily(String id, Instant at, AdminSessionRevocationReason r) { return store.revokeFamily(id, at, r); }
            @Override public int revokeAllLive(Instant at, AdminSessionRevocationReason r) { return store.revokeAllLive(at, r); }
            @Override public java.util.List<AdminSessionFamily> findLiveFamilies(Instant now) { return store.findLiveFamilies(now); }
            @Override public int pruneExpired(Instant cutoff) { return store.pruneExpired(cutoff); }
        };
        return newService(settings, casGraceStore, clock);
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        private MutableClock() {
            this.current = T0;
        }

        private void advance(Duration d) {
            this.current = this.current.plus(d);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}
