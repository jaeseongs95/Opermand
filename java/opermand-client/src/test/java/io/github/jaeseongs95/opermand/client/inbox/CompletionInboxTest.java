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

class CompletionInboxTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-02T03:00:00Z"), ZoneOffset.UTC);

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

    @Test
    @DisplayName("waitForPending returns newly written notice when notified while waiting")
    void waitForPendingObservesNewNotice(@TempDir Path tempDir) {
        Path inboxFile = tempDir.resolve("watch-inbox.jsonl");
        CompletionInbox inbox = new CompletionInbox(inboxFile, new JsonMapper(), Clock.systemUTC());
        CompletionInbox writerInbox = new CompletionInbox(inboxFile, new JsonMapper(), Clock.systemUTC());

        CompletableFuture.runAsync(() -> writerInbox.record(new CompletionNotice(
            "rcpt-async", "claim-async", "claude-code", "sess-wait", "req-wait", "", "", "COMPLETED", 0, true, "2026-12-02T03:00:00Z", null
        )), CompletableFuture.delayedExecutor(80, TimeUnit.MILLISECONDS));

        List<CompletionNotice> arrived = inbox.waitForPending("claude-code", "sess-wait", 3_000L);
        assertThat(arrived).extracting(CompletionNotice::receipt).containsExactly("rcpt-async");
    }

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

        // Blank lines in JSONL are skipped and ack is idempotent when already acknowledged
        java.nio.file.Files.writeString(inboxFile, java.nio.file.Files.readString(inboxFile) + "\n   \n");
        CompletionNotice firstAck = inbox.ack("codex", "s-1", "r-dup", "c-2");
        CompletionNotice repeatAck = inbox.ack("codex", "s-1", "r-dup", "c-2");
        assertThat(repeatAck).isEqualTo(firstAck);

        // Blank ack parameters rejected
        assertThatThrownBy(() -> inbox.ack("", "s-1", "r-dup", "c-2"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> inbox.ack("codex", " ", "r-dup", "c-2"))
            .isInstanceOf(IllegalArgumentException.class);

        // Corrupt JSONL raises IllegalStateException
        java.nio.file.Files.writeString(inboxFile, "{broken-json\n");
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

        Path throughJunction = junction.resolve("sub").resolve("inbox.jsonl");
        assertThatThrownBy(() -> CompletionInbox.validateSafePath(throughJunction))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Symbolic link or reparse point");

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
        assertThat(aclView.getAcl().get(0).principal()).isEqualTo(aclView.getOwner());
    }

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

    @Test
    @DisplayName("Covers wildcard listPending filters, null/blank ACK validation, immediate/interrupted waitForPending, and reserved path prefixes")
    void coversFiltersAckValidationAndWaitBoundaries(@TempDir Path tempDir) throws Exception {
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
            Thread.interrupted();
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

    @Test
    @DisplayName("Enforces bounded retention and file size across 1,100+ writes, prunes expired ACKs, and rejects oversized files")
    void boundsGrowthPrunesExpiredAcksAndRejectsOversizedReads(@TempDir Path tempDir) throws Exception {
        Path inboxFile = tempDir.resolve("bounded-inbox.jsonl");
        CompletionInbox inbox = new CompletionInbox(inboxFile, new JsonMapper(), FIXED_CLOCK);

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
}
