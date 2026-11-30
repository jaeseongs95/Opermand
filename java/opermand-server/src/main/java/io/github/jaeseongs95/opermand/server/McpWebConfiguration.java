package io.github.jaeseongs95.opermand.server;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Map;

import org.springframework.ai.mcp.server.common.autoconfigure.McpServerAutoConfiguration;
import org.springframework.ai.mcp.server.common.autoconfigure.McpServerJsonMapperAutoConfiguration;
import org.springframework.ai.mcp.server.webmvc.autoconfigure.McpServerStreamableHttpWebMvcAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.endpoint.EndpointAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.endpoint.jackson.JacksonEndpointAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.endpoint.web.WebEndpointAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.web.server.ManagementContextAutoConfiguration;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.health.autoconfigure.actuate.endpoint.HealthEndpointAutoConfiguration;
import org.springframework.boot.health.autoconfigure.contributor.HealthContributorAutoConfiguration;
import org.springframework.boot.health.autoconfigure.registry.HealthContributorRegistryAutoConfiguration;
import org.springframework.boot.health.contributor.CompositeHealthContributor;
import org.springframework.boot.health.contributor.HealthContributor;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration;
import org.springframework.boot.servlet.autoconfigure.HttpEncodingAutoConfiguration;
import org.springframework.boot.servlet.autoconfigure.actuate.web.ServletManagementContextAutoConfiguration;
import org.springframework.boot.tomcat.autoconfigure.servlet.TomcatServletWebServerAutoConfiguration;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.boot.web.server.servlet.ConfigurableServletWebServerFactory;
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.actuate.endpoint.web.WebMvcHealthEndpointExtensionAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.error.ErrorMvcAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;

import io.github.jaeseongs95.opermand.server.config.BridgeProperties;
import io.github.jaeseongs95.opermand.server.health.AdmissionHealthIndicator;
import io.github.jaeseongs95.opermand.server.health.StorageHealthIndicator;
import io.github.jaeseongs95.opermand.web.mcp.McpServerConfiguration;
import io.github.jaeseongs95.opermand.web.security.McpSecurityConfiguration;

/**
 * MCP child web context serving {@code POST /mcp} (Streamable HTTP) and unauthenticated Actuator {@code GET /health}
 * on {@code 127.0.0.1:bridge.mcp.port} (stage 4 design A.2, B-5, B-8, S4-WS-01..06, S4-HE-01..04).
 *
 * <p>Uses explicit {@link ImportAutoConfiguration} only — never {@code @EnableAutoConfiguration} — so admin controllers,
 * OAuth2 client registrations, and admin security filter chains cannot activate in this context (review N14).
 */
@Configuration(proxyBeanMethods = false)
@ImportAutoConfiguration({
    TomcatServletWebServerAutoConfiguration.class,
    DispatcherServletAutoConfiguration.class,
    WebMvcAutoConfiguration.class,
    ErrorMvcAutoConfiguration.class,
    HttpEncodingAutoConfiguration.class,
    JacksonAutoConfiguration.class,
    SecurityAutoConfiguration.class,
    ServletWebSecurityAutoConfiguration.class,
    SecurityFilterAutoConfiguration.class,
    EndpointAutoConfiguration.class,
    WebEndpointAutoConfiguration.class,
    JacksonEndpointAutoConfiguration.class,
    ManagementContextAutoConfiguration.class,
    ServletManagementContextAutoConfiguration.class,
    HealthContributorAutoConfiguration.class,
    HealthContributorRegistryAutoConfiguration.class,
    HealthEndpointAutoConfiguration.class,
    WebMvcHealthEndpointExtensionAutoConfiguration.class,
    McpServerAutoConfiguration.class,
    McpServerJsonMapperAutoConfiguration.class,
    McpServerStreamableHttpWebMvcAutoConfiguration.class
})
@Import({McpSecurityConfiguration.class, McpServerConfiguration.class})
public class McpWebConfiguration {

    public static final String PORT_OVERRIDE_PROPERTY = "opermand.server.mcp.port-override";

    @Bean
    public WebServerFactoryCustomizer<ConfigurableServletWebServerFactory> mcpWebServerCustomizer(
        BridgeProperties properties,
        Environment environment
    ) {
        return factory -> {
            try {
                factory.setAddress(InetAddress.getByName("127.0.0.1"));
            } catch (UnknownHostException ex) {
                throw new IllegalStateException("Failed to resolve loopback address 127.0.0.1", ex);
            }
            Integer override = environment.getProperty(PORT_OVERRIDE_PROPERTY, Integer.class);
            factory.setPort(override != null ? override : properties.mcp().port());
        };
    }

    /**
     * Bridges the parent context's {@link StorageHealthIndicator} and {@link AdmissionHealthIndicator} into this
     * child context's Actuator health endpoint (stage 4 design B-5, S4-HE-02).
     */
    @Bean
    public CompositeHealthContributor portalHealth(
        StorageHealthIndicator storageHealthIndicator,
        AdmissionHealthIndicator admissionHealthIndicator
    ) {
        return CompositeHealthContributor.fromMap(Map.<String, HealthContributor>of(
            "storage", storageHealthIndicator,
            "admission", admissionHealthIndicator
        ));
    }
}
