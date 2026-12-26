package io.github.jaeseongs95.opermand.desktop.session;

import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.Executor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseBackend;
import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.app.remote.ExecutionControl;
import io.github.jaeseongs95.opermand.app.remote.ExecutionLimits;
import io.github.jaeseongs95.opermand.app.remote.ForwardHandle;
import io.github.jaeseongs95.opermand.app.remote.ForwardRequest;
import io.github.jaeseongs95.opermand.app.remote.RemoteForwarder;
import io.github.jaeseongs95.opermand.app.remote.RemoteTarget;
import io.github.jaeseongs95.opermand.app.target.TargetSource;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureClassifier;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureException;
import io.github.jaeseongs95.opermand.desktop.model.RfbClientFactory;
import io.github.jaeseongs95.opermand.desktop.model.RfbClientPort;
import io.github.jaeseongs95.opermand.desktop.model.RfbSessionOptions;
import io.github.jaeseongs95.opermand.desktop.preflight.X11PreflightCheck;
import io.github.jaeseongs95.opermand.desktop.tunnel.OwnedForwardRegistry;
import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.error.DispatchFailure;
import io.github.jaeseongs95.opermand.domain.error.DispatchReason;
import io.github.jaeseongs95.opermand.domain.error.DispatchRefusedException;
import io.github.jaeseongs95.opermand.domain.error.DispatchStage;
import io.github.jaeseongs95.opermand.domain.error.ExecutionAttempt;
import io.github.jaeseongs95.opermand.domain.id.CanonicalForm;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.DesktopSettings;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.domain.target.TargetLookup;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;

/**
 * Manages target revision guards, backend/resource-key resolution, X11 preflight, remote Xvnc endpoint
 * lifecycle (including bounded asynchronous teardown for reaped sessions), SSH local forwards, and RFB client creation.
 */
final class DesktopEndpointLifecycle {

    private static final Logger LOG = LoggerFactory.getLogger(DesktopEndpointLifecycle.class);
    private static final String LOOPBACK_HOST = "127.0.0.1";
    private static final int TEARDOWN_CORE_THREADS = 1;
    private static final int TEARDOWN_MAX_THREADS = 2;
    private static final int TEARDOWN_QUEUE_CAPACITY = 256;
    private static final int TEARDOWN_KEEP_ALIVE_SECONDS = 30;
    private static final int TEARDOWN_SHUTDOWN_WAIT_SECONDS = 2;

    private final TargetSource targetSource;
    private final RemoteForwarder forwarder;
    private final RfbClientFactory rfbClientFactory;
    private final OwnedForwardRegistry forwardRegistry;
    private final X11PreflightCheck x11PreflightCheck;
    private final DesktopFailureClassifier classifier;
    private final Digester digester;
    private final DesktopRuntimeSettings settings;
    private final DesktopSessionCoordinator.ManagedXvncEndpointResolver xvncEndpointResolver;

    private final Object teardownLock = new Object();
    private final Executor injectedTeardownExecutor;
    private ThreadPoolTaskExecutor asyncTeardownExecutor;
    private boolean executorShutdown;

    DesktopEndpointLifecycle(
        TargetSource targetSource,
        RemoteForwarder forwarder,
        RfbClientFactory rfbClientFactory,
        OwnedForwardRegistry forwardRegistry,
        X11PreflightCheck x11PreflightCheck,
        DesktopFailureClassifier classifier,
        Digester digester,
        DesktopRuntimeSettings settings,
        DesktopSessionCoordinator.ManagedXvncEndpointResolver xvncEndpointResolver
    ) {
        this(targetSource, forwarder, rfbClientFactory, forwardRegistry, x11PreflightCheck, classifier, digester, settings, xvncEndpointResolver, null);
    }

    DesktopEndpointLifecycle(
        TargetSource targetSource,
        RemoteForwarder forwarder,
        RfbClientFactory rfbClientFactory,
        OwnedForwardRegistry forwardRegistry,
        X11PreflightCheck x11PreflightCheck,
        DesktopFailureClassifier classifier,
        Digester digester,
        DesktopRuntimeSettings settings,
        DesktopSessionCoordinator.ManagedXvncEndpointResolver xvncEndpointResolver,
        Executor injectedTeardownExecutor
    ) {
        this.targetSource = Objects.requireNonNull(targetSource, "targetSource");
        this.forwarder = Objects.requireNonNull(forwarder, "forwarder");
        this.rfbClientFactory = Objects.requireNonNull(rfbClientFactory, "rfbClientFactory");
        this.forwardRegistry = Objects.requireNonNull(forwardRegistry, "forwardRegistry");
        this.x11PreflightCheck = Objects.requireNonNull(x11PreflightCheck, "x11PreflightCheck");
        this.classifier = Objects.requireNonNull(classifier, "classifier");
        this.digester = Objects.requireNonNull(digester, "digester");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.xvncEndpointResolver = Objects.requireNonNull(xvncEndpointResolver, "xvncEndpointResolver");
        this.injectedTeardownExecutor = injectedTeardownExecutor;
    }

    ResolvedTarget requireTargetAt(TargetId targetId, TargetRevision expectedRevision) {
        TargetLookup lookup = targetSource.lookup(targetId);
        return switch (lookup) {
            case TargetLookup.NotRegistered ignored -> throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_NOT_FOUND, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
            case TargetLookup.Disabled ignored -> throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_UNAVAILABLE, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
            case TargetLookup.Found found -> {
                if (!found.target().revision().equals(expectedRevision)) {
                    throw new DesktopFailureException(
                        classifier.classify(DesktopErrorCode.DESKTOP_STALE_TARGET, false, ExecutionAttempt.NOT_ATTEMPTED, "")
                    );
                }
                yield found.target();
            }
        };
    }

    DesktopLeaseBackend resolveBackendAndPreflight(Target target) {
        DesktopLeaseBackend backend = switch (target.desktop()) {
            case DesktopSettings.NoDesktop ignored -> throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_NOT_CONFIGURED, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
            case DesktopSettings.AttachedRfb rfb -> {
                if (!rfb.enabled().isOn()) {
                    throw new DesktopFailureException(
                        classifier.classify(DesktopErrorCode.DESKTOP_UNAVAILABLE, false, ExecutionAttempt.NOT_ATTEMPTED, "")
                    );
                }
                yield DesktopLeaseBackend.RFB;
            }
            case DesktopSettings.ManagedXvnc xvnc -> {
                if (!xvnc.enabled().isOn()) {
                    throw new DesktopFailureException(
                        classifier.classify(DesktopErrorCode.DESKTOP_UNAVAILABLE, false, ExecutionAttempt.NOT_ATTEMPTED, "")
                    );
                }
                yield DesktopLeaseBackend.XVNC;
            }
            case DesktopSettings.Rdp rdp -> {
                if (!rdp.enabled().isOn()) {
                    throw new DesktopFailureException(
                        classifier.classify(DesktopErrorCode.DESKTOP_UNAVAILABLE, false, ExecutionAttempt.NOT_ATTEMPTED, "")
                    );
                }
                yield DesktopLeaseBackend.RDP;
            }
        };
        if (backend == DesktopLeaseBackend.XVNC && !xvncEndpointResolver.performsRemoteX11Preflight()) {
            x11PreflightCheck.verify();
        } else if (backend == DesktopLeaseBackend.RDP) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_RDP_CLIENT_UNAVAILABLE, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        }
        return backend;
    }

    String computeResourceKey(Target target, String sessionId, DesktopLeaseBackend backend) {
        CanonicalForm form = new CanonicalForm()
            .field("targetId", target.id().value())
            .field("backend", backend.name());
        if (backend == DesktopLeaseBackend.XVNC) {
            form.field("sessionId", sessionId);
        } else if (target.desktop() instanceof DesktopSettings.AttachedRfb rfb) {
            form.field("port", rfb.port());
        }
        return form.digest(digester).hex();
    }

    DesktopSessionCoordinator.ManagedXvncEndpoint resolveEndpoint(
        Target target,
        TargetRevision expectedRevision,
        String sessionId,
        CancelSource cancelSource
    ) {
        return switch (target.desktop()) {
            case DesktopSettings.AttachedRfb rfb -> new DesktopSessionCoordinator.ManagedXvncEndpoint(rfb.port());
            case DesktopSettings.ManagedXvnc ignored ->
                xvncEndpointResolver.resolveEndpoint(target, expectedRevision, sessionId, cancelSource);
            case DesktopSettings.NoDesktop ignored -> throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_NOT_CONFIGURED, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
            case DesktopSettings.Rdp ignored -> throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_RDP_CLIENT_UNAVAILABLE, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        };
    }

    RfbClientPort openTransport(
        Target target,
        TargetId targetId,
        TargetRevision expectedRevision,
        String sessionId,
        Instant leaseExpiresAt,
        DesktopSessionCoordinator.ManagedXvncEndpoint endpoint,
        CancelSource cancelSource
    ) {
        ExecutionLimits forwardLimits = new ExecutionLimits(
            settings.connectTimeout(),
            settings.stopGrace(),
            ExecutionLimits.DEFAULT_OUTPUT_PER_STREAM
        );
        RemoteTarget remoteTarget = new RemoteTarget(targetId, expectedRevision, target.writeProfile(), AccessMode.READ_WRITE);
        ForwardRequest forwardRequest = new ForwardRequest(remoteTarget, LOOPBACK_HOST, endpoint.rfbPort(), forwardLimits);
        ExecutionControl control = new ExecutionControl(cancelSource, () -> verifyTargetBeforeDispatch(targetId, expectedRevision));

        ForwardHandle forward = forwardRegistry.openAndTrack(
            sessionId,
            forwarder,
            forwardRequest,
            control,
            leaseExpiresAt
        );

        RfbSessionOptions rfbOptions;
        try {
            rfbOptions = new RfbSessionOptions(
                endpoint.vncPassword() == null && settings.allowAttachedRfbNoneSecurity(),
                settings.maxPixels(),
                settings.connectTimeout(),
                settings.observeTimeout(),
                endpoint.vncPassword()
            );
            return rfbClientFactory.open(LOOPBACK_HOST, forward.localPort(), rfbOptions, cancelSource);
        } catch (RuntimeException | Error ex) {
            try {
                forward.close();
            } catch (RuntimeException | Error closeEx) {
                ex.addSuppressed(closeEx);
            }
            throw ex;
        }
    }

    void releaseEndpointSync(
        Target target,
        TargetRevision targetRevision,
        DesktopSessionCoordinator.ManagedXvncEndpoint endpoint,
        String sessionId
    ) {
        if (endpoint == null) {
            return;
        }
        try {
            xvncEndpointResolver.releaseEndpoint(target, targetRevision, endpoint);
        } catch (RuntimeException ex) {
            LOG.warn("Failed to tear down managed Xvnc process for session {}", sessionId, ex);
        }
    }

    void releaseEndpointAsync(
        Target target,
        TargetRevision targetRevision,
        DesktopSessionCoordinator.ManagedXvncEndpoint endpoint,
        String sessionId
    ) {
        if (endpoint == null) {
            return;
        }
        Executor executor = getOrCreateTeardownExecutor();
        if (executor == null) {
            LOG.debug("Skipping async managed Xvnc teardown for session {} because teardown executor is shut down", sessionId);
            return;
        }
        try {
            executor.execute(() -> releaseEndpointSync(target, targetRevision, endpoint, sessionId));
        } catch (java.util.concurrent.RejectedExecutionException ex) {
            LOG.warn("Async managed Xvnc teardown queue rejected session {}", sessionId, ex);
        }
    }

    void shutdown() {
        ThreadPoolTaskExecutor toShutdown;
        synchronized (teardownLock) {
            executorShutdown = true;
            toShutdown = asyncTeardownExecutor;
            asyncTeardownExecutor = null;
        }
        if (toShutdown != null) {
            toShutdown.shutdown();
        }
    }

    private Executor getOrCreateTeardownExecutor() {
        synchronized (teardownLock) {
            if (executorShutdown) {
                return null;
            }
            if (injectedTeardownExecutor != null) {
                return injectedTeardownExecutor;
            }
            if (asyncTeardownExecutor == null) {
                asyncTeardownExecutor = createTeardownExecutor();
            }
            return asyncTeardownExecutor;
        }
    }

    private static ThreadPoolTaskExecutor createTeardownExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(TEARDOWN_CORE_THREADS);
        executor.setMaxPoolSize(TEARDOWN_MAX_THREADS);
        executor.setQueueCapacity(TEARDOWN_QUEUE_CAPACITY);
        executor.setKeepAliveSeconds(TEARDOWN_KEEP_ALIVE_SECONDS);
        executor.setAllowCoreThreadTimeOut(true);
        executor.setDaemon(true);
        executor.setThreadNamePrefix("desktop-teardown-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(TEARDOWN_SHUTDOWN_WAIT_SECONDS);
        executor.initialize();
        return executor;
    }

    private void verifyTargetBeforeDispatch(TargetId targetId, TargetRevision expectedRevision) {
        TargetLookup lookup = targetSource.lookup(targetId);
        if (!(lookup instanceof TargetLookup.Found(var resolved)) || !resolved.revision().equals(expectedRevision)) {
            throw new DispatchRefusedException(
                DispatchFailure.refused(DispatchReason.TARGET_CHANGED, DispatchStage.TARGET_GUARD)
            );
        }
    }
}
