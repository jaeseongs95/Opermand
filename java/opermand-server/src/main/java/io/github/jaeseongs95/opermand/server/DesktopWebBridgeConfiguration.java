package io.github.jaeseongs95.opermand.server;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import io.github.jaeseongs95.opermand.desktop.runtime.DesktopActionOutcome;
import io.github.jaeseongs95.opermand.desktop.runtime.DesktopAdminHandler;
import io.github.jaeseongs95.opermand.desktop.runtime.DesktopRuntimeConfiguration;
import io.github.jaeseongs95.opermand.web.admin.DesktopAdminPort;

/**
 * Optional integration bridge wiring {@link DesktopRuntimeConfiguration} to {@link DesktopAdminPort}
 * when {@code opermand.desktop.enabled=true}. Left inactive by default so {@code /api/desktop/*} returns
 * 404 when desktop runtime is unconfigured ({@code S4-AD-05}).
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "opermand.desktop", name = "enabled", havingValue = "true")
@Import(DesktopRuntimeConfiguration.class)
public class DesktopWebBridgeConfiguration {

    @Bean
    public DesktopAdminPort desktopAdminPort(DesktopAdminHandler handler) {
        return (action, payload, derivedOwnerId) -> {
            DesktopActionOutcome out = handler.handle(action, payload, derivedOwnerId);
            return new DesktopAdminPort.DesktopActionView(
                out.action(),
                out.sessionId(),
                out.epoch(),
                out.state(),
                out.targetId(),
                out.targetRevision(),
                out.expiresAt(),
                out.detail()
            );
        };
    }
}
