package io.github.jaeseongs95.opermand.web.security;

import io.github.jaeseongs95.opermand.domain.auth.AdminAuthMode;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.web.csrf.DefaultCsrfToken;

import io.github.jaeseongs95.opermand.app.capacity.ConfiguredTargets;
import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.target.CapacityOverride;
import io.github.jaeseongs95.opermand.domain.target.DesktopSettings;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.domain.target.TargetDisplayName;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.Toggle;
import io.github.jaeseongs95.opermand.domain.target.WindowsRuntime;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("SEC")
class SessionProbeControllerTest {

    private static final String ADMIN_TOKEN = "admin-token-0123456789";
    private static final Instant BASE_TIME = Instant.parse("2026-12-02T04:00:00Z");

    private static WebSecuritySettings settings(AdminAuthMode mode) {
        return new WebSecuritySettings(
            mode,
            SecretValue.of("mcp-token-0123456789"),
            mode == AdminAuthMode.TOKEN ? SecretValue.of(ADMIN_TOKEN) : null,
            "https://admin.opermand.test",
            mode == AdminAuthMode.OIDC ? "https://issuer.opermand.test" : "",
            mode == AdminAuthMode.OIDC ? "client-id" : "",
            mode == AdminAuthMode.OIDC ? SecretValue.of("oidc-secret-0123456789") : null,
            mode == AdminAuthMode.OIDC ? "owner-sub" : "",
            null,
            "Opermand Test",
            "prod",
            true,
            false,
            false,
            null,
            null,
            Duration.ofMinutes(15),
            Map.of()
        );
    }

    private static Authentication ownerAuth() {
        var auth = new TestingAuthenticationToken("owner", null, List.of(new SimpleGrantedAuthority("ROLE_OWNER")));
        auth.setAuthenticated(true);
        return auth;
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0346")
    @Test
    @DisplayName("GET /api/session reports unauthenticated for missing, unauthenticated, or expired sessions and includes CSRF/step-up when valid")
    void probeSessionBoundaries() {
        BrowserSessionAdapter adapter = new BrowserSessionAdapter(Clock.fixed(BASE_TIME, ZoneOffset.UTC));
        SessionProbeController controller = new SessionProbeController(settings(AdminAuthMode.TOKEN), adapter);

        MockHttpServletRequest noSessionReq = new MockHttpServletRequest("GET", "/api/session");
        var noSession = controller.probe(noSessionReq, ownerAuth());
        assertThat(noSession.authenticated()).isFalse();
        assertThat(noSession.csrfToken()).isNull();

        MockHttpSession unauthSession = new MockHttpSession();
        MockHttpServletRequest unauthSessionReq = new MockHttpServletRequest("GET", "/api/session");
        unauthSessionReq.setSession(unauthSession);
        assertThat(controller.probe(unauthSessionReq, ownerAuth()).authenticated()).isFalse();

        // Valid session & CSRF attribute
        MockHttpSession validSession = new MockHttpSession();
        adapter.markAuthenticated(validSession, BASE_TIME);
        MockHttpServletRequest validReq = new MockHttpServletRequest("GET", "/api/session");
        validReq.setSession(validSession);
        validReq.setAttribute(org.springframework.security.web.csrf.CsrfToken.class.getName(),
            new DefaultCsrfToken("X-CSRF-TOKEN", "_csrf", "csrf-val-123"));

        var ok = controller.probe(validReq, ownerAuth());
        assertThat(ok.authenticated()).isTrue();
        assertThat(ok.csrfToken()).isEqualTo("csrf-val-123");
        assertThat(ok.stepUpFresh()).isTrue();
        assertThat(ok.stepUpWindowSeconds()).isEqualTo(900L);

        // Unauthenticated Authentication object
        var anonAuth = new TestingAuthenticationToken("anon", null);
        anonAuth.setAuthenticated(false);
        assertThat(controller.probe(validReq, anonAuth).authenticated()).isFalse();

        // Expired session relative to later clock (beyond default 24h max lifetime)
        BrowserSessionAdapter laterAdapter = new BrowserSessionAdapter(Clock.fixed(BASE_TIME.plus(Duration.ofHours(25)), ZoneOffset.UTC));
        SessionProbeController laterController = new SessionProbeController(settings(AdminAuthMode.TOKEN), laterAdapter);
        assertThat(laterController.probe(validReq, ownerAuth()).authenticated()).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0347")
    @Test
    @DisplayName("POST /api/session/reauth enforces OIDC step-up freshness and validates TOKEN re-auth payloads strictly")
    void reauthAllErrorAndSuccessPaths() throws Exception {
        BrowserSessionAdapter adapter = new BrowserSessionAdapter(Clock.fixed(BASE_TIME, ZoneOffset.UTC));
        SessionProbeController oidcController = new SessionProbeController(settings(AdminAuthMode.OIDC), adapter);

        // 1. Missing session -> 401 UNAUTHENTICATED ProblemDetail
        MockHttpServletRequest noSessionReq = new MockHttpServletRequest("POST", "/api/session/reauth");
        assertProblem(oidcController.reauth(noSessionReq, ownerAuth()), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");

        // 2. OIDC stale step-up -> 403 OWNER_REAUTH_REQUIRED
        MockHttpSession staleOidcSession = new MockHttpSession();
        adapter.markAuthenticated(staleOidcSession, BASE_TIME.minus(Duration.ofMinutes(20)));
        MockHttpServletRequest staleOidcReq = new MockHttpServletRequest("POST", "/api/session/reauth");
        staleOidcReq.setSession(staleOidcSession);
        staleOidcReq.setContentType("application/json");
        staleOidcReq.setContent("{}".getBytes(StandardCharsets.UTF_8));
        assertProblem(oidcController.reauth(staleOidcReq, ownerAuth()), HttpStatus.FORBIDDEN, "OWNER_REAUTH_REQUIRED");

        // 3. OIDC fresh step-up -> 200 OK
        adapter.markAuthenticated(staleOidcSession, BASE_TIME.minus(Duration.ofMinutes(5)));
        ResponseEntity<Object> oidcOk = oidcController.reauth(staleOidcReq, ownerAuth());
        assertThat(oidcOk.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(oidcOk.getBody()).isInstanceOf(SessionProbeController.SessionProbeResponse.class);

        // 4. TOKEN mode validations
        SessionProbeController tokenController = new SessionProbeController(settings(AdminAuthMode.TOKEN), adapter);
        MockHttpSession session = new MockHttpSession();
        adapter.markAuthenticated(session, BASE_TIME.minus(Duration.ofMinutes(20)));

        // JSON body valid token -> 200 OK; query param token -> 400 INVALID_OPERATION_INPUT
        MockHttpServletRequest jsonOkReq = new MockHttpServletRequest("POST", "/api/session/reauth");
        jsonOkReq.setSession(session);
        jsonOkReq.setContentType("application/json");
        jsonOkReq.setContent(("{\"token\":\"" + ADMIN_TOKEN + "\"}").getBytes(StandardCharsets.UTF_8));
        assertThat(tokenController.reauth(jsonOkReq, ownerAuth()).getStatusCode()).isEqualTo(HttpStatus.OK);

        MockHttpServletRequest queryRejectReq = new MockHttpServletRequest("POST", "/api/session/reauth");
        queryRejectReq.setSession(session);
        queryRejectReq.setContentType("application/json");
        queryRejectReq.setQueryString("token=" + ADMIN_TOKEN);
        assertProblem(tokenController.reauth(queryRejectReq, ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");

        // Empty body -> 401 UNAUTHENTICATED
        MockHttpServletRequest emptyBodyReq = new MockHttpServletRequest("POST", "/api/session/reauth");
        emptyBodyReq.setSession(session);
        emptyBodyReq.setContentType("application/json");
        emptyBodyReq.setContent(new byte[0]);
        assertProblem(tokenController.reauth(emptyBodyReq, ownerAuth()), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");

        // Oversized body (> 4096 bytes) -> 400 INVALID_OPERATION_INPUT
        MockHttpServletRequest oversizedReq = new MockHttpServletRequest("POST", "/api/session/reauth");
        oversizedReq.setSession(session);
        oversizedReq.setContentType("application/json");
        oversizedReq.setContent(("{\"token\":\"" + "a".repeat(5000) + "\"}").getBytes(StandardCharsets.UTF_8));
        assertProblem(tokenController.reauth(oversizedReq, ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");

        // Non-object JSON array and malformed JSON object -> 400 INVALID_JSON
        MockHttpServletRequest arrayReq = new MockHttpServletRequest("POST", "/api/session/reauth");
        arrayReq.setSession(session);
        arrayReq.setContentType("application/json");
        arrayReq.setContent("[]".getBytes(StandardCharsets.UTF_8));
        assertProblem(tokenController.reauth(arrayReq, ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_JSON");

        MockHttpServletRequest malformedReq = new MockHttpServletRequest("POST", "/api/session/reauth");
        malformedReq.setSession(session);
        malformedReq.setContentType("application/json");
        malformedReq.setContent("{bad".getBytes(StandardCharsets.UTF_8));
        assertProblem(tokenController.reauth(malformedReq, ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_JSON");

        // Non-string token and unknown JSON property -> 400 INVALID_OPERATION_INPUT
        MockHttpServletRequest nonStringReq = new MockHttpServletRequest("POST", "/api/session/reauth");
        nonStringReq.setSession(session);
        nonStringReq.setContentType("application/json");
        nonStringReq.setContent("{\"token\":123}".getBytes(StandardCharsets.UTF_8));
        assertProblem(tokenController.reauth(nonStringReq, ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");

        MockHttpServletRequest unknownFieldReq = new MockHttpServletRequest("POST", "/api/session/reauth");
        unknownFieldReq.setSession(session);
        unknownFieldReq.setContentType("application/json");
        unknownFieldReq.setContent("{\"extra\":\"x\"}".getBytes(StandardCharsets.UTF_8));
        assertProblem(tokenController.reauth(unknownFieldReq, ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");

        // Wrong token value -> 401 UNAUTHENTICATED
        MockHttpServletRequest wrongTokenReq = new MockHttpServletRequest("POST", "/api/session/reauth");
        wrongTokenReq.setSession(session);
        wrongTokenReq.setContentType("application/json");
        wrongTokenReq.setContent("{\"token\":\"wrong-token-value-12345\"}".getBytes(StandardCharsets.UTF_8));
        assertProblem(tokenController.reauth(wrongTokenReq, ownerAuth()), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");

        // Non-JSON Content-Type & non-identity Content-Encoding rejected with 415
        MockHttpServletRequest plainReauthReq = new MockHttpServletRequest("POST", "/api/session/reauth");
        plainReauthReq.setSession(session);
        plainReauthReq.setContentType("text/plain");
        plainReauthReq.setContent("{\"token\":\"x\"}".getBytes(StandardCharsets.UTF_8));
        assertProblem(tokenController.reauth(plainReauthReq, ownerAuth()), HttpStatus.UNSUPPORTED_MEDIA_TYPE, "INVALID_OPERATION_INPUT");

        MockHttpServletRequest gzipReauthReq = new MockHttpServletRequest("POST", "/api/session/reauth");
        gzipReauthReq.setSession(session);
        gzipReauthReq.setContentType("application/json");
        gzipReauthReq.addHeader("Content-Encoding", "gzip");
        gzipReauthReq.setContent("{\"token\":\"x\"}".getBytes(StandardCharsets.UTF_8));
        assertProblem(tokenController.reauth(gzipReauthReq, ownerAuth()), HttpStatus.UNSUPPORTED_MEDIA_TYPE, "INVALID_OPERATION_INPUT");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0348")
    @Test
    @DisplayName("Persistent session API: throttles failed reauth, records streaks, updates policy, revokes individual or all sessions")
    void reauthThrottlingAndSessionPolicyRevokeEndpoints() throws Exception {
        Clock fixedClock = Clock.fixed(BASE_TIME, ZoneOffset.UTC);
        var store = new io.github.jaeseongs95.opermand.app.session.InMemoryAdminSessionStore();
        WebSecuritySettings cfg = settings(AdminAuthMode.TOKEN);
        BrowserSessionAdapter adapter = new BrowserSessionAdapter(fixedClock, cfg, store);
        AdminPersistentSessionService persistent = newPersistentService(cfg, store, fixedClock);
        LoginThrottle throttle = new LoginThrottle(fixedClock);
        var streakEvents = new java.util.ArrayList<String>();
        LoginRefusalRecorder recorder = new LoginRefusalRecorder(
            new io.github.jaeseongs95.opermand.app.audit.RefusalStreakLog() {
                @Override
                public void record(
                    io.github.jaeseongs95.opermand.app.audit.RefusalStreakKind kind,
                    String sourceKey,
                    String subjectKey,
                    Instant at
                ) {
                    streakEvents.add(kind.name() + ":" + sourceKey + ":" + subjectKey);
                }

                @Override
                public void closeOpen(
                    io.github.jaeseongs95.opermand.app.audit.RefusalStreakKind kind,
                    String sourceKey,
                    Instant at
                ) {
                    streakEvents.add("CLOSE:" + kind.name() + ":" + sourceKey);
                }
            },
            fixedClock
        );

        SessionProbeController controller = new SessionProbeController(
            cfg,
            adapter,
            providerOf(persistent),
            providerOf(throttle),
            providerOf(recorder)
        );

        MockHttpServletRequest issueReq = new MockHttpServletRequest("POST", "/login/token");
        issueReq.addHeader("User-Agent", "Mozilla/5.0 (Windows NT 10.0) Chrome/131.0");
        MockHttpServletResponse issueRes = new MockHttpServletResponse();
        var fam1 = persistent.issueSession(issueReq, issueRes, "token-owner", AdminAuthMode.TOKEN, BASE_TIME);
        var fam2 = persistent.issueSession(issueReq, new MockHttpServletResponse(), "token-owner", AdminAuthMode.TOKEN, BASE_TIME);

        // Exhaust reauth throttle failures -> 429 LOGIN_THROTTLED
        for (int i = 0; i < LoginThrottle.FAILURE_THRESHOLD - 1; i++) {
            MockHttpServletRequest badReauth = new MockHttpServletRequest("POST", "/api/session/reauth");
            badReauth.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, fam1);
            badReauth.setRemoteAddr("198.51.100.42");
            badReauth.setContentType("application/json");
            badReauth.setContent("{\"token\":\"wrong-secret-token-value\"}".getBytes(StandardCharsets.UTF_8));
            assertProblem(controller.reauth(badReauth, new MockHttpServletResponse(), ownerAuth()), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        }
        MockHttpServletRequest lockedReauth = new MockHttpServletRequest("POST", "/api/session/reauth");
        lockedReauth.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, fam1);
        lockedReauth.setRemoteAddr("198.51.100.42");
        lockedReauth.setContentType("application/json");
        lockedReauth.setContent("{\"token\":\"wrong-secret-token-value\"}".getBytes(StandardCharsets.UTF_8));
        assertProblem(controller.reauth(lockedReauth, new MockHttpServletResponse(), ownerAuth()), HttpStatus.TOO_MANY_REQUESTS, "LOGIN_THROTTLED", true);
        assertThat(streakEvents).hasSize(LoginThrottle.FAILURE_THRESHOLD);

        // Policy GET & POST (rejects bad bounds/fields, accepts 15..43200 minutes)
        MockHttpServletRequest getPolicy = new MockHttpServletRequest("GET", "/api/session/policy");
        getPolicy.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, fam1);
        var policyRes = controller.getPolicy(getPolicy, ownerAuth());
        assertThat(policyRes.getStatusCode()).isEqualTo(HttpStatus.OK);
        var policyDto = (SessionProbeController.SessionPolicyResponse) policyRes.getBody();
        assertThat(policyDto).isNotNull();
        assertThat(policyDto.ttlMinutes()).isEqualTo(1440);
        assertThat(policyDto.activeSessions()).hasSize(2);

        MockHttpServletRequest badPolicy = new MockHttpServletRequest("POST", "/api/session/policy");
        badPolicy.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, fam1);
        badPolicy.setContentType("application/json");
        badPolicy.setContent("{\"ttlMinutes\":5}".getBytes(StandardCharsets.UTF_8));
        assertProblem(controller.updatePolicy(badPolicy, ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");

        MockHttpServletRequest okPolicy = new MockHttpServletRequest("POST", "/api/session/policy");
        okPolicy.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, fam1);
        okPolicy.setContentType("application/json");
        okPolicy.setContent("{\"ttlMinutes\":60}".getBytes(StandardCharsets.UTF_8));
        var updatedPolicy = (SessionProbeController.SessionPolicyResponse) controller.updatePolicy(okPolicy, ownerAuth()).getBody();
        assertThat(updatedPolicy).isNotNull();
        assertThat(updatedPolicy.ttlMinutes()).isEqualTo(60);

        // Revoke single non-current family, then revoke-all
        MockHttpServletRequest revokeOne = new MockHttpServletRequest("POST", "/api/session/revoke");
        revokeOne.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, fam1);
        revokeOne.setContentType("application/json");
        revokeOne.setContent(("{\"familyId\":\"" + fam2.familyId() + "\"}").getBytes(StandardCharsets.UTF_8));
        var revokeRes = (SessionProbeController.SessionRevokeResponse) controller.revokeSession(
            revokeOne, new MockHttpServletResponse(), ownerAuth()
        ).getBody();
        assertThat(revokeRes).isNotNull();
        assertThat(revokeRes.revoked()).isTrue();
        assertThat(revokeRes.revokedCurrent()).isFalse();
        assertThat(revokeRes.activeSessions()).hasSize(1);

        MockHttpServletRequest revokeAll = new MockHttpServletRequest("POST", "/api/session/revoke-all");
        revokeAll.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, fam1);
        var revokeAllRes = (SessionProbeController.SessionRevokeAllResponse) controller.revokeAllSessions(
            revokeAll, new MockHttpServletResponse(), ownerAuth()
        ).getBody();
        assertThat(revokeAllRes).isNotNull();
        assertThat(revokeAllRes.revokedCount()).isEqualTo(1);
        assertThat(revokeAllRes.signedOut()).isTrue();

        // Revoked persistent session family attempting /api/session/reauth with valid token -> 401 UNAUTHENTICATED
        // Must validate persistent refreshStepUp BEFORE refreshing HttpSession step-up and invalidate HttpSession immediately.
        var stepUpUpdatedBeforeInvalidation = new java.util.concurrent.atomic.AtomicBoolean(false);
        MockHttpSession boundHttpSession = new MockHttpSession() {
            @Override
            public void setAttribute(@NonNull String name, Object value) {
                if ("opermand.session.authTime".equals(name)) {
                    stepUpUpdatedBeforeInvalidation.set(true);
                }
                super.setAttribute(name, value);
            }
        };
        adapter.markAuthenticated(boundHttpSession, BASE_TIME.minus(Duration.ofHours(1)));
        stepUpUpdatedBeforeInvalidation.set(false);
        boundHttpSession.setAttribute(AdminPersistentSessionService.FAMILY_ID_ATTR, fam1.familyId());

        MockHttpServletRequest revokedReauth = new MockHttpServletRequest("POST", "/api/session/reauth");
        revokedReauth.setSession(boundHttpSession);
        revokedReauth.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, fam1);
        revokedReauth.setRemoteAddr("198.51.100.99");
        revokedReauth.setContentType("application/json");
        revokedReauth.setContent(("{\"token\":\"" + ADMIN_TOKEN + "\"}").getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse revokedRes = new MockHttpServletResponse();
        assertProblem(controller.reauth(revokedReauth, revokedRes, ownerAuth()), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        assertThat(stepUpUpdatedBeforeInvalidation.get()).as("HttpSession step-up must not refresh before persistent refresh succeeds").isFalse();
        assertThat(boundHttpSession.isInvalid()).as("HttpSession must be immediately invalidated on persistent refreshStepUp failure").isTrue();
        assertDualHostCookieDeletion(revokedRes.getHeaders("Set-Cookie"));

        // Same invariant when persistent family is bound only via HttpSession FAMILY_ID_ATTR (without REQ_ATTR_SESSION)
        MockHttpSession attrOnlySession = new MockHttpSession() {
            @Override
            public void setAttribute(@NonNull String name, Object value) {
                if ("opermand.session.authTime".equals(name)) {
                    stepUpUpdatedBeforeInvalidation.set(true);
                }
                super.setAttribute(name, value);
            }
        };
        adapter.markAuthenticated(attrOnlySession, BASE_TIME.minus(Duration.ofHours(1)));
        stepUpUpdatedBeforeInvalidation.set(false);
        attrOnlySession.setAttribute(AdminPersistentSessionService.FAMILY_ID_ATTR, fam1.familyId());
        MockHttpServletRequest attrOnlyReauth = new MockHttpServletRequest("POST", "/api/session/reauth");
        attrOnlyReauth.setSession(attrOnlySession);
        attrOnlyReauth.setRemoteAddr("198.51.100.100");
        attrOnlyReauth.setContentType("application/json");
        attrOnlyReauth.setContent(("{\"token\":\"" + ADMIN_TOKEN + "\"}").getBytes(StandardCharsets.UTF_8));
        assertProblem(controller.reauth(attrOnlyReauth, new MockHttpServletResponse(), ownerAuth()), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        assertThat(stepUpUpdatedBeforeInvalidation.get()).isFalse();
        assertThat(attrOnlySession.isInvalid()).isTrue();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0349")
    @Test
    @DisplayName("Rejects malformed reauth, policy, and revoke payloads, query strings, wrong media types, stale step-up, and unauthenticated callers")
    void sessionApiInputAndAuthBoundaries() throws Exception {
        Clock fixedClock = Clock.fixed(BASE_TIME, ZoneOffset.UTC);
        var store = new io.github.jaeseongs95.opermand.app.session.InMemoryAdminSessionStore();
        WebSecuritySettings tokenCfg = settings(AdminAuthMode.TOKEN);
        BrowserSessionAdapter tokenAdapter = new BrowserSessionAdapter(fixedClock, tokenCfg, store);
        AdminPersistentSessionService persistent = newPersistentService(tokenCfg, store, fixedClock);
        SessionProbeController noStoreController = new SessionProbeController(tokenCfg, tokenAdapter);
        SessionProbeController controller = new SessionProbeController(
            tokenCfg, tokenAdapter, providerOf(persistent), null, null
        );

        MockHttpServletRequest anonReq = new MockHttpServletRequest("POST", "/api/session/policy");
        assertProblem(controller.getPolicy(anonReq, null), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        assertProblem(controller.updatePolicy(anonReq, null), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        assertProblem(controller.revokeSession(anonReq, new MockHttpServletResponse(), null), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        assertProblem(controller.revokeAllSessions(anonReq, new MockHttpServletResponse(), null), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        assertProblem(controller.reauth(anonReq, new MockHttpServletResponse(), null), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");

        MockHttpSession staleSession = new MockHttpSession();
        tokenAdapter.markAuthenticated(staleSession, BASE_TIME.minus(Duration.ofHours(1)));
        var fam = persistent.issueSession(new MockHttpServletRequest("POST", "/login/token"), new MockHttpServletResponse(), "owner", AdminAuthMode.TOKEN, BASE_TIME.minus(Duration.ofHours(1)));

        // Query string rejected on all endpoints
        MockHttpServletRequest qsReq = new MockHttpServletRequest("GET", "/api/session/policy");
        qsReq.setQueryString("x=1");
        qsReq.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, fam);
        assertProblem(controller.getPolicy(qsReq, ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
        qsReq.setMethod("POST");
        qsReq.setContentType("application/json");
        assertProblem(controller.reauth(qsReq, new MockHttpServletResponse(), ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
        assertProblem(controller.updatePolicy(qsReq, ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
        assertProblem(controller.revokeSession(qsReq, new MockHttpServletResponse(), ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
        assertProblem(controller.revokeAllSessions(qsReq, new MockHttpServletResponse(), ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");

        // Wrong content type & stale step-up & missing store
        MockHttpServletRequest plainPolicy = new MockHttpServletRequest("POST", "/api/session/policy");
        plainPolicy.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, fam);
        plainPolicy.setContentType("text/plain");
        assertProblem(controller.updatePolicy(plainPolicy, ownerAuth()), HttpStatus.UNSUPPORTED_MEDIA_TYPE, "INVALID_OPERATION_INPUT");

        MockHttpServletRequest stalePolicy = new MockHttpServletRequest("POST", "/api/session/policy");
        stalePolicy.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, fam);
        stalePolicy.setContentType("application/json");
        stalePolicy.setContent("{\"ttlMinutes\":60}".getBytes(StandardCharsets.UTF_8));
        assertProblem(controller.updatePolicy(stalePolicy, ownerAuth()), HttpStatus.FORBIDDEN, "OWNER_REAUTH_REQUIRED");

        // Refresh step-up, then check 503 without store and malformed policy/revoke JSON bodies
        MockHttpServletRequest goodReauth = new MockHttpServletRequest("POST", "/api/session/reauth");
        goodReauth.setSession(staleSession);
        goodReauth.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, fam);
        goodReauth.setContentType("application/json");
        goodReauth.setContent(("{\"token\":\"" + ADMIN_TOKEN + "\"}").getBytes(StandardCharsets.UTF_8));
        assertThat(controller.reauth(goodReauth, new MockHttpServletResponse(), ownerAuth()).getStatusCode()).isEqualTo(HttpStatus.OK);
        var updatedFam = AdminPersistentSessionService.currentRecord(goodReauth).orElseThrow();

        MockHttpServletRequest noStoreReq = new MockHttpServletRequest("POST", "/api/session/policy");
        noStoreReq.setSession(staleSession);
        noStoreReq.setContentType("application/json");
        noStoreReq.setContent("{\"ttlMinutes\":60}".getBytes(StandardCharsets.UTF_8));
        assertThat(noStoreController.getPolicy(noStoreReq, ownerAuth()).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertProblem(noStoreController.updatePolicy(noStoreReq, ownerAuth()), HttpStatus.SERVICE_UNAVAILABLE, "SESSION_STORE_UNAVAILABLE");
        assertProblem(noStoreController.revokeSession(noStoreReq, new MockHttpServletResponse(), ownerAuth()), HttpStatus.SERVICE_UNAVAILABLE, "SESSION_STORE_UNAVAILABLE");
        assertProblem(noStoreController.revokeAllSessions(noStoreReq, new MockHttpServletResponse(), ownerAuth()), HttpStatus.SERVICE_UNAVAILABLE, "SESSION_STORE_UNAVAILABLE");

        for (String badJson : List.of("", "[]")) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/session/policy");
            req.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, updatedFam);
            req.setContentType("application/json");
            req.setContent(badJson.getBytes(StandardCharsets.UTF_8));
            assertProblem(controller.updatePolicy(req, ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_JSON");
        }
        for (String badJson : List.of("{\"extra\":1}", "{\"ttlMinutes\":\"60\"}")) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/session/policy");
            req.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, updatedFam);
            req.setContentType("application/json");
            req.setContent(badJson.getBytes(StandardCharsets.UTF_8));
            assertProblem(controller.updatePolicy(req, ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
        }

        for (String badRevoke : List.of("", "[]")) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/session/revoke");
            req.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, updatedFam);
            req.setContentType("application/json");
            req.setContent(badRevoke.getBytes(StandardCharsets.UTF_8));
            assertProblem(controller.revokeSession(req, new MockHttpServletResponse(), ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_JSON");
        }
        for (String badRevoke : List.of("{\"other\":\"1\"}", "{\"familyId\":\"  \"}", "{\"familyId\":\"" + "x".repeat(40) + "\"}")) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/session/revoke");
            req.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, updatedFam);
            req.setContentType("application/json");
            req.setContent(badRevoke.getBytes(StandardCharsets.UTF_8));
            assertProblem(controller.revokeSession(req, new MockHttpServletResponse(), ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
        }

        // Revoke current session clears session + cookie
        MockHttpServletRequest revokeSelf = new MockHttpServletRequest("POST", "/api/session/revoke");
        revokeSelf.setSession(staleSession);
        revokeSelf.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, updatedFam);
        revokeSelf.setContentType("application/json");
        revokeSelf.setContent(("{\"familyId\":\"" + updatedFam.familyId() + "\"}").getBytes(StandardCharsets.UTF_8));
        var selfRes = (SessionProbeController.SessionRevokeResponse) controller.revokeSession(revokeSelf, new MockHttpServletResponse(), ownerAuth()).getBody();
        assertThat(selfRes).isNotNull();
        assertThat(selfRes.revoked()).isTrue();
        assertThat(selfRes.revokedCurrent()).isTrue();
        assertThat(staleSession.isInvalid()).isTrue();

        // OIDC mode reauth requires fresh auth_time
        WebSecuritySettings oidcCfg = settings(AdminAuthMode.OIDC);
        BrowserSessionAdapter oidcAdapter = new BrowserSessionAdapter(fixedClock, oidcCfg, null);
        SessionProbeController oidcCtrl = new SessionProbeController(oidcCfg, oidcAdapter);
        MockHttpSession oidcSession = new MockHttpSession();
        oidcAdapter.markAuthenticated(oidcSession, BASE_TIME.minus(Duration.ofHours(1)));
        MockHttpServletRequest oidcReauth = new MockHttpServletRequest("POST", "/api/session/reauth");
        oidcReauth.setSession(oidcSession);
        oidcReauth.setContentType("application/json");
        oidcReauth.setContent("{}".getBytes(StandardCharsets.UTF_8));
        assertProblem(oidcCtrl.reauth(oidcReauth, new MockHttpServletResponse(), ownerAuth()), HttpStatus.FORBIDDEN, "OWNER_REAUTH_REQUIRED");
        oidcAdapter.markAuthenticated(oidcSession, BASE_TIME);
        assertThat(oidcCtrl.reauth(oidcReauth, new MockHttpServletResponse(), ownerAuth()).getStatusCode()).isEqualTo(HttpStatus.OK);

        // Non-identity Content-Encoding, oversize body, malformed reauth tokens, and non-owner ROLE_VIEWER rejection
        var liveFam = persistent.issueSession(new MockHttpServletRequest("POST", "/login/token"), new MockHttpServletResponse(), "owner", AdminAuthMode.TOKEN, BASE_TIME);
        MockHttpServletRequest gzipPolicy = new MockHttpServletRequest("POST", "/api/session/policy");
        gzipPolicy.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, liveFam);
        gzipPolicy.addHeader("Content-Encoding", "gzip");
        gzipPolicy.setContentType("application/json");
        assertProblem(controller.updatePolicy(gzipPolicy, ownerAuth()), HttpStatus.UNSUPPORTED_MEDIA_TYPE, "INVALID_OPERATION_INPUT");

        byte[] oversized = new byte[17_000];
        java.util.Arrays.fill(oversized, (byte) ' ');
        MockHttpServletRequest hugePolicy = new MockHttpServletRequest("POST", "/api/session/policy");
        hugePolicy.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, liveFam);
        hugePolicy.setContentType("application/json");
        hugePolicy.setContent(oversized);
        assertProblem(controller.updatePolicy(hugePolicy, ownerAuth()), HttpStatus.CONTENT_TOO_LARGE, "INVALID_OPERATION_INPUT");

        MockHttpServletRequest hugeRevoke = new MockHttpServletRequest("POST", "/api/session/revoke");
        hugeRevoke.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, liveFam);
        hugeRevoke.setContentType("application/json");
        hugeRevoke.setContent(oversized);
        assertProblem(controller.revokeSession(hugeRevoke, new MockHttpServletResponse(), ownerAuth()), HttpStatus.CONTENT_TOO_LARGE, "INVALID_OPERATION_INPUT");

        MockHttpServletRequest hugeReauth = new MockHttpServletRequest("POST", "/api/session/reauth");
        hugeReauth.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, liveFam);
        hugeReauth.setContentType("application/json");
        hugeReauth.setContent(oversized);
        assertProblem(controller.reauth(hugeReauth, new MockHttpServletResponse(), ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");

        int badIp = 10;
        for (String badReauth : List.of("[]", "{", "{\"token\":\"a\"} trailing")) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/session/reauth");
            req.setRemoteAddr("198.51.100." + (badIp++));
            req.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, liveFam);
            req.setContentType("application/json");
            req.setContent(badReauth.getBytes(StandardCharsets.UTF_8));
            assertProblem(controller.reauth(req, new MockHttpServletResponse(), ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_JSON");
        }
        for (String badReauth : List.of("{\"token\":123}", "{\"other\":\"x\"}")) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/session/reauth");
            req.setRemoteAddr("198.51.100." + (badIp++));
            req.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, liveFam);
            req.setContentType("application/json");
            req.setContent(badReauth.getBytes(StandardCharsets.UTF_8));
            assertProblem(controller.reauth(req, new MockHttpServletResponse(), ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
        }

        // Principal identity + non-owner ROLE_VIEWER rejected
        var viewerAuth = new TestingAuthenticationToken("viewer", null, List.of(new SimpleGrantedAuthority("ROLE_VIEWER")));
        viewerAuth.setAuthenticated(true);
        assertProblem(controller.getPolicy(goodReauth, viewerAuth), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");

        var principalAuth = new TestingAuthenticationToken(new AdminPrincipal.OwnerToken(), null, List.of(new SimpleGrantedAuthority("ROLE_OWNER")));
        principalAuth.setAuthenticated(true);
        MockHttpServletRequest okPolicyReq = new MockHttpServletRequest("POST", "/api/session/policy");
        okPolicyReq.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, liveFam);
        okPolicyReq.setContentType("application/json");
        okPolicyReq.setContent("{\"ttlMinutes\":120}".getBytes(StandardCharsets.UTF_8));
        assertThat(controller.updatePolicy(okPolicyReq, principalAuth).getStatusCode()).isEqualTo(HttpStatus.OK);

        // Additional real protocol boundaries: pre-throttled reauth IP, OIDC persistent family stale/fresh,
        // revoke Content-Type & null response checks, malformed trailing/overflow/duplicate JSON, and convenience DTO constructors.
        LoginThrottle reauthThrottle = new LoginThrottle(fixedClock);
        SessionProbeController throttledCtrl = new SessionProbeController(
            tokenCfg, tokenAdapter, providerOf(persistent), providerOf(reauthThrottle), null
        );
        SourceAddressKey throttledKey = SourceAddressKey.fromRemoteAddr("203.0.113.77").scoped("reauth");
        for (int i = 0; i < LoginThrottle.FAILURE_THRESHOLD; i++) {
            reauthThrottle.recordFailure(throttledKey);
        }
        MockHttpServletRequest preThrottledReq = new MockHttpServletRequest("POST", "/api/session/reauth");
        preThrottledReq.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, liveFam);
        preThrottledReq.setRemoteAddr("203.0.113.77");
        preThrottledReq.setContentType("application/json");
        preThrottledReq.setContent(("{\"token\":\"" + ADMIN_TOKEN + "\"}").getBytes(StandardCharsets.UTF_8));
        assertProblem(throttledCtrl.reauth(preThrottledReq, new MockHttpServletResponse(), ownerAuth()), HttpStatus.TOO_MANY_REQUESTS, "LOGIN_THROTTLED", true);

        // OIDC mode with persistent session family (stale -> 403, fresh -> 200)
        var oidcStore = new io.github.jaeseongs95.opermand.app.session.InMemoryAdminSessionStore();
        AdminPersistentSessionService oidcPersistent = newPersistentService(oidcCfg, oidcStore, fixedClock);
        SessionProbeController oidcPersistCtrl = new SessionProbeController(oidcCfg, oidcAdapter, providerOf(oidcPersistent));
        var staleOidcFam = oidcPersistent.issueSession(new MockHttpServletRequest("POST", "/login/oidc"), new MockHttpServletResponse(), "owner-sub", AdminAuthMode.OIDC, BASE_TIME.minus(Duration.ofHours(1)));
        var freshOidcFam = oidcPersistent.issueSession(new MockHttpServletRequest("POST", "/login/oidc"), new MockHttpServletResponse(), "owner-sub", AdminAuthMode.OIDC, BASE_TIME);
        MockHttpServletRequest oidcPersistReq = new MockHttpServletRequest("POST", "/api/session/reauth");
        oidcPersistReq.setContentType("application/json");
        oidcPersistReq.setContent("{}".getBytes(StandardCharsets.UTF_8));
        oidcPersistReq.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, staleOidcFam);
        assertProblem(oidcPersistCtrl.reauth(oidcPersistReq, new MockHttpServletResponse(), ownerAuth()), HttpStatus.FORBIDDEN, "OWNER_REAUTH_REQUIRED");
        oidcPersistReq.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, freshOidcFam);
        assertThat(oidcPersistCtrl.reauth(oidcPersistReq, new MockHttpServletResponse(), ownerAuth()).getStatusCode()).isEqualTo(HttpStatus.OK);

        // Revoke non-JSON Content-Type -> 415, null Content-Type -> 415, null response on revoke-all -> 503
        MockHttpServletRequest badCtRevoke = new MockHttpServletRequest("POST", "/api/session/revoke");
        badCtRevoke.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, liveFam);
        badCtRevoke.setContentType("text/plain");
        assertProblem(controller.revokeSession(badCtRevoke, new MockHttpServletResponse(), ownerAuth()), HttpStatus.UNSUPPORTED_MEDIA_TYPE, "INVALID_OPERATION_INPUT");
        MockHttpServletRequest nullCtPolicy = new MockHttpServletRequest("POST", "/api/session/policy");
        nullCtPolicy.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, liveFam);
        assertProblem(controller.updatePolicy(nullCtPolicy, ownerAuth()), HttpStatus.UNSUPPORTED_MEDIA_TYPE, "INVALID_OPERATION_INPUT");
        assertProblem(controller.revokeAllSessions(okPolicyReq, null, ownerAuth()), HttpStatus.SERVICE_UNAVAILABLE, "SESSION_STORE_UNAVAILABLE");

        // Malformed JSON: syntax error, trailing tokens, duplicate keys, int32 overflow in policy & revoke bodies
        for (String badPol : List.of(
            "{broken",
            "{\"ttlMinutes\":60} extra",
            "{\"ttlMinutes\":60,\"ttlMinutes\":120}"
        )) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/session/policy");
            req.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, liveFam);
            req.setContentType("application/json; charset=utf-8");
            req.setContent(badPol.getBytes(StandardCharsets.UTF_8));
            assertProblem(controller.updatePolicy(req, ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_JSON");
        }
        MockHttpServletRequest overflowPol = new MockHttpServletRequest("POST", "/api/session/policy");
        overflowPol.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, liveFam);
        overflowPol.setContentType("application/json; charset=utf-8");
        overflowPol.setContent("{\"ttlMinutes\":9999999999999}".getBytes(StandardCharsets.UTF_8));
        assertProblem(controller.updatePolicy(overflowPol, ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
        MockHttpServletRequest emptyObjPol = new MockHttpServletRequest("POST", "/api/session/policy");
        emptyObjPol.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, liveFam);
        emptyObjPol.setContentType("application/json; charset=utf-8");
        emptyObjPol.setContent("{}".getBytes(StandardCharsets.UTF_8));
        assertProblem(controller.updatePolicy(emptyObjPol, ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
        String sampleUuid = java.util.UUID.randomUUID().toString();
        for (String badRev : List.of(
            "{broken",
            "{\"familyId\":\"" + sampleUuid + "\"} extra",
            "{\"familyId\":\"" + sampleUuid + "\",\"familyId\":\"" + sampleUuid + "\"}",
            "[]"
        )) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/session/revoke");
            req.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, liveFam);
            req.setContentType("application/json");
            req.setContent(badRev.getBytes(StandardCharsets.UTF_8));
            assertProblem(controller.revokeSession(req, new MockHttpServletResponse(), ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_JSON");
        }
        for (String badRev : List.of(
            "{}",
            "{\"familyId\":\"not-a-uuid\"}",
            "{\"familyId\":\"   \"}",
            "{\"familyId\":123}",
            "{\"other\":\"x\"}"
        )) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/session/revoke");
            req.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, liveFam);
            req.setContentType("application/json");
            req.setContent(badRev.getBytes(StandardCharsets.UTF_8));
            assertProblem(controller.revokeSession(req, new MockHttpServletResponse(), ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
        }
        // Oversized and empty bodies for policy, revoke, and reauth endpoints
        byte[] huge = ("{\"ttlMinutes\":60,\"pad\":\"" + "x".repeat(9_000) + "\"}").getBytes(StandardCharsets.UTF_8);
        MockHttpServletRequest hugePol = new MockHttpServletRequest("POST", "/api/session/policy");
        hugePol.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, liveFam);
        hugePol.setContentType("application/json");
        hugePol.setContent(huge);
        assertProblem(controller.updatePolicy(hugePol, ownerAuth()), HttpStatus.CONTENT_TOO_LARGE, "INVALID_OPERATION_INPUT");

        MockHttpServletRequest emptyPol = new MockHttpServletRequest("POST", "/api/session/policy");
        emptyPol.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, liveFam);
        emptyPol.setContentType("application/json");
        emptyPol.setContent(new byte[0]);
        assertProblem(controller.updatePolicy(emptyPol, ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_JSON");

        MockHttpServletRequest arrPol = new MockHttpServletRequest("POST", "/api/session/policy");
        arrPol.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, liveFam);
        arrPol.setContentType("application/json");
        arrPol.setContent("[]".getBytes(StandardCharsets.UTF_8));
        assertProblem(controller.updatePolicy(arrPol, ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_JSON");

        MockHttpServletRequest hugeRev = new MockHttpServletRequest("POST", "/api/session/revoke");
        hugeRev.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, liveFam);
        hugeRev.setContentType("application/json");
        hugeRev.setContent(huge);
        assertProblem(controller.revokeSession(hugeRev, new MockHttpServletResponse(), ownerAuth()), HttpStatus.CONTENT_TOO_LARGE, "INVALID_OPERATION_INPUT");

        MockHttpServletRequest emptyRev = new MockHttpServletRequest("POST", "/api/session/revoke");
        emptyRev.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, liveFam);
        emptyRev.setContentType("application/json");
        emptyRev.setContent(new byte[0]);
        assertProblem(controller.revokeSession(emptyRev, new MockHttpServletResponse(), ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_JSON");

        // Reauth JSON body edge boundaries: oversized, non-object, trailing token, non-string token, unknown key, broken JSON
        for (String badReauth : List.of("[]", "{\"token\":\"x\"} trailing", "{broken")) {
            MockHttpServletRequest reauthReq = new MockHttpServletRequest("POST", "/api/session/reauth");
            reauthReq.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, liveFam);
            reauthReq.setContentType("application/json");
            reauthReq.setContent(badReauth.getBytes(StandardCharsets.UTF_8));
            assertProblem(controller.reauth(reauthReq, new MockHttpServletResponse(), ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_JSON");
        }
        for (String badReauth : List.of("{\"token\":123}", "{\"unknown\":\"x\"}")) {
            MockHttpServletRequest reauthReq = new MockHttpServletRequest("POST", "/api/session/reauth");
            reauthReq.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, liveFam);
            reauthReq.setContentType("application/json");
            reauthReq.setContent(badReauth.getBytes(StandardCharsets.UTF_8));
            assertProblem(controller.reauth(reauthReq, new MockHttpServletResponse(), ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
        }
        MockHttpServletRequest oversizedReauth = new MockHttpServletRequest("POST", "/api/session/reauth");
        oversizedReauth.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, liveFam);
        oversizedReauth.setContentType("application/json");
        oversizedReauth.setContent(huge);
        assertProblem(controller.reauth(oversizedReauth, new MockHttpServletResponse(), ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");

        // SessionProbeResponse overload constructors preserve contract fields
        var r8 = new SessionProbeController.SessionProbeResponse("token", true, "Bridge", "prod", true, "csrf", true, 900L);
        assertThat(r8.stepUpFresh()).isTrue();
        var r12 = new SessionProbeController.SessionProbeResponse("token", true, "Bridge", "prod", true, "csrf", true, 900L, 1800L, 86400L, "2026-12-02T04:00:00Z", "2026-12-03T04:00:00Z");
        assertThat(r12.maxLifetimeSeconds()).isEqualTo(86400L);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0350")
    @Test
    @DisplayName("GET /api/session computes multiTarget dynamically from live ConfiguredTargets instead of stale startup settings")
    void probeReflectsLiveConfiguredTargetsMultiTarget() {
        BrowserSessionAdapter adapter = new BrowserSessionAdapter(Clock.fixed(BASE_TIME, ZoneOffset.UTC));
        WebSecuritySettings staticSingle = new WebSecuritySettings(
            AdminAuthMode.TOKEN,
            SecretValue.of("mcp-token-0123456789"),
            SecretValue.of(ADMIN_TOKEN),
            "https://admin.opermand.test",
            "",
            "",
            null,
            "",
            null,
            "Opermand Test",
            "prod",
            false
        );
        List<Target> liveTargets = new ArrayList<>();
        liveTargets.add(dummyTarget("t1"));
        ConfiguredTargets configuredTargets = () -> List.copyOf(liveTargets);
        SessionProbeController controller = new SessionProbeController(
            staticSingle, adapter, null, null, null, providerOf(configuredTargets)
        );

        MockHttpSession session = new MockHttpSession();
        adapter.markAuthenticated(session, BASE_TIME);
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/session");
        req.setSession(session);

        assertThat(controller.probe(req, ownerAuth()).multiTarget()).isFalse();
        liveTargets.add(dummyTarget("t2"));
        assertThat(controller.probe(req, ownerAuth()).multiTarget()).isTrue();
        liveTargets.remove(1);
        assertThat(controller.probe(req, ownerAuth()).multiTarget()).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0351")
    @Test
    @DisplayName("POST /api/session/reauth records refusal streaks while throttled and enforces session/persistent combinations")
    void reauthThrottledRefusalRecordingAndSessionCombinations() throws Exception {
        Clock fixedClock = Clock.fixed(BASE_TIME, ZoneOffset.UTC);
        var store = new io.github.jaeseongs95.opermand.app.session.InMemoryAdminSessionStore();
        WebSecuritySettings cfg = settings(AdminAuthMode.TOKEN);
        BrowserSessionAdapter adapter = new BrowserSessionAdapter(fixedClock, cfg, store);
        AdminPersistentSessionService persistent = newPersistentService(cfg, store, fixedClock);
        LoginThrottle throttle = new LoginThrottle(fixedClock);
        List<String> streakEvents = new ArrayList<>();
        LoginRefusalRecorder recorder = new LoginRefusalRecorder(
            new io.github.jaeseongs95.opermand.app.audit.RefusalStreakLog() {
                @Override
                public void record(
                    io.github.jaeseongs95.opermand.app.audit.RefusalStreakKind kind,
                    String sourceKey,
                    String subjectKey,
                    Instant at
                ) {
                    streakEvents.add(kind.name() + ":" + sourceKey);
                }

                @Override
                public void closeOpen(
                    io.github.jaeseongs95.opermand.app.audit.RefusalStreakKind kind,
                    String sourceKey,
                    Instant at
                ) {
                    streakEvents.add("CLOSE:" + kind.name());
                }
            },
            fixedClock
        );
        SessionProbeController controller = new SessionProbeController(
            cfg, adapter, providerOf(persistent), providerOf(throttle), providerOf(recorder)
        );

        var fam = persistent.issueSession(
            new MockHttpServletRequest("POST", "/login/token"),
            new MockHttpServletResponse(),
            "token-owner",
            AdminAuthMode.TOKEN,
            BASE_TIME.minus(Duration.ofHours(1))
        );

        // Pre-throttle IP, then verify an additional reauth attempt records a mismatch streak and returns 429
        SourceAddressKey throttledKey = SourceAddressKey.fromRemoteAddr("203.0.113.88").scoped("reauth");
        for (int i = 0; i < LoginThrottle.FAILURE_THRESHOLD; i++) {
            throttle.recordFailure(throttledKey);
        }
        MockHttpServletRequest throttledReq = new MockHttpServletRequest("POST", "/api/session/reauth");
        throttledReq.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, fam);
        throttledReq.setRemoteAddr("203.0.113.88");
        throttledReq.setContentType("application/json");
        throttledReq.setContent(("{\"token\":\"" + ADMIN_TOKEN + "\"}").getBytes(StandardCharsets.UTF_8));
        assertProblem(controller.reauth(throttledReq, new MockHttpServletResponse(), ownerAuth()), HttpStatus.TOO_MANY_REQUESTS, "LOGIN_THROTTLED", true);
        assertThat(streakEvents).hasSize(1);

        // Reject unauthenticated Authentication, unauthenticated HttpSession, and expired HttpSession on reauth
        var unauthedAuth = new TestingAuthenticationToken("owner", null, List.of(new SimpleGrantedAuthority("ROLE_OWNER")));
        unauthedAuth.setAuthenticated(false);
        MockHttpServletRequest unauthedAuthReq = new MockHttpServletRequest("POST", "/api/session/reauth");
        unauthedAuthReq.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, fam);
        assertProblem(controller.reauth(unauthedAuthReq, new MockHttpServletResponse(), unauthedAuth), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");

        MockHttpServletRequest unauthedHttpReq = new MockHttpServletRequest("POST", "/api/session/reauth");
        unauthedHttpReq.setSession(new MockHttpSession());
        assertProblem(controller.reauth(unauthedHttpReq, new MockHttpServletResponse(), ownerAuth()), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");

        MockHttpSession expiredSession = new MockHttpSession();
        BrowserSessionAdapter oldAdapter = new BrowserSessionAdapter(Clock.fixed(BASE_TIME.minus(Duration.ofHours(25)), ZoneOffset.UTC), cfg, store);
        oldAdapter.markAuthenticated(expiredSession, BASE_TIME.minus(Duration.ofHours(25)));
        MockHttpServletRequest expiredReauthReq = new MockHttpServletRequest("POST", "/api/session/reauth");
        expiredReauthReq.setSession(expiredSession);
        assertProblem(controller.reauth(expiredReauthReq, new MockHttpServletResponse(), ownerAuth()), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");

        // Successful token reauth with persistent family and NO HttpSession
        MockHttpServletRequest famOnlyReauth = new MockHttpServletRequest("POST", "/api/session/reauth");
        famOnlyReauth.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, fam);
        famOnlyReauth.setRemoteAddr("198.51.100.201");
        famOnlyReauth.setContentType("application/json");
        famOnlyReauth.setContent(("{\"token\":\"" + ADMIN_TOKEN + "\"}").getBytes(StandardCharsets.UTF_8));
        assertThat(controller.reauth(famOnlyReauth, new MockHttpServletResponse(), ownerAuth()).getStatusCode()).isEqualTo(HttpStatus.OK);

        // Successful token reauth with HttpSession only and blank FAMILY_ID_ATTR (no persistent family bound)
        MockHttpSession httpOnlySession = new MockHttpSession();
        adapter.markAuthenticated(httpOnlySession, BASE_TIME.minus(Duration.ofHours(1)));
        httpOnlySession.setAttribute(AdminPersistentSessionService.FAMILY_ID_ATTR, "   ");
        MockHttpServletRequest httpOnlyReauth = new MockHttpServletRequest("POST", "/api/session/reauth");
        httpOnlyReauth.setSession(httpOnlySession);
        httpOnlyReauth.setRemoteAddr("198.51.100.202");
        httpOnlyReauth.setContentType("application/json");
        httpOnlyReauth.setContent(("{\"token\":\"" + ADMIN_TOKEN + "\"}").getBytes(StandardCharsets.UTF_8));
        assertThat(controller.reauth(httpOnlyReauth, new MockHttpServletResponse(), ownerAuth()).getStatusCode()).isEqualTo(HttpStatus.OK);

        // Revoked persistent family without HttpSession fails with 401 UNAUTHENTICATED cleanly
        persistent.revokeFamily(fam.familyId(), "owner");
        MockHttpServletRequest revokedFamOnlyReq = new MockHttpServletRequest("POST", "/api/session/reauth");
        revokedFamOnlyReq.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, fam);
        revokedFamOnlyReq.setRemoteAddr("198.51.100.203");
        revokedFamOnlyReq.setContentType("application/json");
        revokedFamOnlyReq.setContent(("{\"token\":\"" + ADMIN_TOKEN + "\"}").getBytes(StandardCharsets.UTF_8));
        assertProblem(controller.reauth(revokedFamOnlyReq, new MockHttpServletResponse(), ownerAuth()), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0352")
    @Test
    @DisplayName("Rejects trailing JSON smuggling payloads, int32 underflow, and handles policy/revoke session edge states")
    void rejectsTrailingJsonSmugglingAndExercisesPolicyRevokeEdges() throws Exception {
        Clock fixedClock = Clock.fixed(BASE_TIME, ZoneOffset.UTC);
        var store = new io.github.jaeseongs95.opermand.app.session.InMemoryAdminSessionStore();
        WebSecuritySettings cfg = settings(AdminAuthMode.TOKEN);
        BrowserSessionAdapter adapter = new BrowserSessionAdapter(fixedClock, cfg, store);
        AdminPersistentSessionService persistent = newPersistentService(cfg, store, fixedClock);
        SessionProbeController controller = new SessionProbeController(cfg, adapter, providerOf(persistent));
        SessionProbeController noStoreController = new SessionProbeController(cfg, adapter);

        var fam1 = persistent.issueSession(new MockHttpServletRequest("POST", "/login/token"), new MockHttpServletResponse(), "owner", AdminAuthMode.TOKEN, BASE_TIME);
        var fam2 = persistent.issueSession(new MockHttpServletRequest("POST", "/login/token"), new MockHttpServletResponse(), "owner", AdminAuthMode.TOKEN, BASE_TIME);

        // Trailing valid JSON object smuggling rejected with 400 INVALID_JSON across policy, revoke, and reauth
        MockHttpServletRequest trailingPolicy = new MockHttpServletRequest("POST", "/api/session/policy");
        trailingPolicy.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, fam1);
        trailingPolicy.setContentType("application/json");
        trailingPolicy.setContent("{\"ttlMinutes\":60} {}".getBytes(StandardCharsets.UTF_8));
        assertProblem(controller.updatePolicy(trailingPolicy, ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_JSON");

        MockHttpServletRequest underflowPolicy = new MockHttpServletRequest("POST", "/api/session/policy");
        underflowPolicy.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, fam1);
        underflowPolicy.setContentType("application/json");
        underflowPolicy.setContent("{\"ttlMinutes\":-9999999999999}".getBytes(StandardCharsets.UTF_8));
        assertProblem(controller.updatePolicy(underflowPolicy, ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");

        MockHttpServletRequest trailingRevoke = new MockHttpServletRequest("POST", "/api/session/revoke");
        trailingRevoke.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, fam1);
        trailingRevoke.setContentType("application/json");
        trailingRevoke.setContent(("{\"familyId\":\"" + fam2.familyId() + "\"} {}").getBytes(StandardCharsets.UTF_8));
        assertProblem(controller.revokeSession(trailingRevoke, new MockHttpServletResponse(), ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_JSON");

        MockHttpServletRequest trailingReauth = new MockHttpServletRequest("POST", "/api/session/reauth");
        trailingReauth.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, fam1);
        trailingReauth.setContentType("application/json");
        trailingReauth.setContent(("{\"token\":\"" + ADMIN_TOKEN + "\"} {}").getBytes(StandardCharsets.UTF_8));
        assertProblem(controller.reauth(trailingReauth, new MockHttpServletResponse(), ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_JSON");

        // Identity or blank Content-Encoding and empty query string are accepted
        for (String encoding : List.of("identity", "   ")) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/session/policy");
            req.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, fam1);
            req.setQueryString("");
            req.addHeader("Content-Encoding", encoding);
            req.setContentType("application/json");
            req.setContent("{\"ttlMinutes\":90}".getBytes(StandardCharsets.UTF_8));
            assertThat(controller.updatePolicy(req, ownerAuth()).getStatusCode()).isEqualTo(HttpStatus.OK);
        }

        // isOwnerSessionValid rejects unauthenticated Authentication, missing session, unauthenticated session, and expired session
        var unauthed = new TestingAuthenticationToken("owner", null, List.of(new SimpleGrantedAuthority("ROLE_OWNER")));
        unauthed.setAuthenticated(false);
        assertProblem(controller.getPolicy(new MockHttpServletRequest("GET", "/api/session/policy"), unauthed), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        assertProblem(controller.getPolicy(new MockHttpServletRequest("GET", "/api/session/policy"), ownerAuth()), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");

        MockHttpServletRequest unauthedSessReq = new MockHttpServletRequest("GET", "/api/session/policy");
        unauthedSessReq.setSession(new MockHttpSession());
        assertProblem(controller.getPolicy(unauthedSessReq, ownerAuth()), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");

        MockHttpSession expiredSess = new MockHttpSession();
        new BrowserSessionAdapter(Clock.fixed(BASE_TIME.minus(Duration.ofHours(25)), ZoneOffset.UTC), cfg, store)
            .markAuthenticated(expiredSess, BASE_TIME.minus(Duration.ofHours(25)));
        MockHttpServletRequest expiredPolicyReq = new MockHttpServletRequest("GET", "/api/session/policy");
        expiredPolicyReq.setSession(expiredSess);
        assertProblem(controller.getPolicy(expiredPolicyReq, ownerAuth()), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");

        // buildPolicyResponse with HttpSession-only (persistent store present) and with family-only (no persistent store -> null effectiveExpiresAt)
        MockHttpSession staleHttpSess = new MockHttpSession();
        adapter.markAuthenticated(staleHttpSess, BASE_TIME.minus(Duration.ofHours(1)));
        MockHttpServletRequest httpOnlyPolicyGet = new MockHttpServletRequest("GET", "/api/session/policy");
        httpOnlyPolicyGet.setSession(staleHttpSess);
        var httpOnlyPolicyBody = (SessionProbeController.SessionPolicyResponse) controller.getPolicy(httpOnlyPolicyGet, ownerAuth()).getBody();
        assertThat(httpOnlyPolicyBody).isNotNull();
        assertThat(httpOnlyPolicyBody.effectiveExpiresAt()).isNotNull();

        MockHttpServletRequest famOnlyNoStoreGet = new MockHttpServletRequest("GET", "/api/session/policy");
        famOnlyNoStoreGet.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, fam1);
        assertProblem(noStoreController.getPolicy(famOnlyNoStoreGet, ownerAuth()), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");

        // isStepUpFresh via HttpSession (no persistent family attribute): stale -> 403, fresh -> 200
        MockHttpServletRequest staleHttpPolicyPost = new MockHttpServletRequest("POST", "/api/session/policy");
        staleHttpPolicyPost.setSession(staleHttpSess);
        staleHttpPolicyPost.setContentType("application/json");
        staleHttpPolicyPost.setContent("{\"ttlMinutes\":120}".getBytes(StandardCharsets.UTF_8));
        assertProblem(controller.updatePolicy(staleHttpPolicyPost, ownerAuth()), HttpStatus.FORBIDDEN, "OWNER_REAUTH_REQUIRED");

        MockHttpSession freshHttpSess = new MockHttpSession();
        adapter.markAuthenticated(freshHttpSess, BASE_TIME);
        MockHttpServletRequest freshHttpPolicyPost = new MockHttpServletRequest("POST", "/api/session/policy");
        freshHttpPolicyPost.setSession(freshHttpSess);
        freshHttpPolicyPost.setContentType("application/json");
        freshHttpPolicyPost.setContent("{\"ttlMinutes\":120}".getBytes(StandardCharsets.UTF_8));
        assertThat(controller.updatePolicy(freshHttpPolicyPost, ownerAuth()).getStatusCode()).isEqualTo(HttpStatus.OK);

        // revokeSession from HttpSession without currentFamilyId -> revokedCurrent=false
        MockHttpServletRequest revokeFromHttpOnly = new MockHttpServletRequest("POST", "/api/session/revoke");
        revokeFromHttpOnly.setSession(freshHttpSess);
        revokeFromHttpOnly.setContentType("application/json");
        revokeFromHttpOnly.setContent(("{\"familyId\":\"" + fam2.familyId() + "\"}").getBytes(StandardCharsets.UTF_8));
        var revokeOtherRes = (SessionProbeController.SessionRevokeResponse) controller.revokeSession(
            revokeFromHttpOnly, new MockHttpServletResponse(), ownerAuth()
        ).getBody();
        assertThat(revokeOtherRes).isNotNull();
        assertThat(revokeOtherRes.revoked()).isTrue();
        assertThat(revokeOtherRes.revokedCurrent()).isFalse();

        // revokeSession of current persistent family without HttpSession and with null HttpServletResponse
        MockHttpServletRequest revokeCurrentNoSess = new MockHttpServletRequest("POST", "/api/session/revoke");
        revokeCurrentNoSess.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, fam1);
        revokeCurrentNoSess.setContentType("application/json");
        revokeCurrentNoSess.setContent(("{\"familyId\":\"" + fam1.familyId() + "\"}").getBytes(StandardCharsets.UTF_8));
        var revokeSelfNoSessRes = (SessionProbeController.SessionRevokeResponse) controller.revokeSession(
            revokeCurrentNoSess, null, ownerAuth()
        ).getBody();
        assertThat(revokeSelfNoSessRes).isNotNull();
        assertThat(revokeSelfNoSessRes.revoked()).isTrue();
        assertThat(revokeSelfNoSessRes.revokedCurrent()).isTrue();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0353")
    @Test
    @DisplayName("Self-revoke, revoke-all, and revokeCurrentSession clear both __Host- cookies with Secure even when request.isSecure() is false")
    void sessionRevocationsClearBothHostCookiesWithSecureOnInsecureRequests() throws Exception {
        Clock fixedClock = Clock.fixed(BASE_TIME, ZoneOffset.UTC);
        var store = new io.github.jaeseongs95.opermand.app.session.InMemoryAdminSessionStore();
        WebSecuritySettings cfg = settings(AdminAuthMode.TOKEN);
        BrowserSessionAdapter adapter = new BrowserSessionAdapter(fixedClock, cfg, store);
        AdminPersistentSessionService persistent = newPersistentService(cfg, store, fixedClock);
        SessionProbeController controller = new SessionProbeController(cfg, adapter, providerOf(persistent));

        // 1. Self-revoke on secure=false request clears BOTH __Host-portal-admin and __Host-portal-preauth with Secure (no duplicates)
        var famSelf = persistent.issueSession(new MockHttpServletRequest("POST", "/login/token"), new MockHttpServletResponse(), "owner", AdminAuthMode.TOKEN, BASE_TIME);
        MockHttpServletRequest selfRevokeReq = new MockHttpServletRequest("POST", "/api/session/revoke");
        selfRevokeReq.setSecure(false);
        selfRevokeReq.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, famSelf);
        selfRevokeReq.setContentType("application/json");
        selfRevokeReq.setContent(("{\"familyId\":\"" + famSelf.familyId() + "\"}").getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse selfRevokeRes = new MockHttpServletResponse();
        assertThat(controller.revokeSession(selfRevokeReq, selfRevokeRes, ownerAuth()).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertDualHostCookieDeletion(selfRevokeRes.getHeaders("Set-Cookie"));

        // 2. Revoke-all on secure=false request clears BOTH __Host-portal-admin and __Host-portal-preauth with Secure (no duplicates)
        var famAll = persistent.issueSession(new MockHttpServletRequest("POST", "/login/token"), new MockHttpServletResponse(), "owner", AdminAuthMode.TOKEN, BASE_TIME);
        MockHttpServletRequest revokeAllReq = new MockHttpServletRequest("POST", "/api/session/revoke-all");
        revokeAllReq.setSecure(false);
        revokeAllReq.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, famAll);
        MockHttpServletResponse revokeAllRes = new MockHttpServletResponse();
        assertThat(controller.revokeAllSessions(revokeAllReq, revokeAllRes, ownerAuth()).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertDualHostCookieDeletion(revokeAllRes.getHeaders("Set-Cookie"));

        // 3. Direct revokeCurrentSession on secure=false request also clears BOTH cookies with Secure (no duplicates)
        var famCurr = persistent.issueSession(new MockHttpServletRequest("POST", "/login/token"), new MockHttpServletResponse(), "owner", AdminAuthMode.TOKEN, BASE_TIME);
        MockHttpServletRequest revokeCurrReq = new MockHttpServletRequest("POST", "/logout");
        revokeCurrReq.setSecure(false);
        revokeCurrReq.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, famCurr);
        MockHttpServletResponse revokeCurrRes = new MockHttpServletResponse();
        persistent.revokeCurrentSession(revokeCurrReq, revokeCurrRes);
        assertDualHostCookieDeletion(revokeCurrRes.getHeaders("Set-Cookie"));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0354")
    @Test
    @DisplayName("POST /api/session/reauth, /policy, and /revoke reject duplicate, blank+compressed, and hidden/control Content-Encoding variants with 415")
    void postEndpointsRejectAmbiguousOrHiddenContentEncodingVariants() throws Exception {
        Clock fixedClock = Clock.fixed(BASE_TIME, ZoneOffset.UTC);
        var store = new io.github.jaeseongs95.opermand.app.session.InMemoryAdminSessionStore();
        WebSecuritySettings cfg = settings(AdminAuthMode.TOKEN);
        BrowserSessionAdapter adapter = new BrowserSessionAdapter(fixedClock, cfg, store);
        AdminPersistentSessionService persistent = newPersistentService(cfg, store, fixedClock);
        SessionProbeController controller = new SessionProbeController(cfg, adapter, providerOf(persistent));
        MockHttpSession session = new MockHttpSession();
        adapter.markAuthenticated(session, BASE_TIME);

        List<List<String>> badVariants = List.of(
            List.of("identity", "gzip"),
            List.of("identity", "identity"),
            List.of("", "gzip"),
            List.of("\tidentity"),
            List.of("identity\u0000"),
            List.of("identity\r\n"),
            List.of("identity\u200B"),
            List.of("\u202Eidentity")
        );

        for (List<String> encodings : badVariants) {
            MockHttpServletRequest reauthReq = new MockHttpServletRequest("POST", "/api/session/reauth");
            reauthReq.setSession(session);
            reauthReq.setContentType("application/json");
            reauthReq.setContent(("{\"token\":\"" + ADMIN_TOKEN + "\"}").getBytes(StandardCharsets.UTF_8));
            encodings.forEach(v -> reauthReq.addHeader("Content-Encoding", v));
            assertProblem(controller.reauth(reauthReq, ownerAuth()), HttpStatus.UNSUPPORTED_MEDIA_TYPE, "INVALID_OPERATION_INPUT");

            MockHttpServletRequest policyReq = new MockHttpServletRequest("POST", "/api/session/policy");
            policyReq.setSession(session);
            policyReq.setContentType("application/json");
            policyReq.setContent("{\"ttlMinutes\":120}".getBytes(StandardCharsets.UTF_8));
            encodings.forEach(v -> policyReq.addHeader("Content-Encoding", v));
            assertProblem(controller.updatePolicy(policyReq, ownerAuth()), HttpStatus.UNSUPPORTED_MEDIA_TYPE, "INVALID_OPERATION_INPUT");

            MockHttpServletRequest revokeReq = new MockHttpServletRequest("POST", "/api/session/revoke");
            revokeReq.setSession(session);
            revokeReq.setContentType("application/json");
            revokeReq.setContent("{\"familyId\":\"00000000-0000-0000-0000-000000000001\"}".getBytes(StandardCharsets.UTF_8));
            encodings.forEach(v -> revokeReq.addHeader("Content-Encoding", v));
            assertProblem(controller.revokeSession(revokeReq, new MockHttpServletResponse(), ownerAuth()),
                HttpStatus.UNSUPPORTED_MEDIA_TYPE, "INVALID_OPERATION_INPUT");
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0355")
    @Test
    @DisplayName("POST /api/session/reauth, /policy, and /revoke reject duplicate Content-Type, non-UTF-8 charset, extra params, invalid UTF-8 bytes, duplicate token keys, and non-canonical UUIDs")
    void postEndpointsEnforceSingleContentTypeStrictUtf8DuplicateTokenAndCanonicalUuid() throws Exception {
        Clock fixedClock = Clock.fixed(BASE_TIME, ZoneOffset.UTC);
        var store = new io.github.jaeseongs95.opermand.app.session.InMemoryAdminSessionStore();
        WebSecuritySettings cfg = settings(AdminAuthMode.TOKEN);
        BrowserSessionAdapter adapter = new BrowserSessionAdapter(fixedClock, cfg, store);
        AdminPersistentSessionService persistent = newPersistentService(cfg, store, fixedClock);
        SessionProbeController controller = new SessionProbeController(cfg, adapter, providerOf(persistent));
        MockHttpSession session = new MockHttpSession();
        adapter.markAuthenticated(session, BASE_TIME);

        // 1. Duplicate Content-Type header (via wrapper since MockHttpServletRequest.addHeader overwrites Content-Type) -> 415 across /reauth, /policy, /revoke
        for (List<String> dupValues : List.of(
            List.of("application/json", "text/plain"),
            List.of("application/json", "application/json")
        )) {
            assertProblem(controller.reauth(withDuplicateContentType("/api/session/reauth", session, "{\"token\":\"" + ADMIN_TOKEN + "\"}", dupValues), ownerAuth()),
                HttpStatus.UNSUPPORTED_MEDIA_TYPE, "INVALID_OPERATION_INPUT");
            assertProblem(controller.updatePolicy(withDuplicateContentType("/api/session/policy", session, "{\"ttlMinutes\":120}", dupValues), ownerAuth()),
                HttpStatus.UNSUPPORTED_MEDIA_TYPE, "INVALID_OPERATION_INPUT");
            assertProblem(controller.revokeSession(withDuplicateContentType("/api/session/revoke", session, "{\"familyId\":\"00000000-0000-0000-0000-000000000001\"}", dupValues), new MockHttpServletResponse(), ownerAuth()),
                HttpStatus.UNSUPPORTED_MEDIA_TYPE, "INVALID_OPERATION_INPUT");
        }

        // 2. Non-UTF-8 charset and arbitrary extra parameters -> 415 across /reauth, /policy, /revoke
        for (String badCt : List.of("application/json; charset=iso-8859-1", "application/json; foo=bar", "application/json; charset=utf-8; foo=bar")) {
            assertProblem(controller.reauth(withContentType("/api/session/reauth", session, badCt, "{\"token\":\"" + ADMIN_TOKEN + "\"}"), ownerAuth()),
                HttpStatus.UNSUPPORTED_MEDIA_TYPE, "INVALID_OPERATION_INPUT");
            assertProblem(controller.updatePolicy(withContentType("/api/session/policy", session, badCt, "{\"ttlMinutes\":120}"), ownerAuth()),
                HttpStatus.UNSUPPORTED_MEDIA_TYPE, "INVALID_OPERATION_INPUT");
            assertProblem(controller.revokeSession(withContentType("/api/session/revoke", session, badCt, "{\"familyId\":\"00000000-0000-0000-0000-000000000001\"}"), new MockHttpServletResponse(), ownerAuth()),
                HttpStatus.UNSUPPORTED_MEDIA_TYPE, "INVALID_OPERATION_INPUT");
        }

        // 3. Invalid UTF-8 byte sequence (\xC3\x28) -> 400 INVALID_JSON on reauth, policy, revoke
        byte[] invalidUtf8 = new byte[] {'{', (byte) 0xC3, (byte) 0x28, '}'};
        MockHttpServletRequest badUtf8Reauth = new MockHttpServletRequest("POST", "/api/session/reauth");
        badUtf8Reauth.setSession(session);
        badUtf8Reauth.setContentType("application/json");
        badUtf8Reauth.setContent(invalidUtf8);
        assertProblem(controller.reauth(badUtf8Reauth, ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_JSON");

        MockHttpServletRequest badUtf8Policy = new MockHttpServletRequest("POST", "/api/session/policy");
        badUtf8Policy.setSession(session);
        badUtf8Policy.setContentType("application/json");
        badUtf8Policy.setContent(invalidUtf8);
        assertProblem(controller.updatePolicy(badUtf8Policy, ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_JSON");

        MockHttpServletRequest badUtf8Revoke = new MockHttpServletRequest("POST", "/api/session/revoke");
        badUtf8Revoke.setSession(session);
        badUtf8Revoke.setContentType("application/json");
        badUtf8Revoke.setContent(invalidUtf8);
        assertProblem(controller.revokeSession(badUtf8Revoke, new MockHttpServletResponse(), ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_JSON");

        // 4. Duplicate "token" JSON key -> 400 (never last-key-wins)
        MockHttpServletRequest dupTokenReq = new MockHttpServletRequest("POST", "/api/session/reauth");
        dupTokenReq.setSession(session);
        dupTokenReq.setContentType("application/json");
        dupTokenReq.setContent(("{\"token\":\"wrong\",\"token\":\"" + ADMIN_TOKEN + "\"}").getBytes(StandardCharsets.UTF_8));
        assertProblem(controller.reauth(dupTokenReq, ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_JSON");

        // 5. Non-canonical or whitespace-padded UUID rejected on revoke
        var fam = persistent.issueSession(new MockHttpServletRequest("POST", "/login/token"), new MockHttpServletResponse(), "owner", AdminAuthMode.TOKEN, BASE_TIME);
        for (String badFamilyId : List.of(
            "1-2-3-4-5",
            " " + fam.familyId() + " ",
            fam.familyId().toUpperCase(java.util.Locale.ROOT)
        )) {
            MockHttpServletRequest badUuidReq = new MockHttpServletRequest("POST", "/api/session/revoke");
            badUuidReq.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, fam);
            badUuidReq.setContentType("application/json");
            badUuidReq.setContent(("{\"familyId\":\"" + badFamilyId + "\"}").getBytes(StandardCharsets.UTF_8));
            assertProblem(controller.revokeSession(badUuidReq, new MockHttpServletResponse(), ownerAuth()),
                HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
        }

        // 6. Revoked family attribute rejected by isOwnerSessionValid -> 401 across GET/POST /policy, /revoke, /revoke-all
        persistent.revokeFamily(fam.familyId(), "owner");
        MockHttpServletRequest revokedReq = new MockHttpServletRequest("GET", "/api/session/policy");
        revokedReq.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, fam);
        assertProblem(controller.getPolicy(revokedReq, ownerAuth()), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        MockHttpServletRequest revokedPostPolicy = withContentType("/api/session/policy", null, "application/json", "{\"ttlMinutes\":120}");
        revokedPostPolicy.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, fam);
        assertProblem(controller.updatePolicy(revokedPostPolicy, ownerAuth()), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        MockHttpServletRequest revokedRevoke = withContentType("/api/session/revoke", null, "application/json", "{\"familyId\":\"" + fam.familyId() + "\"}");
        revokedRevoke.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, fam);
        assertProblem(controller.revokeSession(revokedRevoke, new MockHttpServletResponse(), ownerAuth()), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        MockHttpServletRequest revokedRevokeAll = new MockHttpServletRequest("POST", "/api/session/revoke-all");
        revokedRevokeAll.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, fam);
        assertProblem(controller.revokeAllSessions(revokedRevokeAll, new MockHttpServletResponse(), ownerAuth()), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
    }

    private static jakarta.servlet.http.HttpServletRequest withDuplicateContentType(String path, MockHttpSession session, String body, List<String> values) {
        MockHttpServletRequest base = withContentType(path, session, values.getFirst(), body);
        jakarta.servlet.http.HttpServletRequest wrapped = new jakarta.servlet.http.HttpServletRequestWrapper(base) {
            @Override
            public java.util.Enumeration<String> getHeaders(String name) {
                if ("Content-Type".equalsIgnoreCase(name)) {
                    return java.util.Collections.enumeration(values);
                }
                return super.getHeaders(name);
            }
        };
        assertThat(java.util.Collections.list(wrapped.getHeaders("Content-Type"))).hasSize(2);
        return wrapped;
    }

    private static MockHttpServletRequest withContentType(String path, MockHttpSession session, String contentType, String body) {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", path);
        if (session != null) {
            req.setSession(session);
        }
        req.addHeader("Content-Type", contentType);
        req.setContent(body.getBytes(StandardCharsets.UTF_8));
        return req;
    }

    private static void assertDualHostCookieDeletion(List<String> setCookieHeaders) {
        assertThat(setCookieHeaders).hasSize(2);
        assertThat(setCookieHeaders)
            .anySatisfy(h -> assertThat(h)
                .startsWith(BrowserSessionAdapter.COOKIE_NAME + "=")
                .contains("Path=/")
                .contains("Max-Age=0")
                .contains("Secure")
                .contains("HttpOnly")
                .contains("SameSite=Lax"))
            .anySatisfy(h -> assertThat(h)
                .startsWith(BrowserSessionAdapter.PREAUTH_COOKIE_NAME + "=")
                .contains("Path=/")
                .contains("Max-Age=0")
                .contains("Secure")
                .contains("HttpOnly")
                .contains("SameSite=Lax"));
    }

    private static Target dummyTarget(String id) {
        return new Target(
            new TargetId(id),
            new TargetDisplayName(id),
            new ProfileAlias("ro"),
            new ProfileAlias("rw"),
            new ProfileAlias("rev1"),
            Toggle.ON,
            TargetOs.LINUX,
            WindowsRuntime.none(),
            Setting.unset(),
            new CapacityOverride.Inherited(),
            new CapacityOverride.Inherited(),
            new DesktopSettings.NoDesktop(),
            Setting.unset()
        );
    }

    private static AdminPersistentSessionService newPersistentService(
        WebSecuritySettings settings,
        io.github.jaeseongs95.opermand.app.session.AdminSessionStore store,
        Clock clock
    ) {
        var noopTx = new org.springframework.transaction.PlatformTransactionManager() {
            @Override public org.springframework.transaction.@NonNull TransactionStatus getTransaction(org.springframework.transaction.TransactionDefinition def) {
                return new org.springframework.transaction.support.SimpleTransactionStatus();
            }
            @Override public void commit(org.springframework.transaction.@NonNull TransactionStatus status) { }
            @Override public void rollback(org.springframework.transaction.@NonNull TransactionStatus status) { }
        };
        return new AdminPersistentSessionService(
            settings,
            store,
            clock,
            new io.github.jaeseongs95.opermand.app.session.AdminSessionPruneService(store, noopTx)
        );
    }

    private static <T> org.springframework.beans.factory.ObjectProvider<T> providerOf(T instance) {
        return new org.springframework.beans.factory.ObjectProvider<>() {
            @Override public @NonNull T getObject() { return instance; }
            @Override public T getIfAvailable() { return instance; }
            @Override public T getIfUnique() { return instance; }
        };
    }

    private static void assertProblem(ResponseEntity<Object> response, HttpStatus status, String code) {
        assertProblem(response, status, code, false);
    }

    private static void assertProblem(ResponseEntity<Object> response, HttpStatus status, String code, boolean retryable) {
        assertThat(response.getStatusCode()).isEqualTo(status);
        assertThat(response.getBody()).isInstanceOfSatisfying(ProblemDetail.class, problem -> {
            assertThat(problem.getTitle()).isEqualTo(code);
            assertThat(problem.getProperties()).containsEntry("code", code).containsEntry("retryable", retryable);
        });
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-1020")
    @Test
    @DisplayName("policy and revoke reject mid-body session revocation and repeated malformed reauth bodies trigger LOGIN_THROTTLED")
    void policyAndRevokeRejectMidBodyRevocationAndMalformedReauthThrottles() throws Exception {
        var clock = new java.util.concurrent.atomic.AtomicReference<>(BASE_TIME);
        Clock mutableClock = new Clock() {
            @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return clock.get(); }
        };
        var store = new io.github.jaeseongs95.opermand.app.session.InMemoryAdminSessionStore();
        WebSecuritySettings tokenCfg = settings(AdminAuthMode.TOKEN);
        AdminPersistentSessionService persistent = newPersistentService(tokenCfg, store, mutableClock);
        LoginThrottle throttle = new LoginThrottle(mutableClock);
        SessionProbeController ctrl = new SessionProbeController(
            tokenCfg, new BrowserSessionAdapter(mutableClock), providerOf(persistent), providerOf(throttle), null
        );
        var auth = ownerAuth();

        // 1. Mid-body session revocation on POST /api/session/policy must reject with 401 and leave policy unchanged
        int beforeTtl = persistent.currentPolicy().ttlMinutes();
        var policyFam = persistent.issueSession(new MockHttpServletRequest("POST", "/login/token"), new MockHttpServletResponse(), "owner", AdminAuthMode.TOKEN, BASE_TIME);
        String policyBody = "{\"ttlMinutes\":240}";
        MockHttpServletRequest policyReq = new MockHttpServletRequest("POST", "/api/session/policy") {
            private boolean revoked;
            @Override
            public jakarta.servlet.ServletInputStream getInputStream() {
                if (!revoked) {
                    revoked = true;
                    persistent.revokeFamily(policyFam.familyId(), "test-race");
                }
                return super.getInputStream();
            }
        };
        policyReq.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, policyFam);
        policyReq.setContentType("application/json");
        policyReq.setContent(policyBody.getBytes(StandardCharsets.UTF_8));
        assertProblem(ctrl.updatePolicy(policyReq, auth), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        assertThat(persistent.currentPolicy().ttlMinutes()).isEqualTo(beforeTtl);

        // 2. Mid-body session revocation on POST /api/session/revoke must reject with 401 and leave target family active
        var callerFam = persistent.issueSession(new MockHttpServletRequest("POST", "/login/token"), new MockHttpServletResponse(), "owner", AdminAuthMode.TOKEN, BASE_TIME);
        var targetFam = persistent.issueSession(new MockHttpServletRequest("POST", "/login/token"), new MockHttpServletResponse(), "owner", AdminAuthMode.TOKEN, BASE_TIME);
        String revokeBody = "{\"familyId\":\"" + targetFam.familyId() + "\"}";
        MockHttpServletRequest revokeReq = new MockHttpServletRequest("POST", "/api/session/revoke") {
            private boolean revoked;
            @Override
            public jakarta.servlet.ServletInputStream getInputStream() {
                if (!revoked) {
                    revoked = true;
                    persistent.revokeFamily(callerFam.familyId(), "test-race");
                }
                return super.getInputStream();
            }
        };
        revokeReq.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, callerFam);
        revokeReq.setContentType("application/json");
        revokeReq.setContent(revokeBody.getBytes(StandardCharsets.UTF_8));
        assertProblem(ctrl.revokeSession(revokeReq, new MockHttpServletResponse(), auth), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        assertThat(persistent.isFamilyStillActive(targetFam)).isTrue();

        // 3. Repeated malformed reauth bodies from the same IP trigger 429 LOGIN_THROTTLED
        var liveFam = persistent.issueSession(new MockHttpServletRequest("POST", "/login/token"), new MockHttpServletResponse(), "owner", AdminAuthMode.TOKEN, BASE_TIME);
        boolean sawThrottled = false;
        for (int i = 0; i < LoginThrottle.FAILURE_THRESHOLD + 2; i++) {
            MockHttpServletRequest badReq = new MockHttpServletRequest("POST", "/api/session/reauth");
            badReq.setRemoteAddr("198.51.100.250");
            badReq.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, liveFam);
            badReq.setContentType("application/json");
            badReq.setContent("{broken".getBytes(StandardCharsets.UTF_8));
            ResponseEntity<Object> resp = ctrl.reauth(badReq, new MockHttpServletResponse(), auth);
            if (resp.getStatusCode() == HttpStatus.TOO_MANY_REQUESTS) {
                assertProblem(resp, HttpStatus.TOO_MANY_REQUESTS, "LOGIN_THROTTLED", true);
                sawThrottled = true;
                break;
            }
            assertProblem(resp, HttpStatus.BAD_REQUEST, "INVALID_JSON");
        }
        assertThat(sawThrottled).isTrue();
    }
}
