package io.github.jaeseongs95.opermand.server.admin;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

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
import io.github.jaeseongs95.opermand.app.session.AdminSessionFamily;
import io.github.jaeseongs95.opermand.app.session.AdminSessionStore;
import io.github.jaeseongs95.opermand.domain.device.IssuedDeviceToken;
import io.github.jaeseongs95.opermand.server.AdminWebConfiguration;
import io.github.jaeseongs95.opermand.server.McpWebConfiguration;
import io.github.jaeseongs95.opermand.server.PortalServerApplication;
import io.github.jaeseongs95.opermand.web.security.AdminRouteMatchers;
import io.github.jaeseongs95.opermand.web.security.AdminSessionCsrfTokenRepository;
import io.github.jaeseongs95.opermand.web.security.BrowserSessionAdapter;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Verifies the live Admin child context route table, exact device scope, OAuth 2.1 admin route
 * registration and session/CSRF/Origin/step-up contracts, absence of legacy
 * {@code /api/session/start|logout}, 404 on unconfigured optional services ({@code /api/desktop/*}, {@code /api/environment*}),
 * and strictly read-only {@code GET} semantics against {@code contract/http/admin-routes.json}.
 */
@VeridgerKind("INT")
class AdminRoutesContractTest {

    private static final String MCP_TOKEN = "mcp-routes-contract-token";
    private static final String ADMIN_TOKEN = "admin-routes-contract-token";
    private static final String ADMIN_ORIGIN = "https://admin.opermand.test";
    private static final String BROWSER_USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/131.0.0.0 Safari/537.36";
    private static final String HEX48 = "a".repeat(48);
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

    private static final Set<String> EXPECTED_OAUTH_CONTROL_ROUTES = Set.of(
        "GET ^/api/oauth/control$",
        "PUT ^/api/oauth/control/mode$",
        "PUT ^/api/oauth/control/urls$",
        "POST ^/api/oauth/control/revoke-all$",
        "POST ^/api/oauth/control/pending-consents/clear$",
        "POST ^/api/oauth/control/dcr-clients/cleanup$"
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

    private record Reply(int status, HttpHeaders headers, String body) {
    }

    @VeridgerCase({"SSH_PORTAL-TC-INT-1010", "SSH_PORTAL-TC-INT-1185"})
    @Test
    @DisplayName("verifies admin route registration, device scope, OAuth session/step-up contracts, absent optional routes, and read-only GETs")
    void verifiesAdminRoutesContractAndDeviceScope(@TempDir Path root) throws Exception {
        Path baselineFile = Path.of("..", "opermand-web", "src", "test", "resources", "contract", "http", "admin-routes.json").normalize();
        assertThat(baselineFile).exists();
        JsonNode routes = MAPPER.readTree(Files.readString(baselineFile, StandardCharsets.UTF_8));
        verifyBaselineContract(routes);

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

            // core admin and OAuth paths are registered in the live admin child context
            assertThat(registeredPaths).contains(
                "/api/session",
                "/api/session/reauth",
                "/api/source-offer",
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
                "/api/automation-metrics",
                "/oauth/authorize",
                "/api/oauth/consent/current",
                "/api/oauth/clients",
                "/api/oauth/clients/{clientId}",
                "/api/oauth/clients/{clientId}/revoke",
                "/api/oauth/connections",
                "/api/oauth/connections/{familyId}/revoke",
                "/api/oauth/keys",
                "/api/oauth/keys/{keyId}/retire",
                "/api/oauth/keys/{keyId}/force-retire",
                "/api/oauth/policy",
                "/api/oauth/control",
                "/api/oauth/control/mode",
                "/api/oauth/control/urls",
                "/api/oauth/control/revoke-all",
                "/api/oauth/control/pending-consents/clear",
                "/api/oauth/control/dcr-clients/cleanup"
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

            // live HTTP 404 verification for absent legacy and optional routes
            assertThat(send(adminHttp, "POST", "/api/session/start", ownerAuth, "{}").status()).isEqualTo(404);
            assertThat(send(adminHttp, "POST", "/api/session/logout", ownerAuth, "{}").status()).isEqualTo(404);
            assertThat(send(adminHttp, "POST", "/api/desktop/open", ownerAuth, "{}").status()).isEqualTo(404);
            assertThat(send(adminHttp, "GET", "/api/environment", ownerAuth, null).status()).isEqualTo(404);
            assertThat(send(adminHttp, "POST", "/api/environment", ownerAuth, "{}").status()).isEqualTo(404);
            assertThat(send(adminHttp, "POST", "/api/environment/restart", ownerAuth, "{}").status()).isEqualTo(404);

            // all owner-or-device routes pass security with device token (status is NOT 401/403)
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

            // Owner-only routes (including every /api/oauth/** route) MUST reject device token with 403 FORBIDDEN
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
                {"POST", "/api/targets/manage", "{}"},
                {"GET", "/api/oauth/consent/current", null},
                {"POST", "/api/oauth/consent/current", "{\"decision\":\"deny\",\"consentId\":\"c-1\"}"},
                {"GET", "/api/oauth/clients", null},
                {"POST", "/api/oauth/clients", "{\"clientName\":\"c\",\"redirectUris\":[\"http://127.0.0.1/cb\"]}"},
                {"PUT", "/api/oauth/clients/client-1", "{\"clientName\":\"c\",\"redirectUris\":[\"http://127.0.0.1/cb\"]}"},
                {"POST", "/api/oauth/clients/client-1/revoke", "{}"},
                {"GET", "/api/oauth/connections", null},
                {"POST", "/api/oauth/connections/family-1/revoke", "{}"},
                {"GET", "/api/oauth/keys", null},
                {"POST", "/api/oauth/keys/key-1/retire", "{}"},
                {"POST", "/api/oauth/keys/key-1/force-retire", "{}"},
                {"GET", "/api/oauth/policy", null},
                {"PUT", "/api/oauth/policy", "{}"},
                {"GET", "/api/oauth/control", null},
                {"PUT", "/api/oauth/control/mode", "{\"mode\":\"OFF\"}"},
                {"PUT", "/api/oauth/control/urls", "{\"publicUrl\":\"\",\"authorizationUrl\":\"\",\"adminMcpResourceUrl\":\"\"}"},
                {"POST", "/api/oauth/control/revoke-all", "{\"reason\":\"test\"}"},
                {"POST", "/api/oauth/control/pending-consents/clear", "{}"},
                {"POST", "/api/oauth/control/dcr-clients/cleanup", "{}"}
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
            long auditBefore = Objects.requireNonNull(jdbc.queryForObject("SELECT COUNT(*) FROM audit_record", Long.class));
            long opsBefore = Objects.requireNonNull(jdbc.queryForObject("SELECT COUNT(*) FROM operation", Long.class));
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

            verifyOAuthBrowserSessionContract(portal, adminHttp, ownerAuth, jdbc);

            // Verify AdminRouteMatchers is wired in admin context
            assertThat(portal.admin().getBean(AdminRouteMatchers.class)).isNotNull();

            // Bidirectional parity: every live registered (HTTP method, path) pair (excluding /error) matches admin-routes.json
            record DeclaredRoute(String method, java.util.regex.Pattern pattern) { }
            List<DeclaredRoute> declaredAdminRoutes = new java.util.ArrayList<>();
            for (JsonNode route : routes) {
                if (!"admin".equals(route.path("port").asString())) {
                    continue;
                }
                String rawPattern = route.path("pathPattern").asString();
                if (!rawPattern.startsWith("^") || rawPattern.contains(" with query ")) {
                    continue;
                }
                String rawMethod = route.path("method").asString("").trim().toUpperCase(java.util.Locale.ROOT);
                declaredAdminRoutes.add(new DeclaredRoute(rawMethod, java.util.regex.Pattern.compile(rawPattern)));
            }
            for (RequestMappingInfo info : mapping.getHandlerMethods().keySet()) {
                Set<String> methods = info.getMethodsCondition().getMethods().stream()
                    .map(Enum::name)
                    .collect(Collectors.toCollection(TreeSet::new));
                for (String pathPattern : info.getPatternValues()) {
                    if ("/error".equals(pathPattern)) {
                        continue;
                    }
                    String sample = samplePathFor(pathPattern);
                    if (methods.isEmpty()) {
                        boolean matched = declaredAdminRoutes.stream().anyMatch(r -> r.pattern().matcher(sample).matches());
                        assertThat(matched)
                            .as("Live registered admin route %s (sample %s) must match an entry in admin-routes.json", pathPattern, sample)
                            .isTrue();
                    } else {
                        for (String method : methods) {
                            boolean matched = declaredAdminRoutes.stream().anyMatch(r ->
                                r.pattern().matcher(sample).matches() && methodMatches(r.method(), method));
                            assertThat(matched)
                                .as("Live registered admin route %s %s (sample %s) must match method+path in admin-routes.json", method, pathPattern, sample)
                                .isTrue();
                        }
                    }
                }
            }
        }
    }

    private static boolean methodMatches(String declaredMethod, String liveMethod) {
        if ("*".equals(declaredMethod) || declaredMethod.equals(liveMethod)) {
            return true;
        }
        return java.util.Arrays.stream(declaredMethod.split("[/|,]"))
            .map(String::trim)
            .anyMatch(m -> m.equalsIgnoreCase(liveMethod));
    }

    private static String samplePathFor(String pattern) {
        return pattern
            .replace("{id:[a-f0-9]{48}}", HEX48)
            .replace("{id:[A-Za-z0-9_-]{22}}", DEVICE_ID)
            .replace("{id:[a-z][a-z0-9_-]{0,31}}", "alpha")
            .replace("{nonce:[a-f0-9]{32}}", "0".repeat(32))
            .replace("{uuid:[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}}", UUID_V4)
            .replace("{seq:0|[1-9][0-9]*}", "0")
            .replace("{clientId}", "client-1")
            .replace("{familyId}", "family-1")
            .replace("{keyId}", "key-1")
            .replace("{action}", "open")
            .replace("{*path}", "index.js");
    }

    private static void verifyBaselineContract(JsonNode routes) {
        Set<String> baselineDeviceOpen = new TreeSet<>();
        Set<String> baselineCapability = new TreeSet<>();
        Set<String> baselineOAuthControl = new TreeSet<>();
        int baselineOAuthAdminCount = 0;
        for (JsonNode route : routes) {
            String method = route.path("method").asString();
            String pathPattern = route.path("pathPattern").asString();
            String key = method + " " + pathPattern;
            String auth = route.path("auth").asString();
            String auth30 = route.path("auth30").asString();
            String requestShape = route.path("requestShape").asString();
            String responseShape = route.path("responseShape").asString();
            if ("owner-or-device".equals(auth30)) {
                baselineDeviceOpen.add(key);
            } else if ("download-capability".equals(auth30)) {
                baselineCapability.add(key);
            }
            if ("^/api/([a-f0-9]{48})/(approve|deny)$".equals(pathPattern)) {
                assertThat(auth30).isEqualTo("owner");
            }
            if (pathPattern.startsWith("^/api/oauth/")) {
                baselineOAuthAdminCount++;
                assertOAuthBaselineRoute(key, method, auth, auth30, requestShape, responseShape);
                if (pathPattern.startsWith("^/api/oauth/control")) {
                    baselineOAuthControl.add(key);
                }
            }
        }
        assertThat(baselineDeviceOpen).containsExactlyInAnyOrderElementsOf(EXPECTED_OWNER_OR_DEVICE);
        assertThat(baselineCapability).containsExactlyInAnyOrder(
            "GET ^/downloads/([a-f0-9]{48})/([a-f0-9]{32})$",
            "HEAD ^/downloads/([a-f0-9]{48})/([a-f0-9]{32})$"
        );
        assertThat(baselineOAuthControl).containsExactlyInAnyOrderElementsOf(EXPECTED_OAUTH_CONTROL_ROUTES);
        assertThat(baselineOAuthAdminCount).isEqualTo(19);
    }

    private static void assertOAuthBaselineRoute(
        String key,
        String method,
        String auth,
        String auth30,
        String requestShape,
        String responseShape
    ) {
        assertThat(auth30).as("OAuth admin route %s must be owner-only", key).isEqualTo("owner");
        assertThat(auth).as("OAuth admin route %s must document browser OwnerSession-only auth", key).contains("OwnerSession");
        if (!"GET".equals(method)) {
            assertThat(auth)
                .as("Mutating OAuth route %s must document CSRF, Origin, and fresh step-up", key)
                .contains("X-CSRF-TOKEN")
                .contains("Origin == adminOrigin")
                .contains("fresh step-up");
        }
        if ("GET ^/api/oauth/consent/current$".equals(key)) {
            assertThat(responseShape).contains("consentId?");
        } else if ("POST ^/api/oauth/consent/current$".equals(key)) {
            assertThat(requestShape).contains("consentId");
            assertThat(responseShape).contains("redirectUrl?").contains("409").contains("OAUTH_CONSENT_CHANGED");
        } else if ("PUT ^/api/oauth/policy$".equals(key)) {
            assertThat(requestShape).contains("dcrRedirectHosts?");
            assertThat(responseShape).contains("dcrRedirectHosts");
        }
    }

    private static void verifyOAuthBrowserSessionContract(
        PortalServerApplication.RunningPortal portal,
        RestClient adminHttp,
        String ownerAuth,
        JdbcTemplate jdbc
    ) {
        // Browser OwnerSession-only enforcement: stateless owner Bearer token must be rejected with 403 FORBIDDEN
        String[][] browserSessionOnlyOAuthCalls = {
            {"GET", "/api/oauth/policy", null},
            {"PUT", "/api/oauth/policy", "{}"},
            {"GET", "/api/oauth/control", null},
            {"PUT", "/api/oauth/control/mode", "{\"mode\":\"OFF\"}"},
            {"PUT", "/api/oauth/control/urls", "{\"publicUrl\":\"\",\"authorizationUrl\":\"\",\"adminMcpResourceUrl\":\"\"}"},
            {"POST", "/api/oauth/control/revoke-all", "{\"reason\":\"test\"}"},
            {"POST", "/api/oauth/control/pending-consents/clear", "{}"},
            {"POST", "/api/oauth/control/dcr-clients/cleanup", "{}"}
        };
        for (String[] call : browserSessionOnlyOAuthCalls) {
            Reply r = sendJson(adminHttp, call[0], call[1], ownerAuth, call[2]);
            assertThat(r.status())
                .as("Owner Bearer token on browser-session-only route %s %s must be 403", call[0], call[1])
                .isEqualTo(403);
            assertThat(MAPPER.readTree(r.body()).path("code").asString()).isEqualTo("FORBIDDEN");
        }

        // Interactive browser OwnerSession checks: read-only GETs, Origin + CSRF + step-up on /api/oauth/** mutations
        Map<String, String> cookies = loginBrowserSession(adminHttp);
        Reply sessionReply = sendBrowser(adminHttp, "GET", "/api/session", cookies, null, null, null);
        assertThat(sessionReply.status()).isEqualTo(200);
        JsonNode sessionJson = MAPPER.readTree(sessionReply.body());
        assertThat(sessionJson.path("authenticated").asBoolean()).isTrue();
        String csrfToken = sessionJson.path("csrfToken").asString();
        assertThat(csrfToken).isNotBlank();

        long auditBeforeOAuthGets = Objects.requireNonNull(jdbc.queryForObject("SELECT COUNT(*) FROM audit_record", Long.class));
        long opsBeforeOAuthGets = Objects.requireNonNull(jdbc.queryForObject("SELECT COUNT(*) FROM operation", Long.class));
        assertThat(sendBrowser(adminHttp, "GET", "/api/oauth/control", cookies, null, null, null).status()).isEqualTo(200);
        assertThat(sendBrowser(adminHttp, "GET", "/api/oauth/policy", cookies, null, null, null).status()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_record", Long.class)).isEqualTo(auditBeforeOAuthGets);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM operation", Long.class)).isEqualTo(opsBeforeOAuthGets);

        String[][] mutatingOAuthCalls = {
            {"POST", "/api/oauth/consent/current", "{\"decision\":\"deny\",\"consentId\":\"c-1\"}"},
            {"POST", "/api/oauth/clients", "{\"clientName\":\"c\",\"redirectUris\":[\"http://127.0.0.1/cb\"]}"},
            {"PUT", "/api/oauth/clients/client-1", "{\"clientName\":\"c\",\"redirectUris\":[\"http://127.0.0.1/cb\"]}"},
            {"POST", "/api/oauth/clients/client-1/revoke", "{}"},
            {"POST", "/api/oauth/connections/family-1/revoke", "{}"},
            {"POST", "/api/oauth/keys/key-1/retire", "{}"},
            {"POST", "/api/oauth/keys/key-1/force-retire", "{}"},
            {"PUT", "/api/oauth/policy", "{}"},
            {"PUT", "/api/oauth/control/mode", "{\"mode\":\"OFF\"}"},
            {"PUT", "/api/oauth/control/urls", "{\"publicUrl\":\"\",\"authorizationUrl\":\"\",\"adminMcpResourceUrl\":\"\"}"},
            {"POST", "/api/oauth/control/revoke-all", "{\"reason\":\"test\"}"},
            {"POST", "/api/oauth/control/pending-consents/clear", "{}"},
            {"POST", "/api/oauth/control/dcr-clients/cleanup", "{}"}
        };
        for (String[] call : mutatingOAuthCalls) {
            Reply missingOrigin = sendBrowser(adminHttp, call[0], call[1], cookies, null, csrfToken, call[2]);
            assertThat(missingOrigin.status())
                .as("Mutating OAuth route %s %s without Origin must be 403", call[0], call[1])
                .isEqualTo(403);
            assertThat(MAPPER.readTree(missingOrigin.body()).path("code").asString()).isEqualTo("ORIGIN_REJECTED");

            Reply missingCsrf = sendBrowser(adminHttp, call[0], call[1], cookies, ADMIN_ORIGIN, null, call[2]);
            assertThat(missingCsrf.status())
                .as("Mutating OAuth route %s %s without CSRF token must be 403", call[0], call[1])
                .isEqualTo(403);
            assertThat(MAPPER.readTree(missingCsrf.body()).path("code").asString()).isEqualTo("CSRF_REJECTED");
        }

        // Stale step-up re-authentication must reject always-enabled mutating OAuth routes with 403 OWNER_REAUTH_REQUIRED
        AdminSessionStore sessionStore = portal.admin().getBean(AdminSessionStore.class);
        Instant now = portal.parent().getBean(Clock.class).instant();
        List<AdminSessionFamily> liveFamilies = sessionStore.findLiveFamilies(now);
        assertThat(liveFamilies).isNotEmpty();
        for (AdminSessionFamily family : liveFamilies) {
            sessionStore.updateAuthTime(family.familyId(), Instant.EPOCH, now);
        }
        String[][] stepUpOAuthCalls = {
            {"PUT", "/api/oauth/policy", "{}"},
            {"PUT", "/api/oauth/control/mode", "{\"mode\":\"OFF\"}"},
            {"PUT", "/api/oauth/control/urls", "{\"publicUrl\":\"\",\"authorizationUrl\":\"\",\"adminMcpResourceUrl\":\"\"}"},
            {"POST", "/api/oauth/control/revoke-all", "{\"reason\":\"test\"}"},
            {"POST", "/api/oauth/control/pending-consents/clear", "{}"},
            {"POST", "/api/oauth/control/dcr-clients/cleanup", "{}"}
        };
        for (String[] call : stepUpOAuthCalls) {
            Reply staleStepUp = sendBrowser(adminHttp, call[0], call[1], cookies, ADMIN_ORIGIN, csrfToken, call[2]);
            assertThat(staleStepUp.status())
                .as("Mutating OAuth route %s %s with stale step-up must be 403", call[0], call[1])
                .isEqualTo(403);
            assertThat(MAPPER.readTree(staleStepUp.body()).path("code").asString()).isEqualTo("OWNER_REAUTH_REQUIRED");
        }
    }

    private static Reply send(RestClient client, String method, String path, String authorization, String body) {
        return sendWithMediaType(client, method, path, authorization, MediaType.APPLICATION_OCTET_STREAM, body);
    }

    private static Reply sendJson(RestClient client, String method, String path, String authorization, String body) {
        return sendWithMediaType(client, method, path, authorization, MediaType.APPLICATION_JSON, body);
    }

    private static Reply sendWithMediaType(
        RestClient client,
        String method,
        String path,
        String authorization,
        MediaType putContentType,
        String body
    ) {
        if ("GET".equals(method)) {
            var req = client.get().uri(path);
            if (authorization != null) {
                req = req.header(HttpHeaders.AUTHORIZATION, authorization);
            }
            return req.exchange((_, res) -> new Reply(res.getStatusCode().value(), res.getHeaders(), new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8)), true);
        }
        if ("PUT".equals(method)) {
            var req = client.put().uri(path).contentType(putContentType);
            if (authorization != null) {
                req = req.header(HttpHeaders.AUTHORIZATION, authorization);
            }
            return req.body(body != null ? body.getBytes(StandardCharsets.UTF_8) : new byte[0])
                .exchange((_, res) -> new Reply(res.getStatusCode().value(), res.getHeaders(), new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8)), true);
        }
        var req = client.post().uri(path).contentType(MediaType.APPLICATION_JSON);
        if (authorization != null) {
            req = req.header(HttpHeaders.AUTHORIZATION, authorization);
        }
        return req.body(body != null ? body : "{}")
            .exchange((_, res) -> new Reply(res.getStatusCode().value(), res.getHeaders(), new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8)), true);
    }

    private static Map<String, String> loginBrowserSession(RestClient client) {
        Reply login = client.post().uri("/login/token")
            .contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .header(HttpHeaders.ORIGIN, ADMIN_ORIGIN)
            .header(HttpHeaders.USER_AGENT, BROWSER_USER_AGENT)
            .body("token=" + ADMIN_TOKEN)
            .exchange((_, res) -> new Reply(res.getStatusCode().value(), res.getHeaders(), new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8)), true);
        assertThat(login.status()).isEqualTo(302);
        Map<String, String> cookies = new LinkedHashMap<>();
        absorbCookies(cookies, login.headers());
        assertThat(cookies).containsKey(BrowserSessionAdapter.COOKIE_NAME);
        return cookies;
    }

    private static Reply sendBrowser(
        RestClient client,
        String method,
        String path,
        Map<String, String> cookies,
        String origin,
        String csrfToken,
        String body
    ) {
        String cookieHeader = cookies.entrySet().stream()
            .map(e -> e.getKey() + "=" + e.getValue())
            .collect(Collectors.joining("; "));
        Reply reply;
        if ("GET".equals(method)) {
            var req = client.get().uri(path)
                .header(HttpHeaders.USER_AGENT, BROWSER_USER_AGENT)
                .header(HttpHeaders.COOKIE, cookieHeader);
            if (origin != null) {
                req = req.header(HttpHeaders.ORIGIN, origin);
            }
            reply = req.exchange((_, res) -> new Reply(res.getStatusCode().value(), res.getHeaders(), new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8)), true);
        } else if ("PUT".equals(method)) {
            var req = client.put().uri(path)
                .contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.USER_AGENT, BROWSER_USER_AGENT)
                .header(HttpHeaders.COOKIE, cookieHeader);
            if (origin != null) {
                req = req.header(HttpHeaders.ORIGIN, origin);
            }
            if (csrfToken != null) {
                req = req.header(AdminSessionCsrfTokenRepository.CSRF_HEADER_NAME, csrfToken);
            }
            reply = req.body(body != null ? body : "{}")
                .exchange((_, res) -> new Reply(res.getStatusCode().value(), res.getHeaders(), new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8)), true);
        } else {
            var req = client.post().uri(path)
                .contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.USER_AGENT, BROWSER_USER_AGENT)
                .header(HttpHeaders.COOKIE, cookieHeader);
            if (origin != null) {
                req = req.header(HttpHeaders.ORIGIN, origin);
            }
            if (csrfToken != null) {
                req = req.header(AdminSessionCsrfTokenRepository.CSRF_HEADER_NAME, csrfToken);
            }
            reply = req.body(body != null ? body : "{}")
                .exchange((_, res) -> new Reply(res.getStatusCode().value(), res.getHeaders(), new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8)), true);
        }
        absorbCookies(cookies, reply.headers());
        return reply;
    }

    private static void absorbCookies(Map<String, String> cookies, HttpHeaders headers) {
        List<String> setCookies = headers.get(HttpHeaders.SET_COOKIE);
        if (setCookies == null) {
            return;
        }
        for (String header : setCookies) {
            int semi = header.indexOf(';');
            String pair = semi > 0 ? header.substring(0, semi) : header;
            int eq = pair.indexOf('=');
            if (eq > 0) {
                String name = pair.substring(0, eq).trim();
                String value = pair.substring(eq + 1).trim();
                if (value.isEmpty() || header.contains("Max-Age=0")) {
                    cookies.remove(name);
                } else {
                    cookies.put(name, value);
                }
            }
        }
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
