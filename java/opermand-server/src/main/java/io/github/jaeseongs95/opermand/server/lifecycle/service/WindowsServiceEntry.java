package io.github.jaeseongs95.opermand.server.lifecycle.service;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;

import io.github.jaeseongs95.opermand.server.PortalServerApplication;

/**
 * Apache Commons Daemon {@code procrun} {@code jvm}-mode entry point for running Opermand as a Windows Service.
 *
 * <p>{@link #start(String[])} blocks on a {@link CountDownLatch} until {@link #stop(String[])} is called by SCM/procrun, then closes the running
 * application context cleanly.
 */
public class WindowsServiceEntry {

    /** Callback that launches the application and returns a handle to close it on stop. */
    @FunctionalInterface
    public interface ServiceRunner {
        AutoCloseable start(String[] args) throws Exception;
    }

    @FunctionalInterface
    interface PortalStarter {
        AutoCloseable start(
            String[] args,
            Map<String, Object> parentProperties,
            Map<String, Object> mcpOverrides,
            Map<String, Object> adminOverrides
        );
    }

    private static final Logger LOG = LoggerFactory.getLogger(WindowsServiceEntry.class);
    /** Matches parallel child graceful shutdown plus parent task-scheduler termination and teardown slack. */
    static final long SHUTDOWN_WAIT_SECONDS =
        PortalServerApplication.SHUTDOWN_PHASE_SECONDS
            + PortalServerApplication.PARENT_SHUTDOWN_SECONDS
            + 10L;

    private static final AtomicReference<WindowsServiceEntry> ACTIVE = new AtomicReference<>();
    private static final AtomicReference<ServiceRunner> DEFAULT_RUNNER = new AtomicReference<>(WindowsServiceEntry::startDefaultPortal);
    private static final AtomicReference<PortalStarter> PORTAL_STARTER =
        new AtomicReference<>((args, parentProps, mcpProps, adminProps) ->
            new PortalServerApplication().start(args, parentProps, mcpProps, adminProps));

    private final ServiceRunner runner;
    private final CountDownLatch startedLatch = new CountDownLatch(1);
    private final CountDownLatch stopLatch = new CountDownLatch(1);
    private final CountDownLatch stoppedLatch = new CountDownLatch(1);
    private final AtomicBoolean running = new AtomicBoolean(false);

    public WindowsServiceEntry(ServiceRunner runner) {
        this.runner = Objects.requireNonNull(runner, "runner");
    }

    /** Returns {@code true} when the JVM was started via the Windows Service entry point. */
    public static boolean isWindowsServiceActive() {
        return WindowsServiceState.DEFAULT.isActive();
    }

    /** Static entry point invoked by procrun {@code --StartMethod=start} or service-mode launcher. */
    public static void start(String[] args) throws Exception {
        boolean autoRegistered = false;
        WindowsServiceEntry entry = ACTIVE.get();
        if (entry == null) {
            WindowsServiceEntry defaultEntry = new WindowsServiceEntry(DEFAULT_RUNNER.get());
            if (ACTIVE.compareAndSet(null, defaultEntry)) {
                entry = defaultEntry;
                autoRegistered = true;
            } else {
                entry = ACTIVE.get();
            }
        }
        WindowsServiceState.DEFAULT.enter();
        try {
            entry.startBlocking(args);
        } finally {
            WindowsServiceState.DEFAULT.exit();
            if (autoRegistered) {
                ACTIVE.compareAndSet(entry, null);
            }
        }
    }

    static void setDefaultRunnerForTest(ServiceRunner runner) {
        DEFAULT_RUNNER.set(runner != null ? runner : WindowsServiceEntry::startDefaultPortal);
    }

    static void setPortalStarterForTest(PortalStarter starter) {
        PORTAL_STARTER.set(starter != null
            ? starter
            : (args, parentProps, mcpProps, adminProps) ->
                new PortalServerApplication().start(args, parentProps, mcpProps, adminProps));
    }

    private static AutoCloseable startDefaultPortal(String[] args) {
        return PORTAL_STARTER.get().start(
            args,
            Map.of("opermand.lifecycle.exit-jvm-on-shutdown", "true"),
            Map.of(),
            Map.of()
        );
    }

    /** Static entry point invoked by procrun {@code --StopMethod=stop}. */
    public static void stop(String[] args) {
        WindowsServiceEntry entry = ACTIVE.get();
        if (entry != null) {
            entry.signalStop();
        }
    }

    /** Registers the active entry instance used by static procrun hooks. */
    public static void registerActive(WindowsServiceEntry entry) {
        ACTIVE.set(entry);
    }

    /** Starts the service via {@link ServiceRunner}, blocks until {@link #signalStop()}, and closes the context cleanly. */
    public void startBlocking(String[] args) throws Exception {
        String[] safeArgs = args != null ? args.clone() : new String[0];
        AutoCloseable handle = runner.start(safeArgs);
        running.set(true);
        startedLatch.countDown();
        Thread shutdownHook = new CustomizableThreadFactory("opermand-win-service-shutdown").newThread(() -> {
            signalStop();
            try {
                if (!stoppedLatch.await(SHUTDOWN_WAIT_SECONDS, TimeUnit.SECONDS)) {
                    LOG.warn("Timed out waiting for Windows service shutdown to complete");
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        boolean hookRegistered = false;
        try {
            Runtime.getRuntime().addShutdownHook(shutdownHook);
            hookRegistered = true;
        } catch (IllegalStateException shutdownInProgress) {
            signalStop();
        }
        try {
            stopLatch.await();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            LOG.info("Windows service interrupted; initiating shutdown");
        } finally {
            running.set(false);
            if (handle != null) {
                try {
                    handle.close();
                } catch (Exception ex) {
                    LOG.warn("Error closing service handle during Windows service shutdown", ex);
                }
            }
            stoppedLatch.countDown();
            if (hookRegistered) {
                try {
                    Runtime.getRuntime().removeShutdownHook(shutdownHook);
                } catch (IllegalStateException shutdownInProgress) {
                    LOG.debug("Skipping shutdown hook removal while JVM shutdown is active", shutdownInProgress);
                }
            }
        }
    }

    /** Releases the blocking {@link #startBlocking(String[])} call; idempotent. */
    public void signalStop() {
        stopLatch.countDown();
    }

    /** Waits until {@link #startBlocking(String[])} has started the runner (primarily for deterministic testing). */
    public void awaitStarted() throws InterruptedException {
        startedLatch.await();
    }

    /** Returns {@code true} while the service runner is active and awaiting stop. */
    public boolean isRunning() {
        return running.get();
    }
}
