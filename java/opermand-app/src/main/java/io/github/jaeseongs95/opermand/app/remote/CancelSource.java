package io.github.jaeseongs95.opermand.app.remote;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * The {@link CancelToken} the use case holds and the owner's cancel writes to. {@link #cancel()} may be called any number of times from any thread; the first call
 * wakes everyone who subscribed, the later ones change nothing. A source nobody cancels is the token of a request that is never stopped.
 */
public final class CancelSource implements CancelToken {

    private final CompletableFuture<Void> requested = new CompletableFuture<>();
    private final Object lock = new Object();
    private final Set<DefaultCancelRegistry.ListenerNode> listeners = new LinkedHashSet<>();
    private volatile boolean cancelled;

    /** Asks to stop. */
    public void cancel() {
        List<DefaultCancelRegistry.ListenerNode> snapshot;
        synchronized (lock) {
            if (cancelled) {
                return;
            }
            cancelled = true;
            snapshot = new ArrayList<>(listeners);
            listeners.clear();
        }
        requested.complete(null);
        DefaultCancelRegistry.fireAll(snapshot);
    }

    @Override
    public boolean requested() {
        return cancelled;
    }

    /** A copy of the future, so a subscriber cannot complete the source itself. */
    @Override
    public CompletionStage<Void> whenRequested() {
        return requested.copy();
    }

    @Override
    public Registration onCancel(Runnable listener) {
        Objects.requireNonNull(listener, "listener");
        DefaultCancelRegistry.ListenerNode node = new DefaultCancelRegistry.ListenerNode(listener);
        synchronized (lock) {
            if (!cancelled) {
                listeners.add(node);
                return () -> {
                    synchronized (lock) {
                        listeners.remove(node);
                    }
                    node.clear();
                };
            }
        }
        node.fireOnce();
        return () -> { };
    }

    /** Returns the number of registered cancel listeners currently retained (for leak verification). */
    public int activeListenerCount() {
        synchronized (lock) {
            return listeners.size();
        }
    }

    /** Returns the number of dependents currently attached to the backing cancellation future (for leak verification). */
    public int requestedDependentCount() {
        return requested.getNumberOfDependents();
    }
}
