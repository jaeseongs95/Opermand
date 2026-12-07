package io.github.jaeseongs95.opermand.server;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.StandardEnvironment;

import io.github.jaeseongs95.opermand.server.lifecycle.ExitCodeRestartRequester;
import io.github.jaeseongs95.opermand.server.lifecycle.StartupFailureGuard;

/**
 * Executable entry point of Opermand 3.0.0: one non-web parent context ({@link PortalParentConfiguration}) and
 * two isolated servlet child contexts ({@link McpWebConfiguration} on {@code BRIDGE_MCP_PORT} and
 * {@link AdminWebConfiguration} on {@code BRIDGE_ADMIN_PORT}).
 */
public final class PortalServerApplication {

    private static final Logger LOG = LoggerFactory.getLogger(PortalServerApplication.class);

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

    public static void main(String[] args) {
        PortalServerApplication app = new PortalServerApplication();
        try {
            app.start(args, Map.of("opermand.lifecycle.exit-jvm-on-shutdown", "true"), Map.of(), Map.of());
        } catch (RuntimeException ex) {
            LOG.error("Opermand startup failed", ex);
            StandardEnvironment env = new StandardEnvironment();
            String rawDataDir = env.getProperty("BRIDGE_DATA_DIR");
            if (rawDataDir == null || rawDataDir.isBlank()) {
                rawDataDir = env.getProperty("bridge.data.dir");
            }
            Path dataDir = (rawDataDir != null && !rawDataDir.isBlank()) ? Path.of(rawDataDir.trim()) : null;
            int exitCode = app.resolveStartupFailureExitCode(dataDir, ex);
            System.exit(exitCode);
        }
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
            .properties(parentProps)
            .run(safeArgs);

        boolean started = false;
        ConfigurableApplicationContext mcp = null;
        ConfigurableApplicationContext admin = null;
        try {
            Map<String, Object> mcpProps = new LinkedHashMap<>();
            mcpProps.put("spring.main.banner-mode", "off");
            mcpProps.put("server.shutdown", "graceful");
            mcpProps.put("spring.lifecycle.timeout-per-shutdown-phase", "30s");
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
                .properties(mcpProps);
            if (extraMcpSources != null && extraMcpSources.length > 0) {
                mcpBuilder.sources(extraMcpSources);
            }
            mcp = mcpBuilder.run(safeArgs);

            Map<String, Object> adminProps = new LinkedHashMap<>();
            adminProps.put("spring.main.banner-mode", "off");
            adminProps.put("server.shutdown", "graceful");
            adminProps.put("spring.lifecycle.timeout-per-shutdown-phase", "30s");
            adminProps.put("spring.ai.mcp.server.enabled", "false");
            adminProps.put("spring.autoconfigure.exclude", ADMIN_EXCLUDES);
            if (adminOverrides != null) {
                adminProps.putAll(adminOverrides);
            }

            SpringApplicationBuilder adminBuilder = new SpringApplicationBuilder(AdminWebConfiguration.class)
                .parent(parent)
                .web(WebApplicationType.SERVLET)
                .bannerMode(Banner.Mode.OFF)
                .properties(adminProps);
            if (extraAdminSources != null && extraAdminSources.length > 0) {
                adminBuilder.sources(extraAdminSources);
            }
            admin = adminBuilder.run(safeArgs);

            started = true;
            return new RunningPortal(parent, mcp, admin);
        } finally {
            if (!started) {
                closeQuietly(admin);
                closeQuietly(mcp);
                closeQuietly(parent);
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
        return (implementationVersion == null || implementationVersion.isBlank()) ? "4.3.4" : implementationVersion.trim();
    }

    private void closeQuietly(ConfigurableApplicationContext ctx) {
        if (ctx != null && ctx.isActive()) {
            ctx.close();
        }
    }

    /** Handle to a running two-port Opermand instance; closing closes the parent and both children. */
    public record RunningPortal(
        ConfigurableApplicationContext parent,
        ConfigurableApplicationContext mcp,
        ConfigurableApplicationContext admin
    ) implements AutoCloseable {

        public RunningPortal {
            Objects.requireNonNull(parent, "parent");
            Objects.requireNonNull(mcp, "mcp");
            Objects.requireNonNull(admin, "admin");
        }

        public int mcpPort() {
            return ((WebServerApplicationContext) mcp).getWebServer().getPort();
        }

        public int adminPort() {
            return ((WebServerApplicationContext) admin).getWebServer().getPort();
        }

        @Override
        public void close() {
            if (parent.isActive()) {
                parent.close();
            }
        }
    }
}
