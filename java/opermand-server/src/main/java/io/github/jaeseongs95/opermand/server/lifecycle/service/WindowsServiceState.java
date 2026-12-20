package io.github.jaeseongs95.opermand.server.lifecycle.service;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tracks whether the current JVM process was launched via {@link WindowsServiceEntry}
 * without pulling server bootstrap configuration dependencies into lifecycle callers.
 */
public final class WindowsServiceState {

    public static final WindowsServiceState DEFAULT = new WindowsServiceState();

    private final AtomicInteger activeStarts = new AtomicInteger(0);

    /** Returns {@code true} when at least one Windows Service entry invocation is active. */
    public boolean isActive() {
        return activeStarts.get() > 0;
    }

    void enter() {
        activeStarts.incrementAndGet();
    }

    void exit() {
        activeStarts.decrementAndGet();
    }
}
