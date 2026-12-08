package io.github.jaeseongs95.opermand.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.device.DeviceTokenService;
import io.github.jaeseongs95.opermand.domain.device.IssuedDeviceToken;
import io.github.jaeseongs95.opermand.web.security.BrowserSessionAdapter;
import io.github.jaeseongs95.opermand.web.security.OidcAdminAuthMethod;
import io.github.jaeseongs95.opermand.web.security.PreAuthSessionGuard;
import io.github.jaeseongs95.opermand.web.security.WebSecuritySettings;

/**
 * end-to-end integration tests over real embedded Tomcat ports
 * for MCP Bearer isolation, admin Bearer/device-token scopes, token login with cookie attributes/fixation/throttling,
 * CSRF & Origin enforcement, anonymous {@code GET /api/session} zero-session guarantee, and OIDC redirect URI pinning +
 * pre-auth session cap.
 */
class AdminAndMcpSecurityIntegrationTest {

    private static final String MCP_TOKEN = "mcp-sec-integration-token";
    private static final String ADMIN_TOKEN = "admin-sec-integration-token";
    private static final String ADMIN_ORIGIN = "https://admin.opermand.test";
    private static final String OP_ID = "a".repeat(48);
    private static final String NONCE = "b".repeat(32);
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static final String MINIMAL_PROFILES_TOML = """
        [[profiles]]
        name = "stub_ro"
        host = "stub.internal"
        port = 22
        user = "ops"
        auth = "password"
        trustedHostKey = "SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"
        readOnly = true
        """;

    private record Reply(int status, HttpHeaders headers, String body) {
    }

    @Configuration(proxyBeanMethods = false)
    static class OidcStubRegistrationConfig {
        @Bean
        ClientRegistrationRepository stubOidcClientRegistrationRepository(WebSecuritySettings settings) {
            ClientRegistration reg = ClientRegistration.withRegistrationId(OidcAdminAuthMethod.REGISTRATION_ID)
                .clientId(settings.oidcClientId())
                .clientSecret("stub-secret")
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri(settings.oidcRedirectUri())
                .scope("openid")
                .authorizationUri("https://idp.example/oauth2/authorize")
                .tokenUri("https://idp.example/oauth2/token")
                .jwkSetUri("https://idp.example/oauth2/jwks")
                .issuerUri(settings.oidcIssuer())
                .userNameAttributeName("sub")
                .build();
            return new InMemoryClientRegistrationRepository(reg);
        }
    }

    @Test
    @DisplayName("& enforces MCP token, admin Bearer, device token scope, browser session/CSRF/Origin, and login throttle")
    void enforcesTokenModeAndDeviceTokenSecurityEndToEnd(@TempDir Path root) throws Exception {
        Path dataDir = root.resolve("data-token");
        Path profiles = Files.writeString(root.resolve("profiles.toml"), MINIMAL_PROFILES_TOML, StandardCharsets.UTF_8);

        Map<String, Object> parentProps = baseProps(dataDir, profiles, "token");
        PortalServerApplication app = new PortalServerApplication();
        try (PortalServerApplication.RunningPortal portal = app.start(
            new String[0],
            parentProps,
            Map.of(McpWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
            Map.of(AdminWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
            new Class<?>[0],
            new Class<?>[0]
        )) {
            RestClient mcpHttp = RestClient.create("http://127.0.0.1:" + portal.mcpPort());
            RestClient adminHttp = RestClient.create("http://127.0.0.1:" + portal.adminPort());
            DeviceTokenService deviceTokens = portal.parent().getBean(DeviceTokenService.class);
            JdbcTemplate jdbc = portal.parent().getBean(JdbcTemplate.class);
            IssuedDeviceToken issued = deviceTokens.issue("workstation-a", "owner");

            // & MCP port accepts only MCP token; rejects admin & device tokens with bare 401
            String initBody = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},\"clientInfo\":{\"name\":\"t\",\"version\":\"1\"}}}";
            assertThat(postJson(mcpHttp, "/mcp", "Bearer " + MCP_TOKEN, null, initBody).status()).isEqualTo(200);
            Reply mcpAdminReject = postJson(mcpHttp, "/mcp", "Bearer " + ADMIN_TOKEN, null, initBody);
            assertThat(mcpAdminReject.status()).isEqualTo(401);
            assertThat(mcpAdminReject.body()).isEmpty();
            Reply mcpDeviceReject = postJson(mcpHttp, "/mcp", "Bearer " + issued.token(), null, initBody);
            assertThat(mcpDeviceReject.status()).isEqualTo(401);
            assertThat(mcpDeviceReject.body()).isEmpty();

            // Admin Bearer token accesses owner routes without setting a session cookie (reaches controller: 404 OPERATION_NOT_FOUND, not 401/403)
            Reply ownerBearer = postJson(adminHttp, "/api/" + OP_ID + "/approve", "Bearer " + ADMIN_TOKEN, null, "{}");
            assertThat(ownerBearer.status()).isEqualTo(404);
            assertThat(MAPPER.readTree(ownerBearer.body()).get("code").asString()).isEqualTo("OPERATION_NOT_FOUND");
            assertThat(ownerBearer.headers().get(HttpHeaders.SET_COOKIE)).isNull();

            // optional Origin mismatch rejected with 403 ORIGIN_REJECTED
            Reply badOriginBearer = postJson(adminHttp, "/api/targets", "Bearer " + ADMIN_TOKEN, "https://evil.example", "{}");
            assertThat(badOriginBearer.status()).isEqualTo(403);
            assertThat(MAPPER.readTree(badOriginBearer.body()).get("code").asString()).isEqualTo("ORIGIN_REJECTED");

            // & Device token allowed on owner-or-device + download-capability, forbidden on owner, 401 on maintenance
            assertThat(get(adminHttp, "/api/targets", "Bearer " + issued.token(), null).status()).isEqualTo(200);
            assertThat(postJson(adminHttp, "/api/" + OP_ID + "/download", "Bearer " + issued.token(), null, "{}").status()).isEqualTo(404);
            assertThat(postJson(adminHttp, "/api/artifacts", "Bearer " + issued.token(), null, "{}").status()).isEqualTo(400);
            assertThat(get(adminHttp, "/downloads/" + OP_ID + "/" + NONCE, null, null).status()).isEqualTo(403);

            Reply deviceApprove = postJson(adminHttp, "/api/" + OP_ID + "/approve", "Bearer " + issued.token(), null, "{}");
            assertThat(deviceApprove.status()).isEqualTo(403);
            assertThat(MAPPER.readTree(deviceApprove.body()).get("code").asString()).isEqualTo("FORBIDDEN");

            Reply deviceListDevices = get(adminHttp, "/api/devices", "Bearer " + issued.token(), null);
            assertThat(deviceListDevices.status()).isEqualTo(403);

            Reply deviceMaint = postJson(adminHttp, "/api/maintenance/status", "Bearer " + issued.token(), null, "{}");
            assertThat(deviceMaint.status()).isEqualTo(401);
            assertThat(postJson(adminHttp, "/api/maintenance/status", "Bearer " + ADMIN_TOKEN, null, "{}").status()).isEqualTo(200);

            // malformed or unknown device token -> 401 and zero audit_refusal_streak rows
            assertThat(get(adminHttp, "/api/targets", "Bearer pdt1.bad.format", null).status()).isEqualTo(401);
            assertThat(get(adminHttp, "/api/targets", "Bearer pdt1." + "Z".repeat(22) + "." + "Y".repeat(43), null).status()).isEqualTo(401);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_refusal_streak WHERE kind = 'DEVICE_TOKEN_REFUSED'", Integer.class)).isZero();

            // after revoke, immediate 401 and single aggregated DEVICE_TOKEN_REFUSED streak row
            deviceTokens.revoke(issued.id(), "owner");
            assertThat(get(adminHttp, "/api/targets", "Bearer " + issued.token(), null).status()).isEqualTo(401);
            assertThat(get(adminHttp, "/api/targets", "Bearer " + issued.token(), null).status()).isEqualTo(401);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_refusal_streak WHERE kind = 'DEVICE_TOKEN_REFUSED'", Integer.class)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT attempt_count FROM audit_refusal_streak WHERE kind = 'DEVICE_TOKEN_REFUSED'", Long.class)).isEqualTo(2L);

            // anonymous GET /api/session never creates a session or returns csrfToken
            for (int i = 0; i < 10; i++) {
                Reply anon = get(adminHttp, "/api/session", null, null);
                assertThat(anon.status()).isEqualTo(200);
                assertThat(anon.headers().get(HttpHeaders.SET_COOKIE)).isNull();
                JsonNode node = MAPPER.readTree(anon.body());
                assertThat(node.get("authenticated").asBoolean()).isFalse();
                assertThat(node.has("csrfToken")).isFalse();
            }

            // & POST /login/token succeeds with Origin -> 302 / + __Host-portal-admin Secure HttpOnly SameSite=Lax
            Reply loginOk = postForm(adminHttp, "/login/token", ADMIN_ORIGIN, null, null, "token=" + ADMIN_TOKEN);
            assertThat(loginOk.status()).isEqualTo(302);
            assertThat(loginOk.headers().getFirst(HttpHeaders.LOCATION)).isEqualTo("/");
            List<String> setCookies = loginOk.headers().get(HttpHeaders.SET_COOKIE);
            assertThat(setCookies).isNotNull().isNotEmpty();
            String sessionCookieHeader = setCookies.stream().filter(c -> c.startsWith(BrowserSessionAdapter.COOKIE_NAME + "=")).findFirst().orElseThrow();
            assertThat(sessionCookieHeader).contains("Path=/").contains("HttpOnly").contains("Secure").containsIgnoringCase("SameSite=Lax");
            String cookiePair = sessionCookieHeader.split(";", 2)[0];

            // Authenticated GET /api/session returns csrfToken
            Reply authedSession = get(adminHttp, "/api/session", null, cookiePair);
            assertThat(authedSession.status()).isEqualTo(200);
            JsonNode sessionJson = MAPPER.readTree(authedSession.body());
            assertThat(sessionJson.get("authenticated").asBoolean()).isTrue();
            String csrfToken = sessionJson.get("csrfToken").asString();
            assertThat(csrfToken).isNotBlank();

            // browser POST without CSRF -> 403 CSRF_REJECTED
            Reply noCsrf = postWithCookie(adminHttp, "/api/" + OP_ID + "/approve", cookiePair, ADMIN_ORIGIN, null);
            assertThat(noCsrf.status()).isEqualTo(403);
            assertThat(MAPPER.readTree(noCsrf.body()).get("code").asString()).isEqualTo("CSRF_REJECTED");

            // browser POST with CSRF but wrong/missing Origin -> 403 ORIGIN_REJECTED
            Reply badOrigin = postWithCookie(adminHttp, "/api/" + OP_ID + "/approve", cookiePair, "https://other.example", csrfToken);
            assertThat(badOrigin.status()).isEqualTo(403);
            assertThat(MAPPER.readTree(badOrigin.body()).get("code").asString()).isEqualTo("ORIGIN_REJECTED");
            Reply noOrigin = postWithCookie(adminHttp, "/api/" + OP_ID + "/approve", cookiePair, null, csrfToken);
            assertThat(noOrigin.status()).isEqualTo(403);

            // browser POST with CSRF + matching Origin passes security and reaches controller (404 OPERATION_NOT_FOUND)
            Reply approved = postWithCookie(adminHttp, "/api/" + OP_ID + "/approve", cookiePair, ADMIN_ORIGIN, csrfToken);
            assertThat(approved.status()).isEqualTo(404);
            assertThat(MAPPER.readTree(approved.body()).get("code").asString()).isEqualTo("OPERATION_NOT_FOUND");

            // browser session + CSRF + Origin on owner-token maintenance route -> 401 UNAUTHENTICATED
            Reply sessionMaint = postWithCookie(adminHttp, "/api/maintenance/status", cookiePair, ADMIN_ORIGIN, csrfToken);
            assertThat(sessionMaint.status()).isEqualTo(401);

            // Browser GET with mismatched Origin rejected by BrowserOriginFilter -> 403 ORIGIN_REJECTED
            Reply badBrowserGetOrigin = adminHttp.get().uri("/api/targets")
                .header(HttpHeaders.COOKIE, cookiePair)
                .header(HttpHeaders.ORIGIN, "https://evil.example")
                .exchange((req, res) -> new Reply(res.getStatusCode().value(), res.getHeaders(), new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8)), true);
            assertThat(badBrowserGetOrigin.status()).isEqualTo(403);
            assertThat(MAPPER.readTree(badBrowserGetOrigin.body()).get("code").asString()).isEqualTo("ORIGIN_REJECTED");

            // Browser POST /logout invalidates session and redirects 302 -> /signed-out
            Reply logout = postWithCookie(adminHttp, "/logout", cookiePair, ADMIN_ORIGIN, csrfToken);
            assertThat(logout.status()).isEqualTo(302);
            assertThat(logout.headers().getFirst(HttpHeaders.LOCATION)).isEqualTo("/signed-out");

            // Reset bearer throttle with valid owner token, then verify blank Bearer returns 401 without throttling
            assertThat(get(adminHttp, "/api/targets", "Bearer " + ADMIN_TOKEN, null).status()).isEqualTo(200);
            Reply blankBearer = get(adminHttp, "/api/targets", "Bearer    ", null);
            assertThat(blankBearer.status()).isEqualTo(401);
            assertThat(MAPPER.readTree(blankBearer.body()).get("code").asString()).isEqualTo("UNAUTHENTICATED");

            // Repeated invalid Bearer attempts trigger 429 LOGIN_THROTTLED and subsequent pre-auth throttle rejection
            for (int i = 1; i <= 4; i++) {
                assertThat(get(adminHttp, "/api/targets", "Bearer invalid-bearer-" + i, null).status()).isEqualTo(401);
            }
            Reply bearerThrottled1 = get(adminHttp, "/api/targets", "Bearer invalid-bearer-5", null);
            assertThat(bearerThrottled1.status()).isEqualTo(429);
            assertThat(MAPPER.readTree(bearerThrottled1.body()).get("code").asString()).isEqualTo("LOGIN_THROTTLED");
            Reply bearerThrottled2 = get(adminHttp, "/api/targets", "Bearer " + ADMIN_TOKEN, null);
            assertThat(bearerThrottled2.status()).isEqualTo(429);
            assertThat(MAPPER.readTree(bearerThrottled2.body()).get("code").asString()).isEqualTo("LOGIN_THROTTLED");

            // wrong tokens -> 401 then 429 LOGIN_THROTTLED on 5th attempt + single streak row
            for (int i = 1; i <= 4; i++) {
                Reply fail = postForm(adminHttp, "/login/token", ADMIN_ORIGIN, null, null, "token=wrong-" + i);
                assertThat(fail.status()).isEqualTo(401);
                assertThat(fail.headers().get(HttpHeaders.SET_COOKIE)).isNull();
            }
            Reply throttled = postForm(adminHttp, "/login/token", ADMIN_ORIGIN, null, null, "token=wrong-5");
            assertThat(throttled.status()).isEqualTo(429);
            assertThat(throttled.headers().getFirst(HttpHeaders.RETRY_AFTER)).isNotBlank();
            assertThat(MAPPER.readTree(throttled.body()).get("code").asString()).isEqualTo("LOGIN_THROTTLED");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_refusal_streak WHERE kind = 'ADMIN_LOGIN_REFUSED'", Integer.class)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT attempt_count FROM audit_refusal_streak WHERE kind = 'ADMIN_LOGIN_REFUSED'", Long.class)).isEqualTo(5L);
        }
    }

    @Test
    @DisplayName("OIDC mode pins redirect_uri to BRIDGE_ADMIN_ORIGIN regardless of Host/X-Forwarded-Host and returns 503 LOGIN_BUSY at pre-auth ceiling")
    void enforcesOidcRedirectUriPinningAndPreAuthCeiling(@TempDir Path root) throws Exception {
        Path dataDir = root.resolve("data-oidc");
        Path profiles = Files.writeString(root.resolve("profiles.toml"), MINIMAL_PROFILES_TOML, StandardCharsets.UTF_8);

        Map<String, Object> parentProps = baseProps(dataDir, profiles, "oidc");
        parentProps.put("bridge.oidc.issuer", "https://idp.example");
        parentProps.put("bridge.oidc.client.id", "opermand-client");
        parentProps.put("bridge.oidc.client.secret", "opermand-client-secret");
        parentProps.put("bridge.oidc.owner.subject", "owner-sub-42");

        PortalServerApplication app = new PortalServerApplication();
        try (PortalServerApplication.RunningPortal portal = app.start(
            new String[0],
            parentProps,
            Map.of(McpWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
            Map.of(AdminWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
            new Class<?>[0],
            new Class<?>[]{OidcStubRegistrationConfig.class}
        )) {
            RestClient adminHttp = RestClient.create("http://127.0.0.1:" + portal.adminPort());

            // B-8a / tampered X-Forwarded-Host / X-Forwarded-Proto cannot change redirect_uri
            Reply authRedirect = adminHttp.get().uri("/oauth2/authorization/oidc")
                .header("X-Forwarded-Host", "evil.attacker.example")
                .header("X-Forwarded-Proto", "http")
                .exchange((request, response) -> new Reply(
                    response.getStatusCode().value(),
                    response.getHeaders(),
                    new String(response.getBody().readAllBytes(), StandardCharsets.UTF_8)
                ), true);
            assertThat(authRedirect.status()).isEqualTo(302);
            String location = authRedirect.headers().getFirst(HttpHeaders.LOCATION);
            assertThat(location)
                .startsWith("https://idp.example/oauth2/authorize")
                .contains("redirect_uri=https://admin.opermand.test/login/oauth2/code/oidc")
                .contains("scope=openid")
                .doesNotContain("evil.attacker.example");

            // saturating PreAuthSessionGuard produces 503 LOGIN_BUSY on new OIDC start
            PreAuthSessionGuard guard = portal.admin().getBean(PreAuthSessionGuard.class);
            for (int i = 0; i < PreAuthSessionGuard.MAX_PRE_AUTH_SESSIONS; i++) {
                guard.registerPreAuthSession(new org.springframework.mock.web.MockHttpSession());
            }
            Reply busy = get(adminHttp, "/oauth2/authorization/oidc", null, null);
            assertThat(busy.status()).isEqualTo(503);
            assertThat(MAPPER.readTree(busy.body()).get("code").asString()).isEqualTo("LOGIN_BUSY");
        }
    }

    @Test
    @DisplayName("Throttles Bearer brute force (429 + Retry-After) and isolates throttle buckets via loopback reverse-proxy X-Forwarded-For when trust-proxy=true")
    void throttlesBearerBruteForceAndIsolatesForwardedClientIps(@TempDir Path root) throws Exception {
        Path dataDir = root.resolve("data-throttle");
        Path profiles = Files.writeString(root.resolve("profiles.toml"), MINIMAL_PROFILES_TOML, StandardCharsets.UTF_8);

        Map<String, Object> props = baseProps(dataDir, profiles, "token");
        props.put("opermand.admin.trust-proxy", "true");

        PortalServerApplication app = new PortalServerApplication();
        try (PortalServerApplication.RunningPortal portal = app.start(
            new String[0],
            props,
            Map.of(McpWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
            Map.of(AdminWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
            new Class<?>[0],
            new Class<?>[0]
        )) {
            RestClient mcpHttp = RestClient.create("http://127.0.0.1:" + portal.mcpPort());
            RestClient adminHttp = RestClient.create("http://127.0.0.1:" + portal.adminPort());
            String attackerIp = "203.0.113.10";
            String ownerIp = "198.51.100.5";

            // Admin Bearer brute force from attacker IP -> 429 LOGIN_THROTTLED on 5th failure
            for (int i = 1; i <= 4; i++) {
                Reply fail = getWithForwarded(adminHttp, "/api/targets", "Bearer wrong-admin-token-" + i, attackerIp);
                assertThat(fail.status()).isEqualTo(401);
            }
            Reply adminThrottled = getWithForwarded(adminHttp, "/api/targets", "Bearer wrong-admin-token-5", attackerIp);
            assertThat(adminThrottled.status()).isEqualTo(429);
            assertThat(adminThrottled.headers().getFirst(HttpHeaders.RETRY_AFTER)).isNotBlank();
            assertThat(MAPPER.readTree(adminThrottled.body()).get("code").asString()).isEqualTo("LOGIN_THROTTLED");

            // POST /login/token?token=<valid> with query string must be rejected (prevents URL/referer/log secret leakage) and throttles on repeated attempts
            for (int i = 1; i <= 4; i++) {
                Reply queryStringToken = postFormForwarded(
                    adminHttp,
                    "/login/token?token=" + ADMIN_TOKEN,
                    ADMIN_ORIGIN,
                    "198.51.100.200",
                    "token=" + ADMIN_TOKEN
                );
                assertThat(queryStringToken.status()).isEqualTo(401);
                assertThat(MAPPER.readTree(queryStringToken.body()).get("code").asString()).isEqualTo("UNAUTHENTICATED");
            }
            Reply queryStringThrottled = postFormForwarded(
                adminHttp,
                "/login/token?token=" + ADMIN_TOKEN,
                ADMIN_ORIGIN,
                "198.51.100.200",
                "token=" + ADMIN_TOKEN
            );
            assertThat(queryStringThrottled.status()).isEqualTo(429);
            assertThat(MAPPER.readTree(queryStringThrottled.body()).get("code").asString()).isEqualTo("LOGIN_THROTTLED");

            // MCP Bearer brute force from attacker IP -> 429 on 5th failure
            String initBody = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},\"clientInfo\":{\"name\":\"t\",\"version\":\"1\"}}}";
            for (int i = 1; i <= 4; i++) {
                Reply fail = postJsonForwarded(mcpHttp, "/mcp", "Bearer wrong-mcp-token-" + i, attackerIp, initBody);
                assertThat(fail.status()).isEqualTo(401);
            }
            Reply mcpThrottled = postJsonForwarded(mcpHttp, "/mcp", "Bearer wrong-mcp-token-5", attackerIp, initBody);
            assertThat(mcpThrottled.status()).isEqualTo(429);
            assertThat(mcpThrottled.headers().getFirst(HttpHeaders.RETRY_AFTER)).isNotBlank();

            // Owner behind same loopback reverse proxy with distinct X-Forwarded-For IP must NOT be locked out
            for (int i = 1; i <= 5; i++) {
                Reply attackerLoginFail = postFormForwarded(adminHttp, "/login/token", ADMIN_ORIGIN, ownerIp + ", " + attackerIp, "token=wrong-" + i);
                assertThat(attackerLoginFail.status()).isEqualTo(i < 5 ? 401 : 429);
            }
            Reply ownerLoginOk = postFormForwarded(adminHttp, "/login/token", ADMIN_ORIGIN, ownerIp, "token=" + ADMIN_TOKEN);
            assertThat(ownerLoginOk.status()).isEqualTo(302);
            Reply ownerBearerOk = getWithForwarded(adminHttp, "/api/targets", "Bearer " + ADMIN_TOKEN, ownerIp);
            assertThat(ownerBearerOk.status()).isEqualTo(200);
            Reply ownerMcpOk = postJsonForwarded(mcpHttp, "/mcp", "Bearer " + MCP_TOKEN, ownerIp, initBody);
            assertThat(ownerMcpOk.status()).isEqualTo(200);
        }
    }

    @Test
    @DisplayName("By default (opermand.admin.trust-proxy omitted/false), loopback X-Forwarded-For spoofing is ignored and shares the direct peer throttle bucket")
    void ignoresForwardedHeadersByDefaultSoSpoofedXffCannotBypassThrottling(@TempDir Path root) throws Exception {
        Path dataDir = root.resolve("data-throttle-default");
        Path profiles = Files.writeString(root.resolve("profiles.toml"), MINIMAL_PROFILES_TOML, StandardCharsets.UTF_8);

        PortalServerApplication app = new PortalServerApplication();
        try (PortalServerApplication.RunningPortal portal = app.start(
            new String[0],
            baseProps(dataDir, profiles, "token"),
            Map.of(McpWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
            Map.of(AdminWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
            new Class<?>[0],
            new Class<?>[0]
        )) {
            RestClient mcpHttp = RestClient.create("http://127.0.0.1:" + portal.mcpPort());
            RestClient adminHttp = RestClient.create("http://127.0.0.1:" + portal.adminPort());

            // Admin Bearer brute force rotating spoofed X-Forwarded-For on every request -> still shares 127.0.0.1 bucket and hits 429 on 5th
            for (int i = 1; i <= 4; i++) {
                Reply fail = getWithForwarded(adminHttp, "/api/targets", "Bearer wrong-admin-" + i, "198.51.100." + (10 + i));
                assertThat(fail.status()).isEqualTo(401);
            }
            Reply adminThrottled = getWithForwarded(adminHttp, "/api/targets", "Bearer wrong-admin-5", "198.51.100.99");
            assertThat(adminThrottled.status()).isEqualTo(429);
            assertThat(adminThrottled.headers().getFirst(HttpHeaders.RETRY_AFTER)).isNotBlank();
            assertThat(MAPPER.readTree(adminThrottled.body()).get("code").asString()).isEqualTo("LOGIN_THROTTLED");
            // Even with a fresh spoofed IP and valid token, direct peer bucket remains throttled
            Reply adminBypassAttempt = getWithForwarded(adminHttp, "/api/targets", "Bearer " + ADMIN_TOKEN, "203.0.113.77");
            assertThat(adminBypassAttempt.status()).isEqualTo(429);

            // MCP Bearer brute force rotating spoofed X-Forwarded-For -> shares direct peer bucket and hits 429 on 5th
            String initBody = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},\"clientInfo\":{\"name\":\"t\",\"version\":\"1\"}}}";
            for (int i = 1; i <= 4; i++) {
                Reply fail = postJsonForwarded(mcpHttp, "/mcp", "Bearer wrong-mcp-" + i, "198.51.100." + (20 + i), initBody);
                assertThat(fail.status()).isEqualTo(401);
            }
            Reply mcpThrottled = postJsonForwarded(mcpHttp, "/mcp", "Bearer wrong-mcp-5", "198.51.100.88", initBody);
            assertThat(mcpThrottled.status()).isEqualTo(429);
            assertThat(mcpThrottled.headers().getFirst(HttpHeaders.RETRY_AFTER)).isNotBlank();
            Reply mcpBypassAttempt = postJsonForwarded(mcpHttp, "/mcp", "Bearer " + MCP_TOKEN, "203.0.113.88", initBody);
            assertThat(mcpBypassAttempt.status()).isEqualTo(429);

            // Form /login/token rotating spoofed X-Forwarded-For -> shares direct peer bucket and hits 429 on 5th
            for (int i = 1; i <= 4; i++) {
                Reply fail = postFormForwarded(adminHttp, "/login/token", ADMIN_ORIGIN, "198.51.100." + (30 + i), "token=wrong-" + i);
                assertThat(fail.status()).isEqualTo(401);
            }
            Reply loginThrottled = postFormForwarded(adminHttp, "/login/token", ADMIN_ORIGIN, "203.0.113.99", "token=wrong-5");
            assertThat(loginThrottled.status()).isEqualTo(429);
            assertThat(MAPPER.readTree(loginThrottled.body()).get("code").asString()).isEqualTo("LOGIN_THROTTLED");
        }
    }

    private static Map<String, Object> baseProps(Path dataDir, Path profiles, String authMode) {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("bridge.data.dir", dataDir.toString());
        props.put("bridge.config.path", profiles.toString());
        props.put("bridge.mcp.token", MCP_TOKEN);
        props.put("bridge.admin.token", ADMIN_TOKEN);
        props.put("bridge.admin.origin", ADMIN_ORIGIN);
        props.put("bridge.admin.auth.mode", authMode);
        props.put("spring.datasource.url", "jdbc:h2:mem:sec_int_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        props.put("spring.datasource.username", "sa");
        props.put("spring.datasource.password", "");
        return props;
    }

    private static Reply get(RestClient client, String path, String authorization, String cookie) {
        var req = client.get().uri(path);
        if (authorization != null) {
            req = req.header(HttpHeaders.AUTHORIZATION, authorization);
        }
        if (cookie != null) {
            req = req.header(HttpHeaders.COOKIE, cookie);
        }
        return req.exchange((request, response) -> new Reply(
            response.getStatusCode().value(),
            response.getHeaders(),
            new String(response.getBody().readAllBytes(), StandardCharsets.UTF_8)
        ), true);
    }

    private static Reply postJson(RestClient client, String path, String authorization, String origin, String body) {
        var req = client.post().uri(path)
            .contentType(MediaType.APPLICATION_JSON)
            .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM);
        if (authorization != null) {
            req = req.header(HttpHeaders.AUTHORIZATION, authorization);
        }
        if (origin != null) {
            req = req.header(HttpHeaders.ORIGIN, origin);
        }
        return req.body(body).exchange((request, response) -> new Reply(
            response.getStatusCode().value(),
            response.getHeaders(),
            new String(response.getBody().readAllBytes(), StandardCharsets.UTF_8)
        ), true);
    }

    private static Reply postForm(RestClient client, String path, String origin, String cookie, String csrf, String formBody) {
        var req = client.post().uri(path).contentType(MediaType.APPLICATION_FORM_URLENCODED);
        if (origin != null) {
            req = req.header(HttpHeaders.ORIGIN, origin);
        }
        if (cookie != null) {
            req = req.header(HttpHeaders.COOKIE, cookie);
        }
        if (csrf != null) {
            req = req.header("X-CSRF-TOKEN", csrf);
        }
        return req.body(formBody).exchange((request, response) -> new Reply(
            response.getStatusCode().value(),
            response.getHeaders(),
            new String(response.getBody().readAllBytes(), StandardCharsets.UTF_8)
        ), true);
    }

    private static Reply getWithForwarded(RestClient client, String path, String authorization, String forwardedFor) {
        return client.get().uri(path)
            .header(HttpHeaders.AUTHORIZATION, authorization)
            .header("X-Forwarded-For", forwardedFor)
            .exchange((request, response) -> new Reply(
                response.getStatusCode().value(),
                response.getHeaders(),
                new String(response.getBody().readAllBytes(), StandardCharsets.UTF_8)
            ), true);
    }

    private static Reply postJsonForwarded(RestClient client, String path, String authorization, String forwardedFor, String body) {
        return client.post().uri(path)
            .contentType(MediaType.APPLICATION_JSON)
            .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
            .header(HttpHeaders.AUTHORIZATION, authorization)
            .header("X-Forwarded-For", forwardedFor)
            .body(body)
            .exchange((request, response) -> new Reply(
                response.getStatusCode().value(),
                response.getHeaders(),
                new String(response.getBody().readAllBytes(), StandardCharsets.UTF_8)
            ), true);
    }

    private static Reply postFormForwarded(RestClient client, String path, String origin, String forwardedFor, String formBody) {
        return client.post().uri(path)
            .contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .header(HttpHeaders.ORIGIN, origin)
            .header("X-Forwarded-For", forwardedFor)
            .body(formBody)
            .exchange((request, response) -> new Reply(
                response.getStatusCode().value(),
                response.getHeaders(),
                new String(response.getBody().readAllBytes(), StandardCharsets.UTF_8)
            ), true);
    }

    private static Reply postWithCookie(RestClient client, String path, String cookie, String origin, String csrf) {
        var req = client.post().uri(path).contentType(MediaType.APPLICATION_JSON).header(HttpHeaders.COOKIE, cookie);
        if (origin != null) {
            req = req.header(HttpHeaders.ORIGIN, origin);
        }
        if (csrf != null) {
            req = req.header("X-CSRF-TOKEN", csrf);
        }
        return req.body("{}").exchange((request, response) -> new Reply(
            response.getStatusCode().value(),
            response.getHeaders(),
            new String(response.getBody().readAllBytes(), StandardCharsets.UTF_8)
        ), true);
    }
}
