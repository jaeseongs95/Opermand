package io.github.jaeseongs95.opermand.store.storage;

import java.io.IOException;
import java.io.Serial;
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
import java.util.Optional;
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
    private static final int MAX_QUARANTINE_ATTEMPTS = 10_000;
    private static final int MAX_TRANSIENT_MOVE_ATTEMPTS = 5;
    private static final long INITIAL_MOVE_RETRY_DELAY_MS = 10L;
    private static final long MAX_MOVE_RETRY_DELAY_MS = 80L;
    private static final Set<String> RESERVED_WINDOWS_DEVICES = Set.of(
        "CON", "PRN", "AUX", "NUL", "CONIN$", "CONOUT$",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9"
    );

    private final PrivateStorages storages;
    private final MoveOperation mover;
    private final DirectorySyncOperation syncer;
    private final LongConsumer retryWait;

    public PrivateFileVault(PrivateStorages storages) {
        this(storages, Files::move);
    }

    public PrivateFileVault(PrivateStorages storages, MoveOperation mover) {
        this(storages, mover, PrivateFileVault::defaultDirectorySync, ms -> LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(ms)));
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
        if (upper.startsWith("\\\\?\\") || upper.startsWith("\\\\.\\") || upper.startsWith("\\??\\")) {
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
        int end = upperSegment.length();
        for (int i = 0; i < end; i++) {
            char ch = upperSegment.charAt(i);
            if (ch == '.' || ch == ':') {
                end = i;
                break;
            }
        }
        while (end > 0 && upperSegment.charAt(end - 1) == ' ') {
            end--;
        }
        if (end == 0) {
            return false;
        }
        String base = end == upperSegment.length() ? upperSegment : upperSegment.substring(0, end);
        return RESERVED_WINDOWS_DEVICES.contains(base);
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

    /** Walks every raw and normalized ancestor segment from root to {@code path}, rejecting any UNC/device path, symlink, or NTFS junction. */
    public static void requireNoLinkOrReparseInChain(Path path) throws IOException {
        validateNoLinkOrReparseInChain(path);
    }

    /**
     * Walks every raw segment prefix of {@code path} (rejecting any symlink or NTFS junction before {@code ..}
     * can lexically erase it) and then verifies the normalized path chain as well, returning the verified absolute
     * normalized path for subsequent OS I/O.
     */
    public static Path validateNoLinkOrReparseInChain(Path path) throws IOException {
        requireLocalPath(path);
        Path absolute = path.toAbsolutePath();
        requireLocalPath(absolute);
        inspectPathSegmentsNoFollow(absolute);
        Path normalized = absolute.normalize();
        requireLocalPath(normalized);
        if (!normalized.equals(absolute)) {
            inspectPathSegmentsNoFollow(normalized);
        }
        return normalized;
    }

    private static void inspectPathSegmentsNoFollow(Path absolutePath) throws IOException {
        Path cursor = Objects.requireNonNull(absolutePath.getRoot(), "path root");
        int missingDepth = 0;
        for (Path segment : absolutePath) {
            String name = segment.toString();
            if (".".equals(name)) {
                continue;
            }
            if ("..".equals(name)) {
                if (missingDepth > 0) {
                    missingDepth--;
                }
                Path parent = cursor.getParent();
                cursor = parent != null ? parent : cursor;
                continue;
            }
            cursor = cursor.resolve(segment);
            if (missingDepth > 0) {
                missingDepth++;
                continue;
            }
            BasicFileAttributes attrs = readAttributesIfExists(cursor).orElse(null);
            if (attrs == null) {
                missingDepth = 1;
                continue;
            }
            if (attrs.isSymbolicLink() || attrs.isOther()) {
                throw new UnsafeStorageException(cursor.toString(), UnsafeStorageException.Reason.LINK_OR_REPARSE, "symbolic link or NTFS junction is not permitted");
            }
        }
    }

    /**
     * Verifies {@code directory} and its raw + normalized ancestor chain contain no symlinks or NTFS junctions,
     * returning its canonical real path when it exists as a regular directory or {@code null} when absent.
     */
    public static Path verifySafeExistingDirectory(Path directory) throws IOException {
        Path normalized = validateNoLinkOrReparseInChain(directory);
        BasicFileAttributes attrs = readAttributesIfExists(normalized).orElse(null);
        if (attrs == null) {
            return null;
        }
        if (attrs.isSymbolicLink() || attrs.isOther()) {
            throw new UnsafeStorageException(normalized.toString(), UnsafeStorageException.Reason.LINK_OR_REPARSE, "symbolic link or NTFS junction is not permitted");
        }
        if (!attrs.isDirectory()) {
            throw new UnsafeStorageException(normalized.toString(), UnsafeStorageException.Reason.NOT_DIRECTORY, "not a directory");
        }
        Path noFollowReal = normalized.toRealPath(LinkOption.NOFOLLOW_LINKS);
        Path followedReal = normalized.toRealPath();
        if (!noFollowReal.equals(followedReal)) {
            throw new UnsafeStorageException(normalized.toString(), UnsafeStorageException.Reason.LINK_OR_REPARSE, "directory contains redirected ancestor link or junction");
        }
        return followedReal;
    }

    private static Optional<BasicFileAttributes> readAttributesIfExists(Path path) throws IOException {
        try {
            return Optional.of(Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS));
        } catch (NoSuchFileException missing) {
            return Optional.empty();
        }
    }

    /** Raised by {@link #readBoundedRegularFile} when a regular file exceeds its configured byte limit. */
    public static final class BoundedFileTooLargeException extends IOException {

        @Serial
        private static final long serialVersionUID = 1L;

        private final long actualBytes;
        private final int maxBytes;

        public BoundedFileTooLargeException(long actualBytes, int maxBytes, String fileName) {
            super("File exceeds maximum allowed size (" + actualBytes + " > " + maxBytes + "): " + fileName);
            this.actualBytes = actualBytes;
            this.maxBytes = maxBytes;
        }

        public long actualBytes() {
            return actualBytes;
        }

        public int maxBytes() {
            return maxBytes;
        }
    }

    /** Rejects any existing symbolic link or Windows NTFS junction/reparse point at {@code path} or its ancestors. */
    public static BasicFileAttributes requireNotLinkOrReparse(Path path) throws IOException {
        Path safePath = validateNoLinkOrReparseInChain(path);
        BasicFileAttributes attrs = Files.readAttributes(safePath, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attrs.isSymbolicLink() || attrs.isOther()) {
            throw new UnsafeStorageException(safePath.toString(), UnsafeStorageException.Reason.LINK_OR_REPARSE, "symbolic link or NTFS junction is not permitted");
        }
        return attrs;
    }

    /** Verifies that {@code directory} (when present) and all existing ancestors are real directories, never symlinks or NTFS junctions. */
    public void requireDirectoryNonLink(Path directory) throws IOException {
        Path safeDir = validateNoLinkOrReparseInChain(directory);
        if (!Files.exists(safeDir, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        BasicFileAttributes attrs = requireNotLinkOrReparse(safeDir);
        if (!attrs.isDirectory()) {
            throw new UnsafeStorageException(safeDir.toString(), UnsafeStorageException.Reason.NOT_DIRECTORY, "not a directory");
        }
    }

    /** Verifies that {@code file} and all existing ancestors are real regular entries, never symlinks, dangling links, or NTFS junctions. */
    public void requireRegularNonLink(Path file) throws IOException {
        Path safeFile = validateNoLinkOrReparseInChain(file);
        if (!Files.exists(safeFile, LinkOption.NOFOLLOW_LINKS)) {
            throw new UnsafeStorageException(safeFile.toString(), UnsafeStorageException.Reason.NOT_REGULAR_FILE, "not a regular file");
        }
        BasicFileAttributes attrs = requireNotLinkOrReparse(safeFile);
        if (!attrs.isRegularFile()) {
            throw new UnsafeStorageException(safeFile.toString(), UnsafeStorageException.Reason.NOT_REGULAR_FILE, "not a regular file");
        }
    }

    /** Reads a regular non-link file up to {@code maxBytes} bytes without following symlinks or NTFS junctions. */
    public byte[] readBoundedRegularFile(Path file, int maxBytes) throws IOException {
        if (maxBytes < 0) {
            throw new IllegalArgumentException("maxBytes must not be negative: " + maxBytes);
        }
        Path safeFile = validateNoLinkOrReparseInChain(file);
        requireRegularNonLink(safeFile);
        try (FileChannel channel = FileChannel.open(safeFile, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            long size = channel.size();
            if (size > maxBytes) {
                throw new BoundedFileTooLargeException(size, maxBytes, String.valueOf(safeFile.getFileName()));
            }
            int len = (int) size;
            byte[] out = new byte[len];
            ByteBuffer buf = ByteBuffer.wrap(out);
            while (buf.hasRemaining()) {
                int n = channel.read(buf);
                if (n < 0) {
                    break;
                }
                if (n == 0) {
                    throw new IOException("File channel read made no progress: " + safeFile.getFileName());
                }
            }
            if (!buf.hasRemaining()) {
                ByteBuffer extra = ByteBuffer.allocate(1);
                if (channel.read(extra) > 0) {
                    long currentSize = channel.size();
                    if (currentSize > maxBytes) {
                        throw new BoundedFileTooLargeException(currentSize, maxBytes, String.valueOf(safeFile.getFileName()));
                    }
                    throw new IOException("File grew while reading: " + safeFile.getFileName());
                }
            }
            return buf.position() == len ? out : java.util.Arrays.copyOf(out, buf.position());
        }
    }

    /** Atomically creates a brand-new owner-only file at {@code file} with {@code bytes}, verifying parent non-link safety. */
    public Path createNewOwnerOnly(Path file, byte[] bytes) throws IOException {
        Objects.requireNonNull(bytes, "bytes");
        Path safeFile = validateNoLinkOrReparseInChain(file);
        Path parent = safeFile.getParent();
        if (parent != null) {
            ensureDirectory(parent);
        }
        validateNoLinkOrReparseInChain(safeFile);
        if (Files.exists(safeFile, LinkOption.NOFOLLOW_LINKS)) {
            throw new FileAlreadyExistsException(safeFile.toString());
        }
        try (FileChannel channel = storages.open(safeFile, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
            writeFully(channel, bytes);
            channel.force(true);
        }
        return safeFile;
    }

    /**
     * Ensures {@code directory} exists (creating missing segments owner-only one segment at a time) and verifies
     * every existing and newly created segment is a real non-link directory before descending further.
     */
    public Path ensureDirectory(Path directory) throws IOException {
        Path normalized = validateNoLinkOrReparseInChain(directory);
        Path cursor = Objects.requireNonNull(normalized.getRoot(), "normalized path root");
        for (Path segment : normalized) {
            cursor = cursor.resolve(segment);
            BasicFileAttributes attrs = readAttributesIfExists(cursor).orElse(null);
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
        return normalized;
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

    /** Deletes {@code file} if present after verifying no raw or normalized ancestor is a link or NTFS junction (leaf links are unlinked without touching targets). */
    public boolean deleteIfExists(Path file) throws IOException {
        requireLocalPath(file);
        Path absolute = file.toAbsolutePath();
        requireLocalPath(absolute);
        Path rawParent = absolute.getParent();
        if (rawParent != null) {
            validateNoLinkOrReparseInChain(rawParent);
        }
        Path normalized = absolute.normalize();
        requireLocalPath(normalized);
        Path normalizedParent = normalized.getParent();
        if (normalizedParent != null) {
            validateNoLinkOrReparseInChain(normalizedParent);
        }
        return Files.deleteIfExists(normalized);
    }

    /**
     * Opens {@code file} inside {@code directory}: attempts atomic owner-only creation via {@code CREATE_NEW}, and if the file
     * already exists verifies it is a regular non-link file and opens it with {@code existingOptions} and {@code NOFOLLOW_LINKS}.
     */
    public FileChannel openPrivate(Path directory, Path file, Set<? extends OpenOption> newOptions, Set<? extends OpenOption> existingOptions)
            throws IOException {
        ensureDirectory(directory);
        Path safeFile = validateNoLinkOrReparseInChain(file);
        Set<OpenOption> creating = new HashSet<>(newOptions);
        creating.add(StandardOpenOption.CREATE_NEW);
        try {
            return storages.open(safeFile, creating);
        } catch (IOException notCreated) {
            if (!exists(safeFile)) {
                throw notCreated;
            }
            requireRegularNonLink(safeFile);
            Set<OpenOption> openingExisting = new HashSet<>(existingOptions);
            openingExisting.add(LinkOption.NOFOLLOW_LINKS);
            return storages.open(safeFile, openingExisting);
        }
    }

    /** Opens a private channel directly with the exact caller-supplied {@link OpenOption} set after local-path and chain validation. */
    public FileChannel openChannel(Path file, Set<? extends OpenOption> options) throws IOException {
        Path safeFile = validateNoLinkOrReparseInChain(file);
        return storages.open(safeFile, options);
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
        Objects.requireNonNull(bytes, "bytes");
        Objects.requireNonNull(random, "random");
        Path safeDir = ensureDirectory(directory);
        Path safeTarget = validateNoLinkOrReparseInChain(target);
        byte[] suffix = new byte[8];
        random.nextBytes(suffix);
        Path tmp = safeDir.resolve(".tmp-" + tempPrefix + "-" + HexFormat.of().formatHex(suffix));
        boolean moved = false;
        Throwable primary = null;
        try {
            try (FileChannel channel = storages.open(tmp, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
                writeFully(channel, bytes);
                channel.force(true);
            }
            moveWithTransientRetry(() -> mover.move(tmp, safeTarget, StandardCopyOption.REPLACE_EXISTING));
            moved = true;
            Path targetParent = safeTarget.getParent();
            if (targetParent != null) {
                syncDirectoryBestEffort(targetParent);
            }
        } catch (Throwable failure) {
            primary = failure;
            throw failure;
        } finally {
            if (!moved) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ex) {
                    if (primary != null) {
                        primary.addSuppressed(ex);
                    }
                    LOG.debug("Best-effort temp file cleanup failed: {}", tmp.getFileName(), ex);
                }
            }
        }
    }

    /**
     * Writes {@code bytes} into a freshly created owner-only temp file in {@code directory}, forces data to disk,
     * and moves it into {@code target} without {@code REPLACE_EXISTING}, failing with {@link FileAlreadyExistsException}
     * if {@code target} already exists.
     */
    public void writePrivateTempCreateNew(Path directory, String tempPrefix, Path target, byte[] bytes, SecureRandom random) throws IOException {
        Objects.requireNonNull(bytes, "bytes");
        Objects.requireNonNull(random, "random");
        Path safeDir = ensureDirectory(directory);
        Path safeTarget = validateNoLinkOrReparseInChain(target);
        byte[] suffix = new byte[8];
        random.nextBytes(suffix);
        Path tmp = safeDir.resolve(".tmp-" + tempPrefix + "-" + HexFormat.of().formatHex(suffix));
        boolean moved = false;
        Throwable primary = null;
        try {
            try (FileChannel channel = storages.open(tmp, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
                writeFully(channel, bytes);
                channel.force(true);
            }
            moveWithTransientRetry(() -> mover.move(tmp, safeTarget));
            moved = true;
            Path targetParent = safeTarget.getParent();
            if (targetParent != null) {
                syncDirectoryBestEffort(targetParent);
            }
        } catch (Throwable failure) {
            primary = failure;
            throw failure;
        } finally {
            if (!moved) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ex) {
                    if (primary != null) {
                        primary.addSuppressed(ex);
                    }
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
        Path safeSource = validateNoLinkOrReparseInChain(source);
        Path safeTarget = validateNoLinkOrReparseInChain(target);
        moveWithTransientRetry(() -> {
            try {
                mover.move(safeSource, safeTarget, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                LOG.warn("Atomic move not supported for {} -> {}; falling back to standard replace move", safeSource.getFileName(), safeTarget.getFileName(), e);
                mover.move(safeSource, safeTarget, StandardCopyOption.REPLACE_EXISTING);
            }
        });
        Path parent = safeTarget.getParent();
        if (parent != null) {
            syncDirectoryBestEffort(parent);
        }
    }

    /**
     * Renames {@code source} to {@code target} without overwriting an existing target, retrying boundedly on
     * transient {@link AccessDeniedException} and best-effort forcing the parent directory entries to disk.
     */
    public void moveCreateNewWithSync(Path source, Path target) throws IOException {
        Path safeSource = validateNoLinkOrReparseInChain(source);
        Path safeTarget = validateNoLinkOrReparseInChain(target);
        moveWithTransientRetry(() -> mover.move(safeSource, safeTarget));
        Path parent = safeTarget.getParent();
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
        Path safeSource = validateNoLinkOrReparseInChain(source);
        Path safeQuarantineDir = ensureDirectory(quarantineDir);
        for (int attempt = 0; attempt < MAX_QUARANTINE_ATTEMPTS; attempt++) {
            Path candidate = attempt == 0 ? safeQuarantineDir.resolve(baseName) : safeQuarantineDir.resolve(baseName + "-" + attempt);
            try {
                moveWithTransientRetry(() -> mover.move(safeSource, candidate));
                return candidate;
            } catch (FileAlreadyExistsException ex) {
                LOG.debug("Quarantine target {} already occupied; trying next unique suffix", candidate.getFileName(), ex);
            }
        }
        throw new IOException("Exhausted " + MAX_QUARANTINE_ATTEMPTS + " quarantine name attempts for " + baseName);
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
            Path safeFile = validateNoLinkOrReparseInChain(file);
            return storages.open(safeFile, options);
        } catch (UnsafeStorageException ex) {
            throw new IOException(ex.getMessage(), ex);
        }
    }

    /** Validates that {@code path} is a safe local path (no UNC, device, or reserved name), translating policy failures into {@link IOException}. */
    public void requireLocalPathIo(Path path) throws IOException {
        try {
            requireLocalPath(path);
        } catch (UnsafeStorageException ex) {
            throw new IOException(ex.getMessage(), ex);
        }
    }

    /** Validates raw and normalized path chains without links or reparse points, translating storage policy failures into {@link IOException}. */
    public Path validateNoLinkOrReparseInChainIo(Path path) throws IOException {
        try {
            return validateNoLinkOrReparseInChain(path);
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

    private static void writeFully(FileChannel channel, byte[] bytes) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        while (buffer.hasRemaining()) {
            if (channel.write(buffer) <= 0) {
                throw new IOException("File channel write made no progress");
            }
        }
    }
}
