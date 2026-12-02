package io.github.jaeseongs95.opermand.desktop.runtime;

import java.time.Clock;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.Scheduled;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseService;
import io.github.jaeseongs95.opermand.app.remote.ForwardOpenResult;
import io.github.jaeseongs95.opermand.app.remote.RemoteExecutor;
import io.github.jaeseongs95.opermand.app.remote.RemoteForwarder;
import io.github.jaeseongs95.opermand.app.remote.TransferFailureCause;
import io.github.jaeseongs95.opermand.app.target.TargetSource;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureClassifier;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureException;
import io.github.jaeseongs95.opermand.desktop.model.RfbClientFactory;
import io.github.jaeseongs95.opermand.desktop.preflight.X11PreflightCheck;
import io.github.jaeseongs95.opermand.desktop.rfb.VernacularRfbClientFactory;
import io.github.jaeseongs95.opermand.desktop.session.DesktopRuntimeSettings;
import io.github.jaeseongs95.opermand.desktop.session.DesktopSessionCoordinator;
import io.github.jaeseongs95.opermand.desktop.tunnel.OwnedForwardRegistry;
import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionAttempt;
import io.github.jaeseongs95.opermand.domain.id.Digester;

/**
 * Spring configuration exporting the {@code opermand-desktop} RFB runtime, X11 preflight checker,
 * SSH forward ownership tracker, and {@link DesktopAdminHandler}.
 */
@Configuration(proxyBeanMethods = false)
public class DesktopRuntimeConfiguration {

    @Bean
    public DesktopFailureClassifier desktopFailureClassifier() {
        return new DesktopFailureClassifier();
    }

    @Bean
    public DesktopRuntimeSettings desktopRuntimeSettings() {
        return DesktopRuntimeSettings.defaults();
    }

    @Bean
    public X11PreflightCheck x11PreflightCheck(
        DesktopRuntimeSettings settings,
        DesktopFailureClassifier classifier
    ) {
        return new X11PreflightCheck(settings.preflightTmpDir(), classifier);
    }

    @Bean
    public RfbClientFactory rfbClientFactory(DesktopFailureClassifier classifier) {
        return new VernacularRfbClientFactory(classifier);
    }

    @Bean
    public OwnedForwardRegistry ownedForwardRegistry(
        DesktopFailureClassifier classifier,
        Clock clock
    ) {
        return new OwnedForwardRegistry(classifier, clock);
    }

    @Bean
    public DesktopSessionCoordinator.ManagedXvncEndpointResolver managedXvncEndpointResolver(
        TargetSource targetSource,
        ObjectProvider<RemoteExecutor> remoteExecutorProvider,
        DesktopFailureClassifier classifier,
        DesktopRuntimeSettings settings
    ) {
        RemoteExecutor remoteExecutor = remoteExecutorProvider.getIfAvailable();
        if (remoteExecutor == null) {
            return (target, sessionId, cancel) -> {
                throw new DesktopFailureException(
                    classifier.classify(DesktopErrorCode.DESKTOP_BACKEND_UNAVAILABLE, false, ExecutionAttempt.NOT_ATTEMPTED, "")
                );
            };
        }
        return new RemoteManagedXvncEndpointResolver(remoteExecutor, targetSource, classifier, settings);
    }

    @Bean(destroyMethod = "closeAll")
    public DesktopSessionCoordinator desktopSessionCoordinator(
        DesktopLeaseService leaseService,
        TargetSource targetSource,
        ObjectProvider<RemoteForwarder> remoteForwarderProvider,
        RfbClientFactory rfbClientFactory,
        OwnedForwardRegistry ownedForwardRegistry,
        X11PreflightCheck x11PreflightCheck,
        DesktopFailureClassifier classifier,
        Digester digester,
        Clock clock,
        DesktopRuntimeSettings settings,
        DesktopSessionCoordinator.ManagedXvncEndpointResolver xvncEndpointResolver
    ) {
        RemoteForwarder forwarder = remoteForwarderProvider.getIfAvailable(
            () -> (request, control) -> new ForwardOpenResult.Refused(TransferFailureCause.CONNECT_FAILED)
        );
        return new DesktopSessionCoordinator(
            leaseService,
            targetSource,
            forwarder,
            rfbClientFactory,
            ownedForwardRegistry,
            x11PreflightCheck,
            classifier,
            digester,
            clock,
            settings,
            xvncEndpointResolver
        );
    }

    @Bean
    public DesktopAdminHandler desktopAdminHandler(
        DesktopSessionCoordinator coordinator,
        DesktopFailureClassifier classifier,
        JsonMapper jsonMapper
    ) {
        return new DesktopAdminHandler(coordinator, classifier, jsonMapper);
    }

    @Bean
    public DesktopSessionReaper desktopSessionReaper(DesktopSessionCoordinator coordinator) {
        return new DesktopSessionReaper(coordinator);
    }

    /** Periodic background reaper reclaiming expired or idle desktop sessions without waiting for client calls. */
    public static final class DesktopSessionReaper {
        private final DesktopSessionCoordinator coordinator;

        DesktopSessionReaper(DesktopSessionCoordinator coordinator) {
            this.coordinator = coordinator;
        }

        @Scheduled(initialDelay = 30_000L, fixedDelay = 30_000L)
        public void reapExpiredSessions() {
            coordinator.reapExpiredSessions();
        }
    }
}
