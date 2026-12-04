package io.github.jaeseongs95.opermand.client.daemon;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.UserPrincipal;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Cross-platform safe filesystem primitives enforcing {@link LinkOption#NOFOLLOW_LINKS},
 * symlink/junction rejection without {@code exists()} TOCTOU, owner-only POSIX/NTFS DACLs,
 * fsynced writes, and bounded Windows Defender retry on atomic rename.
 */
public final class SafeFilesystem {

    private static final int ATOMIC_MOVE_MAX_ATTEMPTS = 5;
    private static final long ATOMIC_MOVE_RETRY_BASE_MS = 25L;
    private static final Set<PosixFilePermission> OWNER_DIR_PERMS = EnumSet.of(
        PosixFilePermission.OWNER_READ,
        PosixFilePermission.OWNER_WRITE,
        PosixFilePermission.OWNER_EXECUTE
    );
    private static final Set<PosixFilePermission> OWNER_FILE_PERMS = EnumSet.of(
        PosixFilePermission.OWNER_READ,
        PosixFilePermission.OWNER_WRITE
    );

    public Path ensureOwnerDirectory(Path dir) {
        Path normalized = Objects.requireNonNull(dir, "dir").toAbsolutePath().normalize();
        rejectSymlinkChain(normalized);
        try {
            Files.createDirectories(normalized);
            rejectReparsePoint(normalized, true);
            applyOwnerDirectoryPermissions(normalized);
            return normalized;
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed creating owner-locked directory: " + normalized, ex);
        }
    }

    /**
     * Rejects symlinks and NTFS reparse points/junctions via direct {@code readAttributes(NOFOLLOW_LINKS)}
     * without calling {@code Files.exists()} first (closing dangling symlink bypasses).
     */
    public void rejectReparsePoint(Path path, boolean expectDirectory) {
        try {
            BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attrs.isSymbolicLink() || attrs.isOther()) {
                throw new IllegalArgumentException("Symlink or reparse point rejected: " + path);
            }
            if (expectDirectory && !attrs.isDirectory()) {
                throw new IllegalArgumentException("Expected directory but found non-directory: " + path);
            }
            if (!expectDirectory && !attrs.isRegularFile()) {
                throw new IllegalArgumentException("Expected regular file: " + path);
            }
        } catch (NoSuchFileException missing) {
            // Missing file is safe; dangling symlinks are caught by readAttributes(NOFOLLOW_LINKS) above.
            return;
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed inspecting path attributes: " + path, ex);
        }
    }

    public void rejectSymlinkChain(Path path) {
        Path normalized = Objects.requireNonNull(path, "path").toAbsolutePath().normalize();
        Path cursor = normalized.getRoot();
        for (Path segment : normalized) {
            cursor = cursor == null ? segment : cursor.resolve(segment);
            try {
                BasicFileAttributes attrs = Files.readAttributes(cursor, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attrs.isSymbolicLink() || attrs.isOther()) {
                    throw new IllegalArgumentException("Symlink or junction in path chain rejected: " + cursor);
                }
            } catch (NoSuchFileException ignored) {
                break;
            } catch (IOException ex) {
                throw new UncheckedIOException("Failed inspecting path chain segment: " + cursor, ex);
            }
        }
    }

    public void applyOwnerDirectoryPermissions(Path dir) throws IOException {
        PosixFileAttributeView posix = Files.getFileAttributeView(dir, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (posix != null) {
            posix.setPermissions(OWNER_DIR_PERMS);
            return;
        }
        AclFileAttributeView acl = Files.getFileAttributeView(dir, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (acl != null) {
            UserPrincipal owner = acl.getOwner();
            AclEntry entry = AclEntry.newBuilder()
                .setType(AclEntryType.ALLOW)
                .setPrincipal(owner)
                .setPermissions(EnumSet.allOf(AclEntryPermission.class))
                .setFlags(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT)
                .build();
            acl.setAcl(List.of(entry));
        }
    }

    public void applyOwnerFilePermissions(Path file) throws IOException {
        PosixFileAttributeView posix = Files.getFileAttributeView(file, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (posix != null) {
            posix.setPermissions(OWNER_FILE_PERMS);
            return;
        }
        AclFileAttributeView acl = Files.getFileAttributeView(file, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (acl != null) {
            UserPrincipal owner = acl.getOwner();
            AclEntry entry = AclEntry.newBuilder()
                .setType(AclEntryType.ALLOW)
                .setPrincipal(owner)
                .setPermissions(EnumSet.allOf(AclEntryPermission.class))
                .build();
            acl.setAcl(List.of(entry));
        }
    }

    /**
     * Atomically writes {@code content} with {@code force(true)} fsync, owner-only permissions, and
     * bounded retry on {@code ATOMIC_MOVE} to absorb transient Windows AV/indexer locks.
     */
    public void writeAtomicFsync(Path target, String content) {
        Path normalized = Objects.requireNonNull(target, "target").toAbsolutePath().normalize();
        Path parent = Objects.requireNonNull(normalized.getParent(), "target parent");
        ensureOwnerDirectory(parent);
        rejectReparsePoint(normalized, false);
        byte[] bytes = Objects.requireNonNull(content, "content").getBytes(StandardCharsets.UTF_8);
        try {
            Path temp = Files.createTempFile(parent, normalized.getFileName().toString() + ".", ".tmp");
            try {
                applyOwnerFilePermissions(temp);
                try (FileChannel ch = FileChannel.open(temp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                    ByteBuffer buf = ByteBuffer.wrap(bytes);
                    while (buf.hasRemaining()) {
                        ch.write(buf);
                    }
                    ch.force(true);
                }
                applyOwnerFilePermissions(temp);
                atomicMoveWithRetry(temp, normalized);
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed atomic fsync write to: " + normalized, ex);
        }
    }

    public void atomicMoveWithRetry(Path source, Path target) throws IOException {
        IOException lastError = null;
        for (int attempt = 1; attempt <= ATOMIC_MOVE_MAX_ATTEMPTS; attempt++) {
            try {
                Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch (IOException ex) {
                lastError = ex;
                if (attempt == ATOMIC_MOVE_MAX_ATTEMPTS) {
                    break;
                }
                try {
                    new CountDownLatch(1).await(ATOMIC_MOVE_RETRY_BASE_MS * attempt, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted during atomic move retry", ie);
                }
            }
        }
        throw lastError != null ? lastError : new IOException("Atomic move failed for " + target);
    }

    public boolean isSafeRegularFile(Path file) {
        try {
            BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return attrs.isRegularFile() && !attrs.isSymbolicLink() && !attrs.isOther();
        } catch (IOException ex) {
            return false;
        }
    }
}
