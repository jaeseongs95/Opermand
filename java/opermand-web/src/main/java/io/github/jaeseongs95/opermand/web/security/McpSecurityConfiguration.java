package io.github.jaeseongs95.opermand.web.security;

import java.io.IOException;
import java.util.List;
import java.util.Objects;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.DefaultSecurityFilterChain;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.servletapi.SecurityContextHolderAwareRequestFilter;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Stateless security configuration for the MCP child context (stage 4 design A.3, B-4, B-5, S4-SE-01, S4-DT-09).
 * Permits unauthenticated {@code GET /health} and requires {@code Authorization: Bearer <BRIDGE_MCP_TOKEN>} on all other paths,
 * rejecting admin tokens and device tokens with a bare 401 response body. Uses no session cookies or ambient credentials.
 */
@Configuration(proxyBeanMethods = false)
@EnableWebSecurity
public class McpSecurityConfiguration {

    public static final String ROLE_MCP = "ROLE_MCP";

    @Bean
    public SecurityFilterChain mcpSecurityFilterChain(WebSecuritySettings settings) throws ServletException {
        SecurityContextHolderAwareRequestFilter awareFilter = new SecurityContextHolderAwareRequestFilter();
        awareFilter.afterPropertiesSet();
        return new DefaultSecurityFilterChain(
            request -> true,
            new McpBearerFilter(settings),
            awareFilter
        );
    }

    private static void sendBareUnauthorized(HttpServletResponse response) {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setContentLength(0);
    }

    private static final class McpBearerFilter extends OncePerRequestFilter {
        private final WebSecuritySettings settings;

        private McpBearerFilter(WebSecuritySettings settings) {
            this.settings = Objects.requireNonNull(settings, "settings");
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
            response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
            response.setHeader("X-Content-Type-Options", "nosniff");
            if ("GET".equalsIgnoreCase(request.getMethod()) && "/health".equals(request.getServletPath())) {
                filterChain.doFilter(request, response);
                return;
            }
            String header = request.getHeader(HttpHeaders.AUTHORIZATION);
            if (header == null || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
                sendBareUnauthorized(response);
                return;
            }
            String presented = header.substring(7).trim();
            if (!settings.matchesMcpToken(presented)) {
                sendBareUnauthorized(response);
                return;
            }
            UsernamePasswordAuthenticationToken auth = UsernamePasswordAuthenticationToken.authenticated(
                "mcp-client",
                null,
                List.of(new SimpleGrantedAuthority(ROLE_MCP))
            );
            SecurityContext context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(auth);
            SecurityContextHolder.setContext(context);
            try {
                filterChain.doFilter(request, response);
            } finally {
                SecurityContextHolder.clearContext();
            }
        }
    }
}
