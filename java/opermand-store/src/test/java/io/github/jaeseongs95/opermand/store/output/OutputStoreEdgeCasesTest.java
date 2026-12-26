package io.github.jaeseongs95.opermand.store.output;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import io.github.jaeseongs95.opermand.app.output.FormatSpan;
import io.github.jaeseongs95.opermand.app.output.OutputBinding;
import io.github.jaeseongs95.opermand.app.output.OutputFormat;
import io.github.jaeseongs95.opermand.app.output.OutputFormats;
import io.github.jaeseongs95.opermand.app.output.OutputId;
import io.github.jaeseongs95.opermand.app.output.OutputLookup;
import io.github.jaeseongs95.opermand.app.output.OutputManifest;
import io.github.jaeseongs95.opermand.app.output.OutputManifestStore;
import io.github.jaeseongs95.opermand.app.output.OutputPayloadStore;
import io.github.jaeseongs95.opermand.app.output.OutputState;
import io.github.jaeseongs95.opermand.app.output.OutputTarget;
import io.github.jaeseongs95.opermand.app.output.RetainedBytes;
import io.github.jaeseongs95.opermand.app.output.StreamFrame;
import io.github.jaeseongs95.opermand.app.output.StreamInfo;
import io.github.jaeseongs95.opermand.app.output.StreamKind;
import io.github.jaeseongs95.opermand.app.storage.PayloadRead;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.app.storage.UnsafeStorageException;
import io.github.jaeseongs95.opermand.domain.error.ExecutionErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.store.StorageRoots;
import io.github.jaeseongs95.opermand.store.TestStorage;
import io.github.jaeseongs95.opermand.store.attachment.AttachmentKeyring;
import io.github.jaeseongs95.opermand.store.attachment.ChunkedAeadCodec;
import io.github.jaeseongs95.opermand.store.attachment.CorruptedEncryptedPayloadException;
import io.github.jaeseongs95.opermand.store.output.OutputFiles.PayloadKind;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Behavioral and error-path tests for {@link OutputMapper}, {@link OutputLimits}, {@link OutputStartupCheck},
 * {@link OutputFiles}, and {@link FileOutputPayloadStore}.
 */
@VeridgerKind("UNIT")
class OutputStoreEdgeCasesTest {

    private static final Instant T0 = Instant.parse("2026-12-01T00:00:00Z");
    private static final OutputId OUT_ID = new OutputId("a".repeat(48));
    private static final OperationId OP_ID = new OperationId("b".repeat(48));
    private static final String HEX = "0".repeat(64);
    private final Sha256Digester digester = new Sha256Digester();

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4150")
    @Test
    @DisplayName("OutputLimits validates positive ttl, positive counts/sizes, non-negative margin, budget floor, and overflow saturation")
    void outputLimitsValidatesAllBounds() {
        assertThatThrownBy(() -> new OutputLimits(Duration.ZERO, 1024L, 2048L, 10, 0L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OutputLimits(Duration.ofSeconds(-1), 1024L, 2048L, 10, 0L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OutputLimits(Duration.ofMinutes(1), 0L, 2048L, 10, 0L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OutputLimits(Duration.ofMinutes(1), 1024L, 2048L, 0, 0L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OutputLimits(Duration.ofMinutes(1), 1024L, 2048L, 10, -1L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OutputLimits(Duration.ofMinutes(1), 2048L, 1024L, 10, 0L)).isInstanceOf(IllegalArgumentException.class);

        OutputLimits saturating = new OutputLimits(Duration.ofMinutes(1), Long.MAX_VALUE - 5, Long.MAX_VALUE, 1, 100L);
        assertThat(saturating.diskRequiredBytes()).isEqualTo(Long.MAX_VALUE);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4151")
    @Test
    @DisplayName("OutputMapper handles NoStream reset, missing format renderings, half-bound targets, and missing stream columns")
    void outputMapperValidatesCorruptedRowsAndMissingFormats() {
        OutputMapper mapper = new OutputMapper();
        CommandOutputRow base = new CommandOutputRow(OUT_ID.value(), OP_ID.value(), null, null, OutputState.PENDING,
                T0.plusSeconds(60), null, 100L, StreamState.OPEN, 50L, null, null, null, null, null, 1L);

        CommandOutputRow cleared = mapper.withStream(base, new StreamInfo.NoStream());
        assertThat(cleared.streamState()).isEqualTo(StreamState.NONE);
        assertThat(cleared.streamBytes()).isNull();

        // Missing TEXT format in OutputFormats
        FormatSpan onlyJson = new FormatSpan(0L, 2L, digester.digest("{}".getBytes(StandardCharsets.UTF_8)),
                List.of(digester.digest("{}".getBytes(StandardCharsets.UTF_8))));
        OutputFormats incomplete = new OutputFormats(Map.of(OutputFormat.JSON, onlyJson));
        assertThatThrownBy(() -> mapper.formatRows(OUT_ID, incomplete)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> mapper.pageRows(OUT_ID, incomplete)).isInstanceOf(IllegalArgumentException.class);

        // Half-bound targets
        CommandOutputRow onlyTargetId = new CommandOutputRow(OUT_ID.value(), OP_ID.value(), "target-1", null, OutputState.PENDING,
                T0.plusSeconds(60), null, 100L, StreamState.NONE, null, null, null, null, null, null, 1L);
        CommandOutputRow onlyTargetRev = new CommandOutputRow(OUT_ID.value(), OP_ID.value(), null, HEX, OutputState.PENDING,
                T0.plusSeconds(60), null, 100L, StreamState.NONE, null, null, null, null, null, null, 1L);
        assertThatThrownBy(() -> mapper.toManifest(onlyTargetId, List.of(), List.of())).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> mapper.toManifest(onlyTargetRev, List.of(), List.of())).isInstanceOf(IllegalStateException.class);

        // Missing stream columns for OPEN and COMPLETE states
        CommandOutputRow openNoBytes = new CommandOutputRow(OUT_ID.value(), OP_ID.value(), null, null, OutputState.PENDING,
                T0.plusSeconds(60), null, 100L, StreamState.OPEN, null, null, null, null, null, null, 1L);
        assertThatThrownBy(() -> mapper.toManifest(openNoBytes, List.of(), List.of())).isInstanceOf(IllegalStateException.class);

        CommandOutputRow completeNoSha = new CommandOutputRow(OUT_ID.value(), OP_ID.value(), null, null, OutputState.PENDING,
                T0.plusSeconds(60), null, 100L, StreamState.COMPLETE, 10L, 10L, null, 5L, 5L, StreamInfo.Truncation.COMPLETE, 1L);
        assertThatThrownBy(() -> mapper.toManifest(completeNoSha, List.of(), List.of())).isInstanceOf(IllegalStateException.class);

        CommandOutputRow completeNoTrunc = new CommandOutputRow(OUT_ID.value(), OP_ID.value(), null, null, OutputState.PENDING,
                T0.plusSeconds(60), null, 100L, StreamState.COMPLETE, 10L, 10L, HEX, 5L, 5L, null, 1L);
        assertThatThrownBy(() -> mapper.toManifest(completeNoTrunc, List.of(), List.of())).isInstanceOf(IllegalStateException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4152")
    @Test
    @DisplayName("OutputStartupCheck logs and skips per-output failures across quarantine, measure, markUnavailable, and reap")
    void outputStartupCheckContinuesPastPerOutputRefusals() {
        OutputManifestStore manifests = Mockito.mock(OutputManifestStore.class);
        OutputPayloadStore payloads = Mockito.mock(OutputPayloadStore.class);
        OutputId orphanId = new OutputId("c".repeat(48));
        OutputId expiredId = new OutputId("d".repeat(48));
        OutputManifest pending = new OutputManifest(OUT_ID, new OutputBinding(OP_ID, new OutputTarget.Unbound()), OutputState.PENDING,
                T0.plusSeconds(60), 100L, 0L, new OutputFormats(Map.of()), new StreamInfo.NoStream(), 1L);
        OutputManifest expired = new OutputManifest(expiredId, new OutputBinding(OP_ID, new OutputTarget.Unbound()), OutputState.READY,
                T0.minusSeconds(10), 100L, 100L, new OutputFormats(Map.of()), new StreamInfo.NoStream(), 2L);

        Mockito.when(payloads.stored()).thenReturn(Set.of(orphanId));
        Mockito.when(manifests.find(orphanId, T0)).thenReturn(new OutputLookup.Missing());
        Mockito.doThrow(new RequestRefusedException(ExecutionErrorCode.OUTPUT_CAPTURE_FAILED)).when(payloads).quarantine(orphanId);

        Mockito.when(manifests.inState(OutputState.PENDING)).thenReturn(List.of(pending));
        Mockito.when(manifests.inState(OutputState.UNAVAILABLE)).thenReturn(List.of());
        Mockito.when(payloads.retainedBytes(OUT_ID)).thenThrow(new RequestRefusedException(ExecutionErrorCode.OUTPUT_CAPTURE_FAILED));
        Mockito.doThrow(new RequestRefusedException(ExecutionErrorCode.OUTPUT_CAPTURE_FAILED))
                .when(manifests).markUnavailable(OUT_ID, pending.expiresAt(), new RetainedBytes.Unmeasured());

        Mockito.when(manifests.expired(T0)).thenReturn(List.of(expired));
        Mockito.doThrow(new RequestRefusedException(ExecutionErrorCode.OUTPUT_CAPTURE_FAILED)).when(payloads).delete(expiredId);

        OutputStartupCheck check = new OutputStartupCheck(manifests, payloads);
        check.reconcile(T0);

        Mockito.verify(manifests).markUnavailable(OUT_ID, pending.expiresAt(), new RetainedBytes.Unmeasured());
        Mockito.verify(manifests, Mockito.never()).delete(expiredId);
        Mockito.verify(manifests, Mockito.times(2)).reconcileBudget();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4153")
    @Test
    @DisplayName("OutputFiles translates storage and I/O failures into OUTPUT_CAPTURE_FAILED and supports syncDirectory")
    void outputFilesTranslatesStorageAndIoErrors(@TempDir Path dir) throws IOException {
        StorageRoots roots = new StorageRoots(dir.resolve("artifacts"), dir.resolve("outputs"));
        OutputFiles files = new OutputFiles(roots, TestStorage.rules());

        // syncDirectory on existing folder succeeds cleanly
        files.syncDirectory();

        // Non-empty directory blocks delete and quarantine with OUTPUT_CAPTURE_FAILED without moving the directory
        Path dirBlocker = Files.createDirectories(roots.outputs().resolve("blocker-dir"));
        Files.writeString(dirBlocker.resolve("nested"), "keep", StandardCharsets.UTF_8);
        assertOutputFailed(() -> files.delete(dirBlocker));
        assertOutputFailed(() -> files.quarantine(dirBlocker));
        assertThat(Files.isDirectory(dirBlocker)).isTrue();
        assertThat(Files.exists(roots.outputs().resolve("quarantine").resolve("blocker-dir"))).isFalse();

        // Quarantine when quarantine path is a regular file triggers UnsafeStorageException
        Path targetFile = Files.writeString(roots.outputs().resolve("orphan00"), "data", StandardCharsets.UTF_8);
        Path quarantineFile = Files.writeString(roots.outputs().resolve("quarantine"), "not-a-dir", StandardCharsets.UTF_8);
        assertOutputFailed(() -> files.quarantine(targetFile));
        Files.delete(quarantineFile);

        // Quarantine with a failing mover triggers IOException
        OutputFiles failingMoverFiles = new OutputFiles(roots, TestStorage.rules(), (_, _, _) -> {
            throw new IOException("move failed");
        }, _ -> { });
        assertOutputFailed(() -> failingMoverFiles.quarantine(targetFile));

        // PrivateStorages throwing UnsafeStorageException or IOException
        PrivateStorages unsafeStorages = Mockito.mock(PrivateStorages.class);
        Mockito.doThrow(new UnsafeStorageException("outputs", "bad")).when(unsafeStorages).createFolder(Mockito.any());
        OutputFiles unsafeFiles = new OutputFiles(new StorageRoots(dir.resolve("a1"), dir.resolve("o1")), unsafeStorages);
        assertOutputFailed(unsafeFiles::directory);
        assertOutputFailed(unsafeFiles::usableBytes);
        assertOutputFailed(() -> {
            try (var opened = unsafeFiles.openAppend(dir.resolve("o1").resolve("f"))) {
                throw new AssertionError("expected openAppend() to fail" + ", got " + opened);
            }
        });

        PrivateStorages ioStorages = Mockito.mock(PrivateStorages.class);
        Mockito.doThrow(new IOException("disk error")).when(ioStorages).createFolder(Mockito.any());
        OutputFiles ioFiles = new OutputFiles(new StorageRoots(dir.resolve("a2"), dir.resolve("o2")), ioStorages);
        assertOutputFailed(ioFiles::directory);
        assertOutputFailed(ioFiles::usableBytes);
        assertOutputFailed(() -> {
            try (var opened = ioFiles.openFresh(dir.resolve("o2").resolve("f"))) {
                throw new AssertionError("expected openFresh() to fail" + ", got " + opened);
            }
        });

        // openRead / sizeOf / storedIds IOException paths when PrivateStorages.requireRegularFile allows a non-existent path
        PrivateStorages permissive = Mockito.mock(PrivateStorages.class);
        Path nonExistent = dir.resolve("does-not-exist-file");
        OutputFiles permissiveFiles = new OutputFiles(new StorageRoots(dir.resolve("a3"), nonExistent), permissive);
        assertOutputFailed(() -> {
            try (var opened = permissiveFiles.openRead(nonExistent)) {
                throw new AssertionError("expected openRead() to fail" + ", got " + opened);
            }
        });
        assertOutputFailed(() -> permissiveFiles.sizeOf(nonExistent));
        assertOutputFailed(permissiveFiles::storedIds);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4154")
    @Test
    @DisplayName("FileOutputPayloadStore enforces limits, digest checks, already-finished refusals, corrupted envelopes, and best-effort spool cleanup")
    void fileOutputPayloadStoreHandlesCorruptionAndVerificationErrors(@TempDir Path dir) throws IOException {
        StorageRoots roots = new StorageRoots(dir.resolve("artifacts"), dir.resolve("outputs"));
        OutputFiles files = new OutputFiles(roots, TestStorage.rules());
        AttachmentKeyring keyring = new AttachmentKeyring(roots.keyring().resolve("attachment.keys"), TestStorage.rules(),
                new SecureRandom(), Clock.fixed(T0, ZoneOffset.UTC));
        ChunkedAeadCodec codec = new ChunkedAeadCodec(keyring, new SecureRandom());
        OutputLimits limits = new OutputLimits(Duration.ofMinutes(5), 64L, 128L, 10, 0L);
        FileOutputPayloadStore store = new FileOutputPayloadStore(files, digester, limits, codec);

        // 1. Corrupted spool causes append() and openStream() to fail closed
        Files.write(files.path(OUT_ID, PayloadKind.STREAM), new byte[] {1, 2, 3, 4});
        assertOutputFailed(() -> store.append(OUT_ID, new StreamFrame(StreamKind.STDOUT, new byte[] {5})));
        assertOutputFailed(() -> {
            try (var opened = store.openStream(OUT_ID)) {
                throw new AssertionError("expected openStream() to fail" + ", got " + opened);
            }
        });
        Files.delete(files.path(OUT_ID, PayloadKind.STREAM));

        // 2. Finish succeeds even when spool cannot be removed (spool is a non-empty directory)
        Path spoolDir = Files.createDirectories(files.path(OUT_ID, PayloadKind.STREAM));
        Files.writeString(spoolDir.resolve("keep"), "block-delete", StandardCharsets.UTF_8);
        byte[] json = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
        byte[] text = "ok".getBytes(StandardCharsets.UTF_8);
        OutputFormats formats = store.finish(OUT_ID, json, text);
        assertThat(formats.spans()).containsKeys(OutputFormat.JSON, OutputFormat.TEXT);
        Files.delete(spoolDir.resolve("keep"));
        Files.delete(spoolDir);

        // 3. Calling finish again when .out already exists fails with OUTPUT_CAPTURE_FAILED
        assertOutputFailed(() -> store.finish(OUT_ID, json, text));

        // 4. openFormat rejects span exceeding maxOutputBytes, wrong page digest count, wrong page digest, and wrong whole-rendering sha256
        FormatSpan jsonSpan = formats.spans().get(OutputFormat.JSON);
        FormatSpan tooBigSpan = new FormatSpan(0L, limits.maxOutputBytes() + 1L, jsonSpan.sha256(), jsonSpan.pageDigests());
        assertOutputFailed(() -> {
            try (var opened = store.openFormat(OUT_ID, OutputFormat.JSON, tooBigSpan)) {
                throw new AssertionError("expected openFormat() to fail" + ", got " + opened);
            }
        });

        FormatSpan wrongPageCount = new FormatSpan(jsonSpan.offsetBytes(), jsonSpan.sizeBytes(), jsonSpan.sha256(), List.of());
        assertOutputFailed(() -> {
            try (var opened = store.openFormat(OUT_ID, OutputFormat.JSON, wrongPageCount)) {
                throw new AssertionError("expected openFormat() to fail" + ", got " + opened);
            }
        });

        Digest wrongDigest = digester.digest("wrong".getBytes(StandardCharsets.UTF_8));
        FormatSpan wrongPageDigest = new FormatSpan(jsonSpan.offsetBytes(), jsonSpan.sizeBytes(), jsonSpan.sha256(), List.of(wrongDigest));
        assertOutputFailed(() -> {
            try (var opened = store.openFormat(OUT_ID, OutputFormat.JSON, wrongPageDigest)) {
                throw new AssertionError("expected openFormat() to fail" + ", got " + opened);
            }
        });

        FormatSpan wrongTotalDigest = new FormatSpan(jsonSpan.offsetBytes(), jsonSpan.sizeBytes(), wrongDigest, jsonSpan.pageDigests());
        assertOutputFailed(() -> {
            try (var opened = store.openFormat(OUT_ID, OutputFormat.JSON, wrongTotalDigest)) {
                throw new AssertionError("expected openFormat() to fail" + ", got " + opened);
            }
        });

        // 5. Corrupted .out file triggers damaged() in openFormat and preserves the corruption cause
        Files.write(files.path(OUT_ID, PayloadKind.OUT), new byte[] {9, 9, 9, 9});
        assertThatThrownBy(() -> {
            try (var opened = store.openFormat(OUT_ID, OutputFormat.JSON, jsonSpan)) {
                throw new AssertionError("expected openFormat() to fail" + ", got " + opened);
            }
        })
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> {
                assertThat(e.code()).isEqualTo(ExecutionErrorCode.OUTPUT_CAPTURE_FAILED);
                assertThat(e.getCause()).isInstanceOf(CorruptedEncryptedPayloadException.class);
            });

        // 6. Codec IOException in finish, openFormat, and retainedBytes translates to OUTPUT_CAPTURE_FAILED
        FileOutputPayloadStore failingStore = createFailingCodecPayloadStore(files, limits, keyring);
        OutputId id2 = new OutputId("e".repeat(48));
        assertOutputFailed(() -> failingStore.finish(id2, json, text));
        assertOutputFailed(() -> {
            try (var opened = failingStore.openFormat(OUT_ID, OutputFormat.JSON, jsonSpan)) {
                throw new AssertionError("expected openFormat() to fail" + ", got " + opened);
            }
        });
        assertOutputFailed(() -> failingStore.retainedBytes(OUT_ID));

        // 7. streamDigest rejects spool larger than maxOutputBytes and premature EOF
        OutputId bigSpoolId = new OutputId("f".repeat(48));
        FileOutputPayloadStore oversizedSpoolStore = new FileOutputPayloadStore(files, digester, limits, codec) {
            @Override
            public PayloadRead openStream(OutputId id) {
                if (id.equals(bigSpoolId)) {
                    return new PayloadRead(Channels.newChannel(new ByteArrayInputStream(new byte[0])), limits.maxOutputBytes() + 1L);
                }
                return new PayloadRead(Channels.newChannel(new ByteArrayInputStream(new byte[] {1, 2})), 10L);
            }
        };
        assertOutputFailed(() -> oversizedSpoolStore.streamDigest(bigSpoolId));
        assertOutputFailed(() -> oversizedSpoolStore.streamDigest(id2));
    }

    private void assertOutputFailed(ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(RequestRefusedException.class,
                e -> assertThat(e.code()).isEqualTo(ExecutionErrorCode.OUTPUT_CAPTURE_FAILED));
    }

    private FileOutputPayloadStore createFailingCodecPayloadStore(OutputFiles files, OutputLimits limits, AttachmentKeyring keyring) {
        ChunkedAeadCodec failingCodec = new ChunkedAeadCodec(keyring, new SecureRandom()) {
            @Override
            public void writeAll(FileChannel channel, Scope scope, String fileId, byte[] first, byte[] second) throws IOException {
                throw new IOException("write boom");
            }

            @Override
            public byte[] readRange(FileChannel channel, Scope scope, String fileId, long plainOffset, int plainLength) throws IOException {
                throw new IOException("read boom");
            }

            @Override
            public long plaintextLengthOrRawSize(Path file, Scope scope, String fileId) throws IOException {
                throw new IOException("size boom");
            }
        };
        return new FileOutputPayloadStore(files, digester, limits, failingCodec);
    }
}
