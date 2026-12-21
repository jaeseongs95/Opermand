package io.github.jaeseongs95.opermand.app.remote;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The {@link CancelToken} the use case holds and the owner's cancel writes to. {@link #cancel()} may be called any number of times from any thread; the first call
 * wakes everyone who subscribed, the later ones change nothing. A source nobody cancels is the token of a request that is never stopped.
 */
public final class CancelSource implements CancelToken {

    private final CompletableFuture<Void> requested = new CompletableFuture<>();
    private final Object lock = new Object();
    private final Set<ListenerNode> listeners = new LinkedHashSet<>();
    private volatile boolean cancelled;

    /** Asks to stop. */
    public void cancel() {
        List<ListenerNode> snapshot;
        synchronized (lock) {
            if (cancelled) {
                return;
            }
            cancelled = true;
            snapshot = new ArrayList<>(listeners);
            listeners.clear();
        }
        requested.complete(null);
        RuntimeException firstFailure = null;
        for (ListenerNode node : snapshot) {
            try {
                node.fireOnce();
            } catch (RuntimeException ex) {
                if (firstFailure == null) {
                    firstFailure = ex;
                } else {
                    firstFailure.addSuppressed(ex);
                }
            }
        }
        if (firstFailure != null) {
            throw firstFailure;
        }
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
        ListenerNode node = new ListenerNode(listener);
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

    private static final class ListenerNode {
        private final AtomicReference<Runnable> ref;

        private ListenerNode(Runnable listener) {
            this.ref = new AtomicReference<>(listener);
        }

        private void fireOnce() {
            Runnable action = ref.getAndSet(null);
            if (action != null) {
                action.run();
            }
        }

        private void clear() {
            ref.set(null);
        }
    }
}
