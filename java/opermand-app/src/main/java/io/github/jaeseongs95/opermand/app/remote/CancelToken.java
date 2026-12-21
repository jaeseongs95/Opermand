package io.github.jaeseongs95.opermand.app.remote;

import java.util.Objects;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The owner's request to stop a remote request. The adapter never polls it: it reads {@link #requested()} at its checkpoints and subscribes to
 * {@link #whenRequested()} to be woken while it waits on the network (no {@code Thread.sleep}, no loop). A cancel is a request, not proof that the remote work
 * ended; the result of the adapter says what is known.
 */
public interface CancelToken {

    /** Handle returned by {@link #onCancel(Runnable)} to detach a listener without throwing checked exceptions. */
    interface Registration extends AutoCloseable {
        @Override
        void close();
    }

    /** True once the owner asked to stop. */
    boolean requested();

    /** A stage that completes (with no value) when the owner asks to stop, at once if it already did. */
    CompletionStage<Void> whenRequested();

    /**
     * Registers a listener invoked when cancellation is requested, or immediately if already cancelled.
     * Closing the returned {@link Registration} detaches the listener so reused tokens do not retain completed waiters.
     */
    default Registration onCancel(Runnable listener) {
        Objects.requireNonNull(listener, "listener");
        AtomicReference<Runnable> ref = new AtomicReference<>(listener);
        whenRequested().thenRun(() -> {
            Runnable action = ref.getAndSet(null);
            if (action != null) {
                action.run();
            }
        });
        return () -> ref.set(null);
    }
}
