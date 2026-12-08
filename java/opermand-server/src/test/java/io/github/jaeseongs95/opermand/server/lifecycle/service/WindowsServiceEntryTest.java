package io.github.jaeseongs95.opermand.server.lifecycle.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class WindowsServiceEntryTest {

    @AfterEach
    void resetActive() {
        WindowsServiceEntry.registerActive(null);
    }

    @Test
    @DisplayName("procrun start(args) blocks until stop(args), sets Windows service active state, and closes handle cleanly")
    void procrunStartBlocksUntilStopAndClosesHandle() throws Exception {
        AtomicBoolean closed = new AtomicBoolean(false);
        WindowsServiceEntry entry = new WindowsServiceEntry(args -> () -> closed.set(true));
        WindowsServiceEntry.registerActive(entry);

        ExecutorService pool = Executors.newSingleThreadExecutor();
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
        ExecutorService pool = Executors.newSingleThreadExecutor();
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
}
