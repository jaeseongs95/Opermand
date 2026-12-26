package io.github.jaeseongs95.opermand.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.sql.DataSource;

import io.modelcontextprotocol.server.McpSyncServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.aop.support.AopUtils;
import org.springframework.transaction.interceptor.BeanFactoryTransactionAttributeSourceAdvisor;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.device.DeviceTokenService;
import io.github.jaeseongs95.opermand.app.maintenance.MaintenanceStore;
import io.github.jaeseongs95.opermand.app.operation.ApprovalJudge;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * verifies the real two-port {@link PortalServerApplication}
 * parent + isolated MCP/admin child contexts, strict bean isolation, standard response headers, Actuator {@code /health}
 * on MCP port only (zero detail disclosure, parent indicator propagation), and clean parent-driven shutdown.
 */
@VeridgerKind("INT")
class TwoPortContextTest {

    private static final String MCP_TOKEN = "mcp-secret-token-for-two-port-test";
    private static final String ADMIN_TOKEN = "admin-secret-token-for-two-port-test";
    private static final String ADMIN_ORIGIN = "https://admin.opermand.test";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private record Reply(int status, HttpHeaders headers, String body) {
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1005")
    @Test
    @DisplayName("& isolates MCP and admin child contexts, exposes minimal /health on MCP port only, and shuts down cleanly")
    void isolatesChildContextsExposesHealthOnMcpPortOnlyAndClosesCleanly(@TempDir Path root) throws Exception {
        Path dataDir = root.resolve("data");
        Path profiles = Files.writeString(root.resolve("profiles.toml"), """
            [[profiles]]
            name = "stub_ro"
            host = "stub.internal"
            port = 22
            user = "ops"
            auth = "password"
            trustedHostKey = "SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"
            readOnly = true
            """, StandardCharsets.UTF_8);

        Map<String, Object> parentProps = new LinkedHashMap<>();
        parentProps.put("bridge.data.dir", dataDir.toString());
        parentProps.put("bridge.config.path", profiles.toString());
        parentProps.put("bridge.mcp.token", MCP_TOKEN);
        parentProps.put("bridge.admin.token", ADMIN_TOKEN);
        parentProps.put("bridge.admin.origin", ADMIN_ORIGIN);
        parentProps.put("bridge.admin.auth.mode", "token");
        parentProps.put("spring.datasource.url", "jdbc:h2:mem:two_port_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        parentProps.put("spring.datasource.username", "sa");
        parentProps.put("spring.datasource.password", "");

        Map<String, Object> mcpOverrides = Map.of(McpWebConfiguration.PORT_OVERRIDE_PROPERTY, 0);
        Map<String, Object> adminOverrides = Map.of(AdminWebConfiguration.PORT_OVERRIDE_PROPERTY, 0);

        PortalServerApplication app = new PortalServerApplication();
        RestClient mcpHttp;
        RestClient adminHttp;
        try (PortalServerApplication.RunningPortal portal = app.start(new String[0], parentProps, mcpOverrides, adminOverrides)) {
            assertThat(portal.mcpPort()).isPositive();
            assertThat(portal.adminPort()).isPositive();
            assertThat(portal.mcpPort()).isNotEqualTo(portal.adminPort());

            // shared parent beans
            DataSource parentDs = portal.parent().getBean(DataSource.class);
            assertThat(portal.mcp().getBean(DataSource.class)).isSameAs(parentDs);
            assertThat(portal.admin().getBean(DataSource.class)).isSameAs(parentDs);

            // strict child context bean isolation (review N14)
            assertThat(portal.mcp().getBeansOfType(McpSyncServer.class)).isNotEmpty();
            assertThat(portal.admin().getBeansOfType(McpSyncServer.class)).isEmpty();
            assertThat(portal.mcp().getBeansOfType(ClientRegistrationRepository.class)).isEmpty();
            assertThat(portal.admin().getBeansOfType(ClientRegistrationRepository.class)).isEmpty();

            // Production parent context must enable @Transactional proxy advice for app services
            assertThat(portal.parent().getBeansOfType(BeanFactoryTransactionAttributeSourceAdvisor.class)).isNotEmpty();
            assertThat(AopUtils.isAopProxy(portal.parent().getBean(DeviceTokenService.class))).isTrue();
            assertThat(AopUtils.isAopProxy(portal.parent().getBean(ApprovalJudge.class))).isTrue();

            mcpHttp = RestClient.create("http://127.0.0.1:" + portal.mcpPort());
            adminHttp = RestClient.create("http://127.0.0.1:" + portal.adminPort());

            // unauthenticated GET /health on MCP port returns {"status":"UP"} with zero extra keys
            Reply healthUp = get(mcpHttp, "/health", null);
            assertThat(healthUp.status()).isEqualTo(200);
            JsonNode healthJson = MAPPER.readTree(healthUp.body());
            assertThat(healthJson.propertyNames()).containsExactly("status");
            assertThat(healthJson.get("status").asString()).isEqualTo("UP");
            assertThat(healthUp.headers().getFirst(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
            assertThat(healthUp.headers().getFirst("X-Content-Type-Options")).isEqualTo("nosniff");

            // parent AdmissionHealthIndicator turning DOWN propagates to MCP child /health -> 503 {"status":"DOWN"}
            MaintenanceStore maintenance = portal.parent().getBean(MaintenanceStore.class);
            maintenance.reserve(Instant.parse("2026-11-30T00:00:00Z"));
            try {
                Reply healthDown = get(mcpHttp, "/health", null);
                assertThat(healthDown.status()).isEqualTo(503);
                JsonNode downJson = MAPPER.readTree(healthDown.body());
                assertThat(downJson.propertyNames()).containsExactly("status");
                assertThat(downJson.get("status").asString()).isEqualTo("DOWN");
            } finally {
                maintenance.release();
            }

            // admin port has NO Actuator /health (404 when authenticated as owner)
            Reply adminHealth = get(adminHttp, "/health", "Bearer " + ADMIN_TOKEN);
            assertThat(adminHealth.status()).isEqualTo(404);

            // & cross-port route isolation
            Reply mcpInit = postJson(mcpHttp, "/mcp", "Bearer " + MCP_TOKEN,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},\"clientInfo\":{\"name\":\"t\",\"version\":\"1\"}}}");
            assertThat(mcpInit.status()).isEqualTo(200);
            assertThat(mcpInit.body()).contains("\"Opermand\"");

            assertThat(get(mcpHttp, "/api/targets", "Bearer " + MCP_TOKEN).status()).isEqualTo(404);
            assertThat(get(mcpHttp, "/oauth2/authorization/oidc", "Bearer " + MCP_TOKEN).status()).isEqualTo(404);
            assertThat(postJson(mcpHttp, "/login/token", "Bearer " + MCP_TOKEN, "{}").status()).isEqualTo(404);
            assertThat(postJson(mcpHttp, "/logout", "Bearer " + MCP_TOKEN, "{}").status()).isEqualTo(404);
            assertThat(postJson(adminHttp, "/mcp", "Bearer " + ADMIN_TOKEN, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}").status()).isEqualTo(404);

            // admin standard headers
            Reply sessionProbe = get(adminHttp, "/api/session", null);
            assertThat(sessionProbe.status()).isEqualTo(200);
            assertThat(sessionProbe.headers().getFirst(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
            assertThat(sessionProbe.headers().getFirst("X-Content-Type-Options")).isEqualTo("nosniff");
        }

        // closing parent closes both ports
        assertThatThrownBy(() -> get(mcpHttp, "/health", null)).isInstanceOf(ResourceAccessException.class);
        assertThatThrownBy(() -> get(adminHttp, "/api/session", null)).isInstanceOf(ResourceAccessException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1006")
    @Test
    @DisplayName("resolveVersion falls back to current version when manifest metadata is absent or blank and trims explicit values")
    void resolveVersionHandlesMissingBlankAndExplicitMetadata() {
        assertThat(PortalServerApplication.resolveVersion(null)).isEqualTo("4.5.4");
        assertThat(PortalServerApplication.resolveVersion("   ")).isEqualTo("4.5.4");
        assertThat(PortalServerApplication.resolveVersion(" 4.5.4 ")).isEqualTo("4.5.4");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1007")
    @Test
    @DisplayName("Validates TOML profile config before running ExpandOnStart DB migrations so failed upgrades never advance DB schema")
    void validatesProfilesBeforeRunningExpandMigrations(@TempDir Path root) throws Exception {
        // 1. Unit checks for SettingsAssembly.validateTargetsBeforeDatabaseMigration() across dependsOn combinations
        var bfpp = io.github.jaeseongs95.opermand.server.assembly.SettingsAssembly.validateTargetsBeforeDatabaseMigration();
        var emptyFactory = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
        bfpp.postProcessBeanFactory(emptyFactory);

        emptyFactory.registerBeanDefinition("expandOnStart", new org.springframework.beans.factory.support.RootBeanDefinition(Object.class));
        bfpp.postProcessBeanFactory(emptyFactory);
        assertThat(emptyFactory.getBeanDefinition("expandOnStart").getDependsOn()).isNull();

        emptyFactory.registerBeanDefinition("targetSource", new org.springframework.beans.factory.support.RootBeanDefinition(Object.class));
        bfpp.postProcessBeanFactory(emptyFactory);
        assertThat(emptyFactory.getBeanDefinition("expandOnStart").getDependsOn()).containsExactly("targetSource");

        var existingDepends = new org.springframework.beans.factory.support.RootBeanDefinition(Object.class);
        existingDepends.setDependsOn("dataSource", "targetSource");
        emptyFactory.registerBeanDefinition("expandOnStart", existingDepends);
        for (String extraBean : java.util.List.of("storageSettings", "sshSettings", "webSecuritySettings", "concurrencyLimits")) {
            emptyFactory.registerBeanDefinition(extraBean, new org.springframework.beans.factory.support.RootBeanDefinition(Object.class));
        }
        bfpp.postProcessBeanFactory(emptyFactory);
        bfpp.postProcessBeanFactory(emptyFactory);
        assertThat(emptyFactory.getBeanDefinition("expandOnStart").getDependsOn())
            .containsExactly("dataSource", "targetSource", "storageSettings", "sshSettings", "webSecuritySettings", "concurrencyLimits");

        // 2. End-to-end startup with invalid profiles.toml must fail BEFORE PortalServerApplication touches/creates DB migration history
        Path dataDir = root.resolve("fresh-data");
        Path badProfiles = Files.writeString(root.resolve("bad-profiles.toml"), """
            [[profiles]]
            name = "broken"
            host = "stub.internal"
            user = "ops"
            nonexistentUnknownKey = true
            """, StandardCharsets.UTF_8);

        Map<String, Object> props = baseFailureProps(dataDir, badProfiles);

        PortalServerApplication app = new PortalServerApplication();
        assertThatThrownBy(() -> {
            try (PortalServerApplication.RunningPortal unexpected = app.start(
                new String[0], props, Map.of("server.port", "0"), Map.of("server.port", "0")
            )) {
                org.assertj.core.api.Assertions.fail("Expected startup to fail, but started on ports " + unexpected.mcpPort() + "/" + unexpected.adminPort());
            }
        }).isInstanceOf(RuntimeException.class);
        assertThat(Files.exists(dataDir.resolve("portal.mv.db"))).isFalse();

        // 3. Invalid BRIDGE_ADMIN_AUTH_MODE (webSecuritySettings) also fails BEFORE DB migrations run
        Path okProfiles = Files.writeString(root.resolve("ok-profiles.toml"), """
            [[profiles]]
            name = "stub_ro"
            host = "stub.internal"
            port = 22
            user = "ops"
            auth = "password"
            trustedHostKey = "SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"
            readOnly = true
            """, StandardCharsets.UTF_8);
        Path authFailDir = root.resolve("fresh-auth-fail-data");
        Map<String, Object> authFailProps = new LinkedHashMap<>(props);
        authFailProps.remove("bridge.targets");
        authFailProps.put("bridge.data.dir", authFailDir.toString());
        authFailProps.put("bridge.config.path", okProfiles.toString());
        authFailProps.put("bridge.admin.auth.mode", "invalid_mode");
        assertThatThrownBy(() -> {
            try (PortalServerApplication.RunningPortal unexpected = app.start(
                new String[0], authFailProps, Map.of("server.port", "0"), Map.of("server.port", "0")
            )) {
                org.assertj.core.api.Assertions.fail("Expected startup to fail, but started on ports " + unexpected.mcpPort() + "/" + unexpected.adminPort());
            }
        }).isInstanceOf(RuntimeException.class);
        assertThat(Files.exists(authFailDir.resolve("portal.mv.db"))).isFalse();
    }

    private static Map<String, Object> baseFailureProps(Path dataDir, Path profiles) {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("bridge.data.dir", dataDir.toString());
        props.put("bridge.config.path", profiles.toString());
        props.put("bridge.targets", "stub_ro=broken");
        props.put("bridge.mcp.port", "0");
        props.put("bridge.mcp.token", MCP_TOKEN);
        props.put("bridge.admin.auth.mode", "token");
        props.put("bridge.admin.token", ADMIN_TOKEN);
        props.put("bridge.admin.origin", ADMIN_ORIGIN);
        props.put("bridge.host.key.mode", "tofu");
        return props;
    }

    private static Reply get(RestClient client, String path, String authorization) {
        var req = client.get().uri(path);
        if (authorization != null) {
            req = req.header(HttpHeaders.AUTHORIZATION, authorization);
        }
        return req.exchange((request, response) -> new Reply(
            response.getStatusCode().value(),
            response.getHeaders(),
            new String(response.getBody().readAllBytes(), StandardCharsets.UTF_8)
        ), true);
    }

    private static Reply postJson(RestClient client, String path, String authorization, String body) {
        var req = client.post().uri(path)
            .contentType(MediaType.APPLICATION_JSON)
            .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM);
        if (authorization != null) {
            req = req.header(HttpHeaders.AUTHORIZATION, authorization);
        }
        return req.body(body).exchange((request, response) -> new Reply(
            response.getStatusCode().value(),
            response.getHeaders(),
            new String(response.getBody().readAllBytes(), StandardCharsets.UTF_8)
        ), true);
    }
}
