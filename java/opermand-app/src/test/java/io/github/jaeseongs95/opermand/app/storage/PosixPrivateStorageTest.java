package io.github.jaeseongs95.opermand.app.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.AccessMode;
import java.nio.file.CopyOption;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileStore;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.StandardOpenOption;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.FileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.UserPrincipalLookupService;
import java.nio.file.spi.FileSystemProvider;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("SEC")
class PosixPrivateStorageTest {

    private static final Set<PosixFilePermission> DIR_OWNER_ONLY = Set.of(
        PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE);
    private static final Set<PosixFilePermission> FILE_OWNER_ONLY = Set.of(
        PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);

    @VeridgerCase("SSH_PORTAL-TC-SEC-0474")
    @Test
    @DisplayName("createFolder creates missing parent hierarchy with owner-only POSIX mode and skips existing ancestors")
    void createFolderCreatesMissingParentsWithOwnerOnlyMode(@TempDir Path root) throws IOException {
        SimulatedPosixFs fs = new SimulatedPosixFs();
        PosixPrivateStorage storage = new PosixPrivateStorage(_ -> DIR_OWNER_ONLY);

        Path target = fs.wrap(root.resolve("a").resolve("b").resolve("c"));
        storage.createFolder(target);

        assertThat(Files.isDirectory(root.resolve("a").resolve("b").resolve("c"))).isTrue();
        assertThat(fs.createdDirModes).hasSize(3);
        assertThat(fs.createdDirModes).allSatisfy(mode -> assertThat(mode).isEqualTo(DIR_OWNER_ONLY));

        fs.createdDirModes.clear();
        storage.createFolder(target);
        assertThat(fs.createdDirModes).isEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0475")
    @Test
    @DisplayName("createFolder tolerates concurrent directory creation via FileAlreadyExistsException and AccessDeniedException")
    void createFolderToleratesConcurrentDirectoryCreation(@TempDir Path root) throws IOException {
        SimulatedPosixFs fs = new SimulatedPosixFs();
        Path realExistingDir = Files.createDirectory(root.resolve("raced-dir"));
        Path realDeniedDir = Files.createDirectory(root.resolve("denied-dir"));
        fs.pretendMissingOnExists.add(realExistingDir.toAbsolutePath());
        fs.pretendMissingOnExists.add(realDeniedDir.toAbsolutePath());
        fs.createDirOverrides.put(realExistingDir.toAbsolutePath(), () -> {
            throw new FileAlreadyExistsException(realExistingDir.toString());
        });
        fs.createDirOverrides.put(realDeniedDir.toAbsolutePath(), () -> {
            throw new AccessDeniedException(realDeniedDir.toString());
        });

        PosixPrivateStorage storage = new PosixPrivateStorage(_ -> DIR_OWNER_ONLY);
        storage.createFolder(fs.wrap(realExistingDir.resolve("child")));
        storage.createFolder(fs.wrap(realDeniedDir.resolve("child")));

        assertThat(Files.isDirectory(realExistingDir.resolve("child"))).isTrue();
        assertThat(Files.isDirectory(realDeniedDir.resolve("child"))).isTrue();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0476")
    @Test
    @DisplayName("createFolder rethrows FileAlreadyExistsException and AccessDeniedException when path is not a directory")
    void createFolderRethrowsWhenNotADirectory(@TempDir Path root) throws IOException {
        SimulatedPosixFs fs = new SimulatedPosixFs();
        Path regularFile = Files.writeString(root.resolve("not-a-dir"), "x");
        Path deniedMissing = root.resolve("blocked");
        fs.pretendMissingOnExists.add(regularFile.toAbsolutePath());
        fs.createDirOverrides.put(regularFile.toAbsolutePath(), () -> {
            throw new FileAlreadyExistsException(regularFile.toString());
        });
        fs.createDirOverrides.put(deniedMissing.toAbsolutePath(), () -> {
            throw new AccessDeniedException(deniedMissing.toString());
        });

        PosixPrivateStorage storage = new PosixPrivateStorage(_ -> DIR_OWNER_ONLY);

        assertThatThrownBy(() -> storage.createFolder(fs.wrap(regularFile)))
            .isInstanceOf(FileAlreadyExistsException.class);
        assertThatThrownBy(() -> storage.createFolder(fs.wrap(deniedMissing)))
            .isInstanceOf(AccessDeniedException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0477")
    @Test
    @DisplayName("createFolder rolls back all created directories in reverse order when a nested directory has wide permissions")
    void createFolderRollsBackCreatedDirectoriesOnWidePermissions(@TempDir Path root) {
        SimulatedPosixFs fs = new SimulatedPosixFs();
        Path nested = root.resolve("parent").resolve("child");
        PosixPrivateStorage storage = new PosixPrivateStorage(path -> {
            if (path.toString().endsWith("child")) {
                return Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE, PosixFilePermission.GROUP_READ);
            }
            return DIR_OWNER_ONLY;
        });

        assertThatThrownBy(() -> storage.createFolder(fs.wrap(nested)))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("file store ignored the mode");

        assertThat(Files.exists(root.resolve("parent"))).isFalse();
        assertThat(Files.exists(nested)).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0478")
    @Test
    @DisplayName("createFolder reports cleanup failures and attaches suppressed exceptions when rollback cannot delete wide directory")
    void createFolderReportsCleanupFailuresOnRollback(@TempDir Path root) {
        SimulatedPosixFs fs = new SimulatedPosixFs();
        Path target = root.resolve("unremovable");
        fs.failDeletePaths.add(target.toAbsolutePath());
        PosixPrivateStorage storage = new PosixPrivateStorage(_ -> {
            throw new IOException("stat failed");
        });

        assertThatThrownBy(() -> storage.createFolder(fs.wrap(target)))
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("permissions of the new path could not be read back")
            .hasMessageContaining("could not be removed again")
            .satisfies(ex -> {
                assertThat(ex.getCause()).isInstanceOf(IOException.class);
                assertThat(ex.getSuppressed()).hasSize(1);
                assertThat(ex.getSuppressed()[0]).isInstanceOf(IOException.class);
            });
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0479")
    @Test
    @DisplayName("open rejects StandardOpenOption.CREATE and opens existing files without permission read-back")
    void openRejectsCreateAndOpensExistingWithoutReadBack(@TempDir Path root) throws IOException {
        SimulatedPosixFs fs = new SimulatedPosixFs();
        Path existing = Files.writeString(root.resolve("existing.dat"), "hello");
        AtomicBoolean readerCalled = new AtomicBoolean(false);
        PosixPrivateStorage storage = new PosixPrivateStorage(_ -> {
            readerCalled.set(true);
            return FILE_OWNER_ONLY;
        });

        assertThatThrownBy(() -> {
            try (FileChannel _ = storage.open(fs.wrap(existing), Set.of(StandardOpenOption.CREATE, StandardOpenOption.WRITE))) {
                org.assertj.core.api.Assertions.fail("Expected IllegalArgumentException");
            }
        })
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("CREATE_NEW");

        try (FileChannel channel = storage.open(fs.wrap(existing), Set.of(StandardOpenOption.READ))) {
            assertThat(channel.size()).isEqualTo(5);
        }
        assertThat(readerCalled).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0480")
    @Test
    @DisplayName("open with CREATE_NEW enforces owner-only permissions and succeeds when restricted")
    void openCreateNewSucceedsWithOwnerOnlyMode(@TempDir Path root) throws IOException {
        SimulatedPosixFs fs = new SimulatedPosixFs();
        Path file = root.resolve("secret.bin");
        PosixPrivateStorage storage = new PosixPrivateStorage(_ -> FILE_OWNER_ONLY);

        try (FileChannel channel = storage.open(fs.wrap(file), Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
            assertThat(channel.write(ByteBuffer.wrap(new byte[] {1, 2, 3}))).isEqualTo(3);
        }

        assertThat(Files.readAllBytes(file)).containsExactly(1, 2, 3);
        assertThat(fs.createdFileModes).containsExactly(FILE_OWNER_ONLY);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0481")
    @Test
    @DisplayName("open with CREATE_NEW closes channel and removes file when permission check fails, recording close failure as suppressed")
    void openCreateNewCleansUpAndRecordsSuppressedCloseFailure(@TempDir Path root) {
        SimulatedPosixFs fs = new SimulatedPosixFs();
        Path wideFile = root.resolve("wide.bin");
        PosixPrivateStorage storage = new PosixPrivateStorage(_ -> Set.of(
            PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OTHERS_READ));

        assertThatThrownBy(() -> {
            try (FileChannel _ = storage.open(fs.wrap(wideFile), Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
                org.assertj.core.api.Assertions.fail("Expected UnsafeStorageException");
            }
        })
            .isInstanceOf(UnsafeStorageException.class)
            .hasMessageContaining("file store ignored the mode");

        assertThat(Files.exists(wideFile)).isFalse();

        Path closeFailsFile = root.resolve("close-fails.bin");
        fs.failClosePaths.add(closeFailsFile.toAbsolutePath());
        PosixPrivateStorage runtimeFailureStorage = new PosixPrivateStorage(_ -> {
            throw new SecurityException("denied");
        });

        assertThatThrownBy(() -> {
            try (FileChannel _ = runtimeFailureStorage.open(fs.wrap(closeFailsFile), Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
                org.assertj.core.api.Assertions.fail("Expected UnsafeStorageException");
            }
        })
            .isInstanceOf(UnsafeStorageException.class)
            .satisfies(ex -> {
                assertThat(ex.getCause()).isInstanceOf(SecurityException.class);
                assertThat(ex.getSuppressed()).hasSize(1);
                assertThat(ex.getSuppressed()[0]).isInstanceOf(IOException.class).hasMessage("close failed");
            });
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0482")
    @Test
    @DisplayName("verifyOwnerOnly falls back to absolute parent when given a single-segment path whose getParent is null")
    void verifyOwnerOnlyHandlesNullParentPath(@TempDir Path root) throws IOException {
        SimulatedPosixFs fs = new SimulatedPosixFs();
        Path realKey = Files.writeString(root.resolve("single-segment.key"), "k");
        Path nullParentPath = fs.wrapWithoutParent(realKey);
        java.util.concurrent.atomic.AtomicReference<Path> seenProbe = new java.util.concurrent.atomic.AtomicReference<>();
        PosixPrivateStorage storage = new PosixPrivateStorage(
            _ -> FILE_OWNER_ONLY,
            _ -> 1000,
            probeDir -> {
                seenProbe.set(java.util.Objects.requireNonNull(probeDir, "probeDir was null!"));
                return 1000;
            }
        );

        storage.verifyOwnerOnly(nullParentPath);
        assertThat(seenProbe.get().toString()).isEqualTo(realKey.toAbsolutePath().getParent().toString());
    }

    @FunctionalInterface
    private interface IoAction {
        void run() throws IOException;
    }

    private static final class SimulatedPosixFs {
        final List<Set<PosixFilePermission>> createdDirModes = new ArrayList<>();
        final List<Set<PosixFilePermission>> createdFileModes = new ArrayList<>();
        final List<Path> pretendMissingOnExists = new ArrayList<>();
        final Map<Path, IoAction> createDirOverrides = new HashMap<>();
        final List<Path> failDeletePaths = new ArrayList<>();
        final List<Path> failClosePaths = new ArrayList<>();
        private final SimulatedProvider provider = new SimulatedProvider(this);
        private final SimulatedFileSystem fileSystem = new SimulatedFileSystem(provider);

        Path wrap(Path real) {
            return new SimulatedPath(fileSystem, real, false);
        }

        Path wrapWithoutParent(Path real) {
            return new SimulatedPath(fileSystem, real, true);
        }

        private static Path unwrap(Path path) {
            return path instanceof SimulatedPath wrapped ? wrapped.delegate : path;
        }
    }

    private static final class SimulatedProvider extends FileSystemProvider {
        private final SimulatedPosixFs state;

        SimulatedProvider(SimulatedPosixFs state) {
            this.state = state;
        }

        @Override
        public String getScheme() {
            return "simposix";
        }

        @Override
        public FileSystem newFileSystem(URI uri, Map<String, ?> env) {
            throw new UnsupportedOperationException();
        }

        @Override
        public FileSystem getFileSystem(URI uri) {
            throw new UnsupportedOperationException();
        }

        @Override
        public @NonNull Path getPath(@NonNull URI uri) {
            throw new UnsupportedOperationException();
        }

        @Override
        public FileChannel newFileChannel(Path path, Set<? extends OpenOption> options, FileAttribute<?>... attrs) throws IOException {
            Path real = SimulatedPosixFs.unwrap(path);
            for (FileAttribute<?> attr : attrs) {
                if ("posix:permissions".equals(attr.name()) && attr.value() instanceof Set<?> set) {
                    Set<PosixFilePermission> perms = new java.util.HashSet<>();
                    for (Object o : set) {
                        perms.add((PosixFilePermission) o);
                    }
                    state.createdFileModes.add(perms);
                }
            }
            FileChannel delegate = real.getFileSystem().provider().newFileChannel(real, options);
            if (state.failClosePaths.contains(real.toAbsolutePath())) {
                return new FailingCloseFileChannel(delegate);
            }
            return delegate;
        }

        @Override
        public SeekableByteChannel newByteChannel(Path path, Set<? extends OpenOption> options, FileAttribute<?>... attrs) throws IOException {
            return newFileChannel(path, options, attrs);
        }

        @Override
        public DirectoryStream<Path> newDirectoryStream(Path dir, DirectoryStream.Filter<? super Path> filter) throws IOException {
            Path real = SimulatedPosixFs.unwrap(dir);
            return real.getFileSystem().provider().newDirectoryStream(real, filter);
        }

        @Override
        public void createDirectory(Path dir, FileAttribute<?>... attrs) throws IOException {
            Path real = SimulatedPosixFs.unwrap(dir);
            IoAction override = state.createDirOverrides.get(real.toAbsolutePath());
            if (override != null) {
                override.run();
                return;
            }
            for (FileAttribute<?> attr : attrs) {
                if ("posix:permissions".equals(attr.name()) && attr.value() instanceof Set<?> set) {
                    Set<PosixFilePermission> perms = new java.util.HashSet<>();
                    for (Object o : set) {
                        perms.add((PosixFilePermission) o);
                    }
                    state.createdDirModes.add(perms);
                }
            }
            real.getFileSystem().provider().createDirectory(real);
        }

        @Override
        public void delete(Path path) throws IOException {
            Path real = SimulatedPosixFs.unwrap(path);
            if (state.failDeletePaths.contains(real.toAbsolutePath())) {
                throw new IOException("simulated delete failure");
            }
            real.getFileSystem().provider().delete(real);
        }

        @Override
        public boolean deleteIfExists(Path path) throws IOException {
            Path real = SimulatedPosixFs.unwrap(path);
            if (state.failDeletePaths.contains(real.toAbsolutePath())) {
                throw new IOException("simulated deleteIfExists failure");
            }
            return real.getFileSystem().provider().deleteIfExists(real);
        }

        @Override
        public void copy(Path source, Path target, CopyOption... options) throws IOException {
            Path s = SimulatedPosixFs.unwrap(source);
            Path t = SimulatedPosixFs.unwrap(target);
            s.getFileSystem().provider().copy(s, t, options);
        }

        @Override
        public void move(Path source, Path target, CopyOption... options) throws IOException {
            Path s = SimulatedPosixFs.unwrap(source);
            Path t = SimulatedPosixFs.unwrap(target);
            s.getFileSystem().provider().move(s, t, options);
        }

        @Override
        public boolean isSameFile(Path path, Path path2) throws IOException {
            Path p1 = SimulatedPosixFs.unwrap(path);
            Path p2 = SimulatedPosixFs.unwrap(path2);
            return p1.getFileSystem().provider().isSameFile(p1, p2);
        }

        @Override
        public boolean isHidden(Path path) throws IOException {
            Path real = SimulatedPosixFs.unwrap(path);
            return real.getFileSystem().provider().isHidden(real);
        }

        @Override
        public FileStore getFileStore(Path path) throws IOException {
            Path real = SimulatedPosixFs.unwrap(path);
            return real.getFileSystem().provider().getFileStore(real);
        }

        @Override
        public void checkAccess(Path path, AccessMode... modes) throws IOException {
            Path real = SimulatedPosixFs.unwrap(path);
            real.getFileSystem().provider().checkAccess(real, modes);
        }

        @Override
        public <V extends FileAttributeView> V getFileAttributeView(Path path, Class<V> type, LinkOption... options) {
            Path real = SimulatedPosixFs.unwrap(path);
            return real.getFileSystem().provider().getFileAttributeView(real, type, options);
        }

        @Override
        public <A extends BasicFileAttributes> A readAttributes(Path path, Class<A> type, LinkOption... options) throws IOException {
            Path real = SimulatedPosixFs.unwrap(path);
            if (options.length > 0 && state.pretendMissingOnExists.remove(real.toAbsolutePath())) {
                throw new java.nio.file.NoSuchFileException(real.toString());
            }
            return real.getFileSystem().provider().readAttributes(real, type, options);
        }

        @Override
        public Map<String, Object> readAttributes(Path path, String attributes, LinkOption... options) throws IOException {
            Path real = SimulatedPosixFs.unwrap(path);
            return real.getFileSystem().provider().readAttributes(real, attributes, options);
        }

        @Override
        public void setAttribute(Path path, String attribute, Object value, LinkOption... options) throws IOException {
            Path real = SimulatedPosixFs.unwrap(path);
            real.getFileSystem().provider().setAttribute(real, attribute, value, options);
        }
    }

    private static final class SimulatedFileSystem extends FileSystem {
        private final FileSystemProvider provider;

        SimulatedFileSystem(FileSystemProvider provider) {
            this.provider = provider;
        }

        @Override
        public FileSystemProvider provider() {
            return provider;
        }

        @Override
        public void close() {
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public boolean isReadOnly() {
            return false;
        }

        @Override
        public String getSeparator() {
            return java.nio.file.FileSystems.getDefault().getSeparator();
        }

        @Override
        public Iterable<Path> getRootDirectories() {
            return List.of();
        }

        @Override
        public Iterable<FileStore> getFileStores() {
            return List.of();
        }

        @Override
        public Set<String> supportedFileAttributeViews() {
            return Set.of("basic", "posix");
        }

        @Override
        public @NonNull Path getPath(@NonNull String first, String @NonNull ... more) {
            return new SimulatedPath(this, Path.of(first, more));
        }

        @Override
        public PathMatcher getPathMatcher(String syntaxAndPattern) {
            throw new UnsupportedOperationException();
        }

        @Override
        public UserPrincipalLookupService getUserPrincipalLookupService() {
            throw new UnsupportedOperationException();
        }

        @Override
        public WatchService newWatchService() {
            throw new UnsupportedOperationException();
        }
    }

    private record SimulatedPath(SimulatedFileSystem fs, Path delegate, boolean hideParent) implements Path {
        private SimulatedPath(SimulatedFileSystem fs, Path delegate) {
            this(fs, delegate, false);
        }

        private Path wrapOrNull(Path p) {
            return p == null ? null : new SimulatedPath(fs, p, false);
        }

        @Override
        public @NonNull FileSystem getFileSystem() {
            return fs;
        }

        @Override
        public boolean isAbsolute() {
            return delegate.isAbsolute();
        }

        @Override
        public Path getRoot() {
            return wrapOrNull(delegate.getRoot());
        }

        @Override
        public Path getFileName() {
            return wrapOrNull(delegate.getFileName());
        }

        @Override
        public Path getParent() {
            return hideParent ? null : wrapOrNull(delegate.getParent());
        }

        @Override
        public int getNameCount() {
            return delegate.getNameCount();
        }

        @Override
        public @NonNull Path getName(int index) {
            return new SimulatedPath(fs, delegate.getName(index));
        }

        @Override
        public @NonNull Path subpath(int beginIndex, int endIndex) {
            return new SimulatedPath(fs, delegate.subpath(beginIndex, endIndex));
        }

        @Override
        public boolean startsWith(@NonNull Path other) {
            return delegate.startsWith(SimulatedPosixFs.unwrap(other));
        }

        @Override
        public boolean endsWith(@NonNull Path other) {
            return delegate.endsWith(SimulatedPosixFs.unwrap(other));
        }

        @Override
        public @NonNull Path normalize() {
            return new SimulatedPath(fs, delegate.normalize());
        }

        @Override
        public @NonNull Path resolve(@NonNull Path other) {
            return new SimulatedPath(fs, delegate.resolve(SimulatedPosixFs.unwrap(other)));
        }

        @Override
        public @NonNull Path relativize(@NonNull Path other) {
            return new SimulatedPath(fs, delegate.relativize(SimulatedPosixFs.unwrap(other)));
        }

        @Override
        public @NonNull URI toUri() {
            return delegate.toUri();
        }

        @Override
        public @NonNull Path toAbsolutePath() {
            return new SimulatedPath(fs, delegate.toAbsolutePath());
        }

        @Override
        public @NonNull Path toRealPath(LinkOption @NonNull ... options) throws IOException {
            return new SimulatedPath(fs, delegate.toRealPath(options));
        }

        @Override
        public @NonNull WatchKey register(@NonNull WatchService watcher, WatchEvent.@NonNull Kind<?> @NonNull [] events, WatchEvent.@NonNull Modifier @NonNull ... modifiers) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int compareTo(@NonNull Path other) {
            return delegate.compareTo(SimulatedPosixFs.unwrap(other));
        }

        @Override
        public @NonNull Iterator<Path> iterator() {
            Iterator<Path> it = delegate.iterator();
            return new Iterator<>() {
                @Override
                public boolean hasNext() {
                    return it.hasNext();
                }

                @Override
                public Path next() {
                    return new SimulatedPath(fs, it.next());
                }
            };
        }

        @Override
        public @NonNull String toString() {
            return delegate.toString();
        }
    }

    private static final class FailingCloseFileChannel extends FileChannel {
        private final FileChannel delegate;

        FailingCloseFileChannel(FileChannel delegate) {
            this.delegate = delegate;
        }

        @Override
        public int read(ByteBuffer dst) throws IOException {
            return delegate.read(dst);
        }

        @Override
        public long read(ByteBuffer[] dsts, int offset, int length) throws IOException {
            return delegate.read(dsts, offset, length);
        }

        @Override
        public int write(ByteBuffer src) throws IOException {
            return delegate.write(src);
        }

        @Override
        public long write(ByteBuffer[] srcs, int offset, int length) throws IOException {
            return delegate.write(srcs, offset, length);
        }

        @Override
        public long position() throws IOException {
            return delegate.position();
        }

        @Override
        public FileChannel position(long newPosition) throws IOException {
            delegate.position(newPosition);
            return this;
        }

        @Override
        public long size() throws IOException {
            return delegate.size();
        }

        @Override
        public FileChannel truncate(long size) throws IOException {
            delegate.truncate(size);
            return this;
        }

        @Override
        public void force(boolean metaData) throws IOException {
            delegate.force(metaData);
        }

        @Override
        public long transferTo(long position, long count, WritableByteChannel target) throws IOException {
            return delegate.transferTo(position, count, target);
        }

        @Override
        public long transferFrom(ReadableByteChannel src, long position, long count) throws IOException {
            return delegate.transferFrom(src, position, count);
        }

        @Override
        public int read(ByteBuffer dst, long position) throws IOException {
            return delegate.read(dst, position);
        }

        @Override
        public int write(ByteBuffer src, long position) throws IOException {
            return delegate.write(src, position);
        }

        @Override
        public MappedByteBuffer map(MapMode mode, long position, long size) throws IOException {
            return delegate.map(mode, position, size);
        }

        @Override
        public FileLock lock(long position, long size, boolean shared) throws IOException {
            return delegate.lock(position, size, shared);
        }

        @Override
        public FileLock tryLock(long position, long size, boolean shared) throws IOException {
            return delegate.tryLock(position, size, shared);
        }

        @Override
        protected void implCloseChannel() throws IOException {
            delegate.close();
            throw new IOException("close failed");
        }
    }
}
