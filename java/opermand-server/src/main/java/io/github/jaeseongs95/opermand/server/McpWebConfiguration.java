package io.github.jaeseongs95.opermand.server;

import java.net.InetAddress;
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
import io.github.jaeseongs95.opermand.server.web.mcp.McpSecurityAssembly;
import io.github.jaeseongs95.opermand.server.web.mcp.McpServerAssembly;
import java.time.Clock;
import org.springframework.beans.factory.ObjectProvider;
import io.github.jaeseongs95.opermand.app.oauth.OAuthAccessTokenCodec;
import io.github.jaeseongs95.opermand.app.oauth.OAuthServerSettings;
import io.github.jaeseongs95.opermand.app.oauth.OAuthTokenService;
import io.github.jaeseongs95.opermand.app.oauth.OAuthUriPolicy;
import io.github.jaeseongs95.opermand.web.mcp.oauth.OAuthMetadataController;
import io.github.jaeseongs95.opermand.web.mcp.oauth.OAuthTokenController;
import io.github.jaeseongs95.opermand.web.security.LoginThrottle;
import io.github.jaeseongs95.opermand.web.security.OAuthBearerAuthenticator;
import io.github.jaeseongs95.opermand.web.security.OAuthDcrRateLimiter;
import io.github.jaeseongs95.opermand.web.security.WebSecuritySettings;

/**
 * MCP child web context serving {@code POST /mcp} (Streamable HTTP) and unauthenticated Actuator {@code GET /health}
 * on {@code 127.0.0.1:bridge.mcp.port}.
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
@Import({McpSecurityAssembly.class, McpServerAssembly.class})
public class McpWebConfiguration {

    public static final String PORT_OVERRIDE_PROPERTY = "opermand.server.mcp.port-override";

    @Bean
    public WebServerFactoryCustomizer<ConfigurableServletWebServerFactory> mcpWebServerCustomizer(
        BridgeProperties properties,
        Environment environment
    ) {
        return factory -> {
            factory.setAddress(InetAddress.ofLiteral("127.0.0.1"));
            Integer override = environment.getProperty(PORT_OVERRIDE_PROPERTY, Integer.class);
            factory.setPort(override != null ? override : properties.mcp().port());
        };
    }

    /**
     * Bridges the parent context's {@link StorageHealthIndicator} and {@link AdmissionHealthIndicator} into this
     * child context's Actuator health endpoint.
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

    @Bean
    public OAuthDcrRateLimiter oauthDcrRateLimiter(ObjectProvider<Clock> clockProvider) {
        return new OAuthDcrRateLimiter(clockProvider.getIfAvailable(Clock::systemUTC), 10, 60L);
    }

    @Bean
    public OAuthBearerAuthenticator oauthBearerAuthenticator(
        OAuthServerSettings settings,
        OAuthServerSettings.KeyRingHolder keyRingHolder,
        OAuthAccessTokenCodec tokenCodec,
        OAuthTokenService tokenService,
        OAuthUriPolicy uriPolicy,
        ObjectProvider<Clock> clockProvider
    ) {
        return new OAuthBearerAuthenticator(
            settings, keyRingHolder, tokenCodec, tokenService, uriPolicy,
            clockProvider.getIfAvailable(Clock::systemUTC)
        );
    }

    @Bean
    public OAuthMetadataController oauthMetadataController(
        OAuthServerSettings settings,
        OAuthServerSettings.RuntimePolicyHolder policyHolder,
        OAuthServerSettings.KeyRingHolder keyRingHolder,
        OAuthUriPolicy uriPolicy
    ) {
        return new OAuthMetadataController(settings, policyHolder, keyRingHolder, uriPolicy);
    }

    @Bean
    public LoginThrottle mcpLoginThrottle(ObjectProvider<Clock> clockProvider) {
        return new LoginThrottle(clockProvider.getIfAvailable(Clock::systemUTC));
    }

    @Bean
    public OAuthTokenController oauthTokenController(
        OAuthTokenService tokenService,
        WebSecuritySettings securitySettings,
        LoginThrottle mcpLoginThrottle,
        OAuthDcrRateLimiter oauthDcrRateLimiter
    ) {
        return new OAuthTokenController(
            tokenService,
            securitySettings,
            mcpLoginThrottle,
            oauthDcrRateLimiter
        );
    }
}
