package io.github.jaeseongs95.opermand.app.remote;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Shared fallback listener registry for custom {@link CancelToken} implementations that rely on
 * {@link CancelToken#onCancel(Runnable)}'s default method. Attaches at most one completion callback
 * per live token instance and detaches closed registrations immediately in constant memory.
 */
final class DefaultCancelRegistry {

    static final DefaultCancelRegistry INSTANCE = new DefaultCancelRegistry();
    private static final CancelToken.Registration NOOP = () -> { };

    private final Object lock = new Object();
    private final ReferenceQueue<CancelToken> queue = new ReferenceQueue<>();
    private final Map<TokenKey, TokenListeners> entries = new HashMap<>();

    CancelToken.Registration register(CancelToken token, Runnable listener) {
        if (token.requested()) {
            listener.run();
            return NOOP;
        }
        ListenerNode node = new ListenerNode(listener);
        TokenListeners target;
        boolean shouldAttach = false;
        synchronized (lock) {
            drainExpired();
            TokenListeners existing = entries.get(new TokenKey(token, null));
            if (existing == null) {
                TokenKey key = new TokenKey(token, queue);
                existing = new TokenListeners(key);
                entries.put(key, existing);
            }
            if (existing.fired) {
                target = null;
            } else {
                existing.nodes.add(node);
                target = existing;
                if (!existing.attached) {
                    existing.attached = true;
                    shouldAttach = true;
                }
            }
        }
        if (target == null) {
            node.fireOnce();
            return NOOP;
        }
        if (shouldAttach) {
            try {
                token.whenRequested().thenRun(() -> fire(target));
            } catch (RuntimeException ex) {
                synchronized (lock) {
                    target.attached = false;
                    target.nodes.remove(node);
                    if (target.nodes.isEmpty()) {
                        entries.remove(target.key, target);
                    }
                }
                node.clear();
                throw ex;
            }
        }
        return () -> {
            synchronized (lock) {
                target.nodes.remove(node);
            }
            node.clear();
        };
    }

    private void fire(TokenListeners target) {
        List<ListenerNode> snapshot;
        synchronized (lock) {
            if (target.fired) {
                return;
            }
            target.fired = true;
            snapshot = new ArrayList<>(target.nodes);
            target.nodes.clear();
            entries.remove(target.key, target);
        }
        fireAll(snapshot);
    }

    static void fireAll(List<ListenerNode> snapshot) {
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

    private void drainExpired() {
        Reference<? extends CancelToken> ref;
        while ((ref = queue.poll()) != null) {
            if (ref instanceof TokenKey key) {
                entries.remove(key);
            }
        }
    }

    private static final class TokenListeners {
        private final TokenKey key;
        private final Set<ListenerNode> nodes = new LinkedHashSet<>();
        private boolean attached;
        private boolean fired;

        private TokenListeners(TokenKey key) {
            this.key = key;
        }
    }

    private static final class TokenKey extends WeakReference<CancelToken> {
        private final int hash;

        private TokenKey(CancelToken referent, ReferenceQueue<CancelToken> queue) {
            super(referent, queue);
            this.hash = System.identityHashCode(referent);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof TokenKey other)) {
                return false;
            }
            CancelToken mine = get();
            return mine != null && mine == other.get();
        }
    }

    record ListenerNode(AtomicReference<Runnable> ref) {
        ListenerNode(Runnable listener) {
            this(new AtomicReference<>(listener));
        }

        void fireOnce() {
            Runnable action = ref.getAndSet(null);
            if (action != null) {
                action.run();
            }
        }

        void clear() {
            ref.set(null);
        }
    }
}
