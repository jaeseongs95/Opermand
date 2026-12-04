package io.github.jaeseongs95.opermand.server.admin;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.client.RestClient;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.device.DeviceTokenService;
import io.github.jaeseongs95.opermand.domain.device.IssuedDeviceToken;
import io.github.jaeseongs95.opermand.server.AdminWebConfiguration;
import io.github.jaeseongs95.opermand.server.McpWebConfiguration;
import io.github.jaeseongs95.opermand.server.PortalServerApplication;
import io.github.jaeseongs95.opermand.web.security.AdminRouteMatchers;

/**
 * {@code },,,,:
 * verifies the live Admin child context route table, exact 14-route device scope, absence of legacy
 * {@code /api/session/start|logout}, 404 on unconfigured optional services ({@code /api/desktop/*}, {@code /api/environment*}),
 * and strictly read-only {@code GET} semantics against {@code contract/http/admin-routes.json}.
 */
class AdminRoutesContractTest {

    private static final String MCP_TOKEN = "mcp-routes-contract-token";
    private static final String ADMIN_TOKEN = "admin-routes-contract-token";
    private static final String ADMIN_ORIGIN = "https://admin.opermand.test";
    private static final String HEX48 = "a".repeat(48);
    private static final String HEX32 = "b".repeat(32);
    private static final String UUID_V4 = "11111111-2222-4333-8444-555555555555";
    private static final String DEVICE_ID = "AAAAAAAAAAAAAAAAAAAAAA";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static final Set<String> EXPECTED_OWNER_OR_DEVICE = Set.of(
        "GET ^/api/targets$",
        "POST ^/api/files/uploads$",
        "GET ^/api/files/uploads/([a-f0-9]{48})$",
        "POST ^/api/files/uploads/([a-f0-9]{48})/chunks$",
        "POST ^/api/files/uploads/([a-f0-9]{48})/finish$",
        "POST ^/api/files/downloads$",
        "POST ^/api/([a-f0-9]{48})/download$",
        "GET ^/api/operations/by-key$",
        "POST ^/api/operations/watch$",
        "GET ^/api/([a-f0-9]{48})$ with query observe=1",
        "GET ^/api/([a-f0-9]{48})$",
        "POST ^/api/artifacts$",
        "GET ^/api/artifacts/([a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12})$",
        "POST ^/api/artifacts/([a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12})/complete$",
        "PUT ^/api/artifacts/([a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12})/chunks/(0|[1-9][0-9]*)$"
    );

    private static final String MINIMAL_PROFILES_TOML = """
        [[profiles]]
        name = "stub_rw"
        host = "stub.internal"
        port = 22
        user = "ops"
        auth = "password"
        trustedHostKey = "SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"
        readOnly = false
        """;

    private record Reply(int status, String body) {
    }

    @Test
    @DisplayName("verifies admin route registration, 14-route device scope, absent optional routes, and read-only GETs")
    void verifiesAdminRoutesContractAndDeviceScope(@TempDir Path root) throws Exception {
        Path baselineFile = Path.of("..", "opermand-web", "src", "test", "resources", "contract", "http", "admin-routes.json").normalize();
        assertThat(baselineFile).exists();
        JsonNode routes = MAPPER.readTree(Files.readString(baselineFile, StandardCharsets.UTF_8));

        // baseline parity check: exact 14 owner-or-device routes, approve/deny owner-only, 2 download-capability routes
        Set<String> baselineDeviceOpen = new TreeSet<>();
        Set<String> baselineCapability = new TreeSet<>();
        for (JsonNode route : routes) {
            String key = route.path("method").asString() + " " + route.path("pathPattern").asString();
            String auth30 = route.path("auth30").asString();
            if ("owner-or-device".equals(auth30)) {
                baselineDeviceOpen.add(key);
            } else if ("download-capability".equals(auth30)) {
                baselineCapability.add(key);
            }
            if ("^/api/([a-f0-9]{48})/(approve|deny)$".equals(route.path("pathPattern").asString())) {
                assertThat(auth30).isEqualTo("owner");
            }
        }
        assertThat(baselineDeviceOpen).containsExactlyInAnyOrderElementsOf(EXPECTED_OWNER_OR_DEVICE);
        assertThat(baselineCapability).containsExactlyInAnyOrder(
            "GET ^/downloads/([a-f0-9]{48})/([a-f0-9]{32})$",
            "HEAD ^/downloads/([a-f0-9]{48})/([a-f0-9]{32})$"
        );

        Path dataDir = root.resolve("data");
        Path profiles = Files.writeString(root.resolve("profiles.toml"), MINIMAL_PROFILES_TOML, StandardCharsets.UTF_8);
        Map<String, Object> props = baseProps(dataDir, profiles);
        props.put("opermand.env.enabled", "false");

        PortalServerApplication app = new PortalServerApplication();
        try (PortalServerApplication.RunningPortal portal = app.start(
            new String[0],
            props,
            Map.of(McpWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
            Map.of(AdminWebConfiguration.PORT_OVERRIDE_PROPERTY, 0, "opermand.env.enabled", "false")
        )) {
            RequestMappingHandlerMapping mapping = portal.admin().getBean("requestMappingHandlerMapping", RequestMappingHandlerMapping.class);
            Set<String> registeredPaths = new TreeSet<>();
            for (RequestMappingInfo info : mapping.getHandlerMethods().keySet()) {
                registeredPaths.addAll(info.getPatternValues());
            }

            // core U6 admin paths are registered in the live admin child context
            assertThat(registeredPaths).contains(
                "/api/session",
                "/api/targets",
                "/api/targets/manage",
                "/api/pending",
                "/api/requests",
                "/api/operations/by-key",
                "/api/operations/watch",
                "/api/{id:[a-f0-9]{48}}",
                "/api/{id:[a-f0-9]{48}}/source",
                "/api/{id:[a-f0-9]{48}}/approve",
                "/api/{id:[a-f0-9]{48}}/deny",
                "/api/operations/reconciliation",
                "/api/operations/{id:[a-f0-9]{48}}/reconcile",
                "/api/outputs/{id:[a-f0-9]{48}}",
                "/api/history",
                "/api/devices",
                "/api/devices/{id:[A-Za-z0-9_-]{22}}/revoke",
                "/api/files/uploads",
                "/api/files/uploads/{id:[a-f0-9]{48}}",
                "/api/files/uploads/{id:[a-f0-9]{48}}/chunks",
                "/api/files/uploads/{id:[a-f0-9]{48}}/finish",
                "/api/files/downloads",
                "/api/{id:[a-f0-9]{48}}/download",
                "/api/artifacts",
                "/api/artifacts/{uuid:[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}}",
                "/api/artifacts/{uuid:[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}}/chunks/{seq:0|[1-9][0-9]*}",
                "/api/artifacts/{uuid:[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}}/complete",
                "/downloads/{id:[a-f0-9]{48}}/{nonce:[a-f0-9]{32}}",
                "/api/version",
                "/api/capacity",
                "/api/command-policy",
                "/api/command-policy/review",
                "/api/maintenance/capabilities",
                "/api/maintenance/status",
                "/api/maintenance/reserve",
                "/api/maintenance/release",
                "/api/maintenance/preservation/capture",
                "/api/maintenance/preservation/compare",
                "/api/automation-metrics"
            );

            // legacy 2.x session routes are absent
            assertThat(registeredPaths).doesNotContain("/api/session/start", "/api/session/logout");

            // absent optional services (DesktopAdminPort, EnvironmentEditorPort) are NOT registered
            assertThat(registeredPaths).noneMatch(p -> p.startsWith("/api/desktop") || p.startsWith("/api/environment"));

            RestClient adminHttp = RestClient.create("http://127.0.0.1:" + portal.adminPort());
            DeviceTokenService deviceTokens = portal.parent().getBean(DeviceTokenService.class);
            IssuedDeviceToken issued = deviceTokens.issue("contract-device", "owner");
            String deviceAuth = "Bearer " + issued.token();
            String ownerAuth = "Bearer " + ADMIN_TOKEN;

            // & live HTTP 404 verification
            assertThat(send(adminHttp, "POST", "/api/session/start", ownerAuth, "{}").status()).isEqualTo(404);
            assertThat(send(adminHttp, "POST", "/api/session/logout", ownerAuth, "{}").status()).isEqualTo(404);
            assertThat(send(adminHttp, "POST", "/api/desktop/open", ownerAuth, "{}").status()).isEqualTo(404);
            assertThat(send(adminHttp, "GET", "/api/environment", ownerAuth, null).status()).isEqualTo(404);
            assertThat(send(adminHttp, "POST", "/api/environment", ownerAuth, "{}").status()).isEqualTo(404);
            assertThat(send(adminHttp, "POST", "/api/environment/restart", ownerAuth, "{}").status()).isEqualTo(404);

            // all 14 owner-or-device routes pass security with device token (status is NOT 401/403)
            String[][] deviceAllowedCalls = {
                {"GET", "/api/targets", null},
                {"POST", "/api/files/uploads", "{}"},
                {"GET", "/api/files/uploads/" + HEX48, null},
                {"POST", "/api/files/uploads/" + HEX48 + "/chunks", "{}"},
                {"POST", "/api/files/uploads/" + HEX48 + "/finish", "{}"},
                {"POST", "/api/files/downloads", "{}"},
                {"POST", "/api/" + HEX48 + "/download", "{}"},
                {"GET", "/api/operations/by-key?operationKey=0123456789abcdef", null},
                {"POST", "/api/operations/watch", "{\"items\":[{\"id\":\"" + HEX48 + "\"}],\"waitMs\":0}"},
                {"GET", "/api/" + HEX48 + "?observe=1", null},
                {"GET", "/api/" + HEX48, null},
                {"POST", "/api/artifacts", "{}"},
                {"GET", "/api/artifacts/" + UUID_V4, null},
                {"POST", "/api/artifacts/" + UUID_V4 + "/complete", "{}"},
                {"PUT", "/api/artifacts/" + UUID_V4 + "/chunks/0", "raw"}
            };
            for (String[] call : deviceAllowedCalls) {
                Reply r = send(adminHttp, call[0], call[1], deviceAuth, call[2]);
                assertThat(r.status())
                    .as("Device token on %s %s must not be rejected by auth/scope (got %d: %s)", call[0], call[1], r.status(), r.body())
                    .isNotIn(401, 403);
            }

            // Owner-only routes MUST reject device token with 403 FORBIDDEN
            String[][] ownerOnlyCalls = {
                {"GET", "/api/pending", null},
                {"GET", "/api/requests", null},
                {"GET", "/api/history", null},
                {"GET", "/api/devices", null},
                {"POST", "/api/devices", "{\"name\":\"x\"}"},
                {"POST", "/api/devices/" + DEVICE_ID + "/revoke", "{}"},
                {"GET", "/api/operations/reconciliation", null},
                {"POST", "/api/operations/" + HEX48 + "/reconcile", "{\"outcome\":\"failed\"}"},
                {"POST", "/api/" + HEX48 + "/approve", "{}"},
                {"POST", "/api/" + HEX48 + "/deny", "{}"},
                {"GET", "/api/version", null},
                {"GET", "/api/capacity", null},
                {"POST", "/api/capacity", "{}"},
                {"GET", "/api/command-policy", null},
                {"POST", "/api/command-policy/review", "{}"},
                {"GET", "/api/automation-metrics", null},
                {"GET", "/api/targets/manage", null},
                {"POST", "/api/targets/manage", "{}"}
            };
            for (String[] call : ownerOnlyCalls) {
                Reply r = send(adminHttp, call[0], call[1], deviceAuth, call[2]);
                assertThat(r.status())
                    .as("Device token on owner route %s %s must be 403", call[0], call[1])
                    .isEqualTo(403);
            }

            // Maintenance routes MUST reject device token with 401 UNAUTHENTICATED
            for (String path : new String[]{"/api/maintenance/capabilities", "/api/maintenance/status", "/api/maintenance/reserve", "/api/maintenance/release"}) {
                Reply r = send(adminHttp, "POST", path, deviceAuth, "{}");
                assertThat(r.status()).as("Device token on %s must be 401", path).isEqualTo(401);
            }

            // GET endpoints never mutate audit_record or operation rows
            JdbcTemplate jdbc = portal.parent().getBean(JdbcTemplate.class);
            long auditBefore = jdbc.queryForObject("SELECT COUNT(*) FROM audit_record", Long.class);
            long opsBefore = jdbc.queryForObject("SELECT COUNT(*) FROM operation", Long.class);
            for (String getPath : new String[]{
                "/api/targets", "/api/pending", "/api/requests", "/api/history", "/api/devices",
                "/api/operations/reconciliation", "/api/version", "/api/capacity", "/api/command-policy",
                "/api/automation-metrics", "/api/maintenance/capabilities", "/api/maintenance/status"
            }) {
                assertThat(send(adminHttp, "GET", getPath, ownerAuth, null).status())
                    .as("GET %s should succeed", getPath)
                    .isEqualTo(200);
            }
            assertThat(send(adminHttp, "GET", "/api/agent-cli", ownerAuth, null).status()).isEqualTo(404);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_record", Long.class)).isEqualTo(auditBefore);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM operation", Long.class)).isEqualTo(opsBefore);

            // Verify AdminRouteMatchers is wired in admin context
            assertThat(portal.admin().getBean(AdminRouteMatchers.class)).isNotNull();
        }
    }

    private static Reply send(RestClient client, String method, String path, String authorization, String body) {
        if ("GET".equals(method)) {
            var req = client.get().uri(path);
            if (authorization != null) {
                req = req.header(HttpHeaders.AUTHORIZATION, authorization);
            }
            return req.exchange((r, res) -> new Reply(res.getStatusCode().value(), new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8)), true);
        }
        if ("PUT".equals(method)) {
            var req = client.put().uri(path).contentType(MediaType.APPLICATION_OCTET_STREAM);
            if (authorization != null) {
                req = req.header(HttpHeaders.AUTHORIZATION, authorization);
            }
            return req.body(body != null ? body.getBytes(StandardCharsets.UTF_8) : new byte[0])
                .exchange((r, res) -> new Reply(res.getStatusCode().value(), new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8)), true);
        }
        var req = client.post().uri(path).contentType(MediaType.APPLICATION_JSON);
        if (authorization != null) {
            req = req.header(HttpHeaders.AUTHORIZATION, authorization);
        }
        return req.body(body != null ? body : "{}")
            .exchange((r, res) -> new Reply(res.getStatusCode().value(), new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8)), true);
    }

    private static Map<String, Object> baseProps(Path dataDir, Path profiles) {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("bridge.data.dir", dataDir.toString());
        props.put("bridge.config.path", profiles.toString());
        props.put("bridge.mcp.token", MCP_TOKEN);
        props.put("bridge.admin.token", ADMIN_TOKEN);
        props.put("bridge.admin.origin", ADMIN_ORIGIN);
        props.put("bridge.admin.auth.mode", "token");
        props.put("spring.datasource.url", "jdbc:h2:mem:admin_routes_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        props.put("spring.datasource.username", "sa");
        props.put("spring.datasource.password", "");
        return props;
    }
}
