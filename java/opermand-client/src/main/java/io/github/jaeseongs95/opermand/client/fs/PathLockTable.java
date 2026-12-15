package io.github.jaeseongs95.opermand.client.fs;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Weak-value per-path {@link ReentrantLock} table that serializes in-JVM access to a given
 * canonical file path without permanently retaining entries for disposed or temporary paths.
 */
public final class PathLockTable {

    private final ConcurrentHashMap<Path, LockRef> locks = new ConcurrentHashMap<>();
    private final ReferenceQueue<ReentrantLock> queue = new ReferenceQueue<>();

    /**
     * Returns the canonical {@link ReentrantLock} associated with {@code key}. Callers must keep
     * a strong reference to the returned lock for the full duration of the critical section.
     */
    public ReentrantLock get(Path key) {
        Objects.requireNonNull(key, "key");
        expungeStaleEntries();
        while (true) {
            LockRef existing = locks.get(key);
            ReentrantLock current = existing != null ? existing.get() : null;
            if (current != null) {
                return current;
            }
            ReentrantLock fresh = new ReentrantLock();
            LockRef freshRef = new LockRef(key, fresh, queue);
            if (existing == null) {
                if (locks.putIfAbsent(key, freshRef) == null) {
                    return fresh;
                }
            } else if (locks.replace(key, existing, freshRef)) {
                return fresh;
            }
        }
    }

    int approximateSize() {
        expungeStaleEntries();
        return locks.size();
    }

    private void expungeStaleEntries() {
        for (LockRef ref; (ref = (LockRef) queue.poll()) != null; ) {
            locks.remove(ref.key, ref);
        }
    }

    private static final class LockRef extends WeakReference<ReentrantLock> {

        private final Path key;

        private LockRef(Path key, ReentrantLock referent, ReferenceQueue<ReentrantLock> queue) {
            super(referent, queue);
            this.key = key;
        }
    }
}
