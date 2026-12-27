package io.github.jaeseongs95.opermand.server.web.mcp;

import java.time.Clock;

import jakarta.servlet.ServletException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.web.SecurityFilterChain;

import io.github.jaeseongs95.opermand.app.oauth.OAuthServerSettings;
import io.github.jaeseongs95.opermand.web.security.LoginThrottle;
import io.github.jaeseongs95.opermand.web.security.McpSecurityConfiguration;
import io.github.jaeseongs95.opermand.web.security.OAuthBearerAuthenticator;
import io.github.jaeseongs95.opermand.web.security.WebSecuritySettings;

/** Stateless Spring Security filter chains for the MCP child servlet context. */
@Configuration(proxyBeanMethods = false)
@EnableWebSecurity
public class McpSecurityAssembly {

    private final McpSecurityConfiguration support = new McpSecurityConfiguration();

    @Bean
    @Order(1)
    public SecurityFilterChain oauthEndpointsSecurityFilterChain(
        WebSecuritySettings settings,
        ObjectProvider<OAuthServerSettings> oauthSettingsProvider,
        ObjectProvider<OAuthServerSettings.RuntimePolicyHolder> policyHolderProvider
    ) {
        return support.oauthEndpointsSecurityFilterChain(settings, oauthSettingsProvider, policyHolderProvider);
    }

    @Bean
    @Order(2)
    public SecurityFilterChain mcpSecurityFilterChain(
        WebSecuritySettings settings,
        ObjectProvider<Clock> clockProvider,
        ObjectProvider<OAuthServerSettings> oauthSettingsProvider,
        ObjectProvider<OAuthBearerAuthenticator> oauthAuthenticatorProvider,
        ObjectProvider<LoginThrottle> loginThrottleProvider
    ) throws ServletException {
        return support.mcpSecurityFilterChain(settings, clockProvider, oauthSettingsProvider, oauthAuthenticatorProvider, loginThrottleProvider);
    }
}
