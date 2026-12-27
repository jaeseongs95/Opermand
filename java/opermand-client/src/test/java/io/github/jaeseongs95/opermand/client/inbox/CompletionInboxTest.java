package io.github.jaeseongs95.opermand.client.inbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class CompletionInboxTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-02T03:00:00Z"), ZoneOffset.UTC);

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3916")
    @Test
    @DisplayName("Records completion notices, filters by host/session, and requires matching claim and session for ACK")
    void recordFilterAndAckLifecycle(@TempDir Path tempDir) {
        CompletionInbox inbox = new CompletionInbox(tempDir.resolve("state").resolve("inbox.jsonl"), new JsonMapper(), FIXED_CLOCK);

        CompletionNotice n1 = new CompletionNotice(
            "rcpt-1", "claim-1", "codex", "sess-a", "req-1", "key-1", "default", "COMPLETED", 0, true, "2026-12-02T02:59:00Z", null
        );
        CompletionNotice n2 = new CompletionNotice(
            "rcpt-2", "claim-2", "claude-code", "sess-b", "req-2", "key-2", "prod", "FAILED", 1, true, "2026-12-02T02:59:30Z", null
        );
        inbox.record(n1);
        inbox.record(n2);

        assertThat(inbox.listPending("codex", "sess-a")).containsExactly(n1);
        assertThat(inbox.listPending("codex", "sess-other")).isEmpty();

        assertThatThrownBy(() -> inbox.ack("codex", "sess-wrong", "rcpt-1", "claim-1"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("host or session");
        assertThatThrownBy(() -> inbox.ack("codex", "sess-a", "rcpt-1", "stale-claim"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("claim");
        assertThatThrownBy(() -> inbox.ack("codex", "sess-a", "missing", "claim-1"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("not found");

        CompletionNotice acked = inbox.ack("codex", "sess-a", "rcpt-1", "claim-1");
        assertThat(acked.ackedAt()).isEqualTo("2026-12-02T03:00:00Z");
        assertThat(inbox.listPending("codex", "sess-a")).isEmpty();
        assertThat(inbox.listPending("claude-code", "sess-b")).containsExactly(n2);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3917")
    @Test
    @DisplayName("waitForPending returns newly written notice when notified while waiting")
    void waitForPendingObservesNewNotice(@TempDir Path tempDir) {
        Path inboxFile = tempDir.resolve("watch-inbox.jsonl");
        CompletionInbox inbox = new CompletionInbox(inboxFile, new JsonMapper(), Clock.systemUTC());
        CompletionInbox writerInbox = new CompletionInbox(inboxFile, new JsonMapper(), Clock.systemUTC());

        java.util.concurrent.atomic.AtomicReference<Thread> waiterThread = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.CountDownLatch waiterStarted = new java.util.concurrent.CountDownLatch(1);
        CompletableFuture<Void> writer = CompletableFuture.runAsync(() -> {
            try {
                assertThat(waiterStarted.await(5, TimeUnit.SECONDS)).isTrue();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (System.nanoTime() < deadline) {
                    Thread t = waiterThread.get();
                    if (t != null && (t.getState() == Thread.State.WAITING || t.getState() == Thread.State.TIMED_WAITING)) {
                        break;
                    }
                    Thread.onSpinWait();
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            writerInbox.record(new CompletionNotice(
                "rcpt-async", "claim-async", "claude-code", "sess-wait", "req-wait", "", "", "COMPLETED", 0, true, "2026-12-02T03:00:00Z", null
            ));
        });
        waiterThread.set(Thread.currentThread());
        waiterStarted.countDown();
        List<CompletionNotice> arrived = inbox.waitForPending("claude-code", "sess-wait", 3_000L);
        writer.join();
        assertThat(arrived).extracting(CompletionNotice::receipt).containsExactly("rcpt-async");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3918")
    @Test
    @DisplayName("validateSafePath rejects UNC paths, traversal segments, and reserved Windows device names")
    void validatesPathSafety() {
        assertThatThrownBy(() -> CompletionInbox.validateSafePath("\\\\server\\share\\inbox.jsonl"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CompletionInbox.validateSafePath(Path.of("a/../b/inbox.jsonl")))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CompletionInbox.validateSafePath(Path.of("inbox/CON/state.jsonl")))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CompletionInbox.validateSafePath("//server/share/inbox.jsonl"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CompletionInbox.validateSafePath("\\/server/share/inbox.jsonl"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CompletionInbox.validateSafePath("C:drive-relative.jsonl"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("drive-relative");
        assertThatThrownBy(() -> CompletionInbox.validateSafePath(Path.of("C:drive-relative.jsonl")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("drive-relative");
        assertThatThrownBy(() -> CompletionInbox.validateSafePath("d:sub\\inbox.jsonl"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("drive-relative");
        assertThatThrownBy(() -> CompletionInbox.validateSafePath("C:"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("drive-relative");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3919")
    @Test
    @DisplayName("Handles idempotent ack, receipt upsert, blank lines, corrupt JSONL rejection, directory mismatches, and wait timeout")
    void inboxEdgeCasesAndCorruptionRejection(@TempDir Path tempDir) throws Exception {
        Path inboxFile = tempDir.resolve("edge.jsonl");
        CompletionInbox inbox = new CompletionInbox(inboxFile, new JsonMapper(), FIXED_CLOCK);
        assertThat(inbox.inboxFile()).isEqualTo(inboxFile);

        // Upsert by same receipt replaces prior notice instead of duplicating
        CompletionNotice initial = new CompletionNotice(
            "r-dup", "c-1", "codex", "s-1", "req-1", null, null, "RUNNING", 0, false, "2026-12-02T03:00:00Z", null
        );
        CompletionNotice updated = new CompletionNotice(
            "r-dup", "c-2", "codex", "s-1", "req-1", "k-1", "t-1", "COMPLETED", 0, true, "2026-12-02T03:00:01Z", null
        );
        inbox.record(initial);
        inbox.record(updated);
        assertThat(inbox.listPending("codex", "s-1")).containsExactly(updated);

        // Blank lines in JSON Lines are skipped and ack is idempotent when already acknowledged
        java.nio.file.Files.writeString(inboxFile, java.nio.file.Files.readString(inboxFile) + "\n   \n");
        CompletionNotice firstAck = inbox.ack("codex", "s-1", "r-dup", "c-2");
        CompletionNotice repeatAck = inbox.ack("codex", "s-1", "r-dup", "c-2");
        assertThat(repeatAck).isEqualTo(firstAck);

        // Blank ack parameters rejected
        assertThatThrownBy(() -> inbox.ack("", "s-1", "r-dup", "c-2"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> inbox.ack("codex", " ", "r-dup", "c-2"))
            .isInstanceOf(IllegalArgumentException.class);

        // Corrupt JSON Lines raises IllegalStateException (including JSON literal null rows)
        java.nio.file.Files.writeString(inboxFile, "{broken-json\n");
        assertThatThrownBy(() -> inbox.listPending("codex", "s-1"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Corrupted");
        java.nio.file.Files.writeString(inboxFile, "null\n");
        assertThatThrownBy(() -> inbox.listPending("codex", "s-1"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Corrupted");

        // Regular file as parent or directory as inboxFile rejected
        Path dirAsInbox = tempDir.resolve("dir-inbox");
        java.nio.file.Files.createDirectories(dirAsInbox);
        CompletionInbox dirInbox = new CompletionInbox(dirAsInbox, new JsonMapper(), FIXED_CLOCK);
        assertThatThrownBy(() -> dirInbox.listPending(null, null))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("not a regular file");

        Path fileAsParent = tempDir.resolve("regular-parent");
        java.nio.file.Files.writeString(fileAsParent, "x");
        CompletionInbox badParentInbox = new CompletionInbox(fileAsParent.resolve("inbox.jsonl"), new JsonMapper(), FIXED_CLOCK);
        assertThatThrownBy(() -> badParentInbox.record(updated))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("not a directory");

        // waitForPending timeout returns empty list without hanging
        CompletionInbox waitInbox = new CompletionInbox(tempDir.resolve("empty-wait.jsonl"), new JsonMapper(), Clock.systemUTC());
        assertThat(waitInbox.waitForPending("codex", "s-none", 40L)).isEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3920")
    @Test
    @Tag("windows-only")
    @DisplayName("Rejects Windows NTFS junctions (reparse points) and restricts non-POSIX ACLs to owner only")
    void rejectsNtfsJunctionsAndRestrictsAcls(@TempDir Path tempDir) throws Exception {
        assertThat(java.nio.file.Files.getFileStore(tempDir).supportsFileAttributeView("acl")).isTrue();
        assertThat(java.nio.file.FileSystems.getDefault().supportedFileAttributeViews()).doesNotContain("posix");
        Path realTarget = java.nio.file.Files.createDirectories(tempDir.resolve("real-target"));
        Path junction = io.github.jaeseongs95.opermand.client.TestClientFsLinks.createNtfsJunction(
            tempDir.resolve("inbox-junction"),
            realTarget
        );
        try {
            Path throughJunction = junction.resolve("sub").resolve("inbox.jsonl");
            assertThatThrownBy(() -> CompletionInbox.validateSafePath(throughJunction))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Symbolic link or reparse point");
        } finally {
            java.nio.file.Files.deleteIfExists(junction);
        }

        Path aclInboxFile = tempDir.resolve("acl-box").resolve("inbox.jsonl");
        CompletionInbox aclInbox = new CompletionInbox(aclInboxFile, new JsonMapper(), FIXED_CLOCK);
        aclInbox.record(new CompletionNotice(
            "r-acl", "c-acl", "codex", "s-acl", "req-acl", null, null, "COMPLETED", 0, true, "2026-12-02T03:00:00Z", null
        ));
        var aclView = java.nio.file.Files.getFileAttributeView(
            aclInboxFile,
            java.nio.file.attribute.AclFileAttributeView.class,
            java.nio.file.LinkOption.NOFOLLOW_LINKS
        );
        assertThat(aclView.getAcl()).hasSize(1);
        assertThat(aclView.getAcl().getFirst().principal()).isEqualTo(aclView.getOwner());
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3921")
    @Test
    @DisplayName("Concurrent record calls preserve every notice without lost updates")
    void concurrentRecordPreservesAllNotices(@TempDir Path tempDir) throws Exception {
        Path inboxFile = tempDir.resolve("concurrent.jsonl");
        CompletionInbox inbox = new CompletionInbox(inboxFile, new JsonMapper(), FIXED_CLOCK);
        int count = 12;
        List<CompletableFuture<Void>> tasks = new java.util.ArrayList<>();
        for (int i = 0; i < count; i++) {
            int idx = i;
            tasks.add(CompletableFuture.runAsync(() -> inbox.record(new CompletionNotice(
                "r-" + idx, "c-" + idx, "claude-code", "s-conc", "req-" + idx, "k-" + idx, "default",
                "COMPLETED", 0, true, "2026-12-02T03:00:00Z", null
            ))));
        }
        CompletableFuture.allOf(tasks.toArray(CompletableFuture[]::new)).get(10, TimeUnit.SECONDS);
        assertThat(inbox.listPending("claude-code", "s-conc")).hasSize(count);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3922")
    @Test
    @DisplayName("Covers wildcard listPending filters, null/blank ACK validation, immediate/interrupted waitForPending, and reserved path prefixes")
    void coversFiltersAckValidationAndWaitBoundaries(@TempDir Path tempDir) {
        Path inboxFile = tempDir.resolve("filters-inbox.jsonl");
        CompletionInbox inbox = new CompletionInbox(inboxFile, new JsonMapper(), FIXED_CLOCK);
        CompletionNotice n1 = new CompletionNotice(
            "rcpt-f1", "claim-f1", "codex", "sess-1", "req-f1", "key-f1", "srv", "COMPLETED", 0, true, "2026-12-02T03:00:00Z", null
        );
        CompletionNotice n2 = new CompletionNotice(
            "rcpt-f2", "claim-f2", "claude-code", "sess-2", "req-f2", "key-f2", "srv", "COMPLETED", 0, true, "2026-12-02T03:00:01Z", null
        );
        inbox.record(n1);
        inbox.record(n2);

        // Wildcard null/blank host & session filtering
        assertThat(inbox.listPending(null, null)).containsExactly(n1, n2);
        assertThat(inbox.listPending(" ", " ")).containsExactly(n1, n2);
        assertThat(inbox.listPending("codex", null)).containsExactly(n1);
        assertThat(inbox.listPending(null, "sess-2")).containsExactly(n2);

        // Immediate waitForPending when notice already exists, and zero-timeout wait on empty session
        assertThat(inbox.waitForPending("codex", "sess-1", 5_000L)).containsExactly(n1);
        assertThat(inbox.waitForPending("codex", "sess-missing", 0L)).isEmpty();
        assertThat(inbox.waitForPending("codex", "sess-missing", -10L)).isEmpty();

        // Interrupted waitForPending restores interrupt flag and returns cleanly
        Thread.currentThread().interrupt();
        try {
            assertThat(inbox.waitForPending("codex", "sess-missing", 500L)).isEmpty();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            boolean _ = Thread.interrupted();
        }

        // Null/blank ACK argument validation
        assertThatThrownBy(() -> inbox.ack(null, "sess-1", "rcpt-f1", "claim-f1")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> inbox.ack("codex", null, "rcpt-f1", "claim-f1")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> inbox.ack("codex", "sess-1", null, "claim-f1")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> inbox.ack("codex", "sess-1", " ", "claim-f1")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> inbox.ack("codex", "sess-1", "rcpt-f1", null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> inbox.ack("codex", "sess-1", "rcpt-f1", " ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> inbox.ack("claude-code", "sess-1", "rcpt-f1", "claim-f1")).isInstanceOf(IllegalArgumentException.class);

        // Mixed-slash prefix and reserved Windows device names with extensions
        assertThatThrownBy(() -> CompletionInbox.validateSafePath("/\\server/share/inbox.jsonl")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CompletionInbox.validateSafePath(Path.of("dir/NUL.txt"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CompletionInbox.validateSafePath(Path.of("dir/COM1/inbox.jsonl"))).isInstanceOf(IllegalArgumentException.class);

        // Monotonic nanoClock governs waitForPending deadline regardless of wall clock
        java.util.concurrent.atomic.AtomicLong fakeNanos = new java.util.concurrent.atomic.AtomicLong(1_000_000_000L);
        CompletionInbox monoInbox = new CompletionInbox(
            tempDir.resolve("mono-inbox.jsonl"),
            new JsonMapper(),
            FIXED_CLOCK,
            new io.github.jaeseongs95.opermand.client.fs.SafeFilesystem(),
            () -> fakeNanos.getAndAdd(TimeUnit.MILLISECONDS.toNanos(50L))
        );
        assertThat(monoInbox.waitForPending("codex", "sess-mono", 25L)).isEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3923")
    @Test
    @DisplayName("Enforces bounded retention and file size across 1,100+ writes, prunes expired ACKs, and rejects oversized files")
    void boundsGrowthPrunesExpiredAcksAndRejectsOversizedReads(@TempDir Path tempDir) throws Exception {
        Path inboxFile = tempDir.resolve("bounded-inbox.jsonl");
        exerciseHighVolumeLoadConvergence(inboxFile);

        // 2. Expired ACKed notices older than 7 days are pruned during compaction
        Path pruneFile = tempDir.resolve("prune-inbox.jsonl");
        CompletionInbox pruneInbox = new CompletionInbox(pruneFile, new JsonMapper(), FIXED_CLOCK);
        pruneInbox.record(new CompletionNotice(
            "old-acked", "c-old", "codex", "s-prune", "req-old", null, null,
            "COMPLETED", 0, true, "2026-11-01T00:00:00Z", "2026-11-01T00:01:00Z"
        ));
        for (int i = 0; i < CompletionInbox.COMPACT_AFTER_APPENDS; i++) {
            pruneInbox.record(new CompletionNotice(
                "fresh-" + i, "c-f-" + i, "codex", "s-prune", "req-f-" + i, null, null,
                "COMPLETED", 0, true, "2026-12-02T02:59:00Z", null
            ));
        }
        assertThat(java.nio.file.Files.readString(pruneFile)).doesNotContain("old-acked");

        // 3. Oversized file is rejected fail-closed without unbounded memory allocation
        Path oversizedFile = tempDir.resolve("oversized-inbox.jsonl");
        java.nio.file.Files.writeString(oversizedFile, "x".repeat(CompletionInbox.MAX_READ_BYTES + 128));
        CompletionInbox oversizedInbox = new CompletionInbox(oversizedFile, new JsonMapper(), FIXED_CLOCK);
        assertThatThrownBy(() -> oversizedInbox.listPending(null, null))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("exceeds maximum allowed size");
    }

    private static void exerciseHighVolumeLoadConvergence(Path inboxFile) throws Exception {
        CompletionInbox inbox = new CompletionInbox(
            inboxFile, new JsonMapper(), FIXED_CLOCK,
            new io.github.jaeseongs95.opermand.client.fs.SafeFilesystem(), System::nanoTime,
            CompletionInbox.MAX_ENTRIES, CompletionInbox.COMPACT_RETAIN_ENTRIES,
            CompletionInbox.COMPACT_AFTER_APPENDS, CompletionInbox.COMPACT_RETAIN_BYTES,
            CompletionInbox.COMPACT_TRIGGER_BYTES, false
        );
        // 1. High-volume sequential record + ack load converges below MAX_ENTRIES and MAX_INBOX_BYTES
        for (int i = 0; i < 1_100; i++) {
            String id = "r-" + i;
            String claim = "c-" + i;
            inbox.record(new CompletionNotice(
                id, claim, "codex", "sess-load", "req-" + i, "key-" + i, "prod",
                "COMPLETED", 0, true, "2026-12-02T02:59:00Z", null
            ));
            if (i % 2 == 0) {
                inbox.ack("codex", "sess-load", id, claim);
            }
        }
        assertThat(java.nio.file.Files.size(inboxFile)).isLessThanOrEqualTo(CompletionInbox.MAX_INBOX_BYTES);
        List<CompletionNotice> remainingPending = inbox.listPending("codex", "sess-load");
        assertThat(remainingPending.size()).isLessThanOrEqualTo(CompletionInbox.MAX_ENTRIES);
        assertThat(remainingPending).isNotEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3924")
    @Test
    @DisplayName("Compacts on byte-size trigger for record/ack, upserts existing receipts in place, and prunes by byte budget")
    void sizeTriggeredCompactionUpsertByteBudgetAndUnparseableAckedAt(@TempDir Path tempDir) throws Exception {
        JsonMapper mapper = new JsonMapper();

        // 1. Pre-seed > COMPACT_TRIGGER_BYTES (512 KiB) via appended duplicates whose deduplicated size stays below
        // COMPACT_RETAIN_BYTES (384 KiB), then record an update to an EXISTING receipt on a fresh CompletionInbox
        // (pendingAppends == 1 < COMPACT_AFTER_APPENDS) -> triggers size-based compaction + upsertEntry replace
        String mediumPayload = "p".repeat(30_000);
        Path sizeCompactFile = tempDir.resolve("size-compact.jsonl");
        StringBuilder oversizedSeed = new StringBuilder();
        for (int round = 0; round < 2; round++) {
            for (int i = 0; i < 10; i++) {
                oversizedSeed.append(mapper.writeValueAsString(new CompletionNotice(
                    "sz-" + i, "c-" + i, "codex", "s-sz", "req-" + i, mediumPayload, "srv",
                    "RUNNING", 0, false, "2026-12-02T02:59:00Z", null
                ))).append('\n');
            }
        }
        java.nio.file.Files.writeString(sizeCompactFile, oversizedSeed.toString());
        assertThat(java.nio.file.Files.size(sizeCompactFile)).isGreaterThan(CompletionInbox.COMPACT_TRIGGER_BYTES);

        CompletionInbox freshForRecord = new CompletionInbox(sizeCompactFile, mapper, FIXED_CLOCK);
        CompletionNotice updatedSz0 = new CompletionNotice(
            "sz-0", "c-0-new", "codex", "s-sz", "req-0", "short-key", "srv",
            "COMPLETED", 0, true, "2026-12-02T02:59:30Z", null
        );
        freshForRecord.record(updatedSz0);
        assertThat(freshForRecord.compactionCount()).isEqualTo(1);
        assertThat(java.nio.file.Files.size(sizeCompactFile)).isLessThanOrEqualTo(CompletionInbox.COMPACT_RETAIN_BYTES);
        List<CompletionNotice> afterUpsert = freshForRecord.listPending("codex", "s-sz");
        assertThat(afterUpsert).hasSize(10);
        assertThat(afterUpsert.getFirst()).isEqualTo(updatedSz0);

        // 2. Fresh CompletionInbox acks on a file > COMPACT_TRIGGER_BYTES with entries <= MAX_ENTRIES -> triggers size-based ack compaction
        Path sizeAckFile = tempDir.resolve("size-ack-compact.jsonl");
        java.nio.file.Files.writeString(sizeAckFile, oversizedSeed.toString());
        assertThat(java.nio.file.Files.size(sizeAckFile)).isGreaterThan(CompletionInbox.COMPACT_TRIGGER_BYTES);
        CompletionInbox freshForAck = new CompletionInbox(sizeAckFile, mapper, FIXED_CLOCK);
        CompletionNotice ackedSz1 = freshForAck.ack("codex", "s-sz", "sz-1", "c-1");
        assertThat(ackedSz1.ackedAt()).isEqualTo("2026-12-02T03:00:00Z");
        assertThat(freshForAck.compactionCount()).isEqualTo(1);
        assertThat(freshForAck.listPending("codex", "s-sz")).hasSize(9);

        // 3. Append-count-triggered compaction specifically on ack() (63 records + 1 ack hits COMPACT_AFTER_APPENDS)
        Path ackCountFile = tempDir.resolve("ack-count-compact.jsonl");
        CompletionInbox ackCountInbox = new CompletionInbox(ackCountFile, mapper, FIXED_CLOCK);
        for (int i = 0; i < CompletionInbox.COMPACT_AFTER_APPENDS; i++) {
            ackCountInbox.record(new CompletionNotice(
                "ac-" + i, "c-" + i, "codex", "s-ac", "req-" + i, null, null,
                "COMPLETED", 0, true, "2026-12-02T02:59:00Z", null
            ));
        }
        // First record created file (appends=0), next 63 incremented appends to 63; ack increments to 64 -> compacts!
        CompletionNotice ackedAc0 = ackCountInbox.ack("codex", "s-ac", "ac-0", "c-0");
        assertThat(ackedAc0.isPending()).isFalse();
        assertThat(ackCountInbox.listPending("codex", "s-ac")).hasSize(CompletionInbox.COMPACT_AFTER_APPENDS - 1);

        // 4. Byte-budget pruning (> MAX_INBOX_BYTES = 512 KiB): drops oldest acked first, then oldest pending, while preserving at least 1 entry
        String sixtyKb = "b".repeat(60_000);
        Path budgetMixedFile = tempDir.resolve("budget-mixed.jsonl");
        StringBuilder mixedNdjson = new StringBuilder();
        for (int i = 0; i < 6; i++) {
            mixedNdjson.append(mapper.writeValueAsString(new CompletionNotice(
                "ack-" + i, "c-" + i, "codex", "s-bud", "req-a-" + i, sixtyKb, "srv",
                "COMPLETED", 0, true, "2026-12-02T02:00:00Z", "2026-12-02T02:05:00Z"
            ))).append('\n');
        }
        // Include an acked notice with an unparseable ackedAt timestamp to verify conservative retention in isOlderThan
        mixedNdjson.append(mapper.writeValueAsString(new CompletionNotice(
            "bad-ts-ack", "c-bad", "codex", "s-bud", "req-bad", "small", "srv",
            "COMPLETED", 0, true, "2026-12-02T02:00:00Z", "not-an-instant"
        ))).append('\n');
        for (int i = 0; i < 4; i++) {
            mixedNdjson.append(mapper.writeValueAsString(new CompletionNotice(
                "pend-" + i, "c-p-" + i, "codex", "s-bud", "req-p-" + i, sixtyKb, "srv",
                "COMPLETED", 0, true, "2026-12-02T02:50:00Z", null
            ))).append('\n');
        }
        java.nio.file.Files.writeString(budgetMixedFile, mixedNdjson.toString());
        CompletionInbox mixedInbox = new CompletionInbox(budgetMixedFile, mapper, FIXED_CLOCK);
        mixedInbox.record(new CompletionNotice(
            "pend-new", "c-new", "codex", "s-bud", "req-new", sixtyKb, "srv",
            "COMPLETED", 0, true, "2026-12-02T02:59:00Z", null
        ));
        assertThat(java.nio.file.Files.size(budgetMixedFile)).isLessThanOrEqualTo(CompletionInbox.MAX_INBOX_BYTES);
        // All 5 pending notices (~300 KiB) are retained because acked entries were pruned first
        assertThat(mixedInbox.listPending("codex", "s-bud")).hasSize(5);
        assertThat(java.nio.file.Files.readString(budgetMixedFile)).contains("bad-ts-ack");

        // All-pending > 512 KiB drops oldest pending notices until <= MAX_INBOX_BYTES
        Path budgetPendingFile = tempDir.resolve("budget-pending.jsonl");
        StringBuilder pendingNdjson = new StringBuilder();
        for (int i = 0; i < 10; i++) {
            pendingNdjson.append(mapper.writeValueAsString(new CompletionNotice(
                "p-" + i, "c-" + i, "codex", "s-pend", "req-" + i, sixtyKb, "srv",
                "COMPLETED", 0, true, "2026-12-02T02:50:00Z", null
            ))).append('\n');
        }
        java.nio.file.Files.writeString(budgetPendingFile, pendingNdjson.toString());
        CompletionInbox pendingOnlyInbox = new CompletionInbox(budgetPendingFile, mapper, FIXED_CLOCK);
        pendingOnlyInbox.record(new CompletionNotice(
            "p-10", "c-10", "codex", "s-pend", "req-10", sixtyKb, "srv",
            "COMPLETED", 0, true, "2026-12-02T02:59:00Z", null
        ));
        assertThat(java.nio.file.Files.size(budgetPendingFile)).isLessThanOrEqualTo(CompletionInbox.MAX_INBOX_BYTES);
        List<CompletionNotice> keptPending = pendingOnlyInbox.listPending("codex", "s-pend");
        assertThat(keptPending).extracting(CompletionNotice::receipt).contains("p-10").doesNotContain("p-0");

        // Single oversized entry > MAX_INBOX_BYTES (but < MAX_READ_BYTES) is never pruned away (retained.size() > 1 floor)
        Path singleGiantFile = tempDir.resolve("single-giant.jsonl");
        String giantPayload = "g".repeat(CompletionInbox.MAX_INBOX_BYTES + 4_096);
        CompletionNotice giant = new CompletionNotice(
            "giant-0", "c-g", "codex", "s-giant", "req-g", giantPayload, "srv",
            "COMPLETED", 0, true, "2026-12-02T02:59:00Z", null
        );
        java.nio.file.Files.writeString(singleGiantFile, mapper.writeValueAsString(giant) + "\n");
        CompletionInbox giantInbox = new CompletionInbox(singleGiantFile, mapper, FIXED_CLOCK);
        CompletionNotice updatedGiant = new CompletionNotice(
            "giant-0", "c-g2", "codex", "s-giant", "req-g", giantPayload, "srv",
            "COMPLETED", 0, true, "2026-12-02T02:59:30Z", null
        );
        giantInbox.record(updatedGiant);
        assertThat(giantInbox.listPending("codex", "s-giant")).containsExactly(updatedGiant);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3925")
    @Test
    @DisplayName("Rejects inbox exceeding MAX_READ_LINES and fails closed with UncheckedIOException when append fails")
    void rejectsExcessiveLineCountAndReadOnlyAppendFailure(@TempDir Path tempDir) throws Exception {
        JsonMapper mapper = new JsonMapper();
        Path manyLinesFile = tempDir.resolve("many-lines.jsonl");
        String singleLine = mapper.writeValueAsString(new CompletionNotice(
            "r", "c", "codex", "s", "q", null, null, "OK", 0, true, "2026-12-02T03:00:00Z", null
        )) + "\n";
        StringBuilder sb = new StringBuilder(singleLine.length() * (CompletionInbox.MAX_READ_LINES + 1));
        sb.repeat(singleLine, CompletionInbox.MAX_READ_LINES + 1);
        assertThat(sb.length()).isLessThan(CompletionInbox.MAX_READ_BYTES);
        java.nio.file.Files.writeString(manyLinesFile, sb.toString());

        CompletionInbox manyLinesInbox = new CompletionInbox(manyLinesFile, mapper, FIXED_CLOCK);
        assertThatThrownBy(() -> manyLinesInbox.listPending(null, null))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("maximum allowed line count");

        // Read-only inbox file causes appendLine to wrap IOException in UncheckedIOException
        Path roInboxFile = tempDir.resolve("ro-inbox.jsonl");
        CompletionInbox roInbox = new CompletionInbox(roInboxFile, mapper, FIXED_CLOCK);
        roInbox.record(new CompletionNotice(
            "ro-1", "c-1", "codex", "s-ro", "req-1", null, null, "COMPLETED", 0, true, "2026-12-02T03:00:00Z", null
        ));
        java.nio.file.attribute.PosixFileAttributeView posix = java.nio.file.Files.getFileAttributeView(
            roInboxFile, java.nio.file.attribute.PosixFileAttributeView.class, java.nio.file.LinkOption.NOFOLLOW_LINKS
        );
        java.nio.file.attribute.DosFileAttributeView dos = java.nio.file.Files.getFileAttributeView(
            roInboxFile, java.nio.file.attribute.DosFileAttributeView.class, java.nio.file.LinkOption.NOFOLLOW_LINKS
        );
        try {
            if (posix != null) {
                posix.setPermissions(java.util.EnumSet.of(java.nio.file.attribute.PosixFilePermission.OWNER_READ));
            } else if (dos != null) {
                dos.setReadOnly(true);
            }
            assertThatThrownBy(() -> roInbox.record(new CompletionNotice(
                "ro-2", "c-2", "codex", "s-ro", "req-2", null, null, "COMPLETED", 0, true, "2026-12-02T03:00:01Z", null
            )))
                .isInstanceOf(java.io.UncheckedIOException.class)
                .hasMessageContaining("Failed appending to completion inbox");
        } finally {
            if (posix != null) {
                posix.setPermissions(java.util.EnumSet.of(
                    java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                    java.nio.file.attribute.PosixFilePermission.OWNER_WRITE
                ));
            } else if (dos != null) {
                dos.setReadOnly(false);
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3926")
    @Test
    @DisplayName("Steady-state realistic notice writes, acks, and duplicate records preserve append-only fast path without per-write compaction thrashing")
    void steadyStateRealisticWorkloadAvoidsCompactionThrashing(@TempDir Path tempDir) throws Exception {
        Path inboxFile = tempDir.resolve("steady-state.jsonl");
        CompletionInbox inbox = new CompletionInbox(
            inboxFile, new JsonMapper(), FIXED_CLOCK,
            new io.github.jaeseongs95.opermand.client.fs.SafeFilesystem(), System::nanoTime,
            CompletionInbox.MAX_ENTRIES, CompletionInbox.COMPACT_RETAIN_ENTRIES,
            CompletionInbox.COMPACT_AFTER_APPENDS, CompletionInbox.COMPACT_RETAIN_BYTES,
            CompletionInbox.COMPACT_TRIGGER_BYTES, false
        );
        String realisticOpKey = "opermand-production-operation-key-0123456789abcdef";
        String realisticReqId = "a".repeat(48);
        String realisticSession = "11111111-2222-4333-8444-555555555555";

        // Phase 1: reach steady state (~448 realistic ~410B notices)
        for (int i = 0; i < 450; i++) {
            inbox.record(new CompletionNotice(
                "rcpt-steady-" + String.format("%04d", i),
                "claim-steady-" + String.format("%04d", i),
                "claude-code",
                realisticSession,
                realisticReqId,
                realisticOpKey + "-" + i,
                "prod-cluster-alpha",
                "COMPLETED",
                0,
                true,
                "2026-12-02T02:59:00Z",
                null
            ));
        }

        // Phase 2: 550 steady-state record() calls must compact at most once per COMPACT_AFTER_APPENDS (never 550/550)
        int compactionsBeforeRecords = inbox.compactionCount();
        for (int i = 450; i < 1_000; i++) {
            inbox.record(new CompletionNotice(
                "rcpt-steady-" + String.format("%04d", i),
                "claim-steady-" + String.format("%04d", i),
                "claude-code",
                realisticSession,
                realisticReqId,
                realisticOpKey + "-" + i,
                "prod-cluster-alpha",
                "COMPLETED",
                0,
                true,
                "2026-12-02T02:59:30Z",
                null
            ));
        }
        int steadyRecordCompactions = inbox.compactionCount() - compactionsBeforeRecords;
        assertThat(steadyRecordCompactions).isLessThanOrEqualTo((550 / CompletionInbox.COMPACT_AFTER_APPENDS) + 1);

        // Phase 3: 50 steady-state ack() calls must NOT compact on every ack
        int compactionsBeforeAcks = inbox.compactionCount();
        for (int i = 950; i < 1_000; i++) {
            inbox.ack(
                "claude-code",
                realisticSession,
                "rcpt-steady-" + String.format("%04d", i),
                "claim-steady-" + String.format("%04d", i)
            );
        }
        int steadyAckCompactions = inbox.compactionCount() - compactionsBeforeAcks;
        assertThat(steadyAckCompactions).isLessThanOrEqualTo(2);

        // Phase 4: 10 duplicate record() calls at steady state must NOT trigger per-write compaction
        int compactionsBeforeDups = inbox.compactionCount();
        CompletionNotice dup = new CompletionNotice(
            "rcpt-steady-0999",
            "claim-steady-0999",
            "claude-code",
            realisticSession,
            realisticReqId,
            realisticOpKey + "-999",
            "prod-cluster-alpha",
            "COMPLETED",
            0,
            true,
            "2026-12-02T02:59:55Z",
            null
        );
        for (int i = 0; i < 10; i++) {
            inbox.record(dup);
        }
        int steadyDupCompactions = inbox.compactionCount() - compactionsBeforeDups;
        assertThat(steadyDupCompactions).isLessThanOrEqualTo(1);
        assertThat(java.nio.file.Files.size(inboxFile)).isLessThanOrEqualTo(CompletionInbox.MAX_INBOX_BYTES);
    }
}
