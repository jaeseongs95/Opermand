package io.github.jaeseongs95.opermand.web.ui;

import java.util.Set;
import java.util.regex.Pattern;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jspecify.annotations.NonNull;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Serves pure ES modules and static assets from {@code classpath:/static/} without server-side templating.
 */
@Configuration(proxyBeanMethods = false)
@Import(StaticPageController.class)
public class StaticPageConfiguration implements WebMvcConfigurer {

    private static final String ASSETS_PREFIX = "/assets/";
    private static final Pattern ASSET_SEGMENT = Pattern.compile("^[A-Za-z0-9_-][A-Za-z0-9._-]*$");
    private static final Set<String> ALLOWED_EXTENSIONS = Set.of(
        ".js", ".css", ".svg", ".png", ".ico", ".woff2", ".json"
    );

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        registry.addResourceHandler("/assets/**")
            .addResourceLocations("classpath:/static/assets/")
            .setCacheControl(CacheControl.noStore());
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new StaticAssetHeaderInterceptor()).addPathPatterns("/assets/**");
    }

    private static final class StaticAssetHeaderInterceptor implements HandlerInterceptor {

        @Override
        public boolean preHandle(@NonNull HttpServletRequest request, @NonNull HttpServletResponse response, @NonNull Object handler) throws Exception {
            response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
            response.setHeader("X-Content-Type-Options", "nosniff");
            response.setHeader("Referrer-Policy", "no-referrer");
            String path = pathOf(request);
            if (!isAllowedAssetPath(path)) {
                response.sendError(HttpServletResponse.SC_NOT_FOUND);
                return false;
            }
            return true;
        }

        private static boolean isAllowedAssetPath(String path) {
            if (path == null || !path.startsWith(ASSETS_PREFIX) || path.endsWith("/")) {
                return false;
            }
            String relative = path.substring(ASSETS_PREFIX.length());
            String[] segments = relative.split("/", -1);
            for (String segment : segments) {
                if (!ASSET_SEGMENT.matcher(segment).matches()) {
                    return false;
                }
            }
            String fileName = segments[segments.length - 1];
            return ALLOWED_EXTENSIONS.stream().anyMatch(fileName::endsWith);
        }

        private static String pathOf(HttpServletRequest request) {
            String servletPath = request.getServletPath();
            String pathInfo = request.getPathInfo();
            if (pathInfo == null) {
                return servletPath == null ? "" : servletPath;
            }
            return (servletPath == null ? "" : servletPath) + pathInfo;
        }
    }
}
