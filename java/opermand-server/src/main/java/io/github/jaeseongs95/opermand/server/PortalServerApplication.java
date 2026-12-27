package io.github.jaeseongs95.opermand.server;

import java.io.UncheckedIOException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.SimpleCommandLinePropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.task.SimpleAsyncTaskExecutor;

import io.github.jaeseongs95.opermand.app.storage.UnsafeStorageException;
import io.github.jaeseongs95.opermand.server.config.SecretEnvFileLoader;
import io.github.jaeseongs95.opermand.server.lifecycle.ExitCodeRestartRequester;
import io.github.jaeseongs95.opermand.server.lifecycle.PortalLifecycle;
import io.github.jaeseongs95.opermand.server.lifecycle.StartupFailureGuard;
import io.github.jaeseongs95.opermand.server.lifecycle.service.WindowsServiceEntry;
import io.github.jaeseongs95.opermand.store.storage.PrivateFileVault;

/**
 * Executable entry point of Opermand 3.0.0: one non-web parent context ({@link PortalParentConfiguration}) and
 * two isolated servlet child contexts ({@link McpWebConfiguration} on {@code BRIDGE_MCP_PORT} and
 * {@link AdminWebConfiguration} on {@code BRIDGE_ADMIN_PORT}).
 */
public final class PortalServerApplication {

    private static final Logger LOG = LoggerFactory.getLogger(PortalServerApplication.class);
    static final String WINDOWS_SERVICE_FLAG = "--opermand.windows-service=true";
    public static final long SHUTDOWN_PHASE_SECONDS = 30L;
    public static final long PARENT_SHUTDOWN_SECONDS = 10L;

    private static final String MCP_EXCLUDES = String.join(",",
        "org.springframework.boot.security.oauth2.client.autoconfigure.OAuth2ClientAutoConfiguration",
        "org.springframework.boot.security.oauth2.client.autoconfigure.servlet.OAuth2ClientWebSecurityAutoConfiguration",
        "org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration"
    );

    private static final String ADMIN_EXCLUDES = String.join(",",
        "org.springframework.ai.mcp.server.common.autoconfigure.McpServerAutoConfiguration",
        "org.springframework.ai.mcp.server.common.autoconfigure.McpServerJsonMapperAutoConfiguration",
        "org.springframework.ai.mcp.server.webmvc.autoconfigure.McpServerStreamableHttpWebMvcAutoConfiguration",
        "org.springframework.ai.mcp.server.webmvc.autoconfigure.McpServerSseWebMvcAutoConfiguration",
        "org.springframework.ai.mcp.server.webmvc.autoconfigure.McpServerStatelessWebMvcAutoConfiguration",
        "org.springframework.boot.health.autoconfigure.actuate.endpoint.HealthEndpointAutoConfiguration",
        "org.springframework.boot.health.autoconfigure.contributor.HealthContributorAutoConfiguration",
        "org.springframework.boot.health.autoconfigure.registry.HealthContributorRegistryAutoConfiguration",
        "org.springframework.boot.actuate.autoconfigure.endpoint.EndpointAutoConfiguration",
        "org.springframework.boot.actuate.autoconfigure.endpoint.web.WebEndpointAutoConfiguration",
        "org.springframework.boot.webmvc.autoconfigure.actuate.endpoint.web.WebMvcHealthEndpointExtensionAutoConfiguration",
        "org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration"
    );

    public PortalServerApplication() {
    }

    static void main(String[] args) {
        PortalServerApplication app = new PortalServerApplication();
        if (hasWindowsServiceFlag(args)) {
            try {
                WindowsServiceEntry.start(stripWindowsServiceFlag(args));
            } catch (Exception ex) {
                LOG.error("Opermand Windows service startup failed", ex);
                Path dataDir = resolveFailureDataDir(args);
                int exitCode = app.resolveStartupFailureExitCode(dataDir, ex);
                System.exit(exitCode);
            }
            return;
        }
        try {
            app.start(args, Map.of("opermand.lifecycle.exit-jvm-on-shutdown", "true"), Map.of(), Map.of());
        } catch (RuntimeException ex) {
            LOG.error("Opermand startup failed", ex);
            Path dataDir = resolveFailureDataDir(args);
            int exitCode = app.resolveStartupFailureExitCode(dataDir, ex);
            System.exit(exitCode);
        }
    }

    static Path resolveFailureDataDir(String[] args) {
        return resolveFailureDataDir(args, new StandardEnvironment());
    }

    static Path resolveFailureDataDir(String[] args, Environment baseEnvironment) {
        ConfigurableEnvironment env = new StandardEnvironment();
        if (baseEnvironment instanceof ConfigurableEnvironment configurableBase) {
            MutablePropertySources dst = env.getPropertySources();
            dst.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
            dst.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
            for (PropertySource<?> ps : configurableBase.getPropertySources()) {
                dst.addLast(ps);
            }
        } else if (baseEnvironment != null) {
            Map<String, Object> fallback = new LinkedHashMap<>();
            for (String key : new String[] {
                "BRIDGE_DATA_DIR", "bridge.data.dir",
                SecretEnvFileLoader.FILE_PROPERTY, "OPERMAND_SECRET_ENV_FILE"
            }) {
                String value = baseEnvironment.getProperty(key);
                if (value != null) {
                    fallback.put(key, value);
                }
            }
            env.getPropertySources().addFirst(new MapPropertySource("base-environment", fallback));
        }
        String[] safeArgs = stripWindowsServiceFlag(args);
        if (safeArgs.length > 0) {
            env.getPropertySources().addFirst(new SimpleCommandLinePropertySource(safeArgs));
        }
        try {
            new SecretEnvFileLoader().loadFromEnvironment(env);
        } catch (IllegalArgumentException | IllegalStateException | UncheckedIOException | UnsafeStorageException ex) {
            LOG.debug("Ignoring invalid secret env file while resolving startup failure dataDir", ex);
        }
        String rawDataDir = env.getProperty("BRIDGE_DATA_DIR");
        if (rawDataDir == null || rawDataDir.isBlank()) {
            rawDataDir = env.getProperty("bridge.data.dir");
        }
        if (rawDataDir == null || rawDataDir.isBlank()) {
            return null;
        }
        String trimmed = rawDataDir.trim();
        if (trimmed.isEmpty() || hasInvalidDataDirChars(trimmed) || PrivateFileVault.isUncOrDevicePath(trimmed)) {
            LOG.warn("Ignoring blank or unsafe BRIDGE_DATA_DIR while resolving startup failure dataDir");
            return null;
        }
        try {
            return Path.of(trimmed);
        } catch (InvalidPathException ex) {
            LOG.warn("Ignoring invalid BRIDGE_DATA_DIR while resolving startup failure dataDir ({})", ex.getClass().getSimpleName());
            return null;
        }
    }

    private static boolean hasInvalidDataDirChars(String path) {
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c < 0x20 || c == 0x7F || c == '<' || c == '>' || c == '"' || c == '|' || c == '?' || c == '*'
                || (c == ':' && !isWindowsDriveColon(path, i))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isWindowsDriveColon(String path, int index) {
        if (index != 1 || path.length() < 3) {
            return false;
        }
        char drive = path.charAt(0);
        char sep = path.charAt(2);
        return ((drive >= 'A' && drive <= 'Z') || (drive >= 'a' && drive <= 'z')) && (sep == '\\' || sep == '/');
    }

    static boolean hasWindowsServiceFlag(String[] args) {
        if (args == null) {
            return false;
        }
        for (String arg : args) {
            if (WINDOWS_SERVICE_FLAG.equals(arg)) {
                return true;
            }
        }
        return false;
    }

    static String[] stripWindowsServiceFlag(String[] args) {
        if (args == null || args.length == 0) {
            return new String[0];
        }
        return java.util.Arrays.stream(args)
            .filter(arg -> arg != null && !WINDOWS_SERVICE_FLAG.equals(arg))
            .toArray(String[]::new);
    }

    /** Launches the two-port Opermand server and returns the running handle. */
    public RunningPortal launch(String[] args) {
        try {
            return start(args, Map.of(), Map.of(), Map.of());
        } catch (RuntimeException ex) {
            LOG.error("Opermand startup failed", ex);
            throw ex;
        }
    }

    /** Starts the parent and both child contexts with optional property overrides (used by tests and launchers). */
    public RunningPortal start(
        String[] args,
        Map<String, Object> parentProperties,
        Map<String, Object> mcpOverrides,
        Map<String, Object> adminOverrides
    ) {
        return start(args, parentProperties, mcpOverrides, adminOverrides, new Class<?>[0], new Class<?>[0]);
    }

    /** Starts the parent and both child contexts with optional extra configuration classes for each child (used by integration tests). */
    public RunningPortal start(
        String[] args,
        Map<String, Object> parentProperties,
        Map<String, Object> mcpOverrides,
        Map<String, Object> adminOverrides,
        Class<?>[] extraMcpSources,
        Class<?>[] extraAdminSources
    ) {
        String[] safeArgs = args != null ? args : new String[0];
        Map<String, Object> parentProps = new LinkedHashMap<>();
        parentProps.put("spring.main.banner-mode", "off");
        parentProps.put("spring.ai.mcp.server.enabled", "false");
        if (parentProperties != null) {
            parentProps.putAll(parentProperties);
        }

        ConfigurableApplicationContext parent = new SpringApplicationBuilder(PortalParentConfiguration.class)
            .web(WebApplicationType.NONE)
            .bannerMode(Banner.Mode.OFF)
            .registerShutdownHook(false)
            .properties(parentProps)
            .run(safeArgs);

        boolean started = false;
        ConfigurableApplicationContext mcp = null;
        ConfigurableApplicationContext admin = null;
        Throwable startupFailure = null;
        try {
            Map<String, Object> mcpProps = new LinkedHashMap<>();
            mcpProps.put("spring.main.banner-mode", "off");
            mcpProps.put("server.shutdown", "graceful");
            mcpProps.put("spring.lifecycle.timeout-per-shutdown-phase", SHUTDOWN_PHASE_SECONDS + "s");
            mcpProps.put("spring.ai.mcp.server.enabled", "true");
            mcpProps.put("spring.ai.mcp.server.protocol", "STREAMABLE");
            mcpProps.put("spring.ai.mcp.server.version", resolveVersion());
            mcpProps.put("spring.ai.mcp.server.streamable-http.mcp-endpoint", "/mcp");
            mcpProps.put("management.endpoints.web.base-path", "/");
            mcpProps.put("management.endpoints.web.exposure.include", "health");
            mcpProps.put("management.endpoint.health.show-details", "never");
            mcpProps.put("management.endpoint.health.show-components", "never");
            mcpProps.put("management.health.defaults.enabled", "false");
            mcpProps.put("spring.autoconfigure.exclude", MCP_EXCLUDES);
            if (mcpOverrides != null) {
                mcpProps.putAll(mcpOverrides);
            }

            SpringApplicationBuilder mcpBuilder = new SpringApplicationBuilder(McpWebConfiguration.class)
                .parent(parent)
                .web(WebApplicationType.SERVLET)
                .bannerMode(Banner.Mode.OFF)
                .registerShutdownHook(false)
                .properties(mcpProps);
            if (extraMcpSources != null && extraMcpSources.length > 0) {
                mcpBuilder.sources(extraMcpSources);
            }
            mcp = mcpBuilder.run(safeArgs);

            Map<String, Object> adminProps = new LinkedHashMap<>();
            adminProps.put("spring.main.banner-mode", "off");
            adminProps.put("server.shutdown", "graceful");
            adminProps.put("spring.lifecycle.timeout-per-shutdown-phase", SHUTDOWN_PHASE_SECONDS + "s");
            adminProps.put("spring.ai.mcp.server.enabled", "false");
            adminProps.put("spring.autoconfigure.exclude", ADMIN_EXCLUDES);
            if (adminOverrides != null) {
                adminProps.putAll(adminOverrides);
            }

            SpringApplicationBuilder adminBuilder = new SpringApplicationBuilder(AdminWebConfiguration.class)
                .parent(parent)
                .web(WebApplicationType.SERVLET)
                .bannerMode(Banner.Mode.OFF)
                .registerShutdownHook(false)
                .properties(adminProps);
            if (extraAdminSources != null && extraAdminSources.length > 0) {
                adminBuilder.sources(extraAdminSources);
            }
            admin = adminBuilder.run(safeArgs);

            parent.publishEvent(new PortalLifecycle.ReadyEvent());
            Thread shutdownHook = null;
            if (Boolean.parseBoolean(String.valueOf(parentProps.getOrDefault("opermand.lifecycle.exit-jvm-on-shutdown", "false")))) {
                ConfigurableApplicationContext finalAdmin = admin;
                ConfigurableApplicationContext finalMcp = mcp;
                shutdownHook = new org.springframework.scheduling.concurrent.CustomizableThreadFactory("opermand-shutdown-hook-")
                    .newThread(() -> closeContextsInOrder(finalAdmin, finalMcp, parent, null));
                Runtime.getRuntime().addShutdownHook(shutdownHook);
            }
            started = true;
            return new RunningPortal(parent, mcp, admin, shutdownHook);
        } catch (RuntimeException | Error ex) {
            startupFailure = ex;
            throw ex;
        } finally {
            if (!started) {
                closeContextsInOrder(admin, mcp, parent, startupFailure);
            }
        }
    }

    /** Handles a startup failure using {@link StartupFailureGuard} when {@code dataDir} is known (stage 4 design B-11). */
    public int resolveStartupFailureExitCode(Path dataDir, Throwable failure) {
        if (dataDir == null) {
            return ExitCodeRestartRequester.CONFIG_ERROR_EXIT_STATUS;
        }
        return new StartupFailureGuard(dataDir).handleStartupFailure(failure);
    }

    private String resolveVersion() {
        Package pkg = PortalServerApplication.class.getPackage();
        return resolveVersion(pkg != null ? pkg.getImplementationVersion() : null);
    }

    static String resolveVersion(String implementationVersion) {
        return (implementationVersion == null || implementationVersion.isBlank()) ? "4.5.4" : implementationVersion.trim();
    }

    static void closeQuietly(ConfigurableApplicationContext ctx, Throwable primaryFailure) {
        Throwable failure = closeQuietlyReturningFailure(ctx);
        if (failure != null && primaryFailure != null) {
            primaryFailure.addSuppressed(failure);
        }
    }

    private static Throwable closeQuietlyReturningFailure(ConfigurableApplicationContext ctx) {
        if (ctx == null || !ctx.isActive()) {
            return null;
        }
        try {
            ctx.close();
            return null;
        } catch (RuntimeException | Error ex) {
            LOG.warn("Failed closing application context during startup failure cleanup", ex);
            return ex;
        }
    }

    static void closeContextsInOrder(
        ConfigurableApplicationContext admin,
        ConfigurableApplicationContext mcp,
        ConfigurableApplicationContext parent,
        Throwable primaryFailure
    ) {
        if (admin != null && admin.isActive() && mcp != null && mcp.isActive()) {
            try (SimpleAsyncTaskExecutor shutdownExecutor = new SimpleAsyncTaskExecutor("portal-shutdown-")) {
                shutdownExecutor.setVirtualThreads(true);
                CompletableFuture<Throwable> closeAdmin = CompletableFuture.supplyAsync(() -> closeQuietlyReturningFailure(admin), shutdownExecutor);
                CompletableFuture<Throwable> closeMcp = CompletableFuture.supplyAsync(() -> closeQuietlyReturningFailure(mcp), shutdownExecutor);
                CompletableFuture.allOf(closeAdmin, closeMcp).join();
                Throwable adminFailure = closeAdmin.join();
                if (adminFailure != null && primaryFailure != null) {
                    primaryFailure.addSuppressed(adminFailure);
                }
                Throwable mcpFailure = closeMcp.join();
                if (mcpFailure != null && primaryFailure != null) {
                    primaryFailure.addSuppressed(mcpFailure);
                }
            }
        } else {
            closeQuietly(admin, primaryFailure);
            closeQuietly(mcp, primaryFailure);
        }
        closeQuietly(parent, primaryFailure);
    }

    /** Handle to a running two-port Opermand instance; closing shuts down the parent and both children. */
    public record RunningPortal(
        ConfigurableApplicationContext parent,
        ConfigurableApplicationContext mcp,
        ConfigurableApplicationContext admin,
        Thread shutdownHook
    ) implements AutoCloseable {

        public RunningPortal(
            ConfigurableApplicationContext parent,
            ConfigurableApplicationContext mcp,
            ConfigurableApplicationContext admin
        ) {
            this(parent, mcp, admin, null);
        }

        public RunningPortal {
            Objects.requireNonNull(parent, "parent");
            Objects.requireNonNull(mcp, "mcp");
            Objects.requireNonNull(admin, "admin");
        }

        public int mcpPort() {
            return webServerPort(mcp, "MCP");
        }

        public int adminPort() {
            return webServerPort(admin, "Admin");
        }

        private static int webServerPort(ConfigurableApplicationContext ctx, String label) {
            var server = ((WebServerApplicationContext) ctx).getWebServer();
            if (server == null) {
                throw new IllegalStateException(label + " web server is not initialized");
            }
            return server.getPort();
        }

        @Override
        public void close() {
            if (shutdownHook != null) {
                try {
                    Runtime.getRuntime().removeShutdownHook(shutdownHook);
                } catch (IllegalStateException ex) {
                    LOG.debug("JVM shutdown is already in progress while removing shutdown hook", ex);
                }
            }
            closeContextsInOrder(admin, mcp, parent, null);
        }
    }
}
