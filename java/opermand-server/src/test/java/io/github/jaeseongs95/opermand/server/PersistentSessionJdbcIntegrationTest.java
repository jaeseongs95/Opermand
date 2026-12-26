package io.github.jaeseongs95.opermand.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.session.AdminSessionRevocationReason;
import io.github.jaeseongs95.opermand.domain.id.StreamDigest;
import io.github.jaeseongs95.opermand.web.security.BrowserSessionAdapter;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * End-to-end integration test proving persistent admin sessions work with real JDBC migrations
 * (V1–V16 {@code JdbcAdminSessionStore}) across expiration, downward TTL clamping, config/mode changes,
 * token replay, client fingerprint mismatch, and logout. Rejected requests return clean 401/302 responses
 * and clear cookies instead of throwing DB constraint HTTP 500 errors.
 */
@VeridgerKind("INT")
class PersistentSessionJdbcIntegrationTest {

    private static final String MCP_TOKEN = "mcp-jdbc-session-token";
    private static final String ADMIN_TOKEN = "admin-jdbc-session-token";
    private static final String ADMIN_ORIGIN = "https://admin.opermand.test";
    private static final String CHROME_WIN = "Mozilla/5.0 (Windows NT 10.0) Chrome/131.0 Safari/537.36";
    private static final String FIREFOX_LINUX = "Mozilla/5.0 (X11; Linux x86_64) Firefox/130.0";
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

    @VeridgerCase("SSH_PORTAL-TC-INT-0996")
    @Test
    @DisplayName("Real JDBC persistent sessions handle expiration, TTL clamp, config mismatch, replay, client mismatch, and logout cleanly")
    void persistentSessionLifecycleOverRealJdbc(@TempDir Path root) throws Exception {
        Path dataDir = root.resolve("data");
        Path profiles = Files.writeString(root.resolve("profiles.toml"), MINIMAL_PROFILES_TOML, StandardCharsets.UTF_8);

        Map<String, Object> parentProps = new LinkedHashMap<>();
        parentProps.put("bridge.data.dir", dataDir.toString());
        parentProps.put("bridge.config.path", profiles.toString());
        parentProps.put("bridge.mcp.token", MCP_TOKEN);
        parentProps.put("bridge.admin.token", ADMIN_TOKEN);
        parentProps.put("bridge.admin.origin", ADMIN_ORIGIN);
        parentProps.put("bridge.admin.auth.mode", "token");
        parentProps.put("spring.datasource.url", "jdbc:h2:mem:persist_sess_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        parentProps.put("spring.datasource.username", "sa");
        parentProps.put("spring.datasource.password", "");

        PortalServerApplication app = new PortalServerApplication();
        try (PortalServerApplication.RunningPortal portal = app.start(
            new String[0],
            parentProps,
            Map.of(McpWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
            Map.of(AdminWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
            new Class<?>[0],
            new Class<?>[0]
        )) {
            RestClient adminHttp = RestClient.create("http://127.0.0.1:" + portal.adminPort());
            JdbcTemplate jdbc = portal.parent().getBean(JdbcTemplate.class);

            // 1. Expired family in DB -> PersistentSessionAuthenticationFilter revokes with 'EXPIRED', clears cookie, zero HTTP 500 across /, /login, /api/session, /api/targets
            String expCookie = loginAndExtractPersistentCookie(adminHttp);
            String expFamilyId = familyIdForCookie(jdbc, expCookie);
            LocalDateTime past = LocalDateTime.ofInstant(Instant.now().minusSeconds(120), ZoneOffset.UTC);
            jdbc.update("UPDATE admin_session_family SET expires_at = ? WHERE family_id = ?", past, expFamilyId);

            Reply expiredTargets = getWithCookie(adminHttp, "/api/targets", expCookie, CHROME_WIN);
            assertThat(expiredTargets.status()).isEqualTo(401);
            assertCookieCleared(expiredTargets);
            assertThat(reasonOf(jdbc, expFamilyId)).isEqualTo(AdminSessionRevocationReason.EXPIRED.wire());

            Reply expiredRoot = getWithCookie(adminHttp, "/", expCookie, CHROME_WIN);
            assertThat(expiredRoot.status()).isIn(200, 302, 401);
            Reply expiredLogin = getWithCookie(adminHttp, "/login", expCookie, CHROME_WIN);
            assertThat(expiredLogin.status()).isEqualTo(200);
            Reply expiredProbe = getWithCookie(adminHttp, "/api/session", expCookie, CHROME_WIN);
            assertThat(expiredProbe.status()).isEqualTo(200);
            JsonNode probeJson = MAPPER.readTree(expiredProbe.body());
            assertThat(probeJson.get("authenticated").asBoolean()).isFalse();

            // 2. Downward TTL clamping -> revokes with 'EXPIRED', clears cookie, 401
            String clampCookie = loginAndExtractPersistentCookie(adminHttp);
            String clampFamilyId = familyIdForCookie(jdbc, clampCookie);
            String csrf = MAPPER.readTree(getWithCookie(adminHttp, "/api/session", clampCookie, CHROME_WIN).body()).get("csrfToken").asString();
            Reply policyRes = postJsonWithCookie(adminHttp, "/api/session/policy", clampCookie, csrf, "{\"ttlMinutes\":15}");
            assertThat(policyRes.status()).isEqualTo(200);
            LocalDateTime twentyMinutesAgo = LocalDateTime.ofInstant(Instant.now().minusSeconds(20 * 60L), ZoneOffset.UTC);
            jdbc.update("UPDATE admin_session_family SET created_at = ? WHERE family_id = ?", twentyMinutesAgo, clampFamilyId);

            Reply clampedTargets = getWithCookie(adminHttp, "/api/targets", clampCookie, CHROME_WIN);
            assertThat(clampedTargets.status()).isEqualTo(401);
            assertCookieCleared(clampedTargets);
            assertThat(reasonOf(jdbc, clampFamilyId)).isEqualTo(AdminSessionRevocationReason.EXPIRED.wire());

            // 3. Config fingerprint mismatch -> revokes with 'CONFIG_CHANGED', clears cookie, 401
            String cfgCookie = loginAndExtractPersistentCookie(adminHttp);
            String cfgFamilyId = familyIdForCookie(jdbc, cfgCookie);
            jdbc.update("UPDATE admin_session_family SET config_fingerprint = ? WHERE family_id = ?", "f".repeat(64), cfgFamilyId);

            Reply cfgTargets = getWithCookie(adminHttp, "/api/targets", cfgCookie, CHROME_WIN);
            assertThat(cfgTargets.status()).isEqualTo(401);
            assertCookieCleared(cfgTargets);
            assertThat(reasonOf(jdbc, cfgFamilyId)).isEqualTo(AdminSessionRevocationReason.CONFIG_CHANGED.wire());

            // 4. Token replay outside grace window -> revokes with 'REUSE_DETECTED'
            String reuseCookie = loginAndExtractPersistentCookie(adminHttp);
            String reuseFamilyId = familyIdForCookie(jdbc, reuseCookie);
            jdbc.update("UPDATE admin_session_token SET rotated_at = ? WHERE family_id = ?",
                LocalDateTime.ofInstant(Instant.now().minusSeconds(20), ZoneOffset.UTC), reuseFamilyId);

            Reply replayTargets = getWithCookie(adminHttp, "/api/targets", reuseCookie, CHROME_WIN);
            assertThat(replayTargets.status()).isEqualTo(401);
            assertCookieCleared(replayTargets);
            assertThat(reasonOf(jdbc, reuseFamilyId)).isEqualTo(AdminSessionRevocationReason.REUSE_DETECTED.wire());

            // 5. Client fingerprint mismatch -> revokes with 'CLIENT_MISMATCH'
            String mismatchCookie = loginAndExtractPersistentCookie(adminHttp);
            String mismatchFamilyId = familyIdForCookie(jdbc, mismatchCookie);

            Reply mismatchTargets = getWithCookie(adminHttp, "/api/targets", mismatchCookie, FIREFOX_LINUX);
            assertThat(mismatchTargets.status()).isEqualTo(401);
            assertCookieCleared(mismatchTargets);
            assertThat(reasonOf(jdbc, mismatchFamilyId)).isEqualTo(AdminSessionRevocationReason.CLIENT_MISMATCH.wire());

            // 6. Explicit logout -> revokes with 'LOGOUT'
            String logoutCookie = loginAndExtractPersistentCookie(adminHttp);
            String logoutFamilyId = familyIdForCookie(jdbc, logoutCookie);
            String logoutCsrf = MAPPER.readTree(getWithCookie(adminHttp, "/api/session", logoutCookie, CHROME_WIN).body()).get("csrfToken").asString();
            Reply logoutRes = postJsonWithCookie(adminHttp, "/logout", logoutCookie, logoutCsrf, "");
            assertThat(logoutRes.status()).isIn(200, 302);
            assertCookieCleared(logoutRes);
            assertThat(reasonOf(jdbc, logoutFamilyId)).isEqualTo(AdminSessionRevocationReason.LOGOUT.wire());
        }
    }

    private static String loginAndExtractPersistentCookie(RestClient adminHttp) {
        Reply login = adminHttp.post().uri("/login/token")
            .contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .header(HttpHeaders.ORIGIN, ADMIN_ORIGIN)
            .header(HttpHeaders.USER_AGENT, CHROME_WIN)
            .body("token=" + ADMIN_TOKEN)
            .exchange((req, res) -> new Reply(res.getStatusCode().value(), res.getHeaders(), ""), true);
        assertThat(login.status()).isEqualTo(302);
        List<String> setCookies = login.headers().get(HttpHeaders.SET_COOKIE);
        assertThat(setCookies).isNotNull();
        for (String hdr : setCookies) {
            if (hdr.startsWith(BrowserSessionAdapter.COOKIE_NAME + "=")) {
                int semi = hdr.indexOf(';');
                return semi > 0 ? hdr.substring(0, semi) : hdr;
            }
        }
        throw new AssertionError("Missing persistent admin cookie in login response");
    }

    private static String familyIdForCookie(JdbcTemplate jdbc, String cookieHeader) {
        String raw = cookieHeader.substring((BrowserSessionAdapter.COOKIE_NAME + "=").length());
        String hash = StreamDigest.sha256().update(raw.getBytes(StandardCharsets.UTF_8)).finishSha256().hex();
        return jdbc.queryForObject(
            "SELECT family_id FROM admin_session_token WHERE token_hash = ?",
            String.class,
            hash
        );
    }

    private static String reasonOf(JdbcTemplate jdbc, String familyId) {
        return jdbc.queryForObject(
            "SELECT revocation_reason FROM admin_session_family WHERE family_id = ?",
            String.class,
            familyId
        );
    }

    private static void assertCookieCleared(Reply reply) {
        List<String> cookies = reply.headers().get(HttpHeaders.SET_COOKIE);
        assertThat(cookies).isNotNull()
            .anyMatch(c -> c.startsWith(BrowserSessionAdapter.COOKIE_NAME + "=") && c.contains("Max-Age=0"));
    }

    private static Reply getWithCookie(RestClient client, String path, String cookie, String ua) {
        return client.get().uri(path)
            .header(HttpHeaders.COOKIE, cookie)
            .header(HttpHeaders.USER_AGENT, ua)
            .exchange((req, res) -> new Reply(
                res.getStatusCode().value(),
                res.getHeaders(),
                new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8)
            ), true);
    }

    private static Reply postJsonWithCookie(RestClient client, String path, String cookie, String csrf, String body) {
        return client.post().uri(path)
            .contentType(MediaType.APPLICATION_JSON)
            .header(HttpHeaders.COOKIE, cookie)
            .header(HttpHeaders.ORIGIN, ADMIN_ORIGIN)
            .header("X-CSRF-TOKEN", csrf)
            .header(HttpHeaders.USER_AGENT, CHROME_WIN)
            .body(body)
            .exchange((req, res) -> new Reply(
                res.getStatusCode().value(),
                res.getHeaders(),
                new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8)
            ), true);
    }
}
