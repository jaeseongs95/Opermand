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
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class DaemonStateStoreAndIpcTest {

    private static final String OP_ID = "a".repeat(48);
    private static final String OP_KEY = "daemon_wal_test_key_0001";
    private static final String SESSION_A = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee";
    private static final String SESSION_B = "11111111-2222-4333-8444-555555555555";

    private final JsonMapper json = JsonMapper.builder().build();
    private final SafeFilesystem fs = new SafeFilesystem();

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
            ch.write(ByteBuffer.wrap(new byte[]{0, 0, 0, 50, 1, 2, 3, 4, 't', 'o', 'r', 'n'}));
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

    @Test
    @DisplayName("DaemonIpcServer authenticates per-boot nonce, rejects bad nonces, and works across AF_UNIX or loopback")
    void ipcServerRoundTripAndAuthRejection(@TempDir Path dir) throws Exception {
        Path stateDir = dir.resolve("ipc");
        SimpleAsyncTaskExecutor exec = new SimpleAsyncTaskExecutor("test-ipc-");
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

    @Test
    @DisplayName("DaemonIpcServer falls back to loopback when AF_UNIX path is too long or blocked, isolates handler exceptions, and drops bad frames")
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
        SimpleAsyncTaskExecutor exec = new SimpleAsyncTaskExecutor("test-ipc-loop-");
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

        // Short path where d.sock is pre-created as a directory also falls back cleanly to loopback
        Path blockedUnixDir = dir.resolve("short");
        fs.ensureOwnerDirectory(blockedUnixDir.resolve("d.sock"));
        try (DaemonIpcServer fallbackServer = new DaemonIpcServer(blockedUnixDir, json, fs, exec, req -> Map.of("ok", true))) {
            assertThat(fallbackServer.transport()).isEqualTo("loopback");
            assertThat(new DaemonIpcClient(blockedUnixDir, json, fs).send("status", Map.of()).orElseThrow().path("ok").asBoolean()).isTrue();
        }
    }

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

            // Async terminal notice wakes long-polling claimNextWake immediately
            Thread producer = Thread.ofVirtual().start(() -> {
                try {
                    new java.util.concurrent.CountDownLatch(1).await(40L, java.util.concurrent.TimeUnit.MILLISECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                store.updateWatchProgress(w.watchId(), OP_ID, OP_KEY, "srv-1", 2L, "TERMINAL_RECORDED");
                store.recordTerminalNotice("prod", "antigravity", SESSION_A, OP_ID, OP_KEY, "srv-1", "COMPLETED", 0);
            });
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
            Thread waiter = Thread.ofVirtual().start(() -> {
                interruptedResult.set(store.claimNextWake("antigravity", 5_000L, 10_000L));
                wasInterrupted.set(Thread.currentThread().isInterrupted());
            });
            new java.util.concurrent.CountDownLatch(1).await(40L, java.util.concurrent.TimeUnit.MILLISECONDS);
            waiter.interrupt();
            waiter.join();
            assertThat(interruptedResult.get()).isEmpty();
            assertThat(wasInterrupted.get()).isTrue();
        }
    }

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
                    ch.write(buf);
                } else if (shape == 1) {
                    // Invalid zero length
                    ByteBuffer buf = ByteBuffer.allocate(8).putInt(0).putInt(0).flip();
                    ch.write(buf);
                } else {
                    // Valid CRC32C over invalid JSON bytes
                    byte[] badJson = "{not-valid-json".getBytes(StandardCharsets.UTF_8);
                    java.util.zip.CRC32C crc = new java.util.zip.CRC32C();
                    crc.update(badJson);
                    ByteBuffer buf = ByteBuffer.allocate(8 + badJson.length).putInt(badJson.length).putInt((int) crc.getValue()).put(badJson).flip();
                    ch.write(buf);
                }
                ch.force(true);
            }
            try (DaemonStateStore recovered = DaemonStateStore.tryOpen(corruptDir, json, mutableClock, fs).orElseThrow()) {
                assertThat(recovered.activeWatches()).hasSize(1);
                assertThat(recovered.activeWatches().getFirst().requestId()).isEqualTo(OP_ID);
            }
        }
    }
}
