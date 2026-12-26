package io.github.jaeseongs95.opermand.server.lifecycle.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.mock.env.MockEnvironment;

import io.github.jaeseongs95.opermand.server.assembly.SettingsAssembly;
import io.github.jaeseongs95.opermand.server.lifecycle.ExitCodeRestartRequester;
import io.github.jaeseongs95.opermand.server.lifecycle.JvmShutdownHandler;
import io.github.jaeseongs95.opermand.server.lifecycle.RestartGate;
import io.github.jaeseongs95.opermand.server.lifecycle.RestartOutcome;
import io.github.jaeseongs95.opermand.server.lifecycle.RestartReason;
import io.github.jaeseongs95.opermand.server.lifecycle.ShutdownHandler;
import io.github.jaeseongs95.opermand.server.lifecycle.SupervisorKind;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("CLI")
class WindowsServiceEntryTest {

    @AfterEach
    void resetActive() {
        WindowsServiceEntry.registerActive(null);
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0113")
    @Test
    @DisplayName("procrun start(args) blocks until stop(args), sets Windows service active state, and closes handle cleanly")
    void procrunStartBlocksUntilStopAndClosesHandle() throws InterruptedException, ExecutionException, TimeoutException {
        AtomicBoolean closed = new AtomicBoolean(false);
        WindowsServiceEntry entry = new WindowsServiceEntry(args -> () -> closed.set(true));
        WindowsServiceEntry.registerActive(entry);

        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            try {
                Future<?> running = pool.submit(() -> {
                    try {
                        WindowsServiceEntry.start(new String[] {"--mode=service"});
                    } catch (Exception ex) {
                        throw new RuntimeException(ex);
                    }
                });

                entry.awaitStarted();
                assertThat(entry.isRunning()).isTrue();
                assertThat(WindowsServiceEntry.isWindowsServiceActive()).isTrue();
                assertThat(closed.get()).isFalse();

                WindowsServiceEntry.stop(new String[0]);
                WindowsServiceEntry.stop(new String[0]); // idempotent

                running.get(5, TimeUnit.SECONDS);
                assertThat(entry.isRunning()).isFalse();
                assertThat(WindowsServiceEntry.isWindowsServiceActive()).isFalse();
                assertThat(closed.get()).isTrue();
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0114")
    @Test
    @DisplayName("procrun start(args) auto-registers a default runner when none is registered, sets service mode, and closes cleanly on stop")
    void autoRegistersDefaultRunnerWhenNoneRegistered() throws Exception {
        WindowsServiceEntry.registerActive(null);
        AtomicBoolean closed = new AtomicBoolean(false);
        CountDownLatch started = new CountDownLatch(1);
        AtomicReference<String[]> seenArgs = new AtomicReference<>();
        WindowsServiceEntry.setDefaultRunnerForTest(args -> {
            seenArgs.set(args);
            started.countDown();
            return () -> closed.set(true);
        });
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            try {
                Future<?> running = pool.submit(() -> {
                    try {
                        WindowsServiceEntry.start(new String[] {"--mode=default-service"});
                    } catch (Exception ex) {
                        throw new RuntimeException(ex);
                    }
                });
                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(WindowsServiceEntry.isWindowsServiceActive()).isTrue();
                assertThat(seenArgs.get()).containsExactly("--mode=default-service");

                WindowsServiceEntry.stop(new String[0]);
                running.get(5, TimeUnit.SECONDS);
                assertThat(WindowsServiceEntry.isWindowsServiceActive()).isFalse();
                assertThat(closed.get()).isTrue();
            } finally {
                WindowsServiceEntry.setDefaultRunnerForTest(null);
                pool.shutdownNow();
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0115")
    @Test
    @DisplayName("cleanly handles close errors on signalStop")
    void throwsWhenNotRegisteredAndHandlesCloseError() throws Exception {
        WindowsServiceEntry.registerActive(null);
        WindowsServiceEntry.stop(new String[0]); // no-op when unregistered

        WindowsServiceEntry failingClose = new WindowsServiceEntry(args -> () -> {
            throw new IllegalStateException("close failure");
        });
        failingClose.signalStop();
        failingClose.startBlocking(null);
        assertThat(failingClose.isRunning()).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0116")
    @Test
    @DisplayName("default Windows service portal startup enables exit-jvm-on-shutdown, executes restart off caller thread, and releases service stop latch with exit code 75")
    void defaultPortalStartupWiresAsyncRestartAndReleasesStopLatch() throws Exception {
        WindowsServiceEntry.registerActive(null);
        CountDownLatch portalStarted = new CountDownLatch(1);
        AtomicReference<Map<String, Object>> capturedParentProps = new AtomicReference<>();
        AtomicBoolean handleClosed = new AtomicBoolean(false);
        WindowsServiceEntry.setPortalStarterForTest((args, parentProps, mcpProps, adminProps) -> {
            capturedParentProps.set(Map.copyOf(parentProps));
            portalStarted.countDown();
            return () -> handleClosed.set(true);
        });

        GenericApplicationContext ctx = new GenericApplicationContext();
        ctx.refresh();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> serviceFuture = pool.submit(() -> {
                try {
                    WindowsServiceEntry.start(new String[0]);
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            });

            assertThat(portalStarted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(WindowsServiceEntry.isWindowsServiceActive()).isTrue();
            assertThat(capturedParentProps.get())
                .containsEntry("opermand.lifecycle.exit-jvm-on-shutdown", "true");

            // Wire real SettingsAssembly beans using the exact parent properties emitted by startDefaultPortal
            MockEnvironment env = new MockEnvironment();
            capturedParentProps.get().forEach((k, v) -> env.setProperty(k, String.valueOf(v)));
            SettingsAssembly assembly = new SettingsAssembly();
            ShutdownHandler wiredHandler = assembly.shutdownHandler(ctx, Clock.systemUTC(), env);
            assertThat(wiredHandler).isInstanceOf(JvmShutdownHandler.class);
            assertThat(((JvmShutdownHandler) wiredHandler).isExitJvmOnShutdown()).isTrue();

            // Run actual ExitCodeRestartRequester + JvmShutdownHandler (with stubbed jvmExiter) to verify
            // non-blocking off-thread shutdown, stopLatch release, and exit code 75 propagation.
            CountDownLatch exited = new CountDownLatch(1);
            List<Integer> exitCodes = new CopyOnWriteArrayList<>();
            AtomicReference<String> shutdownThread = new AtomicReference<>();
            JvmShutdownHandler observableHandler = new JvmShutdownHandler(
                ctx,
                Clock.systemUTC(),
                true,
                25L,
                code -> {
                    shutdownThread.set(Thread.currentThread().getName());
                    exitCodes.add(code);
                    exited.countDown();
                }
            );
            ExitCodeRestartRequester requester = (ExitCodeRestartRequester) assembly.restartRequester(
                new RestartGate(List.of()),
                new SystemdEntry(),
                env,
                observableHandler
            );
            assertThat(requester.supervisor()).isEqualTo(SupervisorKind.WINDOWS_SERVICE);

            RestartOutcome outcome = requester.requestRestart(RestartReason.ENVIRONMENT_CHANGE);
            assertThat(outcome).isInstanceOf(RestartOutcome.Accepted.class);
            assertThat(((RestartOutcome.Accepted) outcome).exitStatus())
                .isEqualTo(ExitCodeRestartRequester.RESTART_EXIT_STATUS);
            // Must NOT have closed synchronously on the caller (HTTP request) thread
            assertThat(ctx.isActive()).isTrue();

            assertThat(exited.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(shutdownThread.get()).startsWith(JvmShutdownHandler.THREAD_NAME_PREFIX);
            assertThat(exitCodes).containsExactly(ExitCodeRestartRequester.RESTART_EXIT_STATUS);
            assertThat(ctx.isActive()).isFalse();

            // Service main thread stopLatch must have been released without zombie hang
            serviceFuture.get(5, TimeUnit.SECONDS);
            assertThat(WindowsServiceEntry.isWindowsServiceActive()).isFalse();
            assertThat(handleClosed.get()).isTrue();
        } finally {
            WindowsServiceEntry.setPortalStarterForTest(null);
            WindowsServiceEntry.stop(new String[0]);
            if (ctx.isActive()) {
                ctx.close();
            }
            pool.shutdownNow();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0117")
    @Test
    @DisplayName("overlapping start() calls keep Windows service active flag true until all invocations exit and wait timeout covers shutdown phase")
    void overlappingStartsKeepServiceModeActiveUntilLastExits() throws Exception {
        assertThat(WindowsServiceEntry.SHUTDOWN_WAIT_SECONDS)
            .isGreaterThanOrEqualTo(
                io.github.jaeseongs95.opermand.server.PortalServerApplication.SHUTDOWN_PHASE_SECONDS
                    + io.github.jaeseongs95.opermand.server.PortalServerApplication.PARENT_SHUTDOWN_SECONDS
                    + 5L
            );

        CountDownLatch bothEntered = new CountDownLatch(2);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch releaseSecond = new CountDownLatch(1);
        WindowsServiceEntry entry = new WindowsServiceEntry(args -> {
            bothEntered.countDown();
            if ("first".equals(args[0])) {
                releaseFirst.await();
            } else {
                releaseSecond.await();
            }
            return () -> { };
        });
        entry.signalStop();
        WindowsServiceEntry.registerActive(entry);

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            try {
                Future<?> first = pool.submit(() -> {
                    try {
                        WindowsServiceEntry.start(new String[] { "first" });
                    } catch (Exception ex) {
                        throw new RuntimeException(ex);
                    }
                });
                Future<?> second = pool.submit(() -> {
                    try {
                        WindowsServiceEntry.start(new String[] { "second" });
                    } catch (Exception ex) {
                        throw new RuntimeException(ex);
                    }
                });

                assertThat(bothEntered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(WindowsServiceEntry.isWindowsServiceActive()).isTrue();

                releaseFirst.countDown();
                first.get(5, TimeUnit.SECONDS);
                assertThat(WindowsServiceEntry.isWindowsServiceActive())
                    .as("first start() returning must not clear service mode while second start() is still active")
                    .isTrue();

                releaseSecond.countDown();
                second.get(5, TimeUnit.SECONDS);
                assertThat(WindowsServiceEntry.isWindowsServiceActive()).isFalse();
            } finally {
                releaseFirst.countDown();
                releaseSecond.countDown();
                pool.shutdownNow();
            }
        }
    }
}
