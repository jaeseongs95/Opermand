package io.github.jaeseongs95.opermand.client.fs;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CodingErrorAction;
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
import java.util.regex.Pattern;

/**
 * Cross-platform safe filesystem primitives enforcing {@link LinkOption#NOFOLLOW_LINKS},
 * symlink/junction rejection without {@code exists()} TOCTOU, owner-only POSIX/NTFS DACLs,
 * fsynced writes, executable/script-wrapper guards, bounded file reads, and bounded Windows Defender retry.
 */
public final class SafeFilesystem {

    public static final int MAX_TOKEN_FILE_BYTES = 65_536;
    private static final int ATOMIC_MOVE_MAX_ATTEMPTS = 5;
    private static final long ATOMIC_MOVE_RETRY_BASE_MS = 25L;
    private static final Pattern RESERVED_WINDOWS_NAME = Pattern.compile("^(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])[ ]*(?:\\..*)?$");
    private static final Pattern DRIVE_RELATIVE_PATH = Pattern.compile("^[A-Za-z]:(?![\\\\/]).*");
    private static final Pattern FORBIDDEN_SCRIPT_EXT = Pattern.compile(
        ".*\\.(?:cmd|bat|ps1|vbs|js|wsf|hta|com|scr)$",
        Pattern.CASE_INSENSITIVE
    );
    private static final Set<PosixFilePermission> OWNER_DIR_PERMS = EnumSet.of(
        PosixFilePermission.OWNER_READ,
        PosixFilePermission.OWNER_WRITE,
        PosixFilePermission.OWNER_EXECUTE
    );
    private static final Set<PosixFilePermission> OWNER_FILE_PERMS = EnumSet.of(
        PosixFilePermission.OWNER_READ,
        PosixFilePermission.OWNER_WRITE
    );

    public Path validateSafePath(String rawPath) {
        Objects.requireNonNull(rawPath, "rawPath");
        if (rawPath.isBlank()) {
            throw new IllegalArgumentException("Path must not be blank");
        }
        String trimmed = rawPath.trim();
        rejectUnsafeRawPrefix(trimmed);
        return validateSafePath(Path.of(trimmed));
    }

    public Path validateSafePath(Path path) {
        Objects.requireNonNull(path, "path");
        String raw = path.toString();
        if (raw.isBlank()) {
            throw new IllegalArgumentException("Path must not be blank");
        }
        rejectUnsafeRawPrefix(raw);
        for (int i = 0; i < path.getNameCount(); i++) {
            String segment = path.getName(i).toString();
            if ("..".equals(segment) || (".".equals(segment) && raw.contains(".."))) {
                throw new IllegalArgumentException("Relative parent traversal is forbidden in path: " + raw);
            }
        }
        Path normalized = path.toAbsolutePath().normalize();
        rejectUnsafeRawPrefix(normalized.toString());
        rejectSymlinkChain(normalized);
        return normalized;
    }

    public Path validateExecutableFile(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            throw new IllegalArgumentException("Executable path must not be blank");
        }
        return validateExecutableFile(validateSafePath(rawPath.trim()));
    }

    public Path validateExecutableFile(Path path) {
        Path safe = validateSafePath(Objects.requireNonNull(path, "executablePath"));
        rejectForbiddenScriptExtension(safe);
        rejectReparsePoint(safe, false);
        if (!Files.isRegularFile(safe, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Executable file not found: " + safe);
        }
        return safe;
    }

    public void rejectForbiddenScriptExtension(Path path) {
        Objects.requireNonNull(path, "path");
        Path fileName = path.getFileName();
        if (fileName == null || FORBIDDEN_SCRIPT_EXT.matcher(fileName.toString()).matches()) {
            throw new IllegalArgumentException("Script wrapper executables are forbidden: " + path);
        }
    }

    public boolean isUnsafeUncOrDriveRelative(String raw) {
        if (raw == null || raw.isBlank()) {
            return true;
        }
        return raw.startsWith("\\\\")
            || raw.startsWith("//")
            || raw.startsWith("\\/")
            || raw.startsWith("/\\")
            || DRIVE_RELATIVE_PATH.matcher(raw).matches();
    }

    private void rejectUnsafeRawPrefix(String raw) {
        if (raw.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("NUL byte is forbidden in path");
        }
        char first = raw.charAt(0);
        if (first == '-' || (first >= '\u2013' && first <= '\u2015')) {
            throw new IllegalArgumentException("Path must not begin with a dash: " + raw);
        }
        if (raw.startsWith("\\\\") || raw.startsWith("//") || raw.startsWith("\\/") || raw.startsWith("/\\")) {
            throw new IllegalArgumentException("UNC or device paths are forbidden: " + raw);
        }
        if (DRIVE_RELATIVE_PATH.matcher(raw).matches()) {
            throw new IllegalArgumentException("Windows drive-relative paths are forbidden: " + raw);
        }
        rejectReservedWindowsSegments(raw);
    }

    private static void rejectReservedWindowsSegments(String raw) {
        int start = 0;
        int len = raw.length();
        while (start < len) {
            int sep = start;
            while (sep < len && raw.charAt(sep) != '\\' && raw.charAt(sep) != '/') {
                sep++;
            }
            if (sep > start) {
                String segment = raw.substring(start, sep);
                if (RESERVED_WINDOWS_NAME.matcher(segment).matches()) {
                    throw new IllegalArgumentException("Reserved Windows device name is forbidden in path: " + segment);
                }
            }
            start = sep + 1;
        }
    }

    /**
     * Reads a regular non-link UTF-8 file with a strict byte ceiling, preventing FIFO blocking
     * or unbounded memory allocation on oversized files.
     */
    public String readBoundedUtf8File(Path path, int maxBytes) {
        if (maxBytes < 1) {
            throw new IllegalArgumentException("maxBytes must be positive");
        }
        Path safe = validateSafePath(Objects.requireNonNull(path, "path"));
        rejectReparsePoint(safe, false);
        if (!Files.isRegularFile(safe, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Expected existing regular file: " + safe);
        }
        try (FileChannel channel = FileChannel.open(safe, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            if (channel.size() > maxBytes) {
                throw new FileTooLargeException(safe, maxBytes);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteBuffer buffer = ByteBuffer.allocate(Math.min(8192, maxBytes));
            long total = 0L;
            while (true) {
                buffer.clear();
                int read = channel.read(buffer);
                if (read < 0) {
                    break;
                }
                total += read;
                if (total > maxBytes) {
                    throw new FileTooLargeException(safe, maxBytes);
                }
                out.write(buffer.array(), 0, read);
            }
            return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(out.toByteArray()))
                .toString();
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed reading bounded file: " + safe, ex);
        }
    }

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
                throw new IllegalArgumentException("Symbolic link or reparse point rejected: " + path);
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
                    throw new IllegalArgumentException("Symbolic link or reparse point in path chain rejected: " + cursor);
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
                try (FileChannel ch = FileChannel.open(temp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS)) {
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

    /** Thrown when a bounded file read exceeds the configured maximum byte limit. */
    public static final class FileTooLargeException extends IllegalArgumentException {

        private static final long serialVersionUID = 1L;

        public FileTooLargeException(Path path, int maxBytes) {
            super("File exceeds maximum allowed size of " + maxBytes + " bytes: " + path);
        }
    }
}
