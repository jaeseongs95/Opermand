package io.github.jaeseongs95.opermand.store.artifact;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.app.storage.UnsafeStorageException;
import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
import io.github.jaeseongs95.opermand.store.StorageRoots;
import io.github.jaeseongs95.opermand.store.TestStorage;
import io.github.jaeseongs95.opermand.store.attachment.AttachmentKeyring;
import io.github.jaeseongs95.opermand.store.attachment.ChunkedAeadCodec;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Error-path, lock-contention, corruption, and unsafe-storage tests for {@link FileArtifactPayloadStore}.
 */
@VeridgerKind("SEC")
class FileArtifactPayloadStoreEdgeTest {

    private static final Instant T0 = Instant.parse("2026-12-01T00:00:00Z");
    private static final ArtifactId ID = new ArtifactId("a".repeat(48));

    private AttachmentKeyring keyringIn(Path dir) {
        return new AttachmentKeyring(dir.resolve("keyring").resolve("attachment.keys"), TestStorage.rules(), new SecureRandom(), Clock.fixed(T0, ZoneOffset.UTC));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0499")
    @Test
    @DisplayName("Maps corrupted PAE1 payloads and lock contention to ARTIFACT_STORAGE_IO_ERROR and ARTIFACT_BUSY")
    void mapsCorruptedPayloadsAndLockContention(@TempDir Path dir) throws IOException {
        StorageRoots roots = new StorageRoots(dir.resolve("artifacts"), dir.resolve("outputs"));
        ChunkedAeadCodec codec = new ChunkedAeadCodec(keyringIn(dir), new SecureRandom());
        FileArtifactPayloadStore store = new FileArtifactPayloadStore(roots, TestStorage.rules(), codec);

        // Write a corrupted non-PAE1 file directly under artifacts/<id>
        Files.createDirectories(roots.artifacts());
        Path file = roots.artifacts().resolve(ID.value());
        Files.write(file, new byte[] {1, 2, 3, 4});

        assertRefused(() -> store.append(ID, 0L, new byte[] {9}), ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR);
        assertRefused(() -> store.truncate(ID, 0L), ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR);
        assertRefused(() -> store.length(ID), ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR);
        assertRefused(() -> {
            try (var opened = store.open(ID)) {
                throw new AssertionError("expected open() to fail, got " + opened);
            }
        }, ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR);
        assertThat(store.rawFileSize(ID)).isEqualTo(4L);

        // tryLock returning null during append translates to ARTIFACT_BUSY
        PrivateStorages nullLockStorages = new NullLockPrivateStorages();
        FileArtifactPayloadStore busyStore = new FileArtifactPayloadStore(roots, nullLockStorages, codec);
        ArtifactId freshId = new ArtifactId("b".repeat(48));
        assertRefused(() -> busyStore.append(freshId, 0L, new byte[] {1, 2}), ArtifactErrorCode.ARTIFACT_BUSY);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0500")
    @Test
    @DisplayName("Classifies real data-region lock contention as ARTIFACT_BUSY independent of exception message, and general IOExceptions as ARTIFACT_STORAGE_IO_ERROR")
    void classifiesReadIoExceptionsBetweenLockViolationAndGeneralIoError(@TempDir Path dir) throws IOException {
        StorageRoots roots = new StorageRoots(dir.resolve("artifacts"), dir.resolve("outputs"));
        Files.createDirectories(roots.artifacts());
        Path artifactFile = Files.write(roots.artifacts().resolve(ID.value()), new byte[] {1, 2, 3, 4});

        AttachmentKeyring ring = keyringIn(dir);
        ChunkedAeadCodec throwingCodec = throwingReadCodec(ring, new IOException("any os error message"));
        FileArtifactPayloadStore store = new FileArtifactPayloadStore(roots, TestStorage.rules(), throwingCodec);

        // When data bytes [0..4) are exclusively locked, IOException classifies as ARTIFACT_BUSY without matching OS strings
        try (FileChannel holder = FileChannel.open(artifactFile, java.nio.file.StandardOpenOption.READ, java.nio.file.StandardOpenOption.WRITE);
             FileLock lock = holder.lock(0L, 4L, false)) {
            assertThat(lock.isValid()).isTrue();
            assertRefused(() -> store.length(ID), ArtifactErrorCode.ARTIFACT_BUSY);
            assertRefused(() -> {
                try (var opened = store.open(ID)) {
                    throw new AssertionError("expected open() to fail, got " + opened);
                }
            }, ArtifactErrorCode.ARTIFACT_BUSY);
        }

        // Without an active data-region lock, read/write IOExceptions map to ARTIFACT_STORAGE_IO_ERROR
        for (String msg : new String[] {null, "disk read failed"}) {
            ChunkedAeadCodec plainCodec = throwingReadCodec(ring, new IOException(msg));
            FileArtifactPayloadStore unlockedStore = new FileArtifactPayloadStore(roots, TestStorage.rules(), plainCodec);
            assertRefused(() -> unlockedStore.length(ID), ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR);
            assertRefused(() -> {
                try (var opened = unlockedStore.open(ID)) {
                    throw new AssertionError("expected open() to fail, got " + opened);
                }
            }, ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR);
            assertRefused(() -> unlockedStore.append(ID, 0L, new byte[] {1}), ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR);
            assertRefused(() -> unlockedStore.truncate(ID, 0L), ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0501")
    @Test
    @DisplayName("Translates delete, quarantine, stored, held, usable, and root-preparation failures to storage error codes")
    void translatesDirectoryAndFileOperationFailures(@TempDir Path dir) throws IOException {
        StorageRoots roots = new StorageRoots(dir.resolve("artifacts"), dir.resolve("outputs"));
        ChunkedAeadCodec codec = new ChunkedAeadCodec(keyringIn(dir), new SecureRandom());
        FileArtifactPayloadStore store = new FileArtifactPayloadStore(roots, TestStorage.rules(), codec);
        Files.createDirectories(roots.artifacts());

        // Non-empty directory at artifact path fails delete (IO_ERROR) and stored() (STORAGE_UNSAFE)
        Path dirAsArtifact = Files.createDirectories(roots.artifacts().resolve(ID.value()));
        Files.writeString(dirAsArtifact.resolve("child"), "keep", StandardCharsets.UTF_8);
        assertRefused(() -> store.delete(ID), ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR);
        assertRefused(store::stored, ArtifactErrorCode.ARTIFACT_STORAGE_UNSAFE);
        Files.delete(dirAsArtifact.resolve("child"));
        Files.delete(dirAsArtifact);

        // held() skips subdirectories whose name matches the quarantined pattern
        Path orphans = Files.createDirectories(roots.artifacts().resolve("orphans"));
        Files.createDirectories(orphans.resolve(ID.value()));
        assertThat(store.held()).isEqualTo(new RetainedPayloads.Held(0L, 0L));

        // Quarantine when orphans is a regular file triggers ARTIFACT_STORAGE_UNSAFE
        Files.delete(orphans.resolve(ID.value()));
        Files.delete(orphans);
        Files.writeString(orphans, "not-a-dir", StandardCharsets.UTF_8);
        store.append(ID, 0L, new byte[] {7, 8});
        assertRefused(() -> store.quarantine(ID), ArtifactErrorCode.ARTIFACT_STORAGE_UNSAFE);
        Files.delete(orphans);

        // Mocked PrivateStorages throwing UnsafeStorageException and IOException on createFolder
        PrivateStorages unsafeStorages = Mockito.mock(PrivateStorages.class);
        Mockito.doThrow(new UnsafeStorageException("root", "unsupported")).when(unsafeStorages).createFolder(Mockito.any());
        FileArtifactPayloadStore unsafeStore = new FileArtifactPayloadStore(new StorageRoots(dir.resolve("missing-a"), dir.resolve("out-a")), unsafeStorages, codec);
        assertRefused(unsafeStore::usable, ArtifactErrorCode.ARTIFACT_STORAGE_UNSAFE);
        assertRefused(unsafeStore::stored, ArtifactErrorCode.ARTIFACT_STORAGE_UNSAFE);

        PrivateStorages ioStorages = Mockito.mock(PrivateStorages.class);
        Mockito.doThrow(new IOException("fs down")).when(ioStorages).createFolder(Mockito.any());
        FileArtifactPayloadStore ioStore = new FileArtifactPayloadStore(new StorageRoots(dir.resolve("missing-b"), dir.resolve("out-b")), ioStorages, codec);
        assertRefused(ioStore::usable, ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR);
        assertRefused(ioStore::stored, ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0502")
    @Test
    @DisplayName("Refuses directory link or NTFS junction in truncate, length, open, rawFileSize, and append paths")
    void refusesDirectoryLinkOrJunctionAcrossPayloadOperations(@TempDir Path dir) throws Exception {
        Path externalDir = Files.createDirectories(dir.resolve("external-target"));
        Path externalFile = Files.write(externalDir.resolve(ID.value()), new byte[] {1, 2, 3, 4});
        Path linkedArtifactsRoot = TestStorage.createDirectoryLink(dir.resolve("linked-artifacts"), externalDir);
        try {
            StorageRoots linkedRoots = new StorageRoots(linkedArtifactsRoot, dir.resolve("outputs"));
            ChunkedAeadCodec codec = new ChunkedAeadCodec(keyringIn(dir), new SecureRandom());
            FileArtifactPayloadStore store = new FileArtifactPayloadStore(linkedRoots, TestStorage.rules(), codec);

            assertRefusedUnsafeLink(() -> store.truncate(ID, 0L));
            assertRefusedUnsafeLink(() -> store.length(ID));
            assertRefusedUnsafeLink(() -> {
                try (var opened = store.open(ID)) {
                    throw new AssertionError("expected open() to fail, got " + opened);
                }
            });
            assertRefusedUnsafeLink(() -> store.rawFileSize(ID));
            assertRefusedUnsafeLink(() -> store.append(ID, 0L, new byte[] {9}));
            assertThat(Files.readAllBytes(externalFile)).containsExactly(1, 2, 3, 4);
        } finally {
            Files.deleteIfExists(linkedArtifactsRoot);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0503")
    @Test
    @Tag("fs-links")
    @DisplayName("Refuses file symbolic link at artifact entry across truncate, length, open, rawFileSize, and append")
    void refusesFileSymlinkAcrossPayloadOperations(@TempDir Path dir) throws Exception {
        StorageRoots roots = new StorageRoots(dir.resolve("artifacts"), dir.resolve("outputs"));
        ChunkedAeadCodec codec = new ChunkedAeadCodec(keyringIn(dir), new SecureRandom());
        FileArtifactPayloadStore store = new FileArtifactPayloadStore(roots, TestStorage.rules(), codec);
        Files.createDirectories(roots.artifacts());
        Path external = Files.write(dir.resolve("outside.bin"), new byte[] {1, 2, 3, 4});
        Path symlink = Files.createSymbolicLink(roots.artifacts().resolve(ID.value()), external);
        try {
            assertRefusedUnsafeLink(() -> store.truncate(ID, 0L));
            assertRefusedUnsafeLink(() -> store.length(ID));
            assertRefusedUnsafeLink(() -> {
                try (var opened = store.open(ID)) {
                    throw new AssertionError("expected open() to fail, got " + opened);
                }
            });
            assertRefusedUnsafeLink(() -> store.rawFileSize(ID));
            assertRefusedUnsafeLink(() -> store.append(ID, 0L, new byte[] {9}));
            assertThat(Files.readAllBytes(external)).containsExactly(1, 2, 3, 4);
        } finally {
            Files.deleteIfExists(symlink);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0504")
    @Test
    @DisplayName("rawFileSize refuses a directory at an existing artifact path without following non-regular entries")
    void rawFileSizeRefusesDirectoryAtArtifactEntry(@TempDir Path dir) throws Exception {
        StorageRoots roots = new StorageRoots(dir.resolve("artifacts"), dir.resolve("outputs"));
        ChunkedAeadCodec codec = new ChunkedAeadCodec(keyringIn(dir), new SecureRandom());
        FileArtifactPayloadStore store = new FileArtifactPayloadStore(roots, TestStorage.rules(), codec);
        Files.createDirectories(roots.artifacts().resolve(ID.value()));

        assertThatThrownBy(() -> store.rawFileSize(ID))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> {
                assertThat(e.code()).isEqualTo(ArtifactErrorCode.ARTIFACT_STORAGE_UNSAFE);
                assertThat(e.getCause()).isInstanceOfSatisfying(UnsafeStorageException.class,
                    cause -> assertThat(cause.reasonKind()).isEqualTo(UnsafeStorageException.Reason.NOT_REGULAR_FILE));
            });
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0505")
    @Test
    @DisplayName("Passes LinkOption.NOFOLLOW_LINKS on every FileChannel open for existing artifacts across append, length, open, truncate, and lock probing")
    void passesNoFollowLinksOnEveryExistingArtifactOpen(@TempDir Path dir) throws Exception {
        StorageRoots roots = new StorageRoots(dir.resolve("artifacts"), dir.resolve("outputs"));
        AttachmentKeyring ring = keyringIn(dir);
        ChunkedAeadCodec codec = new ChunkedAeadCodec(ring, new SecureRandom());

        List<Set<OpenOption>> storageOpens = new ArrayList<>();
        List<Set<OpenOption>> channelOpens = new ArrayList<>();
        Path artifactFile = roots.artifacts().resolve(ID.value());

        RecordingPrivateStorages recordingStorages = new RecordingPrivateStorages(artifactFile, storageOpens);
        FileArtifactPayloadStore.ChannelOpener recordingOpener = (file, options) -> {
            channelOpens.add(Set.of(options));
            return FileChannel.open(file, options);
        };
        FileArtifactPayloadStore store = new FileArtifactPayloadStore(roots, recordingStorages, codec, recordingOpener);

        // Initial creation uses CREATE_NEW
        store.append(ID, 0L, new byte[] {1, 2, 3, 4});
        storageOpens.clear();
        channelOpens.clear();

        // 1. Subsequent append to an existing artifact must pass NOFOLLOW_LINKS via PrivateStorages.open
        store.append(ID, 4L, new byte[] {5, 6});
        assertThat(storageOpens).hasSize(1);
        assertThat(storageOpens.getFirst()).contains(LinkOption.NOFOLLOW_LINKS);

        // 2. length() must pass NOFOLLOW_LINKS
        assertThat(store.length(ID)).isEqualTo(6L);
        assertThat(channelOpens).hasSize(1);
        assertThat(channelOpens.getFirst()).contains(LinkOption.NOFOLLOW_LINKS);

        // 3. open() must pass NOFOLLOW_LINKS
        try (var read = store.open(ID)) {
            assertThat(read.size()).isEqualTo(6L);
        }
        assertThat(channelOpens).hasSize(2);
        assertThat(channelOpens.get(1)).contains(LinkOption.NOFOLLOW_LINKS);

        // 4. truncate() must pass NOFOLLOW_LINKS
        store.truncate(ID, 3L);
        assertThat(channelOpens).hasSize(3);
        assertThat(channelOpens.get(2)).contains(LinkOption.NOFOLLOW_LINKS);

        // 5. readFailure -> isDataRegionLocked() probe must also pass NOFOLLOW_LINKS
        List<Set<OpenOption>> probeOpens = new ArrayList<>();
        FileArtifactPayloadStore.ChannelOpener probeOpener = (file, options) -> {
            probeOpens.add(Set.of(options));
            return FileChannel.open(file, options);
        };
        FileArtifactPayloadStore failingStore = new FileArtifactPayloadStore(
            roots,
            TestStorage.rules(),
            throwingReadCodec(ring, new IOException("simulated read failure")),
            probeOpener
        );
        assertRefused(() -> failingStore.length(ID), ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR);
        assertThat(probeOpens).hasSize(2);
        assertThat(probeOpens).allSatisfy(opts -> assertThat(opts).contains(LinkOption.NOFOLLOW_LINKS));
    }

    private void assertRefusedUnsafeLink(ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(RequestRefusedException.class, e -> {
            assertThat(e.code()).isEqualTo(ArtifactErrorCode.ARTIFACT_STORAGE_UNSAFE);
            assertThat(e.getCause()).isInstanceOfSatisfying(UnsafeStorageException.class,
                cause -> assertThat(cause.reasonKind()).isEqualTo(UnsafeStorageException.Reason.LINK_OR_REPARSE));
        });
    }

    private ChunkedAeadCodec throwingReadCodec(AttachmentKeyring ring, IOException failure) {
        return new ChunkedAeadCodec(ring, new SecureRandom()) {
            @Override
            public long plaintextLength(FileChannel channel, Scope scope, String fileId) throws IOException {
                throw failure;
            }

            @Override
            public DecryptedStream openDecryptingChannel(FileChannel channel, Scope scope, String fileId) throws IOException {
                throw failure;
            }

            @Override
            public long append(FileChannel channel, Scope scope, String fileId, long expectedPlainOffset, byte[] data) throws IOException {
                throw failure;
            }

            @Override
            public void truncate(FileChannel channel, Scope scope, String fileId, long targetPlainLength) throws IOException {
                throw failure;
            }
        };
    }

    private void assertRefused(ThrowingCallable call, ArtifactErrorCode expected) {
        assertThatThrownBy(call).isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(expected));
    }

    private static final class NullLockPrivateStorages extends PrivateStorages {
        private final PrivateStorages delegate = TestStorage.rules();

        NullLockPrivateStorages() {
            super(java.util.List.of());
        }

        @Override
        public void createFolder(Path folder) throws IOException {
            delegate.createFolder(folder);
        }

        @Override
        public void requireFolder(Path folder) {
            delegate.requireFolder(folder);
        }

        @Override
        public void requireRegularFile(Path file) {
            delegate.requireRegularFile(file);
        }

        @Override
        public FileChannel open(Path file, Set<? extends OpenOption> options) throws IOException {
            FileChannel inner = delegate.open(file, options);
            return new FileChannel() {
                @Override public FileLock tryLock(long position, long size, boolean shared) { return null; }
                @Override public int read(ByteBuffer dst) throws IOException { return inner.read(dst); }
                @Override public long read(ByteBuffer[] dsts, int offset, int length) throws IOException { return inner.read(dsts, offset, length); }
                @Override public int write(ByteBuffer src) throws IOException { return inner.write(src); }
                @Override public long write(ByteBuffer[] srcs, int offset, int length) throws IOException { return inner.write(srcs, offset, length); }
                @Override public long position() throws IOException { return inner.position(); }
                @Override public FileChannel position(long newPosition) throws IOException { inner.position(newPosition); return this; }
                @Override public long size() throws IOException { return inner.size(); }
                @Override public FileChannel truncate(long size) throws IOException { inner.truncate(size); return this; }
                @Override public void force(boolean metaData) throws IOException { inner.force(metaData); }
                @Override public long transferTo(long position, long count, WritableByteChannel target) throws IOException { return inner.transferTo(position, count, target); }
                @Override public long transferFrom(ReadableByteChannel src, long position, long count) throws IOException { return inner.transferFrom(src, position, count); }
                @Override public int read(ByteBuffer dst, long position) throws IOException { return inner.read(dst, position); }
                @Override public int write(ByteBuffer src, long position) throws IOException { return inner.write(src, position); }
                @Override public MappedByteBuffer map(MapMode mode, long position, long size) throws IOException { return inner.map(mode, position, size); }
                @Override public FileLock lock(long position, long size, boolean shared) throws IOException { return inner.lock(position, size, shared); }
                @Override protected void implCloseChannel() throws IOException { inner.close(); }
            };
        }
    }

    private static final class RecordingPrivateStorages extends PrivateStorages {
        private final PrivateStorages delegate = TestStorage.rules();
        private final Path targetFile;
        private final List<Set<OpenOption>> recordedOptions;

        RecordingPrivateStorages(Path targetFile, List<Set<OpenOption>> recordedOptions) {
            super(List.of());
            this.targetFile = targetFile.toAbsolutePath().normalize();
            this.recordedOptions = recordedOptions;
        }

        @Override
        public void createFolder(Path folder) throws IOException {
            delegate.createFolder(folder);
        }

        @Override
        public void requireFolder(Path folder) {
            delegate.requireFolder(folder);
        }

        @Override
        public void requireRegularFile(Path file) {
            delegate.requireRegularFile(file);
        }

        @Override
        public FileChannel open(Path file, Set<? extends OpenOption> options) throws IOException {
            if (file.toAbsolutePath().normalize().equals(targetFile)) {
                recordedOptions.add(Set.copyOf(options));
            }
            return delegate.open(file, options);
        }
    }
}
