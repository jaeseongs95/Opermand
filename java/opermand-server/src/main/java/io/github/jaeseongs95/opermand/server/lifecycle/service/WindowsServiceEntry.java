package io.github.jaeseongs95.opermand.server.lifecycle.service;

import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Apache Commons Daemon {@code procrun} {@code jvm}-mode entry point for running Opermand as a Windows Service (stage 4 design A.10, S4-RS-06).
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

    private static final Logger LOG = LoggerFactory.getLogger(WindowsServiceEntry.class);

    private static final AtomicReference<WindowsServiceEntry> ACTIVE = new AtomicReference<>();
    private static final AtomicBoolean SERVICE_MODE = new AtomicBoolean(false);

    private final ServiceRunner runner;
    private final CountDownLatch startedLatch = new CountDownLatch(1);
    private final CountDownLatch stopLatch = new CountDownLatch(1);
    private final AtomicBoolean running = new AtomicBoolean(false);

    public WindowsServiceEntry(ServiceRunner runner) {
        this.runner = Objects.requireNonNull(runner, "runner");
    }

    /** Returns {@code true} when the JVM was started via the Windows Service entry point. */
    public static boolean isWindowsServiceActive() {
        return SERVICE_MODE.get();
    }

    /** Static entry point invoked by procrun {@code --StartMethod=start}. */
    public static void start(String[] args) throws Exception {
        WindowsServiceEntry entry = ACTIVE.get();
        if (entry == null) {
            throw new IllegalStateException("No WindowsServiceEntry runner has been registered");
        }
        SERVICE_MODE.set(true);
        try {
            entry.startBlocking(args);
        } finally {
            SERVICE_MODE.set(false);
        }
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
        }
    }

    /** Releases the blocking {@link #startBlocking(String[])} call; idempotent. */
    public void signalStop() {
        stopLatch.countDown();
    }

    /** Awaits until {@link #startBlocking(String[])} has started the runner (primarily for deterministic testing). */
    public void awaitStarted() throws InterruptedException {
        startedLatch.await();
    }

    /** Returns {@code true} while the service runner is active and awaiting stop. */
    public boolean isRunning() {
        return running.get();
    }
}
