package io.github.jaeseongs95.opermand.web.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.web.csrf.DefaultCsrfToken;

import io.github.jaeseongs95.opermand.app.remote.SecretValue;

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

        // Expired session relative to later clock
        BrowserSessionAdapter laterAdapter = new BrowserSessionAdapter(Clock.fixed(BASE_TIME.plus(Duration.ofHours(13)), ZoneOffset.UTC));
        SessionProbeController laterController = new SessionProbeController(settings(AdminAuthMode.TOKEN), laterAdapter);
        assertThat(laterController.probe(validReq, ownerAuth()).authenticated()).isFalse();
    }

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

        // Query param valid token
        MockHttpServletRequest paramOkReq = new MockHttpServletRequest("POST", "/api/session/reauth");
        paramOkReq.setSession(session);
        paramOkReq.setParameter("token", ADMIN_TOKEN);
        assertThat(tokenController.reauth(paramOkReq, ownerAuth()).getStatusCode()).isEqualTo(HttpStatus.OK);

        // Empty body -> 401 UNAUTHENTICATED
        MockHttpServletRequest emptyBodyReq = new MockHttpServletRequest("POST", "/api/session/reauth");
        emptyBodyReq.setSession(session);
        emptyBodyReq.setContent(new byte[0]);
        assertProblem(tokenController.reauth(emptyBodyReq, ownerAuth()), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");

        // Oversized body (> 4096 bytes) -> 400 INVALID_OPERATION_INPUT
        MockHttpServletRequest oversizedReq = new MockHttpServletRequest("POST", "/api/session/reauth");
        oversizedReq.setSession(session);
        oversizedReq.setContent(("{\"token\":\"" + "a".repeat(5000) + "\"}").getBytes(StandardCharsets.UTF_8));
        assertProblem(tokenController.reauth(oversizedReq, ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");

        // Non-object JSON ([]) and malformed JSON ({bad) -> 400 INVALID_JSON
        MockHttpServletRequest arrayReq = new MockHttpServletRequest("POST", "/api/session/reauth");
        arrayReq.setSession(session);
        arrayReq.setContent("[]".getBytes(StandardCharsets.UTF_8));
        assertProblem(tokenController.reauth(arrayReq, ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_JSON");

        MockHttpServletRequest malformedReq = new MockHttpServletRequest("POST", "/api/session/reauth");
        malformedReq.setSession(session);
        malformedReq.setContent("{bad".getBytes(StandardCharsets.UTF_8));
        assertProblem(tokenController.reauth(malformedReq, ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_JSON");

        // Non-string token and unknown JSON property -> 400 INVALID_OPERATION_INPUT
        MockHttpServletRequest nonStringReq = new MockHttpServletRequest("POST", "/api/session/reauth");
        nonStringReq.setSession(session);
        nonStringReq.setContent("{\"token\":123}".getBytes(StandardCharsets.UTF_8));
        assertProblem(tokenController.reauth(nonStringReq, ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");

        MockHttpServletRequest unknownFieldReq = new MockHttpServletRequest("POST", "/api/session/reauth");
        unknownFieldReq.setSession(session);
        unknownFieldReq.setContent("{\"extra\":\"x\"}".getBytes(StandardCharsets.UTF_8));
        assertProblem(tokenController.reauth(unknownFieldReq, ownerAuth()), HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");

        // Wrong token value -> 401 UNAUTHENTICATED
        MockHttpServletRequest wrongTokenReq = new MockHttpServletRequest("POST", "/api/session/reauth");
        wrongTokenReq.setSession(session);
        wrongTokenReq.setContent("{\"token\":\"wrong-token-value-12345\"}".getBytes(StandardCharsets.UTF_8));
        assertProblem(tokenController.reauth(wrongTokenReq, ownerAuth()), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
    }

    private static void assertProblem(ResponseEntity<Object> response, HttpStatus status, String code) {
        assertThat(response.getStatusCode()).isEqualTo(status);
        assertThat(response.getBody()).isInstanceOfSatisfying(ProblemDetail.class, problem -> {
            assertThat(problem.getTitle()).isEqualTo(code);
            assertThat(problem.getProperties()).containsEntry("code", code).containsEntry("retryable", false);
        });
    }
}
