package io.github.jaeseongs95.opermand.server.lifecycle.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class WindowsServiceEntryTest {

    @AfterEach
    void resetActive() {
        WindowsServiceEntry.registerActive(null);
    }

    @Test
    @DisplayName("S4-RS-06: procrun start(args) blocks until stop(args), sets Windows service active state, and closes handle cleanly")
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
    @DisplayName("S4-RS-06: static start fails fast when no WindowsServiceEntry is registered and close errors are handled cleanly")
    void throwsWhenNotRegisteredAndHandlesCloseError() throws Exception {
        WindowsServiceEntry.registerActive(null);
        WindowsServiceEntry.stop(new String[0]); // no-op when unregistered
        assertThatThrownBy(() -> WindowsServiceEntry.start(new String[0]))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("No WindowsServiceEntry");

        WindowsServiceEntry failingClose = new WindowsServiceEntry(args -> () -> {
            throw new IllegalStateException("close failure");
        });
        failingClose.signalStop();
        failingClose.startBlocking(null);
        assertThat(failingClose.isRunning()).isFalse();
    }
}
