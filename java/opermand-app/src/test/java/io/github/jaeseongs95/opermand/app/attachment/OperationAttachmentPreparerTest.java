package io.github.jaeseongs95.opermand.app.attachment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.domain.attachment.AttachmentId;
import io.github.jaeseongs95.opermand.domain.attachment.AttachmentRole;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.operation.CommandInput;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class OperationAttachmentPreparerTest {

    private static final Sha256Digester DIGESTER = new Sha256Digester();
    private static final Instant NOW = Instant.parse("2026-11-17T00:00:00Z");

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3951")
    @Test
    @DisplayName("prepareInput cleans up already-prepared files on failure and records cleanup failure as suppressed")
    void prepareInputCleansUpPartialFilesAndRecordsSuppressedFailure() {
        AttachmentStore store = mock(AttachmentStore.class);
        OperationAttachmentPreparer preparer = new OperationAttachmentPreparer(store, JsonMapper.builder().build());

        AttachmentId firstId = new AttachmentId("1".repeat(48));
        PreparedAttachment first = new PreparedAttachment(
            new AttachmentMetadata(firstId, AttachmentRole.COMMAND_TEXT, 4L, DIGESTER.digestUtf8("echo"), NOW));
        when(store.prepare(eq(AttachmentRole.COMMAND_TEXT), any())).thenReturn(first);
        RuntimeException primary = new IllegalStateException("cipher failure");
        when(store.prepare(eq(AttachmentRole.CALLER_CONTEXT), any())).thenThrow(primary);
        RuntimeException cleanupFail = new IllegalStateException("unlink failed");
        doThrow(cleanupFail).when(store).discardPrepared(firstId);

        CommandInput input = new CommandInput(new CommandText("echo"), new Utf8Text("caller"), new Utf8Text("display"));
        assertThatThrownBy(() -> preparer.prepareInput(input))
            .isSameAs(primary)
            .satisfies(ex -> assertThat(ex.getSuppressed()).containsExactly(cleanupFail));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3952")
    @Test
    @DisplayName("discard handles null store, null or empty prepared set, and swallows store discard errors")
    void discardHandlesEdgeCasesAndSwallowsErrors() {
        OperationAttachmentPreparer.none().discard(PreparedOperationAttachments.empty());

        AttachmentStore store = mock(AttachmentStore.class);
        OperationAttachmentPreparer preparer = new OperationAttachmentPreparer(store, JsonMapper.builder().build());
        preparer.discard(null);
        preparer.discard(PreparedOperationAttachments.empty());

        AttachmentId id = new AttachmentId("2".repeat(48));
        PreparedAttachment prepared = new PreparedAttachment(
            new AttachmentMetadata(id, AttachmentRole.RESULT_TEXTS, 2L, DIGESTER.digestUtf8("[]"), NOW));
        doThrow(new IllegalStateException("io failure")).when(store).discardPrepared(id);

        preparer.discard(PreparedOperationAttachments.of(Map.of(AttachmentRole.RESULT_TEXTS, prepared)));
        verify(store).discardPrepared(id);
    }
}
