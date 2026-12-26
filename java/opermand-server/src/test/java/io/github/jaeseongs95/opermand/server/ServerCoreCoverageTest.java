package io.github.jaeseongs95.opermand.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseRecord;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseService;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseState;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseStore;
import io.github.jaeseongs95.opermand.app.remote.ForwardHandle;
import io.github.jaeseongs95.opermand.app.remote.ForwardOpenResult;
import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.app.target.TargetSource;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureClassifier;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFrame;
import io.github.jaeseongs95.opermand.desktop.model.RfbClientPort;
import io.github.jaeseongs95.opermand.desktop.preflight.X11PreflightCheck;
import io.github.jaeseongs95.opermand.desktop.runtime.DesktopAdminHandler;
import io.github.jaeseongs95.opermand.desktop.session.DesktopRuntimeSettings;
import io.github.jaeseongs95.opermand.desktop.session.DesktopSessionCoordinator;
import io.github.jaeseongs95.opermand.desktop.tunnel.OwnedForwardRegistry;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopActions;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopReadiness;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.CleanupState;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.AuthMethod;
import io.github.jaeseongs95.opermand.domain.target.CapacityOverride;
import io.github.jaeseongs95.opermand.domain.target.ConnectionProfile;
import io.github.jaeseongs95.opermand.domain.target.DesktopGeometry;
import io.github.jaeseongs95.opermand.domain.target.DesktopSettings;
import io.github.jaeseongs95.opermand.domain.target.PosixPythonExecutable;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.domain.target.TargetDisplayName;
import io.github.jaeseongs95.opermand.domain.target.TargetLookup;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.Toggle;
import io.github.jaeseongs95.opermand.domain.target.TtyMode;
import io.github.jaeseongs95.opermand.domain.target.WindowsRuntime;
import io.github.jaeseongs95.opermand.server.lifecycle.ExitCodeRestartRequester;
import io.github.jaeseongs95.opermand.web.admin.DesktopAdminPort;
import io.github.jaeseongs95.opermand.domain.auth.AdminAuthMode;
import io.github.jaeseongs95.opermand.web.security.WebSecuritySettings;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ResourceLoader;
import org.springframework.core.type.AnnotationMetadata;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("INT")
class ServerCoreCoverageTest {

    @VeridgerCase("SSH_PORTAL-TC-INT-1000")
    @Test
    @DisplayName("DesktopWebBridgeConfiguration adapts DesktopAdminHandler outcomes into DesktopActionView")
    void desktopWebBridgeAdaptsOutcome(@TempDir Path tempDir) {
        Clock clock = Clock.fixed(Instant.parse("2026-11-30T10:00:00Z"), ZoneOffset.UTC);
        Digester digester = new Sha256Digester();
        DesktopFailureClassifier classifier = new DesktopFailureClassifier();
        JsonMapper mapper = JsonMapper.builder().build();

        Target target = new Target(
            new TargetId("linux-rfb"), TargetDisplayName.of("linux-rfb"),
            new ProfileAlias("read"), new ProfileAlias("write"), new ProfileAlias("rev1"),
            Toggle.ON, TargetOs.LINUX, WindowsRuntime.none(), Setting.given(PosixPythonExecutable.DEFAULT),
            new CapacityOverride.Inherited(), new CapacityOverride.Inherited(),
            new DesktopSettings.AttachedRfb(Toggle.ON, 5901, DesktopGeometry.standard())
        );
        ConnectionProfile read = new ConnectionProfile("127.0.0.1", 22, "ops",
            Setting.given("SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"), Setting.unset(),
            AuthMethod.KEY, Setting.given("key-ref"), Setting.given("/home/ops"), AccessMode.READ_ONLY, TtyMode.NO_TTY);
        ConnectionProfile write = new ConnectionProfile("127.0.0.1", 22, "ops",
            Setting.given("SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"), Setting.unset(),
            AuthMethod.KEY, Setting.given("key-ref"), Setting.given("/home/ops"), AccessMode.READ_WRITE, TtyMode.NO_TTY);
        ResolvedTarget resolved = ResolvedTarget.of(target, read, write, digester);
        TargetSource targetSource = id -> id.equals(resolved.target().id()) ? new TargetLookup.Found(resolved) : new TargetLookup.NotRegistered(id);

        DesktopLeaseStore leaseStore = inMemoryLeaseStore();

        RfbClientPort fakeRfb = new RfbClientPort() {
            private boolean closed;

            @Override
            public DesktopFrame observe(Duration timeout) {
                return new DesktopFrame(100, 100, 1L, new byte[] {1, 2, 3});
            }

            @Override
            public void sendInput(DesktopActions actions) {
                // No-op in test stub.
            }

            @Override
            public boolean releaseHeldInputs() {
                return true;
            }

            @Override
            public DesktopReadiness readState(Instant observedAt) {
                return DesktopReadiness.transportReady(observedAt);
            }

            @Override
            public boolean isClosed() {
                return closed;
            }

            @Override
            public void close() {
                closed = true;
            }
        };

        DesktopRuntimeSettings settings = new DesktopRuntimeSettings(
            Duration.ofMinutes(15), Duration.ofMinutes(2), Duration.ofSeconds(5),
            Duration.ofSeconds(5), Duration.ofSeconds(2), 2, 1, 4_194_304, true, tempDir
        );
        DesktopSessionCoordinator coordinator = new DesktopSessionCoordinator(
            new DesktopLeaseService(leaseStore, digester, clock),
            targetSource,
            (req, ctrl) -> new ForwardOpenResult.Opened(new ForwardHandle() {
                @Override
                public int localPort() {
                    return 45901;
                }

                @Override
                public CleanupState release() {
                    return CleanupState.COMPLETE;
                }
            }),
            (h, p, o, c) -> fakeRfb,
            new OwnedForwardRegistry(classifier, clock),
            new X11PreflightCheck(tempDir, classifier, path -> new X11PreflightCheck.ModeResult.PosixMode(0x3FF)),
            classifier, digester, clock, settings
        );

        DesktopAdminHandler handler = new DesktopAdminHandler(coordinator, classifier, mapper);
        DesktopAdminPort port = new DesktopWebBridgeConfiguration().desktopAdminPort(handler);
        JsonNode openPayload = mapper.readTree("{\"target\":\"linux-rfb\",\"expectedTargetRevision\":\"" + resolved.revision().hex() + "\"}");
        DesktopAdminPort.DesktopActionView view = port.handle("open", openPayload, "owner-1");
        assertThat(view.action()).isEqualTo("open");
        assertThat(view.targetId()).isEqualTo("linux-rfb");
        assertThat(view.targetRevision()).isEqualTo(resolved.revision().hex());
        assertThat(view.sessionId()).isNotBlank();
        assertThat(view.epoch()).isGreaterThanOrEqualTo(1L);
        coordinator.closeAll();
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1001")
    @Test
    @DisplayName("AdminWebConfiguration evaluates OidcModeCondition and builds OIDC ClientRegistrationRepository with and without secret")
    void adminWebOidcConditionAndRegistration() throws Exception {
        AdminWebConfiguration.OidcModeCondition condition = new AdminWebConfiguration.OidcModeCondition();
        AnnotationMetadata metadata = AnnotationMetadata.introspect(AdminWebConfiguration.class);
        assertThat(condition.matches(conditionContext(new MockEnvironment().withProperty("bridge.admin.auth.mode", "token")), metadata)).isFalse();
        assertThat(condition.matches(conditionContext(new MockEnvironment().withProperty("bridge.admin.auth.mode", "oidc")), metadata)).isTrue();

        HttpServer oidcServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            String issuer = "http://127.0.0.1:" + oidcServer.getAddress().getPort();
            String discovery = """
                {
                  "issuer": "%s",
                  "authorization_endpoint": "%s/authorize",
                  "token_endpoint": "%s/token",
                  "jwks_uri": "%s/jwks",
                  "response_types_supported": ["code"],
                  "subject_types_supported": ["public"],
                  "id_token_signing_alg_values_supported": ["RS256"]
                }
                """.formatted(issuer, issuer, issuer, issuer);
            oidcServer.createContext("/.well-known/openid-configuration", exchange -> {
                byte[] body = discovery.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            oidcServer.start();

            AdminWebConfiguration adminConfig = new AdminWebConfiguration();
            WebSecuritySettings withSecret = new WebSecuritySettings(
                AdminAuthMode.OIDC,
                SecretValue.of("mcp-secret-token-123456"),
                SecretValue.of("admin-secret-token-1234"),
                "https://portal.example.test",
                issuer,
                "portal-client",
                SecretValue.of("oidc-client-secret-value"),
                "owner-sub-1",
                null,
                "",
                "",
                false,
                true,
                false
            );
            ClientRegistrationRepository repoWithSecret = adminConfig.oidcClientRegistrationRepository(withSecret);
            ClientRegistration reg1 = repoWithSecret.findByRegistrationId("oidc");
            assertThat(reg1).isNotNull();
            assertThat(reg1.getClientId()).isEqualTo("portal-client");
            assertThat(reg1.getClientSecret()).isEqualTo("oidc-client-secret-value");
            assertThat(reg1.getScopes()).containsExactly("openid");
            assertThat(reg1.getRedirectUri()).isEqualTo("https://portal.example.test/login/oauth2/code/oidc");

            WebSecuritySettings withoutSecret = new WebSecuritySettings(
                AdminAuthMode.OIDC,
                SecretValue.of("mcp-secret-token-123456"),
                SecretValue.of("admin-secret-token-1234"),
                "https://portal.example.test",
                issuer,
                "portal-public-client",
                null,
                "owner-sub-1",
                null,
                "",
                "",
                false,
                true,
                false
            );
            ClientRegistrationRepository repoWithoutSecret = adminConfig.oidcClientRegistrationRepository(withoutSecret);
            ClientRegistration reg2 = repoWithoutSecret.findByRegistrationId("oidc");
            assertThat(reg2).isNotNull();
            assertThat(reg2.getClientId()).isEqualTo("portal-public-client");
        } finally {
            oidcServer.stop(0);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1002")
    @Test
    @DisplayName("PortalServerApplication resolves startup failure exit codes and cleans up contexts on startup failure")
    void portalServerStartupFailureHandling(@TempDir Path tempDir) throws Exception {
        PortalServerApplication app = new PortalServerApplication();
        RuntimeException boom = new IllegalStateException("broken config");

        assertThat(app.resolveStartupFailureExitCode(null, boom))
            .isEqualTo(ExitCodeRestartRequester.CONFIG_ERROR_EXIT_STATUS);
        assertThat(app.resolveStartupFailureExitCode(tempDir, boom))
            .isEqualTo(ExitCodeRestartRequester.CONFIG_ERROR_EXIT_STATUS);

        assertThatThrownBy(() -> {
            try (PortalServerApplication.RunningPortal unexpected = app.launch(new String[] {"--bridge.admin.auth.mode=invalid-mode"})) {
                org.assertj.core.api.Assertions.fail("Expected startup to fail, but started on ports " + unexpected.mcpPort() + "/" + unexpected.adminPort());
            }
        }).isInstanceOf(RuntimeException.class);

        // Parent starts, MCP child starts, Admin child fails -> finally block closes mcp and parent cleanly
        Path sshConfig = tempDir.resolve("ssh.toml");
        java.nio.file.Files.writeString(sshConfig, """
            [[profiles]]
            name = "stub_ro"
            host = "stub.internal"
            port = 22
            user = "ops"
            auth = "password"
            trustedHostKey = "SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"
            readOnly = true
            """, StandardCharsets.UTF_8);
        Path dataDir = tempDir.resolve("portal-data");
        java.nio.file.Files.createDirectories(dataDir);
        Map<String, Object> validParentProps = Map.of(
            "bridge.data.dir", dataDir.toString(),
            "bridge.config.path", sshConfig.toString(),
            "bridge.mcp.token", "mcp-secret-token-0123456789",
            "bridge.admin.token", "admin-secret-token-01234567",
            "spring.datasource.url", "jdbc:h2:mem:portal_cleanup_test;DB_CLOSE_DELAY=-1"
        );
        assertThatThrownBy(() -> {
            try (PortalServerApplication.RunningPortal unexpected = app.start(
                null,
                validParentProps,
                Map.of(McpWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
                Map.of(AdminWebConfiguration.PORT_OVERRIDE_PROPERTY, "not-a-number"),
                null,
                null
            )) {
                org.assertj.core.api.Assertions.fail("Expected startup to fail, but started on ports " + unexpected.mcpPort() + "/" + unexpected.adminPort());
            }
        }).isInstanceOf(RuntimeException.class);

        // Start cleanly with null extra sources and close twice to verify idempotent RunningPortal.close()
        PortalServerApplication.RunningPortal running = app.start(
            new String[0],
            Map.of(
                "bridge.data.dir", dataDir.toString(),
                "bridge.config.path", sshConfig.toString(),
                "bridge.mcp.token", "mcp-secret-token-0123456789",
                "bridge.admin.token", "admin-secret-token-01234567",
                "spring.datasource.url", "jdbc:h2:mem:portal_double_close_test;DB_CLOSE_DELAY=-1"
            ),
            Map.of(McpWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
            Map.of(AdminWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
            null,
            null
        );
        assertThat(running.mcpPort()).isPositive();
        assertThat(running.adminPort()).isPositive();
        running.close();
        running.close();

        // Null parent properties fails cleanly
        assertThatThrownBy(() -> {
            try (PortalServerApplication.RunningPortal unexpected = app.start(null, null, null, null, null, null)) {
                org.assertj.core.api.Assertions.fail("Expected startup to fail, but started on ports " + unexpected.mcpPort() + "/" + unexpected.adminPort());
            }
        }).isInstanceOf(RuntimeException.class);

        // WebServerFactoryCustomizers use configured BridgeProperties port when override property is absent
        io.github.jaeseongs95.opermand.server.config.BridgeProperties props =
            new io.github.jaeseongs95.opermand.server.config.BridgeProperties(
                new io.github.jaeseongs95.opermand.server.config.BridgeProperties.Mcp(39201, null),
                new io.github.jaeseongs95.opermand.server.config.BridgeProperties.Admin(39202, null, "", null),
                null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
        org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory mcpFactory =
            new org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory();
        new McpWebConfiguration().mcpWebServerCustomizer(props, new MockEnvironment()).customize(mcpFactory);
        assertThat(mcpFactory.getPort()).isEqualTo(39201);

        org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory adminFactory =
            new org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory();
        new AdminWebConfiguration().adminWebServerCustomizer(props, new MockEnvironment()).customize(adminFactory);
        assertThat(adminFactory.getPort()).isEqualTo(39202);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1003")
    @Test
    @DisplayName("PortalServerApplication resolves failure dataDir across environment variants, strips service flags, resolves version, and launches with null overrides")
    void portalServerCliHelpersFailureDataDirAndLaunch(@TempDir Path tempDir) throws Exception {
        // 1. Windows service flag detection and stripping
        assertThat(PortalServerApplication.hasWindowsServiceFlag(null)).isFalse();
        assertThat(PortalServerApplication.hasWindowsServiceFlag(new String[] {"--bridge.mcp.port=0"})).isFalse();
        assertThat(PortalServerApplication.hasWindowsServiceFlag(new String[] {"--foo=1", PortalServerApplication.WINDOWS_SERVICE_FLAG})).isTrue();
        assertThat(PortalServerApplication.stripWindowsServiceFlag(null)).isEmpty();
        assertThat(PortalServerApplication.stripWindowsServiceFlag(new String[0])).isEmpty();
        assertThat(PortalServerApplication.stripWindowsServiceFlag(
            new String[] {null, PortalServerApplication.WINDOWS_SERVICE_FLAG, "--bridge.data.dir=/x"}
        )).containsExactly("--bridge.data.dir=/x");

        // 2. Version fallback and trimming
        assertThat(PortalServerApplication.resolveVersion(null)).isEqualTo("4.5.4");
        assertThat(PortalServerApplication.resolveVersion("   ")).isEqualTo("4.5.4");
        assertThat(PortalServerApplication.resolveVersion(" 5.2.0 ")).isEqualTo("5.2.0");

        // 3. resolveFailureDataDir: default 1-arg overload, null baseEnvironment, non-ConfigurableEnvironment,
        //    blank BRIDGE_DATA_DIR fallback to bridge.data.dir, missing both -> null, and unreadable secret env file ignored
        Path cliDataDir = tempDir.resolve("cli-data");
        assertThat(PortalServerApplication.resolveFailureDataDir(new String[] {"--bridge.data.dir=" + cliDataDir}))
            .isEqualTo(cliDataDir);
        assertThat(PortalServerApplication.resolveFailureDataDir(new String[0], null)).isNull();
        assertThat(PortalServerApplication.resolveFailureDataDir(
            new String[0],
            new MockEnvironment().withProperty("BRIDGE_DATA_DIR", "   ").withProperty("bridge.data.dir", "  ")
        )).isNull();

        Path fallbackDataDir = tempDir.resolve("plain-env-data");
        Map<String, String> plainProps = Map.of(
            "BRIDGE_DATA_DIR", "   ",
            "bridge.data.dir", fallbackDataDir.toString(),
            io.github.jaeseongs95.opermand.server.config.SecretEnvFileLoader.FILE_PROPERTY, tempDir.resolve("missing-secret.env").toString()
        );
        Environment plainEnv = (Environment) java.lang.reflect.Proxy.newProxyInstance(
            Environment.class.getClassLoader(),
            new Class<?>[] {Environment.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getProperty" -> args != null && args.length == 1 && args[0] instanceof String key
                    ? plainProps.get(key)
                    : null;
                case "equals" -> args != null && args.length == 1 && proxy == args[0];
                case "hashCode" -> System.identityHashCode(proxy);
                case "toString" -> "PlainTestEnvironment";
                default -> null;
            }
        );
        assertThat(PortalServerApplication.resolveFailureDataDir(new String[0], plainEnv))
            .isEqualTo(fallbackDataDir);

        for (String unsafeDataDir : List.of(
            "\\\\127.0.0.1\\share\\opermand",
            "//127.0.0.1/share/opermand",
            "\\/127.0.0.1/share/opermand",
            "/\\127.0.0.1/share/opermand",
            "\\\\.\\pipe\\opermand",
            "\\\\?\\UNC\\127.0.0.1\\share\\opermand",
            "C:relative\\opermand",
            "C:\\temp\\CON",
            "C:\\data\\\0bad",
            "C:\\bad<dir",
            "C:\\bad\u007Fdir",
            "C:\\bad:colon",
            "\0"
        )) {
            MockEnvironment unsafeEnv = new MockEnvironment().withProperty("BRIDGE_DATA_DIR", unsafeDataDir);
            assertThat(PortalServerApplication.resolveFailureDataDir(new String[0], unsafeEnv))
                .as("resolveFailureDataDir for %s", unsafeDataDir)
                .isNull();
        }

        // 4. launch() happy path and start() with null mcpOverrides/adminOverrides
        Path sshConfig = tempDir.resolve("ssh-launch.toml");
        java.nio.file.Files.writeString(sshConfig, """
            [[profiles]]
            name = "stub_ro"
            host = "stub.internal"
            port = 22
            user = "ops"
            auth = "password"
            trustedHostKey = "SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"
            readOnly = true
            """, StandardCharsets.UTF_8);
        Path dataDir = java.nio.file.Files.createDirectories(tempDir.resolve("launch-data"));
        PortalServerApplication app = new PortalServerApplication();
        try (PortalServerApplication.RunningPortal launched = app.launch(new String[] {
            "--bridge.data.dir=" + dataDir,
            "--bridge.config.path=" + sshConfig,
            "--bridge.mcp.token=mcp-launch-token-0123456789",
            "--bridge.admin.token=admin-launch-token-01234567",
            "--" + McpWebConfiguration.PORT_OVERRIDE_PROPERTY + "=0",
            "--" + AdminWebConfiguration.PORT_OVERRIDE_PROPERTY + "=0",
            "--spring.datasource.url=jdbc:h2:mem:portal_launch_test;DB_CLOSE_DELAY=-1"
        })) {
            assertThat(launched.mcpPort()).isPositive();
            assertThat(launched.adminPort()).isPositive();
        }

        try (PortalServerApplication.RunningPortal nullOverrides = app.start(
            new String[0],
            Map.of(
                "bridge.data.dir", dataDir.toString(),
                "bridge.config.path", sshConfig.toString(),
                "bridge.mcp.token", "mcp-null-ov-token-0123456789",
                "bridge.admin.token", "admin-null-ov-token-01234567",
                McpWebConfiguration.PORT_OVERRIDE_PROPERTY, 0,
                AdminWebConfiguration.PORT_OVERRIDE_PROPERTY, 0,
                "spring.datasource.url", "jdbc:h2:mem:portal_null_ov_test;DB_CLOSE_DELAY=-1"
            ),
            null,
            null,
            null,
            null
        )) {
            assertThat(nullOverrides.mcpPort()).isPositive();
            assertThat(nullOverrides.adminPort()).isPositive();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1004")
    @Test
    @DisplayName("PortalServerApplication.closeQuietly handles null/inactive contexts, closes active contexts, and suppresses close failures onto primaryFailure")
    void closeQuietlyHandlesNullInactiveActiveAndFailingContexts() {
        RuntimeException primary = new IllegalStateException("startup failed");

        // Null and inactive contexts are safe no-ops
        PortalServerApplication.closeQuietly(null, primary);
        org.springframework.context.support.GenericApplicationContext inactive =
            new org.springframework.context.support.GenericApplicationContext();
        PortalServerApplication.closeQuietly(inactive, primary);
        assertThat(primary.getSuppressed()).isEmpty();

        // Active context is closed cleanly
        org.springframework.context.support.GenericApplicationContext active =
            new org.springframework.context.support.GenericApplicationContext();
        active.refresh();
        PortalServerApplication.closeQuietly(active, primary);
        assertThat(active.isActive()).isFalse();
        assertThat(primary.getSuppressed()).isEmpty();

        // RuntimeException during close is attached as suppressed when primaryFailure is non-null
        IllegalStateException closeRuntime = new IllegalStateException("close runtime boom");
        org.springframework.context.support.GenericApplicationContext failingRuntime =
            new org.springframework.context.support.GenericApplicationContext() {
                @Override
                public void close() {
                    throw closeRuntime;
                }
            };
        failingRuntime.refresh();
        PortalServerApplication.closeQuietly(failingRuntime, primary);
        assertThat(primary.getSuppressed()).containsExactly(closeRuntime);

        // RuntimeException with null primaryFailure is swallowed cleanly without throwing
        PortalServerApplication.closeQuietly(failingRuntime, null);

        // Error during close is attached as suppressed onto primaryFailure
        AssertionError closeError = new AssertionError("close error boom");
        org.springframework.context.support.GenericApplicationContext failingError =
            new org.springframework.context.support.GenericApplicationContext() {
                @Override
                public void close() {
                    throw closeError;
                }
            };
        failingError.refresh();
        RuntimeException primaryForError = new IllegalStateException("startup failed 2");
        PortalServerApplication.closeQuietly(failingError, primaryForError);
        assertThat(primaryForError.getSuppressed()).containsExactly(closeError);
    }

    private static DesktopLeaseStore inMemoryLeaseStore() {
        Map<String, DesktopLeaseRecord> leases = new ConcurrentHashMap<>();
        return new DesktopLeaseStore() {
            @Override
            public Optional<DesktopLeaseRecord> findByOperationKey(RequestKey operationKey) {
                return leases.values().stream().filter(r -> r.operationKey().equals(operationKey)).findFirst();
            }

            @Override
            public Optional<DesktopLeaseRecord> findBySessionId(String sessionId) {
                return Optional.ofNullable(leases.get(sessionId));
            }

            @Override
            public void insert(DesktopLeaseRecord record) {
                leases.put(record.sessionId(), record);
            }

            @Override
            public boolean closeIfOpen(String sessionId, long expectedVersion, Instant closedAt) {
                DesktopLeaseRecord cur = leases.get(sessionId);
                if (cur == null || cur.state() != DesktopLeaseState.OPEN || cur.version() != expectedVersion) {
                    return false;
                }
                leases.put(sessionId, new DesktopLeaseRecord(cur.sessionId(), cur.operationKey(), cur.inputDigest(), cur.targetId(),
                    cur.targetRevision(), cur.backend(), cur.epoch(), DesktopLeaseState.CLOSED, cur.openedAt(), cur.expiresAt(), closedAt, cur.version() + 1L));
                return true;
            }

            @Override
            public boolean expireIfOpen(String sessionId, long expectedVersion, Instant expiredAt) {
                return false;
            }

            @Override
            public int expireAllOpen(Instant expiredAt) {
                return 0;
            }

            @Override
            public List<DesktopLeaseRecord> listOpen() {
                return List.of();
            }

            @Override
            public long countOpen() {
                return 0;
            }
        };
    }

    private static ConditionContext conditionContext(Environment env) {
        return new ConditionContext() {
            @Override
            public @NonNull BeanDefinitionRegistry getRegistry() {
                throw new AssertionError("unused in test");
            }

            @Override
            public ConfigurableListableBeanFactory getBeanFactory() {
                return null;
            }

            @Override
            public @NonNull Environment getEnvironment() {
                return env;
            }

            @Override
            public @NonNull ResourceLoader getResourceLoader() {
                throw new AssertionError("unused in test");
            }

            @Override
            public ClassLoader getClassLoader() {
                return getClass().getClassLoader();
            }
        };
    }
}
