package io.github.jaeseongs95.opermand.client.fs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.ref.WeakReference;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class PathLockTableTest {

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3914")
    @Test
    @DisplayName("get rejects null keys and deduplicates identical canonical locks across concurrent threads")
    void concurrentGetDeduplicatesIdenticalLockInstance(@TempDir Path tempDir) throws Exception {
        PathLockTable table = new PathLockTable();
        assertThatThrownBy(() -> table.get(null))
            .isInstanceOf(NullPointerException.class);

        int threads = 8;
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            try {
                List<ReentrantLock> retained = new ArrayList<>();
                for (int round = 0; round < 40; round++) {
                    Path key = tempDir.resolve("contended-" + round + ".lock");
                    CyclicBarrier startGate = new CyclicBarrier(threads);
                    Set<ReentrantLock> observed = ConcurrentHashMap.newKeySet();
                    List<Callable<ReentrantLock>> tasks = new ArrayList<>(threads);
                    for (int t = 0; t < threads; t++) {
                        tasks.add(() -> {
                            startGate.await(5, TimeUnit.SECONDS);
                            ReentrantLock lock = table.get(key);
                            observed.add(lock);
                            return lock;
                        });
                    }
                    List<Future<ReentrantLock>> futures = pool.invokeAll(tasks);
                    ReentrantLock canonical = futures.getFirst().get(5, TimeUnit.SECONDS);
                    for (Future<ReentrantLock> f : futures) {
                        assertThat(f.get(5, TimeUnit.SECONDS)).isSameAs(canonical);
                    }
                    assertThat(observed).hasSize(1);
                    retained.add(canonical);
                }
                assertThat(table.approximateSize()).isEqualTo(40);
                assertThat(retained).hasSize(40);
            } finally {
                pool.shutdown();
                assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3915")
    @Test
    @DisplayName("expunges collected weak lock entries and allocates a fresh usable lock on subsequent get")
    void expungesCollectedLocksAndReplacesStaleEntry(@TempDir Path tempDir) {
        PathLockTable table = new PathLockTable();
        Path key = tempDir.resolve("ephemeral.lock");
        WeakReference<ReentrantLock> weakRef = acquireWeakly(table, key);

        boolean reclaimed = false;
        for (int attempt = 0; attempt < 50; attempt++) {
            System.gc();
            if (weakRef.get() == null) {
                reclaimed = true;
                break;
            }
            byte[] pressure = new byte[256 * 1024];
            assertThat(pressure.length).isPositive();
        }

        assertThat(reclaimed).as("weak lock referent must be reclaimed by GC").isTrue();
        // Verify expunging occurs before reacquiring by polling an unrelated lookup so stale entry is dropped.
        Path unrelated = tempDir.resolve("unrelated.lock");
        boolean expungedBeforeReacquire = false;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime() < deadline) {
            table.get(unrelated);
            if (table.approximateSize() == 1) {
                expungedBeforeReacquire = true;
                break;
            }
            System.gc();
            java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10L));
        }
        assertThat(expungedBeforeReacquire).as("stale weak entry must be expunged before reacquiring the same key").isTrue();
        ReentrantLock replacement = table.get(key);
        assertThat(replacement).isNotNull();
        assertThat(table.get(key)).isSameAs(replacement);
        assertThat(table.approximateSize()).isEqualTo(2);
    }

    private static WeakReference<ReentrantLock> acquireWeakly(PathLockTable table, Path key) {
        ReentrantLock lock = table.get(key);
        return new WeakReference<>(lock);
    }
}
