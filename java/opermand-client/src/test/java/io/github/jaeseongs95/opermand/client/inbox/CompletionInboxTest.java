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
        assertThatThrownBy(() -> CompletionInbox.validateSafePath(Path.of("\\\\server\\share\\inbox.jsonl")))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CompletionInbox.validateSafePath(Path.of("a/../b/inbox.jsonl")))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CompletionInbox.validateSafePath(Path.of("inbox/CON/state.jsonl")))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
