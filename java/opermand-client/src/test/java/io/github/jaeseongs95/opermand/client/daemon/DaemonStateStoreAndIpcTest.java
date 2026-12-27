package io.github.jaeseongs95.opermand.client.daemon;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import io.github.jaeseongs95.opermand.client.fs.SafeFilesystem;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import org.veridger.adapter.junit5.VeridgerCase;
import org.veridger.adapter.junit5.VeridgerKind;

@VeridgerKind("INT")
class DaemonStateStoreAndIpcTest {

    private final List<SimpleAsyncTaskExecutor> testExecutors = new java.util.ArrayList<>();

    private SimpleAsyncTaskExecutor newVirtualExecutor(String prefix) {
        SimpleAsyncTaskExecutor exec = new SimpleAsyncTaskExecutor(prefix);
        exec.setVirtualThreads(true);
        testExecutors.add(exec);
        return exec;
    }

    @org.junit.jupiter.api.AfterEach
    void closeTestExecutors() {
        for (SimpleAsyncTaskExecutor exec : testExecutors) {
            exec.close();
        }
        testExecutors.clear();
    }

    private static final Logger LOG = LoggerFactory.getLogger(DaemonStateStoreAndIpcTest.class);
    private static final String OP_ID = "a".repeat(48);
    private static final String OP_KEY = "daemon_wal_test_key_0001";
    private static final String SESSION_A = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee";
    private static final String SESSION_B = "11111111-2222-4333-8444-555555555555";

    private final JsonMapper json = JsonMapper.builder().build();
    private final SafeFilesystem fs = new SafeFilesystem();

    @VeridgerCase("SSH_PORTAL-TC-INT-0449")
    @Test
    @DisplayName("DaemonStateStore enforces OS FileLock singleton, coalesces opKey<->id, deduplicates notices, leases wakes atomically, and recovers from torn WAL")
    void storeDurabilityDeduplicationLeaseAndTornWalRecovery(@TempDir Path dir) throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-12-04T05:00:00Z"), ZoneOffset.UTC);
        Path stateDir = dir.resolve("state");

        try (DaemonStateStore store = DaemonStateStore.tryOpen(stateDir, json, clock, fs).orElseThrow()) {
            // Second concurrent opener must be rejected by OS-held daemon.lock.
            assertThat(DaemonStateStore.tryOpen(stateDir, json, clock, fs)).isEmpty();

            // Coalesce operationKey and requestId registrations into one watch.
            DaemonStateStore.WatchEntry w1 = store.registerWatch("prod", "antigravity", SESSION_A, null, OP_KEY, "srv-1");
            DaemonStateStore.WatchEntry w2 = store.registerWatch("prod", "antigravity", SESSION_A, OP_ID, OP_KEY, "srv-1");
            assertThat(w2.watchId()).isEqualTo(w1.watchId());
            assertThat(w2.requestId()).isEqualTo(OP_ID);
            assertThat(store.activeWatches()).hasSize(1);

            // Terminal notice deduplication by natural key (host, session, route, requestId, outcome).
            DaemonStateStore.RecordOutcome first = store.recordTerminalNotice("prod", "antigravity", SESSION_A, OP_ID, OP_KEY, "srv-1", "COMPLETED", 0);
            DaemonStateStore.RecordOutcome dup = store.recordTerminalNotice("prod", "antigravity", SESSION_A, OP_ID, OP_KEY, "srv-1", "COMPLETED", 0);
            assertThat(first.inserted()).isTrue();
            assertThat(dup.inserted()).isFalse();
            assertThat(dup.notice().receipt()).isEqualTo(first.notice().receipt());

            // Session isolation: SESSION_B sees nothing, SESSION_A sees 1 pending notice after seq 0 and 0 after seq 1.
            assertThat(store.listPending("antigravity", SESSION_B, 0L)).isEmpty();
            assertThat(store.listPending("antigravity", SESSION_A, 0L)).hasSize(1);
            assertThat(store.listPending("antigravity", SESSION_A, first.notice().seq())).isEmpty();

            // Atomic wake lease prevents double-wakeup.
            Optional<DaemonStateStore.NoticeEntry> claimed1 = store.claimNextWake("antigravity", 30_000L);
            Optional<DaemonStateStore.NoticeEntry> claimed2 = store.claimNextWake("antigravity", 30_000L);
            assertThat(claimed1).isPresent();
            assertThat(claimed2).isEmpty();

            store.reportWakeResult(claimed1.orElseThrow().receipt(), "REQUESTED", "OK");
            // Cross-session ACK rejected.
            assertThatThrownBy(() -> store.ack("antigravity", SESSION_B, first.notice().receipt(), first.notice().claim()))
                .isInstanceOf(IllegalArgumentException.class);
            store.ack("antigravity", SESSION_A, first.notice().receipt(), first.notice().claim());
            assertThat(store.listPending("antigravity", SESSION_A, 0L)).isEmpty();

            // Compact into generation 2 snapshot, then record a new DENIED notice into generation 2 WAL.
            store.compactNow();
            DaemonStateStore.RecordOutcome second = store.recordTerminalNotice("test", "claude-code", SESSION_B, "b".repeat(48), null, "srv-2", "DENIED", -1);
            assertThat(second.inserted()).isTrue();
            assertThat(second.notice().seq()).isGreaterThan(first.notice().seq());
        }

        // Simulate crash mid-write by appending corrupt trailing bytes to state.2.wal.
        Path wal2 = stateDir.resolve("state.2.wal");
        try (FileChannel ch = FileChannel.open(wal2, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
            writeFully(ch, ByteBuffer.wrap(new byte[]{0, 0, 0, 50, 1, 2, 3, 4, 't', 'o', 'r', 'n'}));
            ch.force(true);
        }

        // Re-open: torn tail must be truncated cleanly and valid notices preserved.
        try (DaemonStateStore recovered = DaemonStateStore.tryOpen(stateDir, json, clock, fs).orElseThrow()) {
            List<DaemonStateStore.NoticeEntry> pending = recovered.listPending("claude-code", SESSION_B, 0L);
            assertThat(pending).hasSize(1);
            assertThat(pending.getFirst().outcome()).isEqualTo("DENIED");
            assertThat(pending.getFirst().routeName()).isEqualTo("test");
            assertThat(recovered.activeWatches()).hasSize(1);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0450")
    @Test
    @DisplayName("DaemonIpcServer authenticates per-boot nonce, rejects bad nonces, and works across AF_UNIX or loopback")
    void ipcServerRoundTripAndAuthRejection(@TempDir Path dir) throws Exception {
        Path stateDir = dir.resolve("ipc");
        SimpleAsyncTaskExecutor exec = newVirtualExecutor("test-ipc-");
        try (DaemonIpcServer server = new DaemonIpcServer(stateDir, json, fs, exec, req -> {
            String cmd = req.path("command").asString("");
            return Map.of("ok", true, "echo", cmd);
        })) {
            DaemonIpcClient client = new DaemonIpcClient(stateDir, json, fs);
            JsonNode reply = client.send("status", Map.of()).orElseThrow();
            assertThat(reply.path("ok").asBoolean()).isTrue();
            assertThat(reply.path("echo").asString()).isEqualTo("status");

            // Corrupt nonce in endpoint file -> server must reject with UNAUTHORIZED.
            Path ep = server.endpointFile();
            String tampered = Files.readString(ep, StandardCharsets.UTF_8).replaceAll("\"nonce\":\"[0-9a-f]+\"", "\"nonce\":\"" + "0".repeat(64) + "\"");
            fs.writeAtomicFsync(ep, tampered);
            JsonNode denied = client.send("status", Map.of()).orElseThrow();
            assertThat(denied.path("ok").asBoolean()).isFalse();
            assertThat(denied.path("error").asString()).isEqualTo("UNAUTHORIZED");
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0451")
    @Test
    @DisplayName("DaemonIpcServer falls back to loopback when AF_UNIX path is too long, isolates handler exceptions, and drops bad frames")
    void ipcLoopbackFallbackFrameGuardsAndFilesystemBoundaries(@TempDir Path dir) throws Exception {
        // SafeFilesystem type mismatch & regular-file checks
        Path subDir = fs.ensureOwnerDirectory(dir.resolve("sub"));
        Path regFile = subDir.resolve("regular.txt");
        fs.writeAtomicFsync(regFile, "hello");
        assertThat(fs.isSafeRegularFile(regFile)).isTrue();
        assertThat(fs.isSafeRegularFile(subDir)).isFalse();
        assertThat(fs.isSafeRegularFile(subDir.resolve("missing.txt"))).isFalse();
        assertThatThrownBy(() -> fs.rejectReparsePoint(regFile, true))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Expected directory");
        assertThatThrownBy(() -> fs.rejectReparsePoint(subDir, false))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Expected regular file");

        // Long state directory path (> 100 UTF-8 bytes) forces loopback TCP listener fallback
        Path longStateDir = dir.resolve("seg_" + "x".repeat(95)).resolve("ipc_loopback");
        SimpleAsyncTaskExecutor exec = newVirtualExecutor("test-ipc-loop-");
        try (DaemonIpcServer server = new DaemonIpcServer(longStateDir, json, fs, exec, req -> {
            String cmd = req.path("command").asString("");
            return switch (cmd) {
                case "bad_arg" -> throw new IllegalArgumentException("bad parameter");
                case "boom" -> throw new IllegalStateException("unexpected failure");
                default -> Map.of("ok", true, "transportSeen", "loopback");
            };
        })) {
            assertThat(server.transport()).isEqualTo("loopback");
            assertThat(server.port()).isPositive();

            // Send invalid frames (0 length, oversized length, EOF) directly to loopback port; server must survive
            for (int badLen : List.of(0, -5, DaemonIpcServer.MAX_FRAME_BYTES + 10)) {
                try (java.nio.channels.SocketChannel raw = java.nio.channels.SocketChannel.open(
                    new java.net.InetSocketAddress(java.net.InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), server.port())
                )) {
                    ByteBuffer buf = ByteBuffer.allocate(4).putInt(badLen).flip();
                    while (buf.hasRemaining()) {
                        raw.write(buf);
                    }
                }
            }
            try (java.nio.channels.SocketChannel eofSock = java.nio.channels.SocketChannel.open(
                new java.net.InetSocketAddress(java.net.InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), server.port())
            )) {
                ByteBuffer partial = ByteBuffer.allocate(6).putInt(32).put((byte) '{').put((byte) '"').flip();
                while (partial.hasRemaining()) {
                    eofSock.write(partial);
                }
            }

            DaemonIpcClient client = new DaemonIpcClient(longStateDir, json, fs);
            JsonNode invalidReq = client.send("bad_arg", Map.of()).orElseThrow();
            assertThat(invalidReq.path("ok").asBoolean()).isFalse();
            assertThat(invalidReq.path("error").asString()).isEqualTo("INVALID_REQUEST");

            JsonNode internalErr = client.send("boom", Map.of()).orElseThrow();
            assertThat(internalErr.path("ok").asBoolean()).isFalse();
            assertThat(internalErr.path("error").asString()).isEqualTo("INTERNAL_ERROR");

            JsonNode okReply = client.send("status", Map.of()).orElseThrow();
            assertThat(okReply.path("ok").asBoolean()).isTrue();
            assertThat(okReply.path("transportSeen").asString()).isEqualTo("loopback");
        }

        // Short path where d.sock is pre-created as a directory fails closed (no TCP loopback fallback) and preserves the directory
        Path blockedUnixDir = dir.resolve("short");
        Path blockedSock = fs.ensureOwnerDirectory(blockedUnixDir.resolve("d.sock"));
        if (blockedSock.toString().getBytes(StandardCharsets.UTF_8).length <= DaemonIpcServer.MAX_AF_UNIX_PATH_UTF8_BYTES) {
            assertThatThrownBy(() -> new DaemonIpcServer(blockedUnixDir, json, fs, exec, _ -> Map.of("ok", true)))
                .isInstanceOf(SecurityException.class);
            assertThat(Files.isDirectory(blockedSock)).isTrue();
        } else {
            try (DaemonIpcServer fallbackServer = new DaemonIpcServer(blockedUnixDir, json, fs, exec, _ -> Map.of("ok", true))) {
                assertThat(fallbackServer.transport()).isEqualTo("loopback");
                assertThat(new DaemonIpcClient(blockedUnixDir, json, fs).send("status", Map.of()).orElseThrow().path("ok").asBoolean()).isTrue();
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0452")
    @Test
    @DisplayName("DaemonStateStore wakes long-polling claimNextWake and waitForPendingAfter immediately and enforces releaseWakeLease backoff")
    void storeLongPollWakeAndLeaseReleaseBoundaries(@TempDir Path dir) throws Exception {
        Clock clock = Clock.systemUTC();
        Path stateDir = dir.resolve("wake-store");
        try (DaemonStateStore store = DaemonStateStore.tryOpen(stateDir, json, clock, fs).orElseThrow()) {
            assertThat(store.hasActiveWatchesForSession("antigravity", SESSION_A)).isFalse();
            DaemonStateStore.WatchEntry w = store.registerWatch("prod", "antigravity", SESSION_A, OP_ID, OP_KEY, "srv-1");
            assertThat(store.hasActiveWatchesForSession("antigravity", SESSION_A)).isTrue();
            assertThat(store.hasActiveWatchesForSession("antigravity", SESSION_B)).isFalse();

            // Empty long-poll times out cleanly when nothing arrives
            assertThat(store.claimNextWake("antigravity", 5_000L, 40L)).isEmpty();
            assertThat(store.waitForPendingAfter("antigravity", SESSION_A, 0L, 40L)).isEmpty();

            // Async terminal notice wakes long-polling claimNextWake immediately once waiter blocks
            java.util.concurrent.atomic.AtomicReference<Thread> claimWaiter = new java.util.concurrent.atomic.AtomicReference<>();
            java.util.concurrent.CountDownLatch claimStarted = new java.util.concurrent.CountDownLatch(1);
            Thread producer = Thread.ofVirtual().start(() -> {
                try {
                    assertThat(claimStarted.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                    long waitDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                    while (System.nanoTime() < waitDeadline) {
                        Thread t = claimWaiter.get();
                        if (t != null && (t.getState() == Thread.State.WAITING || t.getState() == Thread.State.TIMED_WAITING)) {
                            break;
                        }
                        Thread.onSpinWait();
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                store.updateWatchProgress(w.watchId(), OP_ID, OP_KEY, "srv-1", 2L, "TERMINAL_RECORDED");
                store.recordTerminalNotice("prod", "antigravity", SESSION_A, OP_ID, OP_KEY, "srv-1", "COMPLETED", 0);
            });
            claimWaiter.set(Thread.currentThread());
            claimStarted.countDown();
            Optional<DaemonStateStore.NoticeEntry> claimed = store.claimNextWake("antigravity", 10_000L, 5_000L);
            producer.join();
            assertThat(claimed).isPresent();
            String receipt = claimed.orElseThrow().receipt();

            // Release with 5s retryAfterMs blocks immediate re-claim; release with 0ms makes it immediately claimable again
            store.releaseWakeLease(receipt, 5_000L, "TRANSIENT_ERR");
            assertThat(store.claimNextWake("antigravity", 5_000L, 0L)).isEmpty();

            store.releaseWakeLease(receipt, 0L, "READY_NOW");
            Optional<DaemonStateStore.NoticeEntry> reclaimed = store.claimNextWake("antigravity", 5_000L, 0L);
            assertThat(reclaimed).isPresent();
            assertThat(reclaimed.orElseThrow().receipt()).isEqualTo(receipt);

            // Interrupting a thread blocked in claimNextWake returns empty cleanly and preserves interrupt status
            store.reportWakeResult(receipt, "REQUESTED", "OK");
            java.util.concurrent.atomic.AtomicBoolean wasInterrupted = new java.util.concurrent.atomic.AtomicBoolean(false);
            java.util.concurrent.atomic.AtomicReference<Optional<DaemonStateStore.NoticeEntry>> interruptedResult =
                new java.util.concurrent.atomic.AtomicReference<>();
            java.util.concurrent.CountDownLatch waiterStarted = new java.util.concurrent.CountDownLatch(1);
            Thread waiter = Thread.ofVirtual().start(() -> {
                waiterStarted.countDown();
                interruptedResult.set(store.claimNextWake("antigravity", 5_000L, 10_000L));
                wasInterrupted.set(Thread.currentThread().isInterrupted());
            });
            assertThat(waiterStarted.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            long waiterDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < waiterDeadline) {
                if (waiter.getState() == Thread.State.WAITING || waiter.getState() == Thread.State.TIMED_WAITING) {
                    break;
                }
                Thread.onSpinWait();
            }
            assertThat(waiter.getState()).isIn(Thread.State.WAITING, Thread.State.TIMED_WAITING);
            waiter.interrupt();
            waiter.join();
            assertThat(interruptedResult.get()).isEmpty();
            assertThat(wasInterrupted.get()).isTrue();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0453")
    @Test
    @DisplayName("DaemonStateStore validates inputs, replays watch WAL, truncates CRC/length/JSON corruption, and prunes expired ACKed records on compaction")
    void storeValidationCorruptionAndRetentionPruning(@TempDir Path dir) throws Exception {
        java.util.concurrent.atomic.AtomicReference<Instant> nowRef =
            new java.util.concurrent.atomic.AtomicReference<>(Instant.parse("2026-12-06T00:00:00Z"));
        Clock mutableClock = new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return nowRef.get(); }
        };
        Path stateDir = dir.resolve("prune-state");

        // Pre-seed blank state.1.snap and valid state.2.snap so multi-generation max selection & blank snapshot handling work cleanly
        fs.ensureOwnerDirectory(stateDir);
        fs.writeAtomicFsync(stateDir.resolve("state.1.snap"), "   \n");

        try (DaemonStateStore store = DaemonStateStore.tryOpen(stateDir, json, mutableClock, fs).orElseThrow()) {
            // Input validation guards
            assertThatThrownBy(() -> store.registerWatch("prod", "unknown-host", SESSION_A, OP_ID, null, null))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.registerWatch("prod", "codex", " ", OP_ID, null, null))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.registerWatch("prod", "codex", SESSION_A, null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.reportWakeResult("any-rcpt", "BOGUS_STATE", null))
                .isInstanceOf(IllegalArgumentException.class);
            assertThat(store.reportWakeResult("missing-rcpt", "REQUESTED", "OK")).isEmpty();
            assertThatThrownBy(() -> store.ack("codex", SESSION_A, "", "claim"))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.ack("codex", SESSION_A, "missing-rcpt", "claim"))
                .isInstanceOf(IllegalArgumentException.class);

            // Register across different routes/hosts/sessions and coalesce by requestId
            DaemonStateStore.WatchEntry wProd = store.registerWatch("prod", "codex", SESSION_A, OP_ID, null, "srv-1");
            DaemonStateStore.WatchEntry wProdSame = store.registerWatch("prod", "codex", SESSION_A, OP_ID, OP_KEY, "srv-1");
            assertThat(wProdSame.watchId()).isEqualTo(wProd.watchId());
            DaemonStateStore.WatchEntry wOtherRoute = store.registerWatch("test", "codex", SESSION_A, OP_ID, null, "srv-2");
            assertThat(wOtherRoute.watchId()).isNotEqualTo(wProd.watchId());

            DaemonStateStore.RecordOutcome rec = store.recordTerminalNotice("prod", "codex", SESSION_A, OP_ID, OP_KEY, "srv-1", "COMPLETED", 0);
            String rcpt = rec.notice().receipt();
            String claim = rec.notice().claim();

            // Wrong host and wrong claim rejected; valid ack succeeds and repeat ack is idempotent
            assertThatThrownBy(() -> store.ack("antigravity", SESSION_A, rcpt, claim))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.ack("codex", SESSION_A, rcpt, "wrong-claim"))
                .isInstanceOf(IllegalArgumentException.class);
            DaemonStateStore.NoticeEntry ack1 = store.ack("codex", SESSION_A, rcpt, claim);
            DaemonStateStore.NoticeEntry ack2 = store.ack("codex", SESSION_A, rcpt, claim);
            assertThat(ack2.ackedAt()).isEqualTo(ack1.ackedAt());

            // Mark wProd terminal and advance clock past 7-day retention so compactNow prunes both old ACKed notice & old terminal watch
            store.updateWatchProgress(wProd.watchId(), OP_ID, OP_KEY, "srv-1", 3L, "TERMINAL_RECORDED");
            nowRef.set(nowRef.get().plusSeconds(8L * 24L * 3600L));
            store.compactNow();
            // wOtherRoute is still ACTIVE so it survives; wProd was TERMINAL_RECORDED past retention so pruned
            assertThat(store.activeWatches()).extracting(DaemonStateStore.WatchEntry::watchId)
                .containsExactly(wOtherRoute.watchId());
        }

        // Test 3 WAL corruption shapes: CRC mismatch, bad length (0), and invalid JSON with valid CRC
        for (int shape = 0; shape < 3; shape++) {
            Path corruptDir = dir.resolve("corrupt-" + shape);
            try (DaemonStateStore s = DaemonStateStore.tryOpen(corruptDir, json, mutableClock, fs).orElseThrow()) {
                s.registerWatch("prod", "codex", SESSION_A, OP_ID, null, "srv-1");
            }
            Path wal = corruptDir.resolve("state.1.wal");
            try (FileChannel ch = FileChannel.open(wal, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
                if (shape == 0) {
                    // Valid length, wrong CRC32C
                    byte[] body = "{\"op\":\"UPSERT_WATCH\"}".getBytes(StandardCharsets.UTF_8);
                    ByteBuffer buf = ByteBuffer.allocate(8 + body.length).putInt(body.length).putInt(0xDEADBEEF).put(body).flip();
                    writeFully(ch, buf);
                } else if (shape == 1) {
                    // Invalid zero length
                    ByteBuffer buf = ByteBuffer.allocate(8).putInt(0).putInt(0).flip();
                    writeFully(ch, buf);
                } else {
                    // Valid CRC32C over invalid JSON bytes
                    byte[] badJson = "{not-valid-json".getBytes(StandardCharsets.UTF_8);
                    java.util.zip.CRC32C crc = new java.util.zip.CRC32C();
                    crc.update(badJson);
                    ByteBuffer buf = ByteBuffer.allocate(8 + badJson.length).putInt(badJson.length).putInt((int) crc.getValue()).put(badJson).flip();
                    writeFully(ch, buf);
                }
                ch.force(true);
            }
            try (DaemonStateStore recovered = DaemonStateStore.tryOpen(corruptDir, json, mutableClock, fs).orElseThrow()) {
                assertThat(recovered.activeWatches()).hasSize(1);
                assertThat(recovered.activeWatches().getFirst().requestId()).isEqualTo(OP_ID);
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0454")
    @Test
    @DisplayName("DaemonStateStore.close() wakes blocked claimNextWake/waitForPendingAfter immediately and guards post-close operations without NPE")
    void storeCloseWakesBlockedWaitersAndGuardsPostCloseOperations(@TempDir Path dir) throws Exception {
        Clock clock = Clock.systemUTC();
        Path stateDir = dir.resolve("close-wake-state");
        DaemonStateStore store = DaemonStateStore.tryOpen(stateDir, json, clock, fs).orElseThrow();
        try (java.util.concurrent.ExecutorService waiters = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            java.util.concurrent.atomic.AtomicReference<Thread> claimThreadRef = new java.util.concurrent.atomic.AtomicReference<>();
            java.util.concurrent.atomic.AtomicReference<Thread> pendingThreadRef = new java.util.concurrent.atomic.AtomicReference<>();
            java.util.concurrent.CountDownLatch claimEntered = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.CountDownLatch pendingEntered = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.CompletableFuture<Optional<DaemonStateStore.NoticeEntry>> claimWaiter =
                java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                    claimThreadRef.set(Thread.currentThread());
                    claimEntered.countDown();
                    return store.claimNextWake("antigravity", 5_000L, 15_000L);
                }, waiters);
            java.util.concurrent.CompletableFuture<List<DaemonStateStore.NoticeEntry>> pendingWaiter =
                java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                    pendingThreadRef.set(Thread.currentThread());
                    pendingEntered.countDown();
                    return store.waitForPendingAfter("claude-code", SESSION_A, 0L, 15_000L);
                }, waiters);

            assertThat(claimEntered.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(pendingEntered.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            long waitDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
            while (System.nanoTime() < waitDeadline) {
                Thread.State cs = claimThreadRef.get().getState();
                Thread.State ps = pendingThreadRef.get().getState();
                if ((cs == Thread.State.WAITING || cs == Thread.State.TIMED_WAITING)
                    && (ps == Thread.State.WAITING || ps == Thread.State.TIMED_WAITING)) {
                    break;
                }
                java.util.concurrent.locks.LockSupport.parkNanos(java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(5L));
            }
            assertThat(claimThreadRef.get().getState()).isIn(Thread.State.WAITING, Thread.State.TIMED_WAITING);
            assertThat(pendingThreadRef.get().getState()).isIn(Thread.State.WAITING, Thread.State.TIMED_WAITING);
            long t0 = System.nanoTime();
            store.close();
            Optional<DaemonStateStore.NoticeEntry> claimRes = claimWaiter.get(2, java.util.concurrent.TimeUnit.SECONDS);
            List<DaemonStateStore.NoticeEntry> pendingRes = pendingWaiter.get(2, java.util.concurrent.TimeUnit.SECONDS);
            long elapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);

            assertThat(claimRes).isEmpty();
            assertThat(pendingRes).isEmpty();
            assertThat(elapsedMs).isLessThan(1_000L);

            // Post-close calls return empty for readers and throw IllegalStateException (never NPE) for mutators
            assertThat(store.claimNextWake("antigravity", 5_000L, 1_000L)).isEmpty();
            assertThat(store.waitForPendingAfter("claude-code", SESSION_A, 0L, 1_000L)).isEmpty();
            assertThat(store.releaseWakeLease("missing", 0L, "CLOSED")).isEmpty();
            assertThat(store.reportWakeResult("missing", "REQUESTED", null)).isEmpty();
            assertThatThrownBy(() -> store.registerWatch("prod", "codex", SESSION_A, OP_ID, null, "srv-1"))
                .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> store.recordTerminalNotice("prod", "codex", SESSION_A, OP_ID, OP_KEY, "srv-1", "COMPLETED", 0))
                .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> store.ack("codex", SESSION_A, "rcpt", "claim"))
                .isInstanceOf(IllegalStateException.class);
            // Post-close compactNow and repeated close are safe no-ops without NPE
            store.compactNow();
            store.close();
        } finally {
            store.close();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0455")
    @Test
    @DisplayName("DaemonIpcServer reaps 64 idle unauthenticated connections on read timeout and DaemonIpcClient bounds hung reads")
    void ipcServerReapsSlowlorisConnectionsAndClientBoundsHungReads(@TempDir Path dir) throws Exception {
        Path stateDir = dir.resolve("slowloris-state");
        SimpleAsyncTaskExecutor exec = newVirtualExecutor("slowloris-ipc-");
        try (DaemonIpcServer server = new DaemonIpcServer(
            stateDir,
            json,
            fs,
            exec,
            _ -> Map.of("ok", true, "pong", true),
            200L
        )) {
            JsonNode ep = json.readTree(Files.readString(server.endpointFile(), StandardCharsets.UTF_8));
            java.net.SocketAddress addr = "unix".equals(ep.path("transport").asString(""))
                ? java.net.UnixDomainSocketAddress.of(Path.of(ep.path("path").asString("")))
                : new java.net.InetSocketAddress("127.0.0.1", ep.path("port").asInt());

            // Hold all 64 concurrent IPC slots with idle unauthenticated sockets sending 0 bytes
            List<java.nio.channels.SocketChannel> idleSockets = new java.util.ArrayList<>(64);
            try {
                for (int i = 0; i < 64; i++) {
                    java.nio.channels.SocketChannel sc = "unix".equals(ep.path("transport").asString(""))
                        ? java.nio.channels.SocketChannel.open(java.net.StandardProtocolFamily.UNIX)
                        : java.nio.channels.SocketChannel.open();
                    sc.connect(addr);
                    idleSockets.add(sc);
                }
                // Wait until the 200ms server read timeout reaps idle slots and IPC responds again.
                DaemonIpcClient client = new DaemonIpcClient(stateDir, json, fs);
                Optional<JsonNode> status = Optional.empty();
                long pollDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3);
                while (System.nanoTime() < pollDeadline) {
                    status = client.send("status", Map.of());
                    if (status.isPresent()) {
                        break;
                    }
                    java.util.concurrent.locks.LockSupport.parkNanos(java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(25L));
                }
                assertThat(status).isPresent();
                assertThat(status.orElseThrow().path("ok").asBoolean()).isTrue();
                assertThat(status.orElseThrow().path("pong").asBoolean()).isTrue();
            } finally {
                for (java.nio.channels.SocketChannel sc : idleSockets) {
                    try {
                        sc.close();
                    } catch (java.io.IOException ex) {
                        LOG.debug("Ignoring idle test socket close failure during cleanup", ex);
                    }
                }
            }
        }

        // Silent/hung peer server: DaemonIpcClient must time out cleanly and return Optional.empty()
        Path hungDir = dir.resolve("hung-peer-state");
        fs.ensureOwnerDirectory(hungDir);
        try (java.nio.channels.ServerSocketChannel silentServer = java.nio.channels.ServerSocketChannel.open()) {
            silentServer.bind(new java.net.InetSocketAddress(java.net.InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), 0));
            int port = ((java.net.InetSocketAddress) silentServer.getLocalAddress()).getPort();
            fs.writeAtomicFsync(
                hungDir.resolve("daemon.endpoint"),
                "{\"transport\":\"loopback\",\"host\":\"127.0.0.1\",\"port\":" + port + ",\"nonce\":\"deadbeef\"}\n"
            );
            try (java.util.concurrent.ExecutorService acceptExec = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                java.util.concurrent.CompletableFuture<java.nio.channels.SocketChannel> accepted =
                    java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                        try {
                            return silentServer.accept();
                        } catch (java.io.IOException ex) {
                            return null;
                        }
                    }, acceptExec);
                DaemonIpcClient boundedClient = new DaemonIpcClient(hungDir, json, fs, 200L);
                long t0 = System.nanoTime();
                Optional<JsonNode> hungReply = boundedClient.send("status", Map.of());
                long elapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
                assertThat(hungReply).isEmpty();
                assertThat(elapsedMs).isLessThan(1_500L);
                java.nio.channels.SocketChannel peer = accepted.get(1, java.util.concurrent.TimeUnit.SECONDS);
                if (peer != null) {
                    peer.close();
                }
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0456")
    @Test
    @DisplayName("DaemonIpcClient handles corrupt endpoint JSON, escaping AF_UNIX socket paths, and directory socket paths without throwing")
    void ipcClientHandlesCorruptEndpointAndEscapingUnixSocketPath(@TempDir Path dir) throws Exception {
        Path stateDir = dir.resolve("corrupt-ep-state");
        fs.ensureOwnerDirectory(stateDir);
        DaemonIpcClient client = new DaemonIpcClient(stateDir, json, fs);

        // 1. Corrupt JSON -> Optional.empty() (no JacksonException propagation)
        ch.qos.logback.classic.Logger ipcLogger =
            (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(DaemonIpcClient.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
            new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        ipcLogger.addAppender(appender);
        try {
            // Normal missing endpoint -> empty without WARN diagnostic
            Path missingDir = dir.resolve("missing-ep-state");
            assertThat(new DaemonIpcClient(missingDir, json, fs).send("status", Map.of())).isEmpty();
            assertThat(appender.list).noneMatch(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN);

            // Corrupt JSON containing a secret-like nonce -> WARN emitted without echoing the nonce
            fs.writeAtomicFsync(stateDir.resolve("daemon.endpoint"), "{\"nonce\":\"SECRET_IPC_NONCE_42\",corrupt");
            assertThat(client.send("status", Map.of())).isEmpty();
            assertThat(appender.list)
                .anyMatch(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN
                    && e.getFormattedMessage().contains("malformed")
                    && !e.getFormattedMessage().contains("SECRET_IPC_NONCE_42"));

            // 2. Non-object JSON array -> Optional.empty() with WARN
            appender.list.clear();
            fs.writeAtomicFsync(stateDir.resolve("daemon.endpoint"), "[1,2,3]");
            assertThat(client.send("status", Map.of())).isEmpty();
            assertThat(appender.list).anyMatch(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN);
        } finally {
            ipcLogger.detachAppender(appender);
        }

        // 3. All 5 security/format endpoint rejections log WARN (not just DEBUG) without echoing raw paths/secrets
        ch.qos.logback.classic.Logger warnLogger =
            (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(DaemonIpcClient.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> warnAppender =
            new ch.qos.logback.core.read.ListAppender<>();
        warnAppender.start();
        warnLogger.addAppender(warnAppender);
        try {
            // (a) Unsupported transport
            warnAppender.list.clear();
            fs.writeAtomicFsync(stateDir.resolve("daemon.endpoint"), "{\"transport\":\"bogus\",\"nonce\":\"SECRET_T_1\"}\n");
            assertThat(client.send("status", Map.of())).isEmpty();
            assertThat(warnAppender.list).anyMatch(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN
                && !e.getFormattedMessage().contains("SECRET_T_1"));

            // (b) Missing unix socket path
            warnAppender.list.clear();
            fs.writeAtomicFsync(stateDir.resolve("daemon.endpoint"), "{\"transport\":\"unix\",\"path\":\"  \",\"nonce\":\"abc\"}\n");
            assertThat(client.send("status", Map.of())).isEmpty();
            assertThat(warnAppender.list).anyMatch(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN);

            // (c) AF_UNIX socket path escaping stateDir
            warnAppender.list.clear();
            Path outsideSock = dir.resolve("outside.sock");
            fs.writeAtomicFsync(
                stateDir.resolve("daemon.endpoint"),
                "{\"transport\":\"unix\",\"path\":\"" + outsideSock.toString().replace("\\", "\\\\") + "\",\"nonce\":\"abc\"}\n"
            );
            assertThat(client.send("status", Map.of())).isEmpty();
            assertThat(warnAppender.list).anyMatch(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN
                && !e.getFormattedMessage().contains("outside.sock"));

            // (d) AF_UNIX socket path pointing to a directory or regular file inside stateDir
            warnAppender.list.clear();
            Path dirSock = stateDir.resolve("dir.sock");
            Files.createDirectories(dirSock);
            fs.writeAtomicFsync(
                stateDir.resolve("daemon.endpoint"),
                "{\"transport\":\"unix\",\"path\":\"" + dirSock.toString().replace("\\", "\\\\") + "\",\"nonce\":\"abc\"}\n"
            );
            assertThat(client.send("status", Map.of())).isEmpty();
            assertThat(warnAppender.list).anyMatch(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN);

            warnAppender.list.clear();
            Path regSock = Files.writeString(stateDir.resolve("reg.sock"), "not-a-socket", StandardCharsets.UTF_8);
            fs.writeAtomicFsync(
                stateDir.resolve("daemon.endpoint"),
                "{\"transport\":\"unix\",\"path\":\"" + regSock.toString().replace("\\", "\\\\") + "\",\"nonce\":\"abc\"}\n"
            );
            assertThat(client.send("status", Map.of())).isEmpty();
            assertThat(warnAppender.list).anyMatch(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN);

            // (e) Invalid loopback port
            warnAppender.list.clear();
            fs.writeAtomicFsync(stateDir.resolve("daemon.endpoint"), "{\"transport\":\"loopback\",\"port\":70000,\"nonce\":\"abc\"}\n");
            assertThat(client.send("status", Map.of())).isEmpty();
            assertThat(warnAppender.list).anyMatch(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN);
        } finally {
            warnLogger.detachAppender(warnAppender);
        }

        // Oversized snapshot generation filename is ignored safely without throwing NumberFormatException
        Path overflowSnapDir = dir.resolve("overflow-snap-state");
        fs.ensureOwnerDirectory(overflowSnapDir);
        fs.writeAtomicFsync(overflowSnapDir.resolve("state.99999999999999999999999999.snap"), "{}");
        try (DaemonStateStore overflowStore = DaemonStateStore.tryOpen(overflowSnapDir, json, Clock.systemUTC(), fs).orElseThrow()) {
            assertThat(overflowStore.currentSeq()).isZero();
        }

        // 5. send(command, null) with null fields map and non-object JSON reply from peer -> Optional.empty()
        assertThat(client.send("status", null)).isEmpty();
        Path nonObjDir = dir.resolve("non-obj-reply-state");
        fs.ensureOwnerDirectory(nonObjDir);
        try (java.nio.channels.ServerSocketChannel rawSrv = java.nio.channels.ServerSocketChannel.open()) {
            rawSrv.bind(new java.net.InetSocketAddress(java.net.InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), 0));
            int port = ((java.net.InetSocketAddress) rawSrv.getLocalAddress()).getPort();
            fs.writeAtomicFsync(
                nonObjDir.resolve("daemon.endpoint"),
                "{\"transport\":\"loopback\",\"host\":\"127.0.0.1\",\"port\":" + port + ",\"nonce\":\"abc\"}\n"
            );
            try (java.util.concurrent.ExecutorService respExec = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                java.util.concurrent.CompletableFuture<Void> responder = java.util.concurrent.CompletableFuture.runAsync(() -> {
                    try (java.nio.channels.SocketChannel peer = rawSrv.accept()) {
                        DaemonIpcServer.readFrame(peer, 1_000L);
                        DaemonIpcServer.writeFrame(peer, "[1,2,3]".getBytes(StandardCharsets.UTF_8), 1_000L);
                    } catch (java.io.IOException ex) {
                        LOG.debug("Ignoring peer responder socket close failure during non-object reply test", ex);
                    }
                }, respExec);
                assertThat(new DaemonIpcClient(nonObjDir, json, fs).send("status", null)).isEmpty();
                responder.get(2, java.util.concurrent.TimeUnit.SECONDS);
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0457")
    @Test
    @DisplayName("DaemonStateStore covers duplicate watch no-op, missing updateWatchProgress, interrupted wait, invalid fields, truncated WAL, and corrupt timestamps")
    void storeExtraValidationTruncatedWalAndCorruptTimestamps(@TempDir Path dir) throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-12-06T00:00:00Z"), ZoneOffset.UTC);
        Path stateDir = dir.resolve("extra-store-state");

        // Directory at daemon.lock fails cleanly with UncheckedIOException
        Path lockDirState = dir.resolve("dir-lock-state");
        fs.ensureOwnerDirectory(lockDirState);
        Files.createDirectories(lockDirState.resolve("daemon.lock"));
        assertThatThrownBy(() -> DaemonStateStore.tryOpen(lockDirState, json, clock, fs))
            .isInstanceOf(IllegalArgumentException.class);

        try (DaemonStateStore store = DaemonStateStore.tryOpen(stateDir, json, clock, fs).orElseThrow()) {
            // Identical duplicate registerWatch returns existing entry unchanged; empty/null route defaults to "default", whitespace fails closed
            assertThatThrownBy(() -> store.registerWatch("  ", "codex", SESSION_A, OP_ID, OP_KEY, "srv-1"))
                .isInstanceOf(IllegalArgumentException.class);
            DaemonStateStore.WatchEntry w1 = store.registerWatch("", "codex", SESSION_A, OP_ID, OP_KEY, "srv-1");
            assertThat(w1.routeName()).isEqualTo("default");
            DaemonStateStore.WatchEntry wDup = store.registerWatch(null, "codex", SESSION_A, OP_ID, OP_KEY, "srv-1");
            assertThat(wDup).isEqualTo(w1);

            // updateWatchProgress on unknown watchId returns null
            assertThat(store.updateWatchProgress("missing-watch-id", OP_ID, OP_KEY, "srv-1", 1L, "ACTIVE")).isNull();

            // Invalid routeName, requestId, operationKey, and ack parameters rejected
            assertThatThrownBy(() -> store.registerWatch("bad route!", "codex", SESSION_A, OP_ID, null, null))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.registerWatch("prod", "codex", SESSION_A, "not-48-hex", null, null))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.registerWatch("prod", "codex", SESSION_A, null, "short", null))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.recordTerminalNotice("prod", "codex", SESSION_A, "bad-id", null, "srv", "COMPLETED", 0))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.ack("codex", SESSION_A, null, "claim"))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.ack("codex", SESSION_A, "rcpt", null))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.ack("codex", SESSION_A, "rcpt", " "))
                .isInstanceOf(IllegalArgumentException.class);

            // Interrupted waitForPendingAfter restores interrupt flag and returns cleanly
            Thread.currentThread().interrupt();
            try {
                assertThat(store.waitForPendingAfter("claude-code", SESSION_A, 0L, 500L)).isEmpty();
                assertThat(Thread.currentThread().isInterrupted()).isTrue();
            } finally {
                boolean _ = Thread.interrupted();
            }
        }

        // Snapshot with corrupt wakeLeaseUntil, null wakeLeaseUntil on DISPATCHING, and corrupt createdAt recovers safely
        Path snapCorruptDir = dir.resolve("snap-corrupt-ts");
        fs.ensureOwnerDirectory(snapCorruptDir);
        fs.writeAtomicFsync(snapCorruptDir.resolve("state.1.snap"), """
            {
              "schemaVersion": 1,
              "generation": 1,
              "nextSeq": 3,
              "watches": [],
              "notices": [
                {
                  "seq": 1, "receipt": "11111111-1111-4111-8111-111111111111", "claim": "c1",
                  "routeName": "prod", "host": "antigravity", "sessionId": "%s",
                  "requestId": "%s", "operationKey": null, "target": "srv",
                  "outcome": "COMPLETED", "exitCode": 0, "terminal": true,
                  "createdAt": "not-an-instant", "wakeState": "DISPATCHING",
                  "wakeLeaseUntil": null, "wakeAttempts": 1, "wakeReason": null, "ackedAt": null
                },
                {
                  "seq": 2, "receipt": "22222222-2222-4222-8222-222222222222", "claim": "c2",
                  "routeName": "prod", "host": "antigravity", "sessionId": "%s",
                  "requestId": "%s", "operationKey": null, "target": "srv",
                  "outcome": "COMPLETED", "exitCode": 0, "terminal": true,
                  "createdAt": "not-an-instant", "wakeState": "DISPATCHING",
                  "wakeLeaseUntil": "not-an-instant", "wakeAttempts": 1, "wakeReason": null, "ackedAt": null
                }
              ]
            }
            """.formatted(SESSION_A, OP_ID, SESSION_B, "b".repeat(48)));
        try (DaemonStateStore recovered = DaemonStateStore.tryOpen(snapCorruptDir, json, clock, fs).orElseThrow()) {
            // Both null and unparseable wakeLeaseUntil are treated as expired and reclaimed cleanly
            assertThat(recovered.claimNextWake("antigravity", 1_000L, 0L)).isPresent();
            assertThat(recovered.claimNextWake("antigravity", 1_000L, 0L)).isPresent();
            recovered.compactNow();
        }

        // Truncated WAL header (<8 bytes) and truncated WAL body (declared len > actual bytes) are truncated cleanly
        for (int kind = 0; kind < 2; kind++) {
            Path truncDir = dir.resolve("trunc-wal-" + kind);
            try (DaemonStateStore s = DaemonStateStore.tryOpen(truncDir, json, clock, fs).orElseThrow()) {
                s.registerWatch("prod", "codex", SESSION_A, OP_ID, null, "srv");
            }
            Path wal = truncDir.resolve("state.1.wal");
            try (FileChannel ch = FileChannel.open(wal, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
                if (kind == 0) {
                    writeFully(ch, ByteBuffer.wrap(new byte[]{0, 0, 1})); // truncated 3-byte header
                } else {
                    writeFully(ch, ByteBuffer.allocate(10).putInt(500).putInt(0).putShort((short) 0x7B7D).flip()); // truncated body
                }
                ch.force(true);
            }
            try (DaemonStateStore recovered = DaemonStateStore.tryOpen(truncDir, json, clock, fs).orElseThrow()) {
                assertThat(recovered.activeWatches()).hasSize(1);
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0458")
    @Test
    @org.junit.jupiter.api.Tag("windows-only")
    @DisplayName("DaemonIpcClient rejects Windows NTFS junction stateDir cleanly without following reparse point")
    void ipcClientRejectsWindowsJunctionStateDir(@TempDir Path dir) throws Exception {
        Path realDir = dir.resolve("real-ipc-state");
        fs.ensureOwnerDirectory(realDir);
        fs.writeAtomicFsync(
            realDir.resolve("daemon.endpoint"),
            "{\"transport\":\"loopback\",\"host\":\"127.0.0.1\",\"port\":1,\"nonce\":\"abc\"}\n"
        );
        Path juncDir = io.github.jaeseongs95.opermand.client.TestClientFsLinks.createNtfsJunction(
            dir.resolve("junc-ipc-state"),
            realDir
        );
        try {
            DaemonIpcClient client = new DaemonIpcClient(juncDir, json, fs);
            assertThat(client.send("status", Map.of())).isEmpty();
        } finally {
            Files.deleteIfExists(juncDir);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0459")
    @Test
    @DisplayName("DaemonIpcServer safely handles null IllegalArgumentException messages and WAL append recovers after I/O failure")
    void nullIpcErrorMessageAndWalRollback(@TempDir Path dir) throws Exception {
        Path ipcDir = dir.resolve("null-msg-ipc");
        SimpleAsyncTaskExecutor exec = newVirtualExecutor("test-ipc-null-");
        try (DaemonIpcServer server = new DaemonIpcServer(ipcDir, json, fs, exec, _ -> {
            throw new IllegalArgumentException((String) null);
        })) {
            assertThat(server.endpointFile()).isRegularFile();
            DaemonIpcClient client = new DaemonIpcClient(ipcDir, json, fs);
            JsonNode reply = client.send("ping", Map.of()).orElseThrow();
            assertThat(reply.path("ok").asBoolean()).isFalse();
            assertThat(reply.path("error").asString()).isEqualTo("INVALID_REQUEST");
            assertThat(reply.path("message").asString()).isNotBlank();
        }

        // Verify simulated partial write IOException rolls back WAL size/position and preserves subsequent commits
        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-04T06:00:00Z"), ZoneOffset.UTC);
        Path walDir = dir.resolve("wal-rollback");
        Path wal1 = walDir.resolve("state.1.wal");
        long sizeAfterFirst;
        try (DaemonStateStore store = DaemonStateStore.tryOpen(walDir, json, fixedClock, fs).orElseThrow()) {
            store.registerWatch("prod", "codex", SESSION_A, OP_ID, null, "srv-1");
            sizeAfterFirst = Files.size(wal1);
            assertThat(sizeAfterFirst).isPositive();
            try (FailingFirstWriteFileChannel failingDelegate = new FailingFirstWriteFileChannel()) {
                store.wrapWalChannelForTest(failingDelegate::wrap);
                assertThatThrownBy(() -> store.registerWatch("prod", "codex", SESSION_B, "c".repeat(48), null, "srv-fail"))
                    .isInstanceOf(java.io.UncheckedIOException.class);
                assertThat(Files.size(wal1)).isEqualTo(sizeAfterFirst);
                DaemonStateStore.WatchEntry second = store.registerWatch("prod", "codex", SESSION_B, "b".repeat(48), null, "srv-2");
                assertThat(second.requestId()).isEqualTo("b".repeat(48));
            }
        }
        try (DaemonStateStore reopenedAgain = DaemonStateStore.tryOpen(walDir, json, fixedClock, fs).orElseThrow()) {
            assertThat(reopenedAgain.activeWatches()).extracting(DaemonStateStore.WatchEntry::requestId)
                .containsExactlyInAnyOrder(OP_ID, "b".repeat(48));
        }
    }

    private static void writeFully(FileChannel ch, ByteBuffer buf) throws java.io.IOException {
        while (buf.hasRemaining()) {
            assertThat(ch.write(buf)).isPositive();
        }
    }

    private static final class FailingFirstWriteFileChannel extends FileChannel {
        private FileChannel delegate;
        private final java.util.concurrent.atomic.AtomicBoolean failNextWrite = new java.util.concurrent.atomic.AtomicBoolean(true);

        FileChannel wrap(FileChannel ch) {
            this.delegate = ch;
            return this;
        }

        @Override public int read(ByteBuffer dst) throws java.io.IOException { return delegate.read(dst); }
        @Override public long read(ByteBuffer[] dsts, int offset, int length) throws java.io.IOException { return delegate.read(dsts, offset, length); }
        @Override public int read(ByteBuffer dst, long position) throws java.io.IOException { return delegate.read(dst, position); }
        @Override public int write(ByteBuffer src) throws java.io.IOException {
            if (failNextWrite.compareAndSet(true, false)) {
                byte[] partial = new byte[Math.min(4, src.remaining())];
                src.get(partial);
                ByteBuffer partialBuf = ByteBuffer.wrap(partial);
                while (partialBuf.hasRemaining()) {
                    if (delegate.write(partialBuf) <= 0) {
                        throw new java.io.IOException("Expected partial WAL write progress");
                    }
                }
                throw new java.io.IOException("Simulated mid-frame WAL write failure");
            }
            return delegate.write(src);
        }
        @Override public long write(ByteBuffer[] srcs, int offset, int length) throws java.io.IOException { return delegate.write(srcs, offset, length); }
        @Override public int write(ByteBuffer src, long position) throws java.io.IOException { return delegate.write(src, position); }
        @Override public long position() throws java.io.IOException { return delegate.position(); }
        @Override public FileChannel position(long newPosition) throws java.io.IOException { delegate.position(newPosition); return this; }
        @Override public long size() throws java.io.IOException { return delegate.size(); }
        @Override public FileChannel truncate(long size) throws java.io.IOException { delegate.truncate(size); return this; }
        @Override public void force(boolean metaData) throws java.io.IOException { delegate.force(metaData); }
        @Override public long transferTo(long position, long count, java.nio.channels.WritableByteChannel target) throws java.io.IOException { return delegate.transferTo(position, count, target); }
        @Override public long transferFrom(java.nio.channels.ReadableByteChannel src, long position, long count) throws java.io.IOException { return delegate.transferFrom(src, position, count); }
        @Override public java.nio.MappedByteBuffer map(MapMode mode, long position, long size) throws java.io.IOException { return delegate.map(mode, position, size); }
        @Override public java.nio.channels.FileLock lock(long position, long size, boolean shared) throws java.io.IOException { return delegate.lock(position, size, shared); }
        @Override public java.nio.channels.FileLock tryLock(long position, long size, boolean shared) throws java.io.IOException { return delegate.tryLock(position, size, shared); }
        @Override protected void implCloseChannel() throws java.io.IOException {
            if (delegate != null) {
                delegate.close();
            }
        }
    }
}
