package io.github.jaeseongs95.opermand.server.lifecycle;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;

/**
 * Coordinates Opermand runtime lifecycle state: clears pending environment-change rollback markers once the application is ready
 * and delegates supervised restarts to {@link RestartRequester} (stage 4 design A.10).
 */
public class PortalLifecycle {

    private final RestartRequester restartRequester;
    private final StartupFailureGuard failureGuard;
    private final ShutdownHandler shutdownHandler;
    private final AtomicBoolean ready = new AtomicBoolean(false);

    public PortalLifecycle(RestartRequester restartRequester, StartupFailureGuard failureGuard, ShutdownHandler shutdownHandler) {
        this.restartRequester = Objects.requireNonNull(restartRequester, "restartRequester");
        this.failureGuard = Objects.requireNonNull(failureGuard, "failureGuard");
        this.shutdownHandler = Objects.requireNonNull(shutdownHandler, "shutdownHandler");
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        ready.set(true);
        failureGuard.clearPendingOnHealthyStartup();
    }

    public boolean isReady() {
        return ready.get();
    }

    public RestartOutcome requestRestart(RestartReason reason) {
        return restartRequester.requestRestart(reason);
    }

    public void requestStop() {
        ready.set(false);
        shutdownHandler.shutdown(ExitCodeRestartRequester.STOP_EXIT_STATUS);
    }
}
