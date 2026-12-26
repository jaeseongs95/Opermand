package io.github.jaeseongs95.opermand.client.fs;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.Serial;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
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
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.LongConsumer;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Cross-platform safe filesystem primitives enforcing {@link LinkOption#NOFOLLOW_LINKS},
 * symlink/junction rejection without {@code exists()} TOCTOU, owner-only POSIX/NTFS DACLs,
 * fsynced writes, executable/script-wrapper guards, bounded file reads, and bounded Windows Defender retry.
 */
public final class SafeFilesystem {

    private static final Logger LOG = LoggerFactory.getLogger(SafeFilesystem.class);
    public static final int MAX_TOKEN_FILE_BYTES = 65_536;
    private static final int ATOMIC_MOVE_MAX_ATTEMPTS = 5;
    private static final long ATOMIC_MOVE_RETRY_BASE_MS = 25L;
    private static final Set<String> RESERVED_WINDOWS_STEMS = Set.of(
        "CON", "PRN", "AUX", "NUL",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "COM" + (char) 0x00B9, "COM" + (char) 0x00B2, "COM" + (char) 0x00B3,
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
        "LPT" + (char) 0x00B9, "LPT" + (char) 0x00B2, "LPT" + (char) 0x00B3,
        "CONIN$", "CONOUT$"
    );
    private static final Pattern DRIVE_RELATIVE_PATH = Pattern.compile("^[A-Za-z]:(?![\\\\/]).*");
    private static final Pattern FORBIDDEN_SCRIPT_EXT = Pattern.compile(
        ".*\\.(?:cmd|bat|ps1|psm1|psd1|vbs|vbe|js|jse|wsf|wsh|hta|com|scr|pif|cpl|sct|msi|msp|msc|lnk|reg)$",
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

    private final LongConsumer retryWaiter;

    public SafeFilesystem() {
        this(SafeFilesystem::defaultRetryWait);
    }

    public SafeFilesystem(LongConsumer retryWaiter) {
        this.retryWaiter = Objects.requireNonNull(retryWaiter, "retryWaiter");
    }

    private static void defaultRetryWait(long millis) {
        try {
            if (new CountDownLatch(1).await(millis, TimeUnit.MILLISECONDS)) {
                throw new IllegalStateException("Unexpected latch release during atomic move retry");
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new UncheckedIOException(new IOException("Interrupted during atomic move retry", ie));
        }
    }

    public Path validateSafePath(String rawPath) {
        validatePathSyntax(rawPath);
        return validateSafePath(Path.of(rawPath));
    }

    /**
     * Validates raw path string syntax before platform {@link Path#of} normalization strips extended
     * Windows device prefixes such as {@code \\?\}. Always prefer this overload when validating
     * external string inputs.
     */
    public void validatePathSyntax(String rawPath) {
        Objects.requireNonNull(rawPath, "rawPath");
        if (rawPath.isBlank()) {
            throw new IllegalArgumentException("Path must not be blank");
        }
        rejectControlOrOuterWhitespace(rawPath, "Path");
        rejectUnsafeRawPrefix(rawPath);
        rejectParentTraversalSegments(rawPath);
    }

    private static void rejectControlOrOuterWhitespace(String value, String label) {
        int first = value.codePointAt(0);
        int last = Character.codePointBefore(value, value.length());
        if (isSpaceLikeCodePoint(first) || isSpaceLikeCodePoint(last)) {
            throw new IllegalArgumentException(label + " must not have leading or trailing whitespace");
        }
        value.codePoints().forEach(cp -> {
            if (cp == 0) {
                throw new IllegalArgumentException(label + " must not contain NUL byte");
            }
            int type = Character.getType(cp);
            if (Character.isISOControl(cp)
                || type == Character.FORMAT
                || type == Character.LINE_SEPARATOR
                || type == Character.PARAGRAPH_SEPARATOR) {
                throw new IllegalArgumentException(label + " must not contain control or hidden characters");
            }
        });
    }

    private static boolean isSpaceLikeCodePoint(int cp) {
        return Character.isWhitespace(cp) || Character.isSpaceChar(cp) || cp == '\ufeff';
    }

    /**
     * Validates path syntax (NUL, leading dashes, UNC/mixed-slash/extended prefixes, drive-relative paths,
     * NTFS alternate data streams, reserved Windows device names, and parent traversal) without performing
     * any filesystem I/O. Note: callers starting from a raw {@link String} should invoke
     * {@link #validatePathSyntax(String)} before {@link Path#of} so extended device prefixes like
     * {@code \\?\} are rejected before platform path parsing strips them.
     */
    public void validatePathSyntax(Path path) {
        Objects.requireNonNull(path, "path");
        String raw = path.toString();
        if (raw.isBlank()) {
            throw new IllegalArgumentException("Path must not be blank");
        }
        rejectUnsafeRawPrefix(raw);
        for (int i = 0; i < path.getNameCount(); i++) {
            String segment = path.getName(i).toString();
            if ("..".equals(segment)) {
                throw new IllegalArgumentException("Relative parent traversal is forbidden in path: " + raw);
            }
        }
        Path root = path.getRoot();
        if (root != null && isUnsafeUncOrDriveRelative(root.toString())) {
            throw new IllegalArgumentException("UNC or device paths are forbidden: " + raw);
        }
    }

    public Path validateSafePath(Path path) {
        validatePathSyntax(path);
        Path normalized = path.toAbsolutePath().normalize();
        rejectUnsafeRawPrefix(normalized.toString());
        Path normalizedRoot = normalized.getRoot();
        if (normalizedRoot != null && isUnsafeUncOrDriveRelative(normalizedRoot.toString())) {
            throw new IllegalArgumentException("UNC or device paths are forbidden: " + normalized);
        }
        rejectSymlinkChain(normalized);
        return normalized;
    }

    public Path validateExecutableFile(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            throw new IllegalArgumentException("Executable path must not be blank");
        }
        return validateExecutableFile(validateSafePath(rawPath));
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
        String raw = path.toString();
        int slash = Math.max(raw.lastIndexOf('/'), raw.lastIndexOf('\\'));
        String name = slash >= 0 ? raw.substring(slash + 1) : raw;
        int end = name.length();
        while (end > 0) {
            int cp = Character.codePointBefore(name, end);
            if (cp == '.' || isTrailingPathPadCodePoint(cp)) {
                end -= Character.charCount(cp);
            } else {
                break;
            }
        }
        if (end == 0 || FORBIDDEN_SCRIPT_EXT.matcher(name.substring(0, end)).matches()) {
            throw new IllegalArgumentException("Script wrapper executables are forbidden: " + path);
        }
    }

    /** Returns {@code true} only for ASCII letters ({@code A-Z}, {@code a-z}). */
    public static boolean isAsciiLetter(char ch) {
        return (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z');
    }

    /** Strictly decodes UTF-8 bytes, failing with {@link IllegalArgumentException} on malformed sequences. */
    public static String decodeStrictUtf8(byte[] bytes, String label) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString();
        } catch (CharacterCodingException ex) {
            throw new IllegalArgumentException("Invalid UTF-8 encoding in " + label, ex);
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
        if (first == '-' || (first >= (char) 0x2013 && first <= (char) 0x2015)) {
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
        boolean firstSegment = true;
        while (start < len) {
            int sep = start;
            while (sep < len && raw.charAt(sep) != '\\' && raw.charAt(sep) != '/') {
                sep++;
            }
            if (sep > start) {
                String segment = raw.substring(start, sep);
                boolean isDriveRoot = firstSegment
                    && start == 0
                    && segment.length() == 2
                    && isAsciiLetter(segment.charAt(0))
                    && segment.charAt(1) == ':';
                if (!isDriveRoot && segment.indexOf(':') >= 0) {
                    throw new IllegalArgumentException("NTFS alternate data stream or colon in path segment is forbidden: " + segment);
                }
                if (isReservedWindowsName(segment)) {
                    throw new IllegalArgumentException("Reserved Windows device name is forbidden in path: " + segment);
                }
                firstSegment = false;
            }
            start = sep + 1;
        }
    }

    private static void rejectParentTraversalSegments(String raw) {
        int start = 0;
        int len = raw.length();
        while (start < len) {
            int sep = start;
            while (sep < len && raw.charAt(sep) != '\\' && raw.charAt(sep) != '/') {
                sep++;
            }
            if (sep > start && "..".equals(raw.substring(start, sep))) {
                throw new IllegalArgumentException("Relative parent traversal is forbidden in path: " + raw);
            }
            start = sep + 1;
        }
    }

    private static boolean isReservedWindowsName(String segment) {
        int dot = segment.indexOf('.');
        int end = dot >= 0 ? dot : segment.length();
        while (end > 0) {
            int cp = Character.codePointBefore(segment, end);
            if (isTrailingPathPadCodePoint(cp)) {
                end -= Character.charCount(cp);
            } else {
                break;
            }
        }
        return end > 0 && RESERVED_WINDOWS_STEMS.contains(segment.substring(0, end).toUpperCase(Locale.ROOT));
    }

    private static boolean isTrailingPathPadCodePoint(int cp) {
        int type = Character.getType(cp);
        return Character.isWhitespace(cp)
            || Character.isSpaceChar(cp)
            || Character.isISOControl(cp)
            || type == Character.FORMAT
            || type == Character.LINE_SEPARATOR
            || type == Character.PARAGRAPH_SEPARATOR;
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
        Path normalized = validateSafePath(Objects.requireNonNull(dir, "dir"));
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
        validatePathSyntax(path);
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
            LOG.debug("Path does not exist during reparse-point inspection: {} ({})", path, missing.getClass().getSimpleName());
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed inspecting path attributes: " + path, ex);
        }
    }

    /**
     * Validates a Unix-domain socket path without following links. Rejects symlinks and directories
     * (including NTFS directory junctions, whose {@code BasicFileAttributes#isDirectory()} is {@code true}),
     * and optionally rejects regular files when connecting as a client.
     *
     * <p>Note: legitimate {@code AF_UNIX} socket entries report {@code isOther() == true} (with
     * {@code isRegularFile == false}, {@code isDirectory == false}, {@code isSymbolicLink == false}) on
     * both POSIX ({@code S_IFSOCK}) and Windows JDK 25 ({@code IO_REPARSE_TAG_AF_UNIX}); callers must
     * therefore enforce full {@link #rejectReparsePoint(Path, boolean)} (including {@code isOther()}) on
     * the owning state directory and endpoint metadata file.
     */
    public void rejectUnsafeSocketPath(Path socketPath, boolean allowRegularFile) {
        validatePathSyntax(socketPath);
        try {
            BasicFileAttributes attrs = Files.readAttributes(socketPath, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attrs.isSymbolicLink() || attrs.isDirectory()) {
                throw new IllegalArgumentException("Symbolic link, junction, or directory rejected at socket path: " + socketPath);
            }
            if (!allowRegularFile && attrs.isRegularFile()) {
                throw new IllegalArgumentException("Regular file rejected at unix socket path: " + socketPath);
            }
        } catch (NoSuchFileException missing) {
            // Missing socket path is safe; dangling symlinks are caught by readAttributes(NOFOLLOW_LINKS) above.
            LOG.debug("Socket path does not exist during attribute inspection: {} ({})", socketPath, missing.getClass().getSimpleName());
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed inspecting socket path attributes: " + socketPath, ex);
        }
    }

    public void rejectSymlinkChain(Path path) {
        validatePathSyntax(path);
        Path normalized = path.toAbsolutePath().normalize();
        rejectUnsafeRawPrefix(normalized.toString());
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
        applyAclOwnerPermissions(
            Files.getFileAttributeView(dir, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS),
            true
        );
    }

    public void applyOwnerFilePermissions(Path file) throws IOException {
        PosixFileAttributeView posix = Files.getFileAttributeView(file, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (posix != null) {
            posix.setPermissions(OWNER_FILE_PERMS);
            return;
        }
        applyAclOwnerPermissions(
            Files.getFileAttributeView(file, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS),
            false
        );
    }

    static void applyAclOwnerPermissions(AclFileAttributeView acl, boolean directory) throws IOException {
        if (acl == null) {
            throw new IOException(
                "Filesystem supports neither POSIX permissions nor ACLs; refusing to leave owner-only data unprotected"
            );
        }
        UserPrincipal owner = acl.getOwner();
        AclEntry.Builder builder = AclEntry.newBuilder()
            .setType(AclEntryType.ALLOW)
            .setPrincipal(owner)
            .setPermissions(EnumSet.allOf(AclEntryPermission.class));
        if (directory) {
            builder.setFlags(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT);
        }
        acl.setAcl(List.of(builder.build()));
    }

    /**
     * Atomically writes {@code content} with {@code force(true)} fsync, owner-only permissions, and
     * bounded retry on {@code ATOMIC_MOVE} to absorb transient Windows AV/indexer locks.
     */
    public void writeAtomicFsync(Path target, String content) {
        Path normalized = validateSafePath(Objects.requireNonNull(target, "target"));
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
                        if (ch.write(buf) <= 0) {
                            throw new IOException("File channel write made no progress");
                        }
                    }
                    ch.force(true);
                }
                applyOwnerFilePermissions(temp);
                atomicMoveWithRetry(temp, normalized);
            } catch (IOException | RuntimeException | Error ex) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException cleanupEx) {
                    ex.addSuppressed(cleanupEx);
                }
                throw ex;
            }
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed atomic fsync write to: " + normalized, ex);
        }
    }

    public void atomicMoveWithRetry(Path source, Path target) throws IOException {
        for (int attempt = 1; ; attempt++) {
            try {
                Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch (IOException ex) {
                if (attempt >= ATOMIC_MOVE_MAX_ATTEMPTS) {
                    throw ex;
                }
                try {
                    retryWaiter.accept(ATOMIC_MOVE_RETRY_BASE_MS * attempt);
                } catch (UncheckedIOException wrapped) {
                    throw wrapped.getCause() != null
                        ? wrapped.getCause()
                        : new IOException("Interrupted during atomic move retry", wrapped);
                }
            }
        }
    }

    public boolean isSafeRegularFile(Path file) {
        validatePathSyntax(file);
        try {
            BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return attrs.isRegularFile() && !attrs.isSymbolicLink() && !attrs.isOther();
        } catch (NoSuchFileException missing) {
            return false;
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed inspecting file attributes: " + file, ex);
        }
    }

    /** Thrown when a bounded file read exceeds the configured maximum byte limit. */
    public static final class FileTooLargeException extends IllegalArgumentException {

        @Serial
        private static final long serialVersionUID = 1L;

        public FileTooLargeException(Path path, int maxBytes) {
            super("File exceeds maximum allowed size of " + maxBytes + " bytes: " + path);
        }
    }
}
