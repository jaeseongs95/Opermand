package io.github.jaeseongs95.opermand.server;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import io.github.jaeseongs95.opermand.desktop.runtime.DesktopActionOutcome;
import io.github.jaeseongs95.opermand.desktop.runtime.DesktopAdminHandler;
import io.github.jaeseongs95.opermand.desktop.runtime.DesktopRuntimeConfiguration;
import io.github.jaeseongs95.opermand.desktop.session.DesktopSessionCoordinator;
import io.github.jaeseongs95.opermand.web.admin.DesktopAdminPort;
import io.github.jaeseongs95.opermand.web.desktop.DesktopMcpPort;

/**
 * Optional integration bridge wiring {@link DesktopRuntimeConfiguration} to both {@link DesktopAdminPort}
 * and {@link DesktopMcpPort} when {@code opermand.desktop.enabled=true}. Left inactive by default so
 * {@code /api/desktop/*} returns 404 when the desktop runtime is not enabled.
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
                out.state().wire(),
                out.targetId(),
                out.targetRevision(),
                out.expiresAt(),
                out.detail()
            );
        };
    }

    @Bean
    public DesktopMcpPort desktopMcpPort(DesktopSessionCoordinator coordinator) {
        return new DesktopMcpBridge(coordinator);
    }
}
