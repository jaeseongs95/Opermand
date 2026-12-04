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
}
