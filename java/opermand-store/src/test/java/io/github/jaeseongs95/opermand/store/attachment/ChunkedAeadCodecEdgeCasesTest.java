package io.github.jaeseongs95.opermand.store.attachment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.jaeseongs95.opermand.store.TestStorage;
import io.github.jaeseongs95.opermand.store.attachment.ChunkedAeadCodec.Scope;
import io.github.jaeseongs95.opermand.store.attachment.CorruptedEncryptedPayloadException.Reason;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Edge-case, boundary, and error-path tests for {@link ChunkedAeadCodec}.
 */
@VeridgerKind("SEC")
class ChunkedAeadCodecEdgeCasesTest {

    private static final Instant T0 = Instant.parse("2026-12-01T00:00:00Z");
    private static final String FILE_ID = "a".repeat(48);

    private AttachmentKeyring keyringIn(Path dir) {
        return new AttachmentKeyring(dir.resolve("keyring").resolve("attachment.keys"), TestStorage.rules(), new SecureRandom(), Clock.fixed(T0, ZoneOffset.UTC));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0510")
    @Test
    @DisplayName("plaintextLengthOrRawSize handles empty files, valid PAE1 files, and corrupted files")
    void plaintextLengthOrRawSizeHandlesEmptyValidAndCorruptedFiles(@TempDir Path dir) throws IOException {
        ChunkedAeadCodec codec = new ChunkedAeadCodec(keyringIn(dir), new SecureRandom());

        Path empty = Files.createFile(dir.resolve("empty.bin"));
        assertThat(codec.plaintextLengthOrRawSize(empty, Scope.ARTIFACT, FILE_ID)).isZero();

        Path valid = dir.resolve("valid.bin");
        try (FileChannel ch = FileChannel.open(valid, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            codec.append(ch, Scope.ARTIFACT, FILE_ID, 0L, new byte[42]);
        }
        assertThat(codec.plaintextLengthOrRawSize(valid, Scope.ARTIFACT, FILE_ID)).isEqualTo(42L);

        Path corrupt = Files.write(dir.resolve("corrupt.bin"), new byte[] {1, 2, 3, 4, 5});
        assertThat(codec.plaintextLengthOrRawSize(corrupt, Scope.ARTIFACT, FILE_ID)).isEqualTo(5L);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0511")
    @Test
    @DisplayName("plaintextLengthOrRawSize rejects directory links, NTFS junctions, and non-regular directories")
    void plaintextLengthOrRawSizeRejectsDirectoryLinksAndDirectories(@TempDir Path dir) throws Exception {
        ChunkedAeadCodec codec = new ChunkedAeadCodec(keyringIn(dir), new SecureRandom());
        Path realDir = Files.createDirectories(dir.resolve("real-dir"));
        Path realFile = Files.write(realDir.resolve("payload.bin"), new byte[] {1, 2, 3, 4});
        assertThat(codec.plaintextLengthOrRawSize(realFile, Scope.ARTIFACT, FILE_ID)).isEqualTo(4L);

        assertThatThrownBy(() -> codec.plaintextLengthOrRawSize(realDir, Scope.ARTIFACT, FILE_ID))
                .isInstanceOf(IOException.class);

        Path linkedDir = TestStorage.createDirectoryLink(dir.resolve("linked-dir"), realDir);
        try {
            assertThatThrownBy(() -> codec.plaintextLengthOrRawSize(linkedDir, Scope.ARTIFACT, FILE_ID))
                    .isInstanceOf(IOException.class);
            assertThatThrownBy(() -> codec.plaintextLengthOrRawSize(linkedDir.resolve("payload.bin"), Scope.ARTIFACT, FILE_ID))
                    .isInstanceOf(IOException.class);
        } finally {
            Files.deleteIfExists(linkedDir);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0512")
    @Test
    @Tag("fs-links")
    @DisplayName("plaintextLengthOrRawSize rejects file symbolic links without following target")
    void plaintextLengthOrRawSizeRejectsFileSymlink(@TempDir Path dir) throws Exception {
        ChunkedAeadCodec codec = new ChunkedAeadCodec(keyringIn(dir), new SecureRandom());
        Path target = Files.write(dir.resolve("outside.bin"), new byte[] {1, 2, 3, 4, 5});
        Path symlink = Files.createSymbolicLink(dir.resolve("link.bin"), target);
        try {
            assertThatThrownBy(() -> codec.plaintextLengthOrRawSize(symlink, Scope.ARTIFACT, FILE_ID))
                    .isInstanceOf(IOException.class);
        } finally {
            Files.deleteIfExists(symlink);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0513")
    @Test
    @DisplayName("append validates negative offset, mismatched offsets, and zero-length writes")
    void appendValidatesOffsetsAndEmptyPayload(@TempDir Path dir) throws IOException {
        ChunkedAeadCodec codec = new ChunkedAeadCodec(keyringIn(dir), new SecureRandom());
        Path file = dir.resolve("append.bin");

        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            assertThatThrownBy(() -> codec.append(ch, Scope.ARTIFACT, FILE_ID, -1L, new byte[1]))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> codec.append(ch, Scope.ARTIFACT, FILE_ID, 5L, new byte[1]))
                    .isInstanceOf(IllegalStateException.class);

            // Zero-length append on empty file writes header and returns 0
            assertThat(codec.append(ch, Scope.ARTIFACT, FILE_ID, 0L, new byte[0])).isZero();
            assertThat(codec.plaintextLength(ch, Scope.ARTIFACT, FILE_ID)).isZero();

            // Zero-length append on non-empty file returns current length
            assertThat(codec.append(ch, Scope.ARTIFACT, FILE_ID, 0L, new byte[] {7, 8, 9})).isEqualTo(3L);
            assertThat(codec.append(ch, Scope.ARTIFACT, FILE_ID, 3L, new byte[0])).isEqualTo(3L);

            // Mismatched offset on non-empty file is rejected
            assertThatThrownBy(() -> codec.append(ch, Scope.ARTIFACT, FILE_ID, 1L, new byte[] {1}))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0514")
    @Test
    @DisplayName("writeAll handles exact chunk-size multiple with zero trailing partial chunk")
    void writeAllHandlesExactChunkMultiple(@TempDir Path dir) throws IOException {
        ChunkedAeadCodec codec = new ChunkedAeadCodec(keyringIn(dir), new SecureRandom());
        Path file = dir.resolve("exact.bin");
        byte[] first = new byte[ChunkedAeadCodec.CHUNK_PLAIN_BYTES / 2];
        byte[] second = new byte[ChunkedAeadCodec.CHUNK_PLAIN_BYTES / 2];
        first[0] = 11;
        second[second.length - 1] = 22;

        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            codec.writeAll(ch, Scope.OUTPUT_OUT, FILE_ID, first, second);
            assertThat(codec.plaintextLength(ch, Scope.OUTPUT_OUT, FILE_ID)).isEqualTo(ChunkedAeadCodec.CHUNK_PLAIN_BYTES);
            byte[] read = codec.readRange(ch, Scope.OUTPUT_OUT, FILE_ID, 0L, ChunkedAeadCodec.CHUNK_PLAIN_BYTES);
            assertThat(read[0]).isEqualTo((byte) 11);
            assertThat(read[read.length - 1]).isEqualTo((byte) 22);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0515")
    @Test
    @DisplayName("truncate handles empty files, no-op lengths, negative lengths, and over-length targets")
    void truncateHandlesBoundaryConditions(@TempDir Path dir) throws IOException {
        ChunkedAeadCodec codec = new ChunkedAeadCodec(keyringIn(dir), new SecureRandom());
        Path file = dir.resolve("truncate.bin");

        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            assertThatThrownBy(() -> codec.truncate(ch, Scope.ARTIFACT, FILE_ID, -1L))
                    .isInstanceOf(IllegalArgumentException.class);
            codec.truncate(ch, Scope.ARTIFACT, FILE_ID, 0L);
            assertThat(ch.size()).isZero();
            assertThatThrownBy(() -> codec.truncate(ch, Scope.ARTIFACT, FILE_ID, 1L))
                    .isInstanceOf(IllegalArgumentException.class);

            codec.append(ch, Scope.ARTIFACT, FILE_ID, 0L, new byte[10]);
            assertThatThrownBy(() -> codec.truncate(ch, Scope.ARTIFACT, FILE_ID, 11L))
                    .isInstanceOf(IllegalArgumentException.class);
            // Same length is a no-op
            long sizeBefore = ch.size();
            codec.truncate(ch, Scope.ARTIFACT, FILE_ID, 10L);
            assertThat(ch.size()).isEqualTo(sizeBefore);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0516")
    @Test
    @DisplayName("readRange validates negative parameters, empty files, and out-of-bounds ranges")
    void readRangeValidatesBoundaries(@TempDir Path dir) throws IOException {
        ChunkedAeadCodec codec = new ChunkedAeadCodec(keyringIn(dir), new SecureRandom());
        Path file = dir.resolve("range.bin");

        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            assertThatThrownBy(() -> codec.readRange(ch, Scope.ARTIFACT, FILE_ID, -1L, 0))
                    .isInstanceOfSatisfying(CorruptedEncryptedPayloadException.class, e -> assertThat(e.reason()).isEqualTo(Reason.TRUNCATED_FRAME));
            assertThatThrownBy(() -> codec.readRange(ch, Scope.ARTIFACT, FILE_ID, 0L, -1))
                    .isInstanceOfSatisfying(CorruptedEncryptedPayloadException.class, e -> assertThat(e.reason()).isEqualTo(Reason.TRUNCATED_FRAME));

            assertThat(codec.readRange(ch, Scope.ARTIFACT, FILE_ID, 0L, 0)).isEmpty();
            assertThatThrownBy(() -> codec.readRange(ch, Scope.ARTIFACT, FILE_ID, 0L, 1))
                    .isInstanceOfSatisfying(CorruptedEncryptedPayloadException.class, e -> assertThat(e.reason()).isEqualTo(Reason.TRUNCATED_FRAME));
            assertThatThrownBy(() -> codec.readRange(ch, Scope.ARTIFACT, FILE_ID, 1L, 0))
                    .isInstanceOfSatisfying(CorruptedEncryptedPayloadException.class, e -> assertThat(e.reason()).isEqualTo(Reason.TRUNCATED_FRAME));

            codec.append(ch, Scope.ARTIFACT, FILE_ID, 0L, new byte[5]);
            assertThatThrownBy(() -> codec.readRange(ch, Scope.ARTIFACT, FILE_ID, 3L, 5))
                    .isInstanceOfSatisfying(CorruptedEncryptedPayloadException.class, e -> assertThat(e.reason()).isEqualTo(Reason.TRUNCATED_FRAME));
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0517")
    @Test
    @DisplayName("openDecryptingChannel supports empty files, zero-capacity reads, closed-channel rejection, and suppressed close failures")
    void openDecryptingChannelHandlesEmptyStreamAndLifecycleErrors(@TempDir Path dir) throws IOException {
        ChunkedAeadCodec codec = new ChunkedAeadCodec(keyringIn(dir), new SecureRandom());

        Path empty = Files.createFile(dir.resolve("empty-stream.bin"));
        try (FileChannel ch = FileChannel.open(empty, StandardOpenOption.READ)) {
            ChunkedAeadCodec.DecryptedStream stream = codec.openDecryptingChannel(ch, Scope.ARTIFACT, FILE_ID);
            ReadableByteChannel decrypted = stream.channel();
            try {
                assertThat(stream.plaintextLength()).isZero();
                assertThat(decrypted.isOpen()).isTrue();
                assertThat(decrypted.read(ByteBuffer.allocate(0))).isZero();
                assertThat(decrypted.read(ByteBuffer.allocate(8))).isEqualTo(-1);
                decrypted.close();
                assertThat(decrypted.isOpen()).isFalse();
                assertThatThrownBy(() -> decrypted.read(ByteBuffer.allocate(8)))
                        .isInstanceOf(ClosedChannelException.class);
            } finally {
                if (decrypted.isOpen()) {
                    decrypted.close();
                }
            }
        }

        Path bad = Files.write(dir.resolve("bad-header.bin"), new byte[] {'B', 'A', 'D', '1'});
        try (FileChannel raw = FileChannel.open(bad, StandardOpenOption.READ)) {
            FailingCloseFileChannel failing = new FailingCloseFileChannel(raw, new IOException("close boom"));
            assertThatThrownBy(() -> codec.openDecryptingChannel(failing, Scope.ARTIFACT, FILE_ID))
                    .isInstanceOfSatisfying(CorruptedEncryptedPayloadException.class, e -> {
                        assertThat(e.reason()).isEqualTo(Reason.INVALID_HEADER);
                        assertThat(e.getSuppressed()).hasSize(1);
                        assertThat(e.getSuppressed()[0]).hasMessage("close boom");
                    });
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0518")
    @Test
    @DisplayName("Rejects malformed headers: bad version, bad chunk size, zero key length, truncated key id, and unknown key")
    void rejectsMalformedHeadersAndUnknownKey(@TempDir Path dir) throws IOException {
        AttachmentKeyring keyring = keyringIn(dir);
        ChunkedAeadCodec codec = new ChunkedAeadCodec(keyring, new SecureRandom());
        String keyId = keyring.activeKey().keyId();

        // Wrong version
        Path badVer = writeRawHeader(dir.resolve("bad-ver.bin"), (byte) 9, ChunkedAeadCodec.CHUNK_PLAIN_BYTES, keyId.getBytes(StandardCharsets.UTF_8), keyId.length());
        assertHeaderError(codec, badVer, Reason.INVALID_HEADER);

        // Wrong chunk size
        Path badChunk = writeRawHeader(dir.resolve("bad-chunk.bin"), (byte) 1, 4096, keyId.getBytes(StandardCharsets.UTF_8), keyId.length());
        assertHeaderError(codec, badChunk, Reason.INVALID_HEADER);

        // Zero key id length
        Path zeroKey = writeRawHeader(dir.resolve("zero-key.bin"), (byte) 1, ChunkedAeadCodec.CHUNK_PLAIN_BYTES, new byte[] {0}, 0);
        assertHeaderError(codec, zeroKey, Reason.INVALID_HEADER);

        // Declared key id length exceeds actual file size
        Path truncKey = writeRawHeader(dir.resolve("trunc-key.bin"), (byte) 1, ChunkedAeadCodec.CHUNK_PLAIN_BYTES, new byte[] {'k'}, 20);
        assertHeaderError(codec, truncKey, Reason.INVALID_HEADER);

        // Unknown key id
        byte[] unknown = "k-does-not-exist".getBytes(StandardCharsets.UTF_8);
        Path unknownKey = writeRawHeader(dir.resolve("unknown-key.bin"), (byte) 1, ChunkedAeadCodec.CHUNK_PLAIN_BYTES, unknown, unknown.length);
        assertHeaderError(codec, unknownKey, Reason.UNKNOWN_KEY);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0519")
    @Test
    @DisplayName("Rejects corrupted frame lengths, truncated trailing frames, and mid-read EOF")
    void rejectsCorruptedFrameFramingAndUnexpectedEof(@TempDir Path dir) throws IOException {
        ChunkedAeadCodec codec = new ChunkedAeadCodec(keyringIn(dir), new SecureRandom());

        // 1. Full frame with corrupted declared plainLen
        Path fullFile = dir.resolve("full-frame.bin");
        try (FileChannel ch = FileChannel.open(fullFile, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            codec.append(ch, Scope.ARTIFACT, FILE_ID, 0L, new byte[ChunkedAeadCodec.CHUNK_PLAIN_BYTES]);
        }
        byte[] fullRaw = Files.readAllBytes(fullFile);
        int headerLen = fullRaw.length - (int) ChunkedAeadCodec.FULL_FRAME_BYTES;
        byte[] badFullLen = fullRaw.clone();
        ByteBuffer.wrap(badFullLen, headerLen, 4).putInt(123);
        Path badFullFile = Files.write(dir.resolve("bad-full-len.bin"), badFullLen);
        try (FileChannel ch = FileChannel.open(badFullFile, StandardOpenOption.READ)) {
            assertThatThrownBy(() -> codec.plaintextLength(ch, Scope.ARTIFACT, FILE_ID))
                    .isInstanceOfSatisfying(CorruptedEncryptedPayloadException.class, e -> assertThat(e.reason()).isEqualTo(Reason.TRUNCATED_FRAME));
        }

        // 2. Trailing frame shorter than or equal to FRAME_OVERHEAD_BYTES
        byte[] shortTrailing = new byte[headerLen + ChunkedAeadCodec.FRAME_OVERHEAD_BYTES];
        System.arraycopy(fullRaw, 0, shortTrailing, 0, headerLen);
        Path shortTrailingFile = Files.write(dir.resolve("short-trailing.bin"), shortTrailing);
        try (FileChannel ch = FileChannel.open(shortTrailingFile, StandardOpenOption.READ)) {
            assertThatThrownBy(() -> codec.plaintextLength(ch, Scope.ARTIFACT, FILE_ID))
                    .isInstanceOfSatisfying(CorruptedEncryptedPayloadException.class, e -> assertThat(e.reason()).isEqualTo(Reason.TRUNCATED_FRAME));
        }

        // 3. Trailing frame whose declared plainLen differs from remaining file bytes
        Path partialFile = dir.resolve("partial.bin");
        try (FileChannel ch = FileChannel.open(partialFile, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            codec.append(ch, Scope.ARTIFACT, FILE_ID, 0L, new byte[20]);
        }
        byte[] partialRaw = Files.readAllBytes(partialFile);
        ByteBuffer.wrap(partialRaw, headerLen, 4).putInt(19);
        Path badPartialFile = Files.write(dir.resolve("bad-partial-len.bin"), partialRaw);
        try (FileChannel ch = FileChannel.open(badPartialFile, StandardOpenOption.READ)) {
            assertThatThrownBy(() -> codec.plaintextLength(ch, Scope.ARTIFACT, FILE_ID))
                    .isInstanceOfSatisfying(CorruptedEncryptedPayloadException.class, e -> assertThat(e.reason()).isEqualTo(Reason.TRUNCATED_FRAME));
        }

        // 4. Two-chunk file where chunk 0 declared length is tampered (hits decryptChunk length mismatch)
        Path twoChunk = dir.resolve("two-chunk.bin");
        try (FileChannel ch = FileChannel.open(twoChunk, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            codec.append(ch, Scope.ARTIFACT, FILE_ID, 0L, new byte[ChunkedAeadCodec.CHUNK_PLAIN_BYTES + 10]);
        }
        byte[] twoRaw = Files.readAllBytes(twoChunk);
        ByteBuffer.wrap(twoRaw, headerLen, 4).putInt(999);
        Path badChunk0 = Files.write(dir.resolve("bad-chunk0.bin"), twoRaw);
        try (FileChannel ch = FileChannel.open(badChunk0, StandardOpenOption.READ)) {
            assertThatThrownBy(() -> codec.readRange(ch, Scope.ARTIFACT, FILE_ID, 0L, 10))
                    .isInstanceOfSatisfying(CorruptedEncryptedPayloadException.class, e -> assertThat(e.reason()).isEqualTo(Reason.TRUNCATED_FRAME));
        }

        // 5. readRange prevents signed long overflow near Long.MAX_VALUE
        try (FileChannel ch = FileChannel.open(partialFile, StandardOpenOption.READ)) {
            assertThatThrownBy(() -> codec.readRange(ch, Scope.ARTIFACT, FILE_ID, Long.MAX_VALUE - 2L, 10))
                    .isInstanceOfSatisfying(CorruptedEncryptedPayloadException.class, e -> assertThat(e.reason()).isEqualTo(Reason.TRUNCATED_FRAME));
        }

        // 6. Finalized writeAll stream seals total length and detects whole-chunk, empty-seal, and tampered-seal truncation
        Path finalized = dir.resolve("finalized.bin");
        byte[] twoFull = new byte[ChunkedAeadCodec.CHUNK_PLAIN_BYTES * 2];
        twoFull[0] = 5;
        twoFull[twoFull.length - 1] = 9;
        try (FileChannel ch = FileChannel.open(finalized, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            codec.writeAll(ch, Scope.OUTPUT_OUT, FILE_ID, twoFull, new byte[0]);
            assertThatThrownBy(() -> codec.append(ch, Scope.OUTPUT_OUT, FILE_ID, twoFull.length, new byte[] {1}))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> codec.truncate(ch, Scope.OUTPUT_OUT, FILE_ID, 10L))
                    .isInstanceOf(IllegalStateException.class);
        }
        byte[] finalizedRaw = Files.readAllBytes(finalized);
        // Strip the trailing 32-byte FINAL seal frame -> rejected as truncated or auth failure
        Path missingSeal = Files.write(dir.resolve("missing-seal.bin"),
                java.util.Arrays.copyOf(finalizedRaw, finalizedRaw.length - ChunkedAeadCodec.FRAME_OVERHEAD_BYTES));
        try (FileChannel ch = FileChannel.open(missingSeal, StandardOpenOption.READ)) {
            assertThatThrownBy(() -> codec.plaintextLength(ch, Scope.OUTPUT_OUT, FILE_ID))
                    .isInstanceOfSatisfying(CorruptedEncryptedPayloadException.class,
                        e -> assertThat(e.reason()).isIn(Reason.TRUNCATED_FRAME, Reason.AUTH_FAILED));
        }
        // Strip an entire full chunk while leaving header + seal intact -> seal AAD mismatch (AUTH_FAILED)
        Path droppedChunk = dir.resolve("dropped-chunk.bin");
        byte[] truncatedPlusSeal = new byte[finalizedRaw.length - (int) ChunkedAeadCodec.FULL_FRAME_BYTES];
        int copyHead = finalizedRaw.length - (int) ChunkedAeadCodec.FULL_FRAME_BYTES - ChunkedAeadCodec.FRAME_OVERHEAD_BYTES;
        System.arraycopy(finalizedRaw, 0, truncatedPlusSeal, 0, copyHead);
        System.arraycopy(finalizedRaw, finalizedRaw.length - ChunkedAeadCodec.FRAME_OVERHEAD_BYTES, truncatedPlusSeal, copyHead, ChunkedAeadCodec.FRAME_OVERHEAD_BYTES);
        Files.write(droppedChunk, truncatedPlusSeal);
        try (FileChannel ch = FileChannel.open(droppedChunk, StandardOpenOption.READ)) {
            assertThatThrownBy(() -> codec.plaintextLength(ch, Scope.OUTPUT_OUT, FILE_ID))
                    .isInstanceOfSatisfying(CorruptedEncryptedPayloadException.class, e -> assertThat(e.reason()).isEqualTo(Reason.AUTH_FAILED));
        }

        // 7. Empty finalized writeAll has valid seal, and stripping it fails
        Path emptyFinalized = dir.resolve("empty-finalized.bin");
        try (FileChannel ch = FileChannel.open(emptyFinalized, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            codec.writeAll(ch, Scope.OUTPUT_OUT, FILE_ID, new byte[0], new byte[0]);
            assertThat(codec.plaintextLength(ch, Scope.OUTPUT_OUT, FILE_ID)).isZero();
        }
        byte[] emptyRaw = Files.readAllBytes(emptyFinalized);
        Path emptyNoSeal = Files.write(dir.resolve("empty-no-seal.bin"),
                java.util.Arrays.copyOf(emptyRaw, emptyRaw.length - ChunkedAeadCodec.FRAME_OVERHEAD_BYTES));
        try (FileChannel ch = FileChannel.open(emptyNoSeal, StandardOpenOption.READ)) {
            assertThatThrownBy(() -> codec.plaintextLength(ch, Scope.OUTPUT_OUT, FILE_ID))
                    .isInstanceOfSatisfying(CorruptedEncryptedPayloadException.class, e -> assertThat(e.reason()).isEqualTo(Reason.TRUNCATED_FRAME));
        }

        // 5. Unexpected EOF during readFullyAt (channel reports header size larger than readable bytes)
        try (FileChannel raw = FileChannel.open(fullFile, StandardOpenOption.READ)) {
            FileChannel eofChannel = new EofOnReadFileChannel(raw);
            assertThatThrownBy(() -> codec.plaintextLength(eofChannel, Scope.ARTIFACT, FILE_ID))
                    .isInstanceOfSatisfying(CorruptedEncryptedPayloadException.class, e -> assertThat(e.reason()).isEqualTo(Reason.TRUNCATED_FRAME));
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0520")
    @Test
    @DisplayName("Rejects out-of-range keyring ids and invalid cipher keys during encryption and decryption")
    void rejectsInvalidKeyIdLengthsAndInvalidCipherKeys(@TempDir Path dir) throws IOException {
        SecretKey validKey = new SecretKeySpec(new byte[32], "AES");
        SecretKey invalidAesKey = new SecretKeySpec(new byte[5], "AES");

        AttachmentKeyring emptyIdRing = stubKeyring(dir, "", validKey);
        ChunkedAeadCodec emptyIdCodec = new ChunkedAeadCodec(emptyIdRing, new SecureRandom());
        Path f1 = dir.resolve("empty-id.bin");
        try (FileChannel ch = FileChannel.open(f1, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            assertThatThrownBy(() -> emptyIdCodec.append(ch, Scope.ARTIFACT, FILE_ID, 0L, new byte[] {1}))
                    .isInstanceOf(IllegalStateException.class);
        }

        AttachmentKeyring longIdRing = stubKeyring(dir, "k".repeat(256), validKey);
        ChunkedAeadCodec longIdCodec = new ChunkedAeadCodec(longIdRing, new SecureRandom());
        Path f2 = dir.resolve("long-id.bin");
        try (FileChannel ch = FileChannel.open(f2, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            assertThatThrownBy(() -> longIdCodec.append(ch, Scope.ARTIFACT, FILE_ID, 0L, new byte[] {1}))
                    .isInstanceOf(IllegalStateException.class);
        }

        AttachmentKeyring badKeyRing = stubKeyring(dir, "k-bad", invalidAesKey);
        ChunkedAeadCodec badKeyCodec = new ChunkedAeadCodec(badKeyRing, new SecureRandom());
        Path f3 = dir.resolve("bad-enc-key.bin");
        try (FileChannel ch = FileChannel.open(f3, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            assertThatThrownBy(() -> badKeyCodec.append(ch, Scope.ARTIFACT, FILE_ID, 0L, new byte[] {1, 2, 3}))
                    .isInstanceOf(IllegalStateException.class);
        }

        // Encrypt with valid key, then attempt decrypt with invalid AES key length -> GeneralSecurityException -> INVALID_HEADER
        AttachmentKeyring goodRing = stubKeyring(dir, "k-bad", validKey);
        ChunkedAeadCodec goodCodec = new ChunkedAeadCodec(goodRing, new SecureRandom());
        Path f4 = dir.resolve("bad-dec-key.bin");
        try (FileChannel ch = FileChannel.open(f4, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            goodCodec.append(ch, Scope.ARTIFACT, FILE_ID, 0L, new byte[] {1, 2, 3});
            assertThatThrownBy(() -> badKeyCodec.readRange(ch, Scope.ARTIFACT, FILE_ID, 0L, 3))
                    .isInstanceOfSatisfying(CorruptedEncryptedPayloadException.class, e -> assertThat(e.reason()).isEqualTo(Reason.INVALID_HEADER));
        }

        // Key id containing AAD delimiter '|' is rejected before writing header
        AttachmentKeyring pipeKeyRing = stubKeyring(dir, "k|bad", validKey);
        ChunkedAeadCodec pipeCodec = new ChunkedAeadCodec(pipeKeyRing, new SecureRandom());
        Path f5 = dir.resolve("pipe-key.bin");
        try (FileChannel ch = FileChannel.open(f5, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            assertThatThrownBy(() -> pipeCodec.append(ch, Scope.ARTIFACT, FILE_ID, 0L, new byte[] {1}))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("|");
        }

        // Zero-progress FileChannel.write throws IOException instead of looping forever
        Path f6 = dir.resolve("zero-write.bin");
        try (FileChannel raw = FileChannel.open(f6, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ, StandardOpenOption.WRITE);
             FileChannel stuck = new ZeroWriteFileChannel(raw)) {
            assertThatThrownBy(() -> goodCodec.append(stuck, Scope.ARTIFACT, FILE_ID, 0L, new byte[] {1, 2, 3}))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("no progress");
        }
    }

    private AttachmentKeyring stubKeyring(Path dir, String keyId, SecretKey key) {
        return new AttachmentKeyring(dir.resolve("stub.keys"), TestStorage.rules(), new SecureRandom(), Clock.fixed(T0, ZoneOffset.UTC)) {
            @Override
            public synchronized KeyEntry activeKey() {
                return new KeyEntry(keyId, key);
            }

            @Override
            public synchronized Optional<SecretKey> findKey(String id) {
                return keyId.equals(id) ? Optional.of(key) : Optional.empty();
            }
        };
    }

    private Path writeRawHeader(Path target, byte version, int chunkSize, byte[] keyIdBytes, int declaredKeyIdLen) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(10 + keyIdBytes.length);
        buf.put(ChunkedAeadCodec.MAGIC).put(version).putInt(chunkSize).put((byte) declaredKeyIdLen).put(keyIdBytes);
        return Files.write(target, buf.array());
    }

    private void assertHeaderError(ChunkedAeadCodec codec, Path file, Reason expected) throws IOException {
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
            assertThatThrownBy(() -> codec.plaintextLength(ch, Scope.ARTIFACT, FILE_ID))
                    .isInstanceOfSatisfying(CorruptedEncryptedPayloadException.class, e -> assertThat(e.reason()).isEqualTo(expected));
        }
    }

    private static class DelegatingFileChannel extends FileChannel {
        protected final FileChannel delegate;

        DelegatingFileChannel(FileChannel delegate) {
            this.delegate = delegate;
        }

        @Override public int read(ByteBuffer dst) throws IOException { return delegate.read(dst); }
        @Override public long read(ByteBuffer[] dsts, int offset, int length) throws IOException { return delegate.read(dsts, offset, length); }
        @Override public int write(ByteBuffer src) throws IOException { return delegate.write(src); }
        @Override public long write(ByteBuffer[] srcs, int offset, int length) throws IOException { return delegate.write(srcs, offset, length); }
        @Override public long position() throws IOException { return delegate.position(); }
        @Override public FileChannel position(long newPosition) throws IOException { delegate.position(newPosition); return this; }
        @Override public long size() throws IOException { return delegate.size(); }
        @Override public FileChannel truncate(long size) throws IOException { delegate.truncate(size); return this; }
        @Override public void force(boolean metaData) throws IOException { delegate.force(metaData); }
        @Override public long transferTo(long position, long count, WritableByteChannel target) throws IOException { return delegate.transferTo(position, count, target); }
        @Override public long transferFrom(ReadableByteChannel src, long position, long count) throws IOException { return delegate.transferFrom(src, position, count); }
        @Override public int read(ByteBuffer dst, long position) throws IOException { return delegate.read(dst, position); }
        @Override public int write(ByteBuffer src, long position) throws IOException { return delegate.write(src, position); }
        @Override public MappedByteBuffer map(MapMode mode, long position, long size) throws IOException { return delegate.map(mode, position, size); }
        @Override public FileLock lock(long position, long size, boolean shared) throws IOException { return delegate.lock(position, size, shared); }
        @Override public FileLock tryLock(long position, long size, boolean shared) throws IOException { return delegate.tryLock(position, size, shared); }
        @Override protected void implCloseChannel() throws IOException { delegate.close(); }
    }

    private static final class FailingCloseFileChannel extends DelegatingFileChannel {
        private final IOException closeFailure;

        FailingCloseFileChannel(FileChannel delegate, IOException closeFailure) {
            super(delegate);
            this.closeFailure = closeFailure;
        }

        @Override
        protected void implCloseChannel() throws IOException {
            delegate.close();
            throw closeFailure;
        }
    }

    private static final class EofOnReadFileChannel extends DelegatingFileChannel {
        EofOnReadFileChannel(FileChannel delegate) {
            super(delegate);
        }

        @Override
        public int read(ByteBuffer dst, long position) {
            return -1;
        }
    }

    private static final class ZeroWriteFileChannel extends DelegatingFileChannel {
        ZeroWriteFileChannel(FileChannel delegate) {
            super(delegate);
        }

        @Override
        public int write(ByteBuffer src, long position) {
            return 0;
        }
    }
}
