package io.github.jaeseongs95.opermand.app.artifact;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ReadableByteChannel;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.app.remote.SinkResult;
import io.github.jaeseongs95.opermand.app.storage.DiskSpace;
import io.github.jaeseongs95.opermand.app.storage.PayloadRead;
import io.github.jaeseongs95.opermand.app.storage.PayloadWrite;
import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.file.FileName;
import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.operation.Elevation;
import io.github.jaeseongs95.opermand.domain.operation.OverwriteMode;
import io.github.jaeseongs95.opermand.domain.operation.UploadProtocol;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class ArtifactImporterAndSinkTest {

    private static final Instant NOW = Instant.parse("2026-11-17T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Sha256Digester DIGESTER = new Sha256Digester();
    private static final ArtifactId ART_ID = new ArtifactId("a".repeat(48));

    private ArtifactRegistry registry;
    private ArtifactPayloadStore payloads;
    private ArtifactImporter importer;

    @BeforeEach
    void setUp() {
        registry = mock(ArtifactRegistry.class);
        payloads = mock(ArtifactPayloadStore.class);
        when(payloads.usable()).thenReturn(new DiskSpace(1024L * 1024L * 1024L));
        when(payloads.append(eq(ART_ID), anyLong(), any())).thenReturn(new PayloadWrite(1L));
        importer = new ArtifactImporter(registry, payloads, DIGESTER, CLOCK);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3944")
    @Test
    @DisplayName("ArtifactImporter covers IO failure, size/local failure mapping, digest verification, runtime discard, and discard error logging")
    void artifactImporterCoversFailureAndDiscardPaths() {
        byte[] data = "hello".getBytes(StandardCharsets.UTF_8);
        Digest digest = DIGESTER.digest(data);
        ArtifactSpec spec = new ArtifactSpec(ArtifactDirection.UPLOAD, new FileName("a.txt"), data.length,
            new ArtifactOrigin.Transfer(), new ArtifactDestination.Unassigned(), OverwriteMode.REPLACE, Elevation.NONE,
            UploadProtocol.MCP_JSON_V1, ArtifactRetention.RELEASABLE, Duration.ofMinutes(15));
        when(registry.reserve(eq(spec), eq(NOW), any())).thenReturn(new ArtifactReservation.Reserved(ART_ID));

        // 1. Source channel throws IOException -> SOURCE_FAILED
        try (ReadableByteChannel broken = new ReadableByteChannel() {
            @Override
            public int read(ByteBuffer dst) throws IOException {
                throw new IOException("broken stream");
            }

            @Override
            public boolean isOpen() {
                return true;
            }

            @Override
            public void close() {
            }
        }) {
            assertThat(importer.importStream(spec, () -> new PayloadRead(broken, data.length)))
                .isEqualTo(new ImportResult.Failed(ImportResult.Reason.SOURCE_FAILED));
        } catch (IOException e) {
            throw new AssertionError(e);
        }

        // 2. Sink fails with non-size error -> LOCAL_IO_FAILED
        doThrow(new RequestRefusedException(ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR)).when(payloads).append(eq(ART_ID), anyLong(), any());
        assertThat(importer.importStream(spec, () -> new PayloadRead(Channels.newChannel(new ByteArrayInputStream(data)), data.length)))
            .isEqualTo(new ImportResult.Failed(ImportResult.Reason.LOCAL_IO_FAILED));

        // 3. Sink fails with ARTIFACT_SEQUENCE_OR_SIZE -> SIZE_MISMATCH; also discard failure is swallowed
        org.mockito.Mockito.clearInvocations(payloads, registry);
        org.mockito.Mockito.doReturn(new PayloadWrite(data.length)).when(payloads).append(eq(ART_ID), anyLong(), any());
        doThrow(new RequestRefusedException(ArtifactErrorCode.ARTIFACT_SEQUENCE_OR_SIZE)).when(registry).append(eq(ART_ID), anyInt(), any());
        doThrow(new IllegalStateException("discard error")).when(registry).beginDelete(ART_ID);
        assertThat(importer.importStream(spec, () -> new PayloadRead(Channels.newChannel(new ByteArrayInputStream(data)), data.length)))
            .isEqualTo(new ImportResult.Failed(ImportResult.Reason.SIZE_MISMATCH));
        verify(registry).beginDelete(ART_ID);
        verify(payloads, org.mockito.Mockito.never()).delete(ART_ID);

        // 4. markReady throws RuntimeException -> discards and rethrows
        org.mockito.Mockito.doReturn(mock(ArtifactRecord.class)).when(registry).append(eq(ART_ID), anyInt(), any());
        org.mockito.Mockito.doReturn(mock(ArtifactRecord.class)).when(registry).beginDelete(ART_ID);
        doThrow(new IllegalStateException("commit error")).when(registry).markReady(ART_ID, digest);
        assertThatThrownBy(() -> importer.importStream(spec, () -> new PayloadRead(Channels.newChannel(new ByteArrayInputStream(data)), data.length), digest))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("commit error");
        verify(payloads, org.mockito.Mockito.atLeastOnce()).delete(ART_ID);

        // 5. Source channel returning 0 bytes without EOF -> SOURCE_FAILED (no spin or empty chunk append)
        assertThat(importer.importStream(spec, () -> new PayloadRead(new ReadableByteChannel() {
            @Override
            public int read(ByteBuffer dst) {
                return 0;
            }

            @Override
            public boolean isOpen() {
                return true;
            }

            @Override
            public void close() {
            }
        }, data.length)))
            .isEqualTo(new ImportResult.Failed(ImportResult.Reason.SOURCE_FAILED));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3945")
    @Test
    @DisplayName("ArtifactSink handles declared factory, duplicate expect, expect runtime error, sticky failure state, and multi-chunk splitting")
    void artifactSinkCoversExpectFailureAndChunkSplitting() {
        org.mockito.Mockito.clearInvocations(payloads, registry);
        ArtifactSink declared = ArtifactSink.declared(ART_ID, payloads, registry, DIGESTER);
        byte[] oversized = new byte[ChunkDigest.MAX_CHUNK_BYTES + 10];
        assertThat(declared.append(oversized)).isInstanceOf(SinkResult.Accepted.class);
        assertThat(declared.writtenBytes()).isEqualTo(oversized.length);
        org.mockito.ArgumentCaptor<Long> offsetCaptor = org.mockito.ArgumentCaptor.forClass(Long.class);
        org.mockito.ArgumentCaptor<byte[]> bytesCaptor = org.mockito.ArgumentCaptor.forClass(byte[].class);
        verify(payloads, org.mockito.Mockito.times(2)).append(eq(ART_ID), offsetCaptor.capture(), bytesCaptor.capture());
        assertThat(offsetCaptor.getAllValues()).containsExactly(0L, (long) ChunkDigest.MAX_CHUNK_BYTES);
        assertThat(bytesCaptor.getAllValues()).extracting(b -> b.length).containsExactly(ChunkDigest.MAX_CHUNK_BYTES, 10);
        org.mockito.ArgumentCaptor<Integer> seqCaptor = org.mockito.ArgumentCaptor.forClass(Integer.class);
        org.mockito.ArgumentCaptor<ChunkDigest> chunkCaptor = org.mockito.ArgumentCaptor.forClass(ChunkDigest.class);
        verify(registry, org.mockito.Mockito.times(2)).append(eq(ART_ID), seqCaptor.capture(), chunkCaptor.capture());
        assertThat(seqCaptor.getAllValues()).containsExactly(0, 1);
        assertThat(chunkCaptor.getAllValues()).extracting(ChunkDigest::sizeBytes).containsExactly(ChunkDigest.MAX_CHUNK_BYTES, 10);

        ArtifactSink sink = new ArtifactSink(ART_ID, payloads, registry, DIGESTER);
        when(registry.sizeDownload(eq(ART_ID), eq(10L), any())).thenReturn(new ArtifactReservation.Reserved(ART_ID));
        assertThat(sink.expect(10L)).isInstanceOf(SinkResult.Accepted.class);

        // Second expect fails and becomes sticky for both expect() and append()
        SinkResult secondExpect = sink.expect(10L);
        assertThat(secondExpect).isInstanceOfSatisfying(SinkResult.Failed.class,
            f -> assertThat(f.cause()).isInstanceOf(IllegalStateException.class).hasMessageContaining("announced twice"));
        assertThat(sink.expect(10L)).isSameAs(secondExpect);
        assertThat(sink.append(new byte[] {1})).isSameAs(secondExpect);

        // Runtime exception in expect() is captured as Failed
        ArtifactSink errSink = new ArtifactSink(ART_ID, payloads, registry, DIGESTER);
        when(registry.sizeDownload(eq(ART_ID), eq(5L), any())).thenThrow(new IllegalStateException("db down"));
        assertThat(errSink.expect(5L)).isInstanceOfSatisfying(SinkResult.Failed.class,
            f -> assertThat(f.cause()).isInstanceOf(IllegalStateException.class).hasMessage("db down"));
    }
}
