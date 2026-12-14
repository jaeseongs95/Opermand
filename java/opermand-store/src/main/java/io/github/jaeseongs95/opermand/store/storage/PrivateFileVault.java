package io.github.jaeseongs95.opermand.store.storage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.CopyOption;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.SecureRandom;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongConsumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.jaeseongs95.opermand.app.storage.AclPrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PosixPrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.app.storage.UnsafeStorageException;

/**
 * Shared owner-only private file operations backing artifact payloads, command output files, and encrypted operation attachments.
 * Centralizes private directory preparation, regular-file validation, transient {@link AccessDeniedException} move retries,
 * non-overwriting quarantine moves, best-effort POSIX directory sync, and private temp-file publishing without {@code ATOMIC_MOVE}
 * where cross-volume or Windows replace semantics disallow it.
 */
public final class PrivateFileVault {

    @FunctionalInterface
    public interface IoAction {
        void run() throws IOException;
    }

    @FunctionalInterface
    public interface MoveOperation {
        void move(Path source, Path target, CopyOption... options) throws IOException;
    }

    @FunctionalInterface
    public interface DirectorySyncOperation {
        void sync(Path directory) throws IOException;
    }

    private static final Logger LOG = LoggerFactory.getLogger(PrivateFileVault.class);
    private static final int MAX_TRANSIENT_MOVE_ATTEMPTS = 5;
    private static final long INITIAL_MOVE_RETRY_DELAY_MS = 10L;
    private static final long MAX_MOVE_RETRY_DELAY_MS = 80L;
    private static final Set<String> RESERVED_WINDOWS_DEVICES = Set.of(
        "CON", "PRN", "AUX", "NUL",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9"
    );

    private final PrivateStorages storages;
    private final MoveOperation mover;
    private final DirectorySyncOperation syncer;
    private final LongConsumer retryWait;

    public PrivateFileVault(PrivateStorages storages) {
        this(storages, Files::move, PrivateFileVault::defaultDirectorySync, ms -> LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(ms)));
    }

    public PrivateFileVault(PrivateStorages storages, MoveOperation mover, DirectorySyncOperation syncer, LongConsumer retryWait) {
        this.storages = Objects.requireNonNull(storages, "storages");
        this.mover = Objects.requireNonNull(mover, "mover");
        this.syncer = Objects.requireNonNull(syncer, "syncer");
        this.retryWait = Objects.requireNonNull(retryWait, "retryWait");
    }

    /** Standard owner-only storages (POSIX permissions first, then Windows ACL). */
    public static PrivateStorages defaultStorages() {
        return new PrivateStorages(List.of(new PosixPrivateStorage(), new AclPrivateStorage()));
    }

    /** Standard vault configured with {@link #defaultStorages()}. */
    public static PrivateFileVault defaultVault() {
        return new PrivateFileVault(defaultStorages());
    }

    /**
     * Returns {@code true} when {@code rawPath} represents a Windows UNC share (including mixed-slash {@code \/} and {@code /\}),
     * Win32 device namespace ({@code \\.\}, {@code \\?\}), drive-relative path ({@code C:foo}), or reserved Windows device name
     * ({@code CON}, {@code PRN}, {@code AUX}, {@code NUL}, {@code COM1..9}, {@code LPT1..9}). Purely lexical; performs no OS I/O.
     */
    public static boolean isUncOrDevicePath(String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) {
            return false;
        }
        String p = rawPath.trim();
        if (p.isEmpty()) {
            return false;
        }
        if (p.length() >= 2) {
            char c0 = p.charAt(0);
            char c1 = p.charAt(1);
            if ((c0 == '\\' || c0 == '/') && (c1 == '\\' || c1 == '/')) {
                return true;
            }
            if (((c0 >= 'A' && c0 <= 'Z') || (c0 >= 'a' && c0 <= 'z')) && c1 == ':') {
                if (p.length() == 2 || (p.charAt(2) != '\\' && p.charAt(2) != '/')) {
                    return true;
                }
            }
        }
        String upper = p.replace('/', '\\').toUpperCase(Locale.ROOT);
        if (upper.startsWith("\\\\?\\") || upper.startsWith("\\\\.\\")) {
            return true;
        }
        int start = 0;
        int len = upper.length();
        while (start < len) {
            int sep = upper.indexOf('\\', start);
            int end = sep < 0 ? len : sep;
            if (end > start && isReservedWindowsDeviceSegment(upper.substring(start, end))) {
                return true;
            }
            if (sep < 0) {
                break;
            }
            start = sep + 1;
        }
        return false;
    }

    private static boolean isReservedWindowsDeviceSegment(String upperSegment) {
        int dot = upperSegment.indexOf('.');
        String base = dot >= 0 ? upperSegment.substring(0, dot) : upperSegment;
        int end = base.length();
        while (end > 0 && base.charAt(end - 1) == ' ') {
            end--;
        }
        if (end == 0) {
            return false;
        }
        String trimmed = end == base.length() ? base : base.substring(0, end);
        return RESERVED_WINDOWS_DEVICES.contains(trimmed);
    }

    /** Returns {@code true} when {@code path} or its root represents an unsafe UNC, Win32 device, drive-relative, or reserved device path. */
    public static boolean isUncOrDevicePath(Path path) {
        Objects.requireNonNull(path, "path");
        if (isUncOrDevicePath(path.toString())) {
            return true;
        }
        Path root = path.getRoot();
        return root != null && isUncOrDevicePath(root.toString());
    }

    /** Rejects UNC, mixed-slash UNC, Win32 device, drive-relative, and reserved device raw path strings before {@link Path#of} or OS I/O. */
    public static void requireLocalPath(String rawPath) {
        if (isUncOrDevicePath(rawPath)) {
            throw new UnsafeStorageException(
                rawPath.trim(),
                UnsafeStorageException.Reason.UNSAFE_PATH,
                "UNC network share, Win32 device, drive-relative, or reserved device path is not permitted"
            );
        }
    }

    /** Rejects UNC, mixed-slash UNC, Win32 device, drive-relative, and reserved device {@link Path} values before any OS I/O. */
    public static void requireLocalPath(Path path) {
        Objects.requireNonNull(path, "path");
        requireLocalPath(path.toString());
        Path root = path.getRoot();
        if (root != null) {
            requireLocalPath(root.toString());
        }
    }

    /** Walks every existing ancestor segment from root to {@code path}, rejecting any UNC/device path, symlink, or NTFS junction. */
    public static void requireNoLinkOrReparseInChain(Path path) throws IOException {
        requireLocalPath(path);
        Path normalized = path.toAbsolutePath().normalize();
        requireLocalPath(normalized);
        Path cursor = Objects.requireNonNull(normalized.getRoot(), "normalized path root");
        for (Path segment : normalized) {
            cursor = cursor.resolve(segment);
            BasicFileAttributes attrs = readAttributesOrNull(cursor);
            if (attrs == null) {
                break;
            }
            if (attrs.isSymbolicLink() || attrs.isOther()) {
                throw new UnsafeStorageException(cursor.toString(), UnsafeStorageException.Reason.LINK_OR_REPARSE, "symbolic link or NTFS junction is not permitted");
            }
        }
    }

    private static BasicFileAttributes readAttributesOrNull(Path path) throws IOException {
        try {
            return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException missing) {
            return null;
        }
    }

    /** Rejects any existing symbolic link or Windows NTFS junction/reparse point at {@code path} or its ancestors. */
    public static BasicFileAttributes requireNotLinkOrReparse(Path path) throws IOException {
        requireNoLinkOrReparseInChain(path);
        BasicFileAttributes attrs = Files.readAttributes(Objects.requireNonNull(path, "path"), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attrs.isSymbolicLink() || attrs.isOther()) {
            throw new UnsafeStorageException(path.toString(), UnsafeStorageException.Reason.LINK_OR_REPARSE, "symbolic link or NTFS junction is not permitted");
        }
        return attrs;
    }

    /** Verifies that {@code directory} (when present) and all existing ancestors are real directories, never symlinks or NTFS junctions. */
    public void requireDirectoryNonLink(Path directory) throws IOException {
        requireNoLinkOrReparseInChain(directory);
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        BasicFileAttributes attrs = requireNotLinkOrReparse(directory);
        if (!attrs.isDirectory()) {
            throw new UnsafeStorageException(directory.toString(), UnsafeStorageException.Reason.NOT_DIRECTORY, "not a directory");
        }
    }

    /** Verifies that {@code file} and all existing ancestors are real regular entries, never symlinks, dangling links, or NTFS junctions. */
    public void requireRegularNonLink(Path file) throws IOException {
        requireNoLinkOrReparseInChain(file);
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new UnsafeStorageException(file.toString(), UnsafeStorageException.Reason.NOT_REGULAR_FILE, "not a regular file");
        }
        BasicFileAttributes attrs = requireNotLinkOrReparse(file);
        if (!attrs.isRegularFile()) {
            throw new UnsafeStorageException(file.toString(), UnsafeStorageException.Reason.NOT_REGULAR_FILE, "not a regular file");
        }
    }

    /** Reads a regular non-link file up to {@code maxBytes} bytes without following symlinks or NTFS junctions. */
    public byte[] readBoundedRegularFile(Path file, int maxBytes) throws IOException {
        requireRegularNonLink(file);
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            long size = channel.size();
            if (size > maxBytes) {
                throw new BoundedFileTooLargeException(size, maxBytes, String.valueOf(file.getFileName()));
            }
            int len = (int) size;
            byte[] out = new byte[len];
            ByteBuffer buf = ByteBuffer.wrap(out);
            while (buf.hasRemaining()) {
                if (channel.read(buf) < 0) {
                    break;
                }
            }
            return buf.position() == len ? out : java.util.Arrays.copyOf(out, buf.position());
        }
    }

    /** Atomically creates a brand-new owner-only file at {@code file} with {@code bytes}, verifying parent non-link safety. */
    public Path createNewOwnerOnly(Path file, byte[] bytes) throws IOException {
        requireLocalPath(file);
        Objects.requireNonNull(bytes, "bytes");
        Path absolute = file.toAbsolutePath();
        Path parent = absolute.getParent();
        if (parent != null) {
            ensureDirectory(parent);
        }
        requireNoLinkOrReparseInChain(absolute);
        if (Files.exists(absolute, LinkOption.NOFOLLOW_LINKS)) {
            throw new FileAlreadyExistsException(absolute.toString());
        }
        try (FileChannel channel = storages.open(absolute, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
            ByteBuffer buf = ByteBuffer.wrap(bytes);
            while (buf.hasRemaining()) {
                channel.write(buf);
            }
            channel.force(true);
        }
        return absolute;
    }

    /**
     * Ensures {@code directory} exists (creating missing segments owner-only one segment at a time) and verifies
     * every existing and newly created segment is a real non-link directory before descending further.
     */
    public Path ensureDirectory(Path directory) throws IOException {
        requireLocalPath(directory);
        Path normalized = directory.toAbsolutePath().normalize();
        requireLocalPath(normalized);
        Path cursor = Objects.requireNonNull(normalized.getRoot(), "normalized path root");
        for (Path segment : normalized) {
            cursor = cursor.resolve(segment);
            BasicFileAttributes attrs = readAttributesOrNull(cursor);
            if (attrs == null) {
                storages.createFolder(cursor);
                attrs = Files.readAttributes(cursor, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            }
            if (attrs.isSymbolicLink() || attrs.isOther()) {
                throw new UnsafeStorageException(cursor.toString(), UnsafeStorageException.Reason.LINK_OR_REPARSE, "symbolic link or NTFS junction is not permitted");
            }
            if (!attrs.isDirectory()) {
                throw new UnsafeStorageException(cursor.toString(), UnsafeStorageException.Reason.NOT_DIRECTORY, "not a directory");
            }
        }
        storages.requireFolder(normalized);
        return directory;
    }

    /** Verifies that {@code file} is a regular non-link file (never a folder, device, symlink, dangling link, or NTFS junction). */
    public void requireRegularFile(Path file) {
        requireLocalPath(file);
        try {
            requireRegularNonLink(file);
        } catch (IOException e) {
            throw new UnsafeStorageException(file.toString(), UnsafeStorageException.Reason.NOT_REGULAR_FILE, "not a regular file", e);
        }
    }

    /** True when the path entry exists without following symbolic links. */
    public boolean exists(Path path) {
        requireLocalPath(path);
        return Files.exists(path, LinkOption.NOFOLLOW_LINKS);
    }

    /** Usable space on the file store backing {@code directory}, preparing it privately if missing. */
    public long usableBytes(Path directory) throws IOException {
        return Files.getFileStore(ensureDirectory(directory)).getUsableSpace();
    }

    /** Deletes {@code file} if present after verifying no ancestor is a link or NTFS junction (leaf links are unlinked without touching targets). */
    public boolean deleteIfExists(Path file) throws IOException {
        requireLocalPath(file);
        Path parent = file.toAbsolutePath().normalize().getParent();
        if (parent != null) {
            requireNoLinkOrReparseInChain(parent);
        }
        return Files.deleteIfExists(file);
    }

    /**
     * Opens {@code file} inside {@code directory}: attempts atomic owner-only creation via {@code CREATE_NEW}, and if the file
     * already exists verifies it is a regular non-link file and opens it with {@code existingOptions} and {@code NOFOLLOW_LINKS}.
     */
    public FileChannel openPrivate(Path directory, Path file, Set<? extends OpenOption> newOptions, Set<? extends OpenOption> existingOptions)
            throws IOException {
        requireLocalPath(directory);
        requireLocalPath(file);
        ensureDirectory(directory);
        requireNoLinkOrReparseInChain(file);
        Set<OpenOption> creating = new HashSet<>(newOptions);
        creating.add(StandardOpenOption.CREATE_NEW);
        try {
            return storages.open(file, creating);
        } catch (IOException notCreated) {
            if (!exists(file)) {
                throw notCreated;
            }
            requireRegularNonLink(file);
            Set<OpenOption> openingExisting = new HashSet<>(existingOptions);
            openingExisting.add(LinkOption.NOFOLLOW_LINKS);
            return storages.open(file, openingExisting);
        }
    }

    /** Opens a private channel directly with the exact caller-supplied {@link OpenOption} set after local-path validation. */
    public FileChannel openChannel(Path file, Set<? extends OpenOption> options) throws IOException {
        requireLocalPath(file);
        return storages.open(file, options);
    }

    /** Returns the underlying {@link PrivateStorages}. */
    public PrivateStorages storages() {
        return storages;
    }

    /**
     * Writes {@code bytes} into a freshly created owner-only temp file in {@code directory}, forces data to disk,
     * and moves it into {@code target} with {@code REPLACE_EXISTING} (avoiding {@code ATOMIC_MOVE} per cross-OS durability rules),
     * cleaning up the temp file if anything fails before move succeeds.
     */
    public void writePrivateTempAndReplace(Path directory, String tempPrefix, Path target, byte[] bytes, SecureRandom random) throws IOException {
        requireLocalPath(directory);
        requireLocalPath(target);
        Objects.requireNonNull(bytes, "bytes");
        Objects.requireNonNull(random, "random");
        ensureDirectory(directory);
        requireNoLinkOrReparseInChain(target);
        byte[] suffix = new byte[8];
        random.nextBytes(suffix);
        Path tmp = directory.resolve(".tmp-" + tempPrefix + "-" + HexFormat.of().formatHex(suffix));
        boolean moved = false;
        try {
            try (FileChannel channel = storages.open(tmp, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            moveWithTransientRetry(() -> mover.move(tmp, target, StandardCopyOption.REPLACE_EXISTING));
            moved = true;
        } finally {
            if (!moved) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ex) {
                    LOG.debug("Best-effort temp file cleanup failed: {}", tmp.getFileName(), ex);
                }
            }
        }
    }

    /**
     * Renames {@code source} to {@code target} preferring {@code ATOMIC_MOVE, REPLACE_EXISTING}, falling back to
     * {@code REPLACE_EXISTING} when the store rejects atomic move, retrying boundedly on transient {@link AccessDeniedException},
     * and best-effort forcing the parent directory entries to disk.
     */
    public void moveReplacingWithSync(Path source, Path target) throws IOException {
        requireLocalPath(source);
        requireLocalPath(target);
        moveWithTransientRetry(() -> {
            try {
                mover.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                LOG.warn("Atomic move not supported for {} -> {}; falling back to standard replace move", source.getFileName(), target.getFileName(), e);
                mover.move(source, target, StandardCopyOption.REPLACE_EXISTING);
            }
        });
        Path parent = target.getParent();
        if (parent != null) {
            syncDirectoryBestEffort(parent);
        }
    }

    /**
     * Moves {@code source} into {@code quarantineDir} under {@code baseName} (or {@code baseName-1}, {@code baseName-2}, ...)
     * without overwriting existing quarantined artifacts and without using {@code ATOMIC_MOVE}, retrying boundedly on
     * transient {@link AccessDeniedException}.
     */
    public Path quarantineUnique(Path source, Path quarantineDir, String baseName) throws IOException {
        requireLocalPath(source);
        requireLocalPath(quarantineDir);
        ensureDirectory(quarantineDir);
        for (int attempt = 0; ; attempt++) {
            Path candidate = attempt == 0 ? quarantineDir.resolve(baseName) : quarantineDir.resolve(baseName + "-" + attempt);
            try {
                moveWithTransientRetry(() -> mover.move(source, candidate));
                return candidate;
            } catch (FileAlreadyExistsException ex) {
                LOG.debug("Quarantine target {} already occupied; trying next unique suffix", candidate.getFileName(), ex);
            }
        }
    }

    /** Prepares an owner-only folder, translating storage policy failures into {@link IOException} for callers decoupled from {@code app}. */
    public void createPrivateFolderIo(Path dir) throws IOException {
        try {
            ensureDirectory(dir);
        } catch (UnsafeStorageException ex) {
            throw new IOException(ex.getMessage(), ex);
        }
    }

    /** Opens an owner-only channel, translating storage policy failures into {@link IOException} for callers decoupled from {@code app}. */
    public FileChannel openPrivateIo(Path file, Set<? extends OpenOption> options) throws IOException {
        try {
            requireLocalPath(file);
            return storages.open(file, options);
        } catch (UnsafeStorageException ex) {
            throw new IOException(ex.getMessage(), ex);
        }
    }

    /** Verifies a non-link directory, translating storage policy failures into {@link IOException}. */
    public void requireDirectoryNonLinkIo(Path directory) throws IOException {
        try {
            requireDirectoryNonLink(directory);
        } catch (UnsafeStorageException ex) {
            throw new IOException(ex.getMessage(), ex);
        }
    }

    /** Verifies a non-link regular file, translating storage policy failures into {@link IOException}. */
    public void requireRegularNonLinkIo(Path file) throws IOException {
        try {
            requireRegularNonLink(file);
        } catch (UnsafeStorageException ex) {
            throw new IOException(ex.getMessage(), ex);
        }
    }

    /** Reads a bounded non-link regular file, translating storage policy failures into {@link IOException}. */
    public byte[] readBoundedRegularFileIo(Path file, int maxBytes) throws IOException {
        try {
            return readBoundedRegularFile(file, maxBytes);
        } catch (UnsafeStorageException ex) {
            throw new IOException(ex.getMessage(), ex);
        }
    }

    /** Executes a move action with bounded exponential backoff on transient Windows/antivirus {@link AccessDeniedException}. */
    public void moveWithTransientRetry(IoAction action) throws IOException {
        long delayMs = INITIAL_MOVE_RETRY_DELAY_MS;
        for (int attempt = 1; ; attempt++) {
            try {
                action.run();
                return;
            } catch (AccessDeniedException e) {
                if (attempt >= MAX_TRANSIENT_MOVE_ATTEMPTS) {
                    throw e;
                }
                retryWait.accept(delayMs);
                delayMs = Math.min(delayMs * 2L, MAX_MOVE_RETRY_DELAY_MS);
            }
        }
    }

    /** Best-effort forces folder entries to disk on POSIX stores; warns and continues when unsupported (e.g. overlayfs/FUSE). */
    public void syncDirectoryBestEffort(Path directory) {
        requireLocalPath(directory);
        try {
            syncer.sync(directory);
        } catch (IOException | UnsupportedOperationException e) {
            LOG.warn("Directory fsync is unsupported or failed for {}; continuing after rename", directory, e);
        }
    }

    private static void defaultDirectorySync(Path directory) throws IOException {
        if (Files.getFileStore(directory).supportsFileAttributeView("posix")) {
            try (FileChannel folder = FileChannel.open(directory, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                folder.force(true);
            }
        }
    }
}
