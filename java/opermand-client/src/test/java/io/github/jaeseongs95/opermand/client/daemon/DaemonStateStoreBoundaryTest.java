package io.github.jaeseongs95.opermand.client.daemon;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.CRC32C;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.jaeseongs95.opermand.client.fs.SafeFilesystem;
import tools.jackson.databind.json.JsonMapper;
import org.veridger.adapter.junit5.VeridgerCase;
import org.veridger.adapter.junit5.VeridgerKind;

@VeridgerKind("UNIT")
class DaemonStateStoreBoundaryTest {

    private static final String OP_ID_A = "a".repeat(48);
    private static final String OP_ID_B = "b".repeat(48);
    private static final String OP_KEY_A = "store_boundary_op_key_0001";
    private static final String SESSION_A = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee";

    private final JsonMapper json = JsonMapper.builder().build();
    private final SafeFilesystem fs = new SafeFilesystem();
    private final Clock fixedClock = Clock.fixed(Instant.parse("2026-12-06T08:00:00Z"), ZoneOffset.UTC);

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3907")
    @Test
    @DisplayName("closeQuietly attaches cleanup exception as suppressed and ignores null resources")
    void closeQuietlyHandlesNullAndAttachesSuppressedException() {
        IOException primary = new IOException("primary-failure");
        DaemonStateStore.closeQuietly(null, primary);
        assertThat(primary.getSuppressed()).isEmpty();

        AutoCloseable failingResource = () -> {
            throw new IOException("cleanup-failure");
        };
        DaemonStateStore.closeQuietly(failingResource, primary);
        assertThat(primary.getSuppressed()).hasSize(1);
        assertThat(primary.getSuppressed()[0])
            .isInstanceOf(IOException.class)
            .extracting(Throwable::getMessage)
            .isEqualTo("cleanup-failure");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3908")
    @Test
    @DisplayName("DaemonStateStore validates null/blank/invalid host, session, requestId, operationKey, target, and terminal outcome")
    void inputValidationBoundaries(@TempDir Path dir) throws Exception {
        Path stateDir = dir.resolve("validation-state");
        try (DaemonStateStore store = DaemonStateStore.tryOpen(stateDir, json, fixedClock, fs).orElseThrow()) {
            assertThatThrownBy(() -> store.registerWatch("prod", null, SESSION_A, OP_ID_A, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unsupported host");
            assertThatThrownBy(() -> store.registerWatch("prod", "codex", null, OP_ID_A, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid sessionId");
            assertThatThrownBy(() -> store.registerWatch("prod", "codex", SESSION_A, OP_ID_A, null, "bad target!"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid target");
            assertThatThrownBy(() -> store.recordTerminalNotice("prod", "codex", SESSION_A, null, null, "srv", "COMPLETED", 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid 48-hex requestId");
            assertThatThrownBy(() -> store.recordTerminalNotice("prod", "codex", SESSION_A, OP_ID_A, null, "srv", null, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Terminal outcome is required");
            assertThatThrownBy(() -> store.recordTerminalNotice("prod", "codex", SESSION_A, OP_ID_A, null, "srv", "   ", 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Terminal outcome is required");
            assertThatThrownBy(() -> store.recordTerminalNotice("prod", "codex", SESSION_A, OP_ID_A, null, "srv", "RUNNING", 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unsupported terminal outcome");

            // Empty optional requestId, operationKey, and target normalize cleanly to null; whitespace-only values fail closed.
            assertThatThrownBy(() -> store.registerWatch("prod", "codex", SESSION_A, "   ", OP_KEY_A, null))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.registerWatch("prod", "codex", SESSION_A, OP_ID_B, "   ", null))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.registerWatch("prod", "codex", SESSION_A, OP_ID_B, null, "   "))
                .isInstanceOf(IllegalArgumentException.class);
            DaemonStateStore.WatchEntry byKey = store.registerWatch("prod", "codex", SESSION_A, "", OP_KEY_A, "");
            assertThat(byKey.requestId()).isNull();
            assertThat(byKey.operationKey()).isEqualTo(OP_KEY_A);
            assertThat(byKey.target()).isNull();

            DaemonStateStore.WatchEntry byId = store.registerWatch("prod", "claude-code", SESSION_A, OP_ID_B, "", null);
            assertThat(byId.requestId()).isEqualTo(OP_ID_B);
            assertThat(byId.operationKey()).isNull();
            assertThat(byId.target()).isNull();

            // Lowercase terminal outcome normalizes to uppercase.
            DaemonStateStore.RecordOutcome cancelled = store.recordTerminalNotice(
                "prod", "codex", SESSION_A, OP_ID_A, null, "srv-1", "cancelled", -1
            );
            assertThat(cancelled.inserted()).isTrue();
            assertThat(cancelled.notice().outcome()).isEqualTo("CANCELLED");
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3909")
    @Test
    @DisplayName("DaemonStateStore coalesces missing targets, preserves fields on partial updates, and scopes active-watch checks by host")
    void watchCoalescingPartialUpdateAndPostCloseBoundaries(@TempDir Path dir) throws Exception {
        Path stateDir = dir.resolve("coalesce-state");
        DaemonStateStore closedStore;
        try (DaemonStateStore store = DaemonStateStore.tryOpen(stateDir, json, fixedClock, fs).orElseThrow()) {
            closedStore = store;
            DaemonStateStore.WatchEntry initial = store.registerWatch("prod", "codex", SESSION_A, OP_ID_A, null, null);
            assertThat(initial.target()).isNull();

            // Re-registering with a non-null target populates the missing target on the existing watch.
            DaemonStateStore.WatchEntry enriched = store.registerWatch("prod", "codex", SESSION_A, OP_ID_A, null, "srv-enriched");
            assertThat(enriched.watchId()).isEqualTo(initial.watchId());
            assertThat(enriched.target()).isEqualTo("srv-enriched");

            // Re-registering with a different target keeps the existing target unchanged.
            DaemonStateStore.WatchEntry unchanged = store.registerWatch("prod", "codex", SESSION_A, OP_ID_A, null, "srv-other");
            assertThat(unchanged).isEqualTo(enriched);

            // updateWatchProgress with null target and null nextStatus preserves existing values.
            DaemonStateStore.WatchEntry progress = store.updateWatchProgress(initial.watchId(), null, null, null, 4L, (WatchState) null);
            assertThat(progress).isNotNull();
            assertThat(progress.target()).isEqualTo("srv-enriched");
            assertThat(progress.status()).isEqualTo("ACTIVE");
            assertThat(progress.lastSeenVersion()).isEqualTo(4L);
            assertThat(store.updateWatchProgress(initial.watchId(), null, null, null, 4L, (String) null).status())
                .isEqualTo("ACTIVE");

            // Active watch belongs to codex, not claude-code; marking terminal clears active status.
            assertThat(store.hasActiveWatchesForSession("claude-code", SESSION_A)).isFalse();
            assertThat(store.hasActiveWatchesForSession("codex", SESSION_A)).isTrue();
            assertThatThrownBy(() -> store.updateWatchProgress(initial.watchId(), OP_ID_A, null, "srv-enriched", 5L, "INVALID_STATUS"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unsupported watch status");
            assertThatThrownBy(() -> store.reportWakeResult("any-rcpt", (WakeState) null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unsupported wakeState");
            assertThatThrownBy(() -> store.reportWakeResult("any-rcpt", WakeState.PENDING, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unsupported wakeState");
            store.updateWatchProgress(initial.watchId(), OP_ID_A, null, "srv-enriched", 5L, WatchState.TERMINAL_RECORDED);
            assertThat(store.hasActiveWatchesForSession("codex", SESSION_A)).isFalse();
        }

        // Post-close updateWatchProgress returns null cleanly.
        assertThat(closedStore.updateWatchProgress("any-id", OP_ID_A, null, "srv", 1L, "ACTIVE")).isNull();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3910")
    @Test
    @DisplayName("DaemonStateStore selects highest snapshot generation, tolerates absent arrays, rejects directory snapshots, handles unknown WAL ops, and preserves corrupt retention timestamps")
    void snapshotGenerationWalUnknownOpAndCorruptRetentionRecovery(@TempDir Path dir) throws Exception {
        // 1. Multi-generation snapshot selection (1, 3, 2) + missing watches/notices arrays
        Path multiGenDir = dir.resolve("multi-gen");
        fs.ensureOwnerDirectory(multiGenDir);
        fs.writeAtomicFsync(multiGenDir.resolve("state.1.snap"), "{\"schemaVersion\":1,\"generation\":1,\"nextSeq\":2}\n");
        fs.writeAtomicFsync(multiGenDir.resolve("state.3.snap"), "{\"schemaVersion\":1,\"generation\":3,\"nextSeq\":12}\n");
        fs.writeAtomicFsync(multiGenDir.resolve("state.2.snap"), "{\"schemaVersion\":1,\"generation\":2,\"nextSeq\":7}\n");
        fs.writeAtomicFsync(multiGenDir.resolve("unrelated.txt"), "ignore\n");

        try (DaemonStateStore store = DaemonStateStore.tryOpen(multiGenDir, json, fixedClock, fs).orElseThrow()) {
            assertThat(store.currentSeq()).isEqualTo(12L);
            assertThat(store.activeWatches()).isEmpty();
        }

        // 2. Directory occupying latest state.4.snap fails closed instead of silently resetting state
        Path dirSnapState = dir.resolve("dir-snap");
        fs.ensureOwnerDirectory(dirSnapState);
        Files.createDirectories(dirSnapState.resolve("state.4.snap"));
        assertThatThrownBy(() -> DaemonStateStore.tryOpen(dirSnapState, json, fixedClock, fs))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("not a safe regular file");

        // 3. WAL with unknown op (valid CRC32C) + valid watch record + oversized length header (>256 KiB)
        Path unknownOpDir = dir.resolve("wal-unknown-op");
        try (DaemonStateStore store = DaemonStateStore.tryOpen(unknownOpDir, json, fixedClock, fs).orElseThrow()) {
            assertThat(store.currentSeq()).isZero();
        }
        Path wal1 = unknownOpDir.resolve("state.1.wal");
        byte[] unknownRecord = "{\"op\":\"FUTURE_OP\",\"payload\":{\"ignored\":true}}".getBytes(StandardCharsets.UTF_8);
        byte[] watchRecord = ("""
            {"op":"UPSERT_WATCH","payload":{"watchId":"w-1","routeName":"prod","host":"codex","sessionId":"%s","requestId":"%s","operationKey":null,"target":"srv-1","lastSeenVersion":1,"status":"ACTIVE","createdAt":"2026-12-06T08:00:00Z","updatedAt":"2026-12-06T08:00:00Z","expiresAt":"2026-12-07T08:00:00Z"}}
            """.formatted(SESSION_A, OP_ID_A).trim()).getBytes(StandardCharsets.UTF_8);
        try (FileChannel ch = FileChannel.open(wal1, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            writeWalFrame(ch, unknownRecord);
            writeWalFrame(ch, watchRecord);
            ByteBuffer oversizedHeader = ByteBuffer.allocate(8).putInt(262_145).putInt(0).flip();
            while (oversizedHeader.hasRemaining()) {
                assertThat(ch.write(oversizedHeader)).isPositive();
            }
            ch.force(true);
        }
        try (DaemonStateStore recovered = DaemonStateStore.tryOpen(unknownOpDir, json, fixedClock, fs).orElseThrow()) {
            assertThat(recovered.activeWatches()).hasSize(1);
            assertThat(recovered.activeWatches().getFirst().requestId()).isEqualTo(OP_ID_A);
        }

        // 4. Snapshot with blank wakeLeaseUntil, exhausted DISPATCHING attempts (4), and corrupt ackedAt/updatedAt
        Path corruptRetentionDir = dir.resolve("corrupt-retention");
        fs.ensureOwnerDirectory(corruptRetentionDir);
        fs.writeAtomicFsync(corruptRetentionDir.resolve("state.1.snap"), """
            {
              "schemaVersion": 1,
              "generation": 1,
              "nextSeq": 3,
              "watches": [
                {
                  "watchId": "w-term-bad-ts", "routeName": "prod", "host": "codex", "sessionId": "%s",
                  "requestId": "%s", "operationKey": null, "target": "srv-1", "lastSeenVersion": 2,
                  "status": "TERMINAL_RECORDED", "createdAt": "2026-12-01T00:00:00Z",
                  "updatedAt": "not-an-instant", "expiresAt": "2026-12-07T00:00:00Z"
                }
              ],
              "notices": [
                {
                  "seq": 1, "receipt": "11111111-1111-4111-8111-111111111111", "claim": "c1",
                  "routeName": "prod", "host": "antigravity", "sessionId": "%s",
                  "requestId": "%s", "operationKey": null, "target": "srv-1",
                  "outcome": "COMPLETED", "exitCode": 0, "terminal": true,
                  "createdAt": "2026-12-01T00:00:00Z", "wakeState": "REQUESTED",
                  "wakeLeaseUntil": null, "wakeAttempts": 1, "wakeReason": "OK", "ackedAt": "not-an-instant"
                },
                {
                  "seq": 2, "receipt": "22222222-2222-4222-8222-222222222222", "claim": "c2",
                  "routeName": "prod", "host": "antigravity", "sessionId": "%s",
                  "requestId": "%s", "operationKey": null, "target": "srv-1",
                  "outcome": "COMPLETED", "exitCode": 0, "terminal": true,
                  "createdAt": "2026-12-06T07:00:00Z", "wakeState": "DISPATCHING",
                  "wakeLeaseUntil": "   ", "wakeAttempts": 1, "wakeReason": null, "ackedAt": null
                },
                {
                  "seq": 3, "receipt": "33333333-3333-4333-8333-333333333333", "claim": "c3",
                  "routeName": "prod", "host": "codex", "sessionId": "%s",
                  "requestId": "%s", "operationKey": null, "target": "srv-1",
                  "outcome": "COMPLETED", "exitCode": 0, "terminal": true,
                  "createdAt": "2026-12-06T07:00:00Z", "wakeState": "DISPATCHING",
                  "wakeLeaseUntil": "2026-12-06T09:00:00Z", "wakeAttempts": 4, "wakeReason": null, "ackedAt": ""
                },
                {
                  "seq": 4, "receipt": "44444444-4444-4444-8444-444444444444", "claim": "c4",
                  "routeName": "prod", "host": "claude-code", "sessionId": "%s",
                  "requestId": "%s", "operationKey": null, "target": "srv-1",
                  "outcome": "COMPLETED", "exitCode": 0, "terminal": true,
                  "createdAt": "2026-12-06T07:00:00Z", "wakeState": "DISPATCHING",
                  "wakeLeaseUntil": "not-an-instant", "wakeAttempts": 1, "wakeReason": null, "ackedAt": null
                }
              ]
            }
            """.formatted(SESSION_A, OP_ID_A, SESSION_A, OP_ID_A, SESSION_A, OP_ID_B, SESSION_A, "c".repeat(48), SESSION_A, "d".repeat(48)));
        try (DaemonStateStore store = DaemonStateStore.tryOpen(corruptRetentionDir, json, fixedClock, fs).orElseThrow()) {
            // Blank wakeLeaseUntil is treated as expired and reclaimed immediately.
            assertThat(store.claimNextWake("antigravity", 5_000L, 0L))
                .isPresent()
                .get()
                .extracting(DaemonStateStore.NoticeEntry::receipt)
                .isEqualTo("22222222-2222-4222-8222-222222222222");

            // Malformed wakeLeaseUntil is treated as expired and reclaimed cleanly without crashing.
            assertThat(store.claimNextWake("claude-code", 5_000L, 0L))
                .isPresent()
                .get()
                .extracting(DaemonStateStore.NoticeEntry::receipt)
                .isEqualTo("44444444-4444-4444-8444-444444444444");

            // Exhausted codex notice (wakeAttempts=4) is never claimed even with short waitMs.
            assertThat(store.claimNextWake("codex", 5_000L, 30L)).isEmpty();

            // Compaction handles unparseable ackedAt/updatedAt safely via fallback without throwing.
            store.compactNow();
            assertThat(Files.isRegularFile(corruptRetentionDir.resolve("state.2.snap"))).isTrue();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3911")
    @Test
    @DisplayName("DaemonStateStore attaches truncate rollback failure as suppressed, guards null walChannel, and releases daemon.lock when walChannel.close() fails")
    void walChannelWriteRollbackRotationAndCloseFailures(@TempDir Path dir) throws Exception {
        // 1. Simultaneous write() + truncate() failure attaches rollback IOException as suppressed, and null walChannel throws IllegalStateException
        Path rollbackDir = dir.resolve("wal-rollback-suppressed");
        try (DaemonStateStore store = DaemonStateStore.tryOpen(rollbackDir, json, fixedClock, fs).orElseThrow()) {
            AtomicReference<FileChannel> realWalRef = new AtomicReference<>();
            store.wrapWalChannelForTest(ch -> {
                realWalRef.set(ch);
                return new FaultInjectingFileChannel(ch, true, true, false);
            });
            assertThatThrownBy(() -> store.registerWatch("prod", "codex", SESSION_A, OP_ID_A, null, "srv-1"))
                .isInstanceOf(UncheckedIOException.class)
                .satisfies(ex -> {
                    assertThat(ex.getCause()).isInstanceOf(IOException.class);
                    assertThat(ex.getCause().getSuppressed()).hasSize(1);
                    assertThat(ex.getCause().getSuppressed()[0])
                        .extracting(Throwable::getMessage)
                        .isEqualTo("simulated-truncate-error");
                });

            // Null walChannel is rejected with IllegalStateException instead of NPE
            store.wrapWalChannelForTest(_ -> null);
            assertThatThrownBy(() -> store.registerWatch("prod", "codex", SESSION_A, OP_ID_A, null, "srv-1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("closed");

            // Restore real WAL channel so try-with-resources close succeeds cleanly
            store.wrapWalChannelForTest(_ -> realWalRef.get());
        }

        // 2. previousChannel.close() failure after generation 2 commit is non-fatal (logs warning) and leaves gen 2 healthy
        Path rotateFailDir = dir.resolve("wal-rotate-fail");
        try (DaemonStateStore store = DaemonStateStore.tryOpen(rotateFailDir, json, fixedClock, fs).orElseThrow()) {
            store.wrapWalChannelForTest(ch -> new FaultInjectingFileChannel(ch, false, false, true));
            org.assertj.core.api.Assertions.assertThatCode(store::compactNow).doesNotThrowAnyException();
            assertThat(Files.isRegularFile(rotateFailDir.resolve("state.2.snap"))).isTrue();
            assertThat(Files.isRegularFile(rotateFailDir.resolve("state.2.wal"))).isTrue();
            store.registerWatch("prod", "codex", SESSION_A, OP_ID_A, null, "srv-1");
            assertThat(store.activeWatches()).hasSize(1);
        }

        // 3. walChannel.close() failure during close() propagates IOException AND still releases daemon.lock
        Path closeFailDir = dir.resolve("wal-close-fail");
        try (DaemonStateStore store = DaemonStateStore.tryOpen(closeFailDir, json, fixedClock, fs).orElseThrow()) {
            store.wrapWalChannelForTest(ch -> new FaultInjectingFileChannel(ch, false, false, true));
            assertThatThrownBy(store::close)
                .isInstanceOf(IOException.class)
                .hasMessageContaining("simulated-close-error");
        }

        // Lock must have been released despite WAL close error -> reopening in same JVM succeeds immediately
        try (DaemonStateStore reopened = DaemonStateStore.tryOpen(closeFailDir, json, fixedClock, fs).orElseThrow()) {
            assertThat(reopened.currentSeq()).isZero();
        }
    }

    private static void writeWalFrame(FileChannel ch, byte[] body) throws IOException {
        CRC32C crc = new CRC32C();
        crc.update(body);
        ByteBuffer buf = ByteBuffer.allocate(8 + body.length)
            .putInt(body.length)
            .putInt((int) crc.getValue())
            .put(body)
            .flip();
        while (buf.hasRemaining()) {
            assertThat(ch.write(buf)).isPositive();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3912")
    @Test
    @DisplayName("DaemonStateStore.closeHandles preserves primary IOException and attaches secondary close failures via addSuppressed")
    void closeHandlesAttachesAllSuppressedFailures() {
        IOException walErr = new IOException("wal-close");
        IOException lockRelErr = new IOException("lock-release");
        IOException lockChErr = new IOException("lock-close");

        assertThatThrownBy(() -> DaemonStateStore.closeHandles(
            () -> { throw walErr; },
            () -> { throw lockRelErr; },
            () -> { throw lockChErr; }
        ))
            .isSameAs(walErr)
            .satisfies(ex -> assertThat(ex.getSuppressed()).containsExactly(lockRelErr, lockChErr));

        assertThatThrownBy(() -> DaemonStateStore.closeHandles(
            null,
            () -> { throw lockRelErr; },
            () -> { throw lockChErr; }
        ))
            .isSameAs(lockRelErr)
            .satisfies(ex -> assertThat(ex.getSuppressed()).containsExactly(lockChErr));

        assertThatThrownBy(() -> DaemonStateStore.closeHandles(
            null,
            null,
            () -> { throw lockChErr; }
        )).isSameAs(lockChErr);

        org.assertj.core.api.Assertions.assertThatCode(() -> DaemonStateStore.closeHandles(null, null, null))
            .doesNotThrowAnyException();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3913")
    @Test
    @DisplayName("DaemonStateStore compaction enforces deterministic notice/watch count caps and snapshot byte ceiling within retention window")
    void compactionEnforcesEntryCountAndSnapshotByteCaps(@TempDir Path dir) throws Exception {
        Path capDir = dir.resolve("compaction-caps");
        try (DaemonStateStore store = DaemonStateStore.tryOpen(capDir, json, fixedClock, fs).orElseThrow()) {
            // Register 6 watches (3 terminal + 3 active) and 8 notices (4 acked + 4 pending), all fresh within 7 days
            for (int i = 0; i < 6; i++) {
                String reqId = String.format("%048x", i + 1);
                DaemonStateStore.WatchEntry w = store.registerWatch("prod", "codex", SESSION_A, reqId, null, "srv-" + i);
                if (i < 3) {
                    store.updateWatchProgress(w.watchId(), reqId, null, "srv-" + i, 2L, WatchState.TERMINAL_RECORDED);
                }
            }
            for (int i = 0; i < 8; i++) {
                String reqId = String.format("%048x", 100 + i);
                DaemonStateStore.RecordOutcome rec = store.recordTerminalNotice("prod", "codex", SESSION_A, reqId, null, "srv-" + i, "COMPLETED", 0);
                if (i < 4) {
                    store.ack("codex", SESSION_A, rec.notice().receipt(), rec.notice().claim());
                }
            }

            // Entry-count cap: retain at most 3 notices (all 4 acked pruned first, plus oldest pending -> 3 newest pending survive)
            // and at most 2 watches (all 3 inactive pruned first, plus oldest active -> 2 newest active survive)
            store.setCompactionLimitsForTest(3, 2, 16 * 1024 * 1024);
            store.compactNow();
            assertThat(store.listPending("codex", SESSION_A, 0L)).hasSize(3);
            assertThat(store.activeWatches()).hasSize(2);

            // Byte-budget cap: tighten maxSnapshotBytes so compaction shrinks snapshot below budget while keeping at least 1 entry
            store.setCompactionLimitsForTest(10, 10, 900);
            store.compactNow();
            Path snapFile = capDir.resolve("state.3.snap");
            assertThat(Files.isRegularFile(snapFile)).isTrue();
            assertThat(Files.size(snapFile)).isLessThanOrEqualTo(900L);
            assertThat(store.listPending("codex", SESSION_A, 0L).size() + store.activeWatches().size()).isGreaterThanOrEqualTo(1);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4380")
    @Test
    @DisplayName("DaemonStateStore rejects payload:null WAL entries, non-array snapshot fields, and WAL open failure without orphan snapshot")
    void rejectsNullPayloadNonArraySnapshotAndRecoversFromWalOpenFailure(@TempDir Path dir) throws Exception {
        // 1. Non-array watches / notices in snapshot fail closed
        Path badSnapDir = Files.createDirectories(dir.resolve("bad-snap-array"));
        Files.writeString(badSnapDir.resolve("state.1.snap"), "{\"generation\":1,\"nextSeq\":1,\"watches\":\"corrupt\",\"notices\":[]}", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> DaemonStateStore.tryOpen(badSnapDir, json, fixedClock, fs))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("watches");

        Path badNoticesDir = Files.createDirectories(dir.resolve("bad-snap-notices"));
        Files.writeString(badNoticesDir.resolve("state.1.snap"), "{\"generation\":1,\"nextSeq\":1,\"watches\":[],\"notices\":{}}", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> DaemonStateStore.tryOpen(badNoticesDir, json, fixedClock, fs))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("notices");

        // 2. WAL record with "payload": null or non-object payload passes CRC32C and fails closed during replay (truncated cleanly)
        Path nullPayloadDir = Files.createDirectories(dir.resolve("null-payload-wal"));
        try (DaemonStateStore store = DaemonStateStore.tryOpen(nullPayloadDir, json, fixedClock, fs).orElseThrow()) {
            store.registerWatch("prod", "codex", SESSION_A, "a".repeat(48), null, "srv-1");
        }
        Path wal1 = nullPayloadDir.resolve("state.1.wal");
        long sizeBeforeCorrupt = Files.size(wal1);
        byte[] nullPayloadBytes = "{\"op\":\"UPSERT_WATCH\",\"payload\":null}".getBytes(StandardCharsets.UTF_8);
        try (FileChannel ch = FileChannel.open(wal1, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
            writeWalFrame(ch, nullPayloadBytes);
        }
        try (DaemonStateStore reopened = DaemonStateStore.tryOpen(nullPayloadDir, json, fixedClock, fs).orElseThrow()) {
            assertThat(reopened.activeWatches()).hasSize(1);
        }
        assertThat(Files.size(wal1)).isEqualTo(sizeBeforeCorrupt);

        byte[] strPayloadBytes = "{\"op\":\"UPSERT_WATCH\",\"payload\":\"bad\"}".getBytes(StandardCharsets.UTF_8);
        try (FileChannel ch = FileChannel.open(wal1, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
            writeWalFrame(ch, strPayloadBytes);
        }
        try (DaemonStateStore reopened = DaemonStateStore.tryOpen(nullPayloadDir, json, fixedClock, fs).orElseThrow()) {
            assertThat(reopened.activeWatches()).hasSize(1);
        }
        assertThat(Files.size(wal1)).isEqualTo(sizeBeforeCorrupt);

        // 3. Compaction failure when state.2.wal is a directory must NOT leave an orphan state.2.snap and writes keep working on gen 1
        Path failRotateDir = Files.createDirectories(dir.resolve("fail-rotate"));
        try (DaemonStateStore store = DaemonStateStore.tryOpen(failRotateDir, json, fixedClock, fs).orElseThrow()) {
            store.registerWatch("prod", "codex", SESSION_A, "b".repeat(48), null, "srv-1");
            Files.createDirectory(failRotateDir.resolve("state.2.wal"));
            assertThatThrownBy(store::compactNow).isInstanceOfAny(IllegalArgumentException.class, UncheckedIOException.class);
            assertThat(Files.exists(failRotateDir.resolve("state.2.snap"))).isFalse();
            store.registerWatch("prod", "codex", SESSION_A, "c".repeat(48), null, "srv-2");
            assertThat(store.activeWatches()).hasSize(2);
            Files.delete(failRotateDir.resolve("state.2.wal"));
        }

        // 4. Snapshot and WAL entries missing required WatchEntry/NoticeEntry fields fail closed (never NPE on subsequent queries)
        Path missingWatchSnapDir = Files.createDirectories(dir.resolve("missing-watch-fields-snap"));
        Files.writeString(missingWatchSnapDir.resolve("state.1.snap"),
            "{\"schemaVersion\":1,\"generation\":1,\"nextSeq\":1,\"watches\":[{\"watchId\":\"w1\",\"status\":\"ACTIVE\"}],\"notices\":[]}",
            StandardCharsets.UTF_8);
        assertThatThrownBy(() -> DaemonStateStore.tryOpen(missingWatchSnapDir, json, fixedClock, fs))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("required fields");

        Path missingNoticeSnapDir = Files.createDirectories(dir.resolve("missing-notice-fields-snap"));
        Files.writeString(missingNoticeSnapDir.resolve("state.1.snap"),
            "{\"schemaVersion\":1,\"generation\":1,\"nextSeq\":1,\"watches\":[],\"notices\":[{\"receipt\":\"r1\",\"seq\":1}]}",
            StandardCharsets.UTF_8);
        assertThatThrownBy(() -> DaemonStateStore.tryOpen(missingNoticeSnapDir, json, fixedClock, fs))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("required fields");

        Path missingFieldWalDir = Files.createDirectories(dir.resolve("missing-fields-wal"));
        try (DaemonStateStore store = DaemonStateStore.tryOpen(missingFieldWalDir, json, fixedClock, fs).orElseThrow()) {
            store.registerWatch("prod", "codex", SESSION_A, "d".repeat(48), null, "srv-1");
        }
        Path walMissing = missingFieldWalDir.resolve("state.1.wal");
        long validWalLen = Files.size(walMissing);
        try (FileChannel ch = FileChannel.open(walMissing, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
            writeWalFrame(ch, "{\"op\":\"UPSERT_WATCH\",\"payload\":{\"watchId\":\"w-corrupt\",\"status\":\"ACTIVE\"}}".getBytes(StandardCharsets.UTF_8));
        }
        try (DaemonStateStore reopened = DaemonStateStore.tryOpen(missingFieldWalDir, json, fixedClock, fs).orElseThrow()) {
            assertThat(reopened.hasActiveWatchesForSession("codex", SESSION_A)).isTrue();
            assertThat(reopened.activeWatches()).hasSize(1);
        }
        assertThat(Files.size(walMissing)).isEqualTo(validWalLen);

        try (FileChannel ch = FileChannel.open(walMissing, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
            writeWalFrame(ch, "{\"op\":\"UPSERT_NOTICE\",\"payload\":{\"receipt\":\"r-corrupt\",\"seq\":9}}".getBytes(StandardCharsets.UTF_8));
        }
        try (DaemonStateStore reopened = DaemonStateStore.tryOpen(missingFieldWalDir, json, fixedClock, fs).orElseThrow()) {
            assertThat(reopened.listPending("codex", SESSION_A, 0L)).isEmpty();
        }
        assertThat(Files.size(walMissing)).isEqualTo(validWalLen);

        // 5. Whitespace/CRLF strings in normalizeRouteName / normalizeOptional* and CompletionNotice.ackedAt fail closed
        Path blankRejectDir = Files.createDirectories(dir.resolve("blank-crlf-reject"));
        try (DaemonStateStore store = DaemonStateStore.tryOpen(blankRejectDir, json, fixedClock, fs).orElseThrow()) {
            assertThatThrownBy(() -> store.registerWatch(" \r\n\t ", "codex", SESSION_A, "e".repeat(48), null, "srv"))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.registerWatch("prod", "codex", SESSION_A, " \r\n ", "op-key-1", "srv"))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.registerWatch("prod", "codex", SESSION_A, "e".repeat(48), " \r\n ", "srv"))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.registerWatch("prod", "codex", SESSION_A, "e".repeat(48), null, " \r\n\t "))
                .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new io.github.jaeseongs95.opermand.client.inbox.CompletionNotice(
            "r-1", "c-1", "codex", SESSION_A, "a".repeat(48), null, "srv", "COMPLETED", 0, true, "2026-12-06T08:00:00Z", " \r\n\t "
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new io.github.jaeseongs95.opermand.client.inbox.CompletionNotice(
            "r-1", "c-1", "codex", SESSION_A, "a".repeat(48), null, "srv", "COMPLETED", 0, true, "2026-12-06T08:00:00Z", "2026-12-06T08:00:00Z\u202E"
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new io.github.jaeseongs95.opermand.client.inbox.CompletionNotice(
            "r-1", "c-1", "codex", SESSION_A, "a".repeat(48), null, "srv", "COMPLETED", 0, true, "2026-12-06T08:00:00Z", "2026-12-06T08:00:00Z "
        )).isInstanceOf(IllegalArgumentException.class);
    }

    private static final class FaultInjectingFileChannel extends FileChannel {
        private final FileChannel delegate;
        private final boolean failWrite;
        private final boolean failTruncate;
        private final boolean failClose;

        FaultInjectingFileChannel(FileChannel delegate, boolean failWrite, boolean failTruncate, boolean failClose) {
            this.delegate = delegate;
            this.failWrite = failWrite;
            this.failTruncate = failTruncate;
            this.failClose = failClose;
        }

        @Override public int read(ByteBuffer dst) throws IOException { return delegate.read(dst); }
        @Override public long read(ByteBuffer[] dsts, int offset, int length) throws IOException { return delegate.read(dsts, offset, length); }
        @Override public int read(ByteBuffer dst, long position) throws IOException { return delegate.read(dst, position); }

        @Override
        public int write(ByteBuffer src) throws IOException {
            if (failWrite) {
                throw new IOException("simulated-write-error");
            }
            return delegate.write(src);
        }

        @Override public long write(ByteBuffer[] srcs, int offset, int length) throws IOException { return delegate.write(srcs, offset, length); }
        @Override public int write(ByteBuffer src, long position) throws IOException { return delegate.write(src, position); }
        @Override public long position() throws IOException { return delegate.position(); }
        @Override public FileChannel position(long newPosition) throws IOException { delegate.position(newPosition); return this; }
        @Override public long size() throws IOException { return delegate.size(); }

        @Override
        public FileChannel truncate(long size) throws IOException {
            if (failTruncate) {
                throw new IOException("simulated-truncate-error");
            }
            delegate.truncate(size);
            return this;
        }

        @Override public void force(boolean metaData) throws IOException { delegate.force(metaData); }
        @Override public long transferTo(long position, long count, WritableByteChannel target) throws IOException { return delegate.transferTo(position, count, target); }
        @Override public long transferFrom(ReadableByteChannel src, long position, long count) throws IOException { return delegate.transferFrom(src, position, count); }
        @Override public MappedByteBuffer map(MapMode mode, long position, long size) throws IOException { return delegate.map(mode, position, size); }
        @Override public FileLock lock(long position, long size, boolean shared) throws IOException { return delegate.lock(position, size, shared); }
        @Override public FileLock tryLock(long position, long size, boolean shared) throws IOException { return delegate.tryLock(position, size, shared); }

        @Override
        protected void implCloseChannel() throws IOException {
            delegate.close();
            if (failClose) {
                throw new IOException("simulated-close-error");
            }
        }
    }
}
