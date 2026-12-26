package io.github.jaeseongs95.opermand.store.artifact;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ReadableByteChannel;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactPayloadStore;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRecord;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRegistry;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactState;
import io.github.jaeseongs95.opermand.app.artifact.ChunkDigest;
import io.github.jaeseongs95.opermand.app.artifact.ConsumeState;
import io.github.jaeseongs95.opermand.app.artifact.ContentDigest;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactProvenance;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactSubmission;
import io.github.jaeseongs95.opermand.app.artifact.QuarantineNotice;
import io.github.jaeseongs95.opermand.app.storage.PayloadRead;
import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.store.artifact.ArtifactStoreCorruptedException.Reason;
import io.github.jaeseongs95.opermand.store.attachment.CorruptedEncryptedPayloadException;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Unit tests for error classification and defensive branches in {@link ArtifactStartupCheck}.
 */
@VeridgerKind("UNIT")
class ArtifactStartupCheckEdgeTest {

    private static final ArtifactId ID = new ArtifactId("a".repeat(48));
    private final ArtifactFixtures fixtures = new ArtifactFixtures();
    private final Sha256Digester digester = new Sha256Digester();

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4129")
    @Test
    @DisplayName("Handles CONSUMED rows and CONSUMING rows without Consuming state safely during reconciliation")
    void handlesConsumedAndNonConsumingStateRows() {
        ArtifactRegistry registry = Mockito.mock(ArtifactRegistry.class);
        ArtifactPayloadStore payloads = Mockito.mock(ArtifactPayloadStore.class);
        QuarantineNotice notice = Mockito.mock(QuarantineNotice.class);

        ArtifactRecord consumed = record(ArtifactState.CONSUMED, 0L, new ConsumeState.NotConsumed());
        ArtifactRecord oddConsuming = record(ArtifactState.CONSUMING, 0L, new ConsumeState.NotConsumed());
        Mockito.when(payloads.stored()).thenReturn(Set.of());
        Mockito.when(registry.holding()).thenReturn(List.of(consumed, oddConsuming));

        ArtifactReconciliation result = new ArtifactStartupCheck(registry, payloads, digester, notice).reconcile();
        assertThat(result.deleted()).isEmpty();
        assertThat(result.finishedConsumptions()).isEmpty();
        Mockito.verify(registry).reconcileBudget();
        Mockito.verify(notice).log();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4130")
    @Test
    @DisplayName("Classifies length(), open(), and channel read failures into ArtifactStoreCorruptedException or rethrows non-corruption refusals")
    void classifiesLengthOpenAndReadErrors() throws IOException {
        ArtifactRegistry registry = Mockito.mock(ArtifactRegistry.class);
        ArtifactPayloadStore payloads = Mockito.mock(ArtifactPayloadStore.class);
        QuarantineNotice notice = Mockito.mock(QuarantineNotice.class);
        ArtifactRecord staged = record(ArtifactState.STAGING, 4L, new ConsumeState.NotConsumed());
        byte[] expectedBytes = {1, 2, 3, 4};

        Mockito.when(payloads.stored()).thenReturn(Set.of(ID));
        Mockito.when(registry.holding()).thenReturn(List.of(staged));
        Mockito.when(registry.chunks(ID)).thenReturn(List.of(new ChunkDigest(4, digester.digest(expectedBytes))));

        ArtifactStartupCheck check = new ArtifactStartupCheck(registry, payloads, digester, notice);

        // 1. length() fails with CorruptedEncryptedPayloadException on a non-FileArtifactPayloadStore -> CHUNK_MISMATCH
        CorruptedEncryptedPayloadException corrupted = new CorruptedEncryptedPayloadException(
                CorruptedEncryptedPayloadException.Reason.AUTH_FAILED, "bad tag");
        Mockito.when(payloads.length(ID)).thenThrow(new RequestRefusedException(ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR, corrupted));
        assertCorrupted(check, Reason.CHUNK_MISMATCH);

        // 2. length() fails with plain RequestRefusedException -> rethrown unchanged
        RequestRefusedException plainRefusal = new RequestRefusedException(ArtifactErrorCode.ARTIFACT_BUSY);
        Mockito.reset(payloads);
        Mockito.when(payloads.stored()).thenReturn(Set.of(ID));
        Mockito.when(payloads.length(ID)).thenThrow(plainRefusal);
        assertThatThrownBy(check::reconcile).isSameAs(plainRefusal);

        // 3. open() fails with CorruptedEncryptedPayloadException -> CHUNK_MISMATCH
        Mockito.reset(payloads);
        Mockito.when(payloads.stored()).thenReturn(Set.of(ID));
        Mockito.when(payloads.length(ID)).thenReturn(4L);
        try (PayloadRead ignored = Mockito.doThrow(new RequestRefusedException(ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR, corrupted)).when(payloads).open(ID)) {
            assertThat(ignored).isNull();
        }
        assertCorrupted(check, Reason.CHUNK_MISMATCH);

        // 4. open() fails with plain RequestRefusedException -> rethrown unchanged
        try (PayloadRead ignored = Mockito.doThrow(plainRefusal).when(payloads).open(ID)) {
            assertThat(ignored).isNull();
        }
        assertThatThrownBy(check::reconcile).isSameAs(plainRefusal);

        // 5. channel reaches EOF early before chunk size -> PAYLOAD_SHORTER
        try (PayloadRead ignored = Mockito.doReturn(new PayloadRead(Channels.newChannel(new ByteArrayInputStream(new byte[] {1, 2})), 4L)).when(payloads).open(ID)) {
            assertThat(ignored).isNull();
        }
        assertCorrupted(check, Reason.PAYLOAD_SHORTER);

        // 6. channel returns wrong bytes for chunk digest -> CHUNK_MISMATCH
        try (PayloadRead ignored = Mockito.doReturn(new PayloadRead(Channels.newChannel(new ByteArrayInputStream(new byte[] {9, 9, 9, 9})), 4L)).when(payloads).open(ID)) {
            assertThat(ignored).isNull();
        }
        assertCorrupted(check, Reason.CHUNK_MISMATCH);

        // 7. channel read throws IOException with CorruptedEncryptedPayloadException cause -> CHUNK_MISMATCH
        try (PayloadRead ignored = Mockito.doReturn(new PayloadRead(failingChannel(new IOException("gcm fail", corrupted)), 4L)).when(payloads).open(ID)) {
            assertThat(ignored).isNull();
        }
        assertCorrupted(check, Reason.CHUNK_MISMATCH);

        // 8. channel read throws plain IOException -> PAYLOAD_UNREADABLE
        try (PayloadRead ignored = Mockito.doReturn(new PayloadRead(failingChannel(new IOException("disk read error")), 4L)).when(payloads).open(ID)) {
            assertThat(ignored).isNull();
        }
        assertCorrupted(check, Reason.PAYLOAD_UNREADABLE);
    }

    private ArtifactRecord record(ArtifactState state, long receivedBytes, ConsumeState consumption) {
        return new ArtifactRecord(ID, fixtures.upload(16), state, receivedBytes, receivedBytes > 0 ? 1 : 0,
                new ContentDigest.Pending(), new ArtifactSubmission.NotSubmitted(), new ArtifactProvenance.NoProvenance(),
                consumption, 0L, fixtures.at(), fixtures.at().plusSeconds(600));
    }

    private ReadableByteChannel failingChannel(IOException failure) {
        return new ReadableByteChannel() {
            private boolean open = true;
            @Override public int read(ByteBuffer dst) throws IOException { throw failure; }
            @Override public boolean isOpen() { return open; }
            @Override public void close() { open = false; }
        };
    }

    private void assertCorrupted(ArtifactStartupCheck check, Reason expected) {
        assertThatThrownBy(check::reconcile).isInstanceOfSatisfying(ArtifactStoreCorruptedException.class, e -> {
            assertThat(e.artifactId()).isEqualTo(ID);
            assertThat(e.reason()).isEqualTo(expected);
        });
    }
}
