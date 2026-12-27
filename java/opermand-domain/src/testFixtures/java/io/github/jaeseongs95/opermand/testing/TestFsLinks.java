package io.github.jaeseongs95.opermand.testing;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileStore;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Shared OS-neutral directory-link and Windows NTFS junction ({@code mklink /J}) test fixture.
 * Consolidates the strictest path validation, {@code SystemRoot} verification, bounded stream draining,
 * and subprocess cleanup rules across all modules.
 */
public final class TestFsLinks {

    public static final int MAX_MKLINK_OUTPUT_BYTES = 65_536;
    private static final long JUNCTION_TIMEOUT_SECONDS = 10L;
    private static final String CMD_METACHARS = "&|^<>%!\"();,=";

    /** Captured bounded stream output with truncation flag. */
    public record BoundedOutput(String text, boolean truncated) {
    }

    private TestFsLinks() {
    }

    /** Creates a directory symlink via NIO, falling back to an NTFS junction only on ACL-only non-POSIX file stores. */
    public static Path createDirectoryLink(Path link, Path target) throws IOException, InterruptedException {
        try {
            Files.createSymbolicLink(link, target);
            return link;
        } catch (FileAlreadyExistsException exists) {
            throw exists;
        } catch (UnsupportedOperationException | IOException e) {
            FileStore store = resolveFileStore(target, link);
            if (store == null
                || !store.supportsFileAttributeView("acl")
                || FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
                throw e;
            }
            return createNtfsJunction(link, target);
        }
    }

    /** Creates an unprivileged Windows NTFS junction using a strictly validated {@code System32\cmd.exe}. */
    public static Path createNtfsJunction(Path link, Path target) throws IOException, InterruptedException {
        String linkAbs = validateJunctionPath(link, "link");
        String targetAbs = validateJunctionPath(target, "target");
        Path cmdExe = resolveWindowsCmdExe();
        Process process = new ProcessBuilder(cmdExe.toString(), "/d", "/c", "mklink", "/J", linkAbs, targetAbs)
            .redirectErrorStream(false)
            .start();
        AtomicReference<String> outRef = new AtomicReference<>("");
        AtomicReference<String> errRef = new AtomicReference<>("");
        Thread stdoutDrainer = startDrainer(process.getInputStream(), outRef, "mklink-stdout");
        Thread stderrDrainer = startDrainer(process.getErrorStream(), errRef, "mklink-stderr");
        boolean finished = false;
        try {
            closeQuietly(process.getOutputStream());
            finished = process.waitFor(JUNCTION_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                awaitProcessExitQuietly(process);
            }
            joinQuietly(stdoutDrainer);
            joinQuietly(stderrDrainer);
            String out = outRef.get();
            String err = errRef.get();
            if (!finished) {
                throw new IOException("mklink /J timed out after " + JUNCTION_TIMEOUT_SECONDS + "s (stdout=" + out + ", stderr=" + err + ")");
            }
            if (process.exitValue() != 0) {
                throw new IOException("mklink /J failed (exit=" + process.exitValue() + ", stdout=" + out + ", stderr=" + err + ")");
            }
            BasicFileAttributes attrs = Files.readAttributes(link, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isDirectory() || (!attrs.isOther() && !attrs.isSymbolicLink())) {
                throw new IOException("mklink /J exited 0 but did not create a directory junction or link at " + link
                    + " (dir=" + attrs.isDirectory() + ", other=" + attrs.isOther() + ", symlink=" + attrs.isSymbolicLink() + ")");
            }
            return link;
        } catch (InterruptedException ex) {
            process.destroyForcibly();
            awaitProcessExitQuietly(process);
            Thread.currentThread().interrupt();
            throw ex;
        } finally {
            boolean wasInterrupted = Thread.interrupted();
            try {
                if (!finished || process.isAlive()) {
                    process.destroyForcibly();
                    try {
                        process.waitFor(2L, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                        wasInterrupted = true;
                    }
                }
                closeQuietly(process.getOutputStream());
                closeQuietly(process.getInputStream());
                closeQuietly(process.getErrorStream());
                stdoutDrainer.interrupt();
                stderrDrainer.interrupt();
                wasInterrupted |= joinQuietlyFlag(stdoutDrainer);
                wasInterrupted |= joinQuietlyFlag(stderrDrainer);
            } finally {
                if (wasInterrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    /** Validates {@code path} (both raw and normalized absolute text) against cmd.exe metacharacters, controls, hidden characters, and leading dashes. */
    public static String validateJunctionPath(Path path, String label) {
        if (path == null) {
            throw new IllegalArgumentException("Junction " + label + " path must not be null");
        }
        String raw = path.toString();
        rejectCmdMetachars(raw, label);
        rejectLexicalUnsafeWindowsPath(raw, label);
        String abs = path.toAbsolutePath().normalize().toString();
        rejectCmdMetachars(abs, label);
        rejectLexicalUnsafeWindowsPath(abs, label);
        return abs;
    }

    /** Resolves {@code System32\cmd.exe} strictly from {@code SystemRoot}. */
    public static Path resolveWindowsCmdExe() throws IOException {
        return resolveWindowsSystemExecutable("System32", "cmd.exe");
    }

    /** Resolves {@code System32\cmd.exe} strictly from the supplied {@code SystemRoot} value. */
    public static Path resolveWindowsCmdExe(String systemRoot) throws IOException {
        return resolveWindowsSystemExecutableAt(systemRoot, "System32", "cmd.exe");
    }

    /** Resolves a Windows system executable under {@code SystemRoot} with strict lexical and reparse-point checks. */
    public static Path resolveWindowsSystemExecutable(String... relativeSegments) throws IOException {
        return resolveWindowsSystemExecutableAt(System.getenv("SystemRoot"), relativeSegments);
    }

    /** Resolves a Windows system executable under the supplied {@code SystemRoot} value with strict lexical and reparse-point checks. */
    public static Path resolveWindowsSystemExecutableAt(String systemRoot, String... relativeSegments) throws IOException {
        if (systemRoot == null || systemRoot.isBlank()) {
            throw new IOException("SystemRoot environment variable is required to resolve system executable");
        }
        if (relativeSegments == null || relativeSegments.length == 0) {
            throw new IllegalArgumentException("At least one relative segment is required");
        }
        rejectCmdMetachars(systemRoot, "SystemRoot");
        if (hasLeadingOrTrailingWhitespace(systemRoot)) {
            throw new IllegalArgumentException("SystemRoot must not have leading or trailing whitespace");
        }
        if (systemRoot.length() >= 2 && isSlash(systemRoot.charAt(0)) && isSlash(systemRoot.charAt(1))) {
            throw new IllegalArgumentException("SystemRoot must not be a UNC or extended device path");
        }
        if (systemRoot.contains("..") && hasTraversalSegment(systemRoot)) {
            throw new IllegalArgumentException("SystemRoot must not contain path traversal segments");
        }
        if (systemRoot.length() < 3 || !isAsciiLetter(systemRoot.charAt(0)) || systemRoot.charAt(1) != ':' || !isSlash(systemRoot.charAt(2))) {
            throw new IllegalArgumentException("SystemRoot must be a rooted absolute Windows path");
        }
        if (systemRoot.indexOf(':', 2) >= 0) {
            throw new IllegalArgumentException("SystemRoot must not contain alternate data stream colons");
        }
        String normalizedRoot = systemRoot.replace('/', '\\');
        while (normalizedRoot.endsWith("\\") && normalizedRoot.length() > 3) {
            normalizedRoot = normalizedRoot.substring(0, normalizedRoot.length() - 1);
        }
        if (normalizedRoot.length() > 3) {
            validateWindowsSegments(normalizedRoot.substring(3), "SystemRoot");
        }
        Path candidate = Path.of(normalizedRoot);
        for (String segment : relativeSegments) {
            if (segment == null || segment.isEmpty() || segment.indexOf('/') >= 0 || segment.indexOf('\\') >= 0
                || ".".equals(segment) || "..".equals(segment) || segment.indexOf(':') >= 0) {
                throw new IllegalArgumentException("Invalid relative system executable segment");
            }
            rejectCmdMetachars(segment, "executable segment");
            validateWindowsSegments(segment, "executable segment");
            candidate = candidate.resolve(segment);
        }
        Path resolved = candidate.toAbsolutePath().normalize();
        String resolvedText = resolved.toString();
        rejectCmdMetachars(resolvedText, "system executable");
        rejectLexicalUnsafeWindowsPath(resolvedText, "system executable");
        rejectLinkChain(resolved);
        if (!Files.isRegularFile(resolved, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Expected Windows system executable not found at: " + resolved);
        }
        return resolved;
    }

    /** Returns the nearest existing ancestor directory or file for {@code path}. */
    public static Path existingAncestor(Path path) {
        Path cursor = path.toAbsolutePath().normalize();
        while (cursor != null
            && !Files.isDirectory(cursor, LinkOption.NOFOLLOW_LINKS)
            && !Files.isRegularFile(cursor, LinkOption.NOFOLLOW_LINKS)) {
            cursor = cursor.getParent();
        }
        if (cursor == null) {
            throw new IllegalArgumentException("No existing ancestor directory found for " + path);
        }
        return cursor;
    }

    /** Returns the {@link FileStore} of the nearest existing ancestor of {@code path}, or {@code null} if none exists. */
    public static FileStore fileStoreOfExistingAncestor(Path path) throws IOException {
        if (path == null) {
            return null;
        }
        Path cursor = path.toAbsolutePath().normalize();
        while (cursor != null) {
            try {
                if (Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)) {
                    return Files.getFileStore(cursor);
                }
                cursor = cursor.getParent();
            } catch (NoSuchFileException missing) {
                cursor = cursor.getParent();
            }
        }
        return null;
    }

    /** Reads console output capped at {@link #MAX_MKLINK_OUTPUT_BYTES}, preferring strict UTF-8 and falling back to the platform console charset. */
    public static String readBoundedUtf8(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(MAX_MKLINK_OUTPUT_BYTES, 4096));
        byte[] buf = new byte[4096];
        int total = 0;
        boolean truncated = false;
        int read;
        while ((read = in.read(buf)) != -1) {
            if (total < MAX_MKLINK_OUTPUT_BYTES) {
                int keep = Math.min(read, MAX_MKLINK_OUTPUT_BYTES - total);
                out.write(buf, 0, keep);
                total += keep;
                if (keep < read) {
                    truncated = true;
                }
            } else if (read > 0) {
                truncated = true;
            }
        }
        byte[] bytes = out.toByteArray();
        String decoded = tryDecodeStrictUtf8(bytes, bytes.length);
        if (decoded != null) {
            return decoded;
        }
        if (truncated) {
            int trimmedLen = trimIncompleteTrailingUtf8(bytes);
            if (trimmedLen < bytes.length) {
                String trimmedDecoded = tryDecodeStrictUtf8(bytes, trimmedLen);
                if (trimmedDecoded != null) {
                    return trimmedDecoded;
                }
            }
        }
        return new String(bytes, nativeConsoleCharset());
    }

    private static String tryDecodeStrictUtf8(byte[] bytes, int length) {
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);
        ByteBuffer in = ByteBuffer.wrap(bytes, 0, length);
        CharBuffer out = CharBuffer.allocate(length);
        CoderResult res = decoder.decode(in, out, true);
        if (res.isError() || res.isOverflow()) {
            return null;
        }
        CoderResult flush = decoder.flush(out);
        if (flush.isError() || flush.isOverflow()) {
            return null;
        }
        out.flip();
        return out.toString();
    }

    private static int trimIncompleteTrailingUtf8(byte[] bytes) {
        int len = bytes.length;
        int scanStart = Math.max(0, len - 3);
        int pos = len - 1;
        while (pos >= scanStart && (bytes[pos] & 0xC0) == 0x80) {
            pos--;
        }
        if (pos < scanStart) {
            return len;
        }
        int lead = bytes[pos] & 0xFF;
        int expected;
        if ((lead & 0xE0) == 0xC0) {
            expected = 2;
        } else if ((lead & 0xF0) == 0xE0) {
            expected = 3;
        } else if ((lead & 0xF8) == 0xF0) {
            expected = 4;
        } else {
            return len;
        }
        return (len - pos) < expected ? pos : len;
    }

    private static Charset nativeConsoleCharset() {
        String nativeName = System.getProperty("native.encoding");
        if (nativeName != null && !nativeName.isBlank() && Charset.isSupported(nativeName)) {
            return Charset.forName(nativeName);
        }
        return Charset.defaultCharset();
    }

    /** Reads UTF-8 output capped at {@code maxBytes}, draining to EOF and marking truncation. */
    public static BoundedOutput readBoundedOutput(InputStream in, int maxBytes) throws IOException {
        if (maxBytes <= 0) {
            throw new IllegalArgumentException("maxBytes must be positive");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 4096));
        byte[] buf = new byte[4096];
        boolean truncated = false;
        boolean interrupted = false;
        int read;
        while ((read = in.read(buf)) >= 0) {
            if (Thread.currentThread().isInterrupted()) {
                interrupted = true;
            }
            int remaining = maxBytes - out.size();
            if (remaining > 0) {
                int toWrite = Math.min(read, remaining);
                out.write(buf, 0, toWrite);
                if (read > remaining) {
                    truncated = true;
                }
            } else if (read > 0) {
                truncated = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        String text = out.toString(StandardCharsets.UTF_8);
        if (truncated) {
            text = text + "\n...[truncated at " + maxBytes + " bytes]";
        }
        return new BoundedOutput(text, truncated);
    }

    /** Synthetic {@link Path} returning {@code rawPath} from {@link Path#toString()} without invoking OS parsers. */
    public static Path syntheticPath(String rawPath) {
        return (Path) Proxy.newProxyInstance(
            Path.class.getClassLoader(),
            new Class<?>[]{Path.class},
            (_, method, _) -> {
                if ("toString".equals(method.getName())) {
                    return rawPath;
                }
                throw new AssertionError("Unexpected Path operation before lexical validation: " + method.getName());
            }
        );
    }

    private static void rejectCmdMetachars(String value, String label) {
        if (value.isBlank()) {
            throw new IllegalArgumentException("Junction " + label + " path must not be blank");
        }
        int firstCp = value.codePointAt(0);
        if (firstCp == '-' || (firstCp >= 0x2013 && firstCp <= 0x2015)) {
            throw new IllegalArgumentException("Junction " + label + " path must not start with a dash");
        }
        value.codePoints().forEach(cp -> {
            int type = Character.getType(cp);
            if (cp <= 0x1F
                || cp == 0x7F
                || Character.isISOControl(cp)
                || type == Character.FORMAT
                || type == Character.LINE_SEPARATOR
                || type == Character.PARAGRAPH_SEPARATOR
                || (cp <= 0x7F && CMD_METACHARS.indexOf(cp) >= 0)) {
                throw new IllegalArgumentException("Refusing unsafe cmd.exe character in " + label + " path");
            }
        });
    }

    private static void rejectLinkChain(Path path) throws IOException {
        Path cursor = path;
        while (cursor != null) {
            try {
                BasicFileAttributes attrs = Files.readAttributes(cursor, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attrs.isSymbolicLink() || attrs.isOther()) {
                    throw new IllegalArgumentException("Symbolic link or reparse point rejected in SystemRoot/cmd.exe chain: " + cursor);
                }
            } catch (NoSuchFileException ignored) {
                // Non-existent ancestor cannot be a link.
            }
            cursor = cursor.getParent();
        }
    }

    private static void rejectLexicalUnsafeWindowsPath(String rawPath, String label) {
        if (rawPath.length() >= 2 && isSlash(rawPath.charAt(0)) && isSlash(rawPath.charAt(1))) {
            throw new IllegalArgumentException("UNC or extended device path rejected for " + label);
        }
        if (rawPath.length() >= 2 && isAsciiLetter(rawPath.charAt(0)) && rawPath.charAt(1) == ':') {
            if (rawPath.indexOf(':', 2) >= 0) {
                throw new IllegalArgumentException("Alternate data stream colon rejected for " + label);
            }
            if (rawPath.length() > 2) {
                int tailStart = isSlash(rawPath.charAt(2)) ? 3 : 2;
                if (rawPath.length() > tailStart) {
                    validateWindowsSegments(rawPath.substring(tailStart).replace('/', '\\'), label);
                }
            }
        }
    }

    private static void validateWindowsSegments(String tail, String label) {
        for (String segment : tail.split("\\\\", -1)) {
            if (segment.isEmpty()) {
                continue;
            }
            int lastCp = Character.codePointBefore(segment, segment.length());
            if (lastCp == '.' || Character.isWhitespace(lastCp) || Character.isSpaceChar(lastCp)) {
                throw new IllegalArgumentException(label + " segment must not end with a dot or whitespace");
            }
            int dot = segment.indexOf('.');
            String base = stripTrailingSpaceOrDot(dot < 0 ? segment : segment.substring(0, dot));
            if (isReservedWindowsDeviceName(base)) {
                throw new IllegalArgumentException(label + " segment must not use a reserved Windows device name");
            }
        }
    }

    private static String stripTrailingSpaceOrDot(String value) {
        int end = value.length();
        while (end > 0) {
            int cp = Character.codePointBefore(value, end);
            if (cp != '.' && !Character.isWhitespace(cp) && !Character.isSpaceChar(cp) && cp != '\ufeff') {
                break;
            }
            end -= Character.charCount(cp);
        }
        return value.substring(0, end);
    }

    private static boolean isReservedWindowsDeviceName(String base) {
        String upper = base.toUpperCase(java.util.Locale.ROOT);
        if ("CON".equals(upper) || "PRN".equals(upper) || "AUX".equals(upper) || "NUL".equals(upper)) {
            return true;
        }
        if (upper.length() == 4 && (upper.startsWith("COM") || upper.startsWith("LPT"))) {
            char d = upper.charAt(3);
            return (d >= '1' && d <= '9') || d == 0x00B9 || d == 0x00B2 || d == 0x00B3;
        }
        return false;
    }

    private static boolean hasLeadingOrTrailingWhitespace(String text) {
        int first = text.codePointAt(0);
        int last = Character.codePointBefore(text, text.length());
        return Character.isWhitespace(first) || Character.isSpaceChar(first)
            || Character.isWhitespace(last) || Character.isSpaceChar(last);
    }

    private static boolean hasTraversalSegment(String rawPath) {
        String normalized = rawPath.replace('/', '\\');
        for (String segment : normalized.split("\\\\", -1)) {
            if ("..".equals(segment)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isSlash(char c) {
        return c == '\\' || c == '/';
    }

    private static boolean isAsciiLetter(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z');
    }

    private static FileStore resolveFileStore(Path target, Path link) throws IOException {
        FileStore found = fileStoreOfExistingAncestor(target);
        return found != null ? found : fileStoreOfExistingAncestor(link);
    }

    private static Thread startDrainer(InputStream stream, AtomicReference<String> target, String name) {
        return Thread.ofVirtual().name(name).start(() -> {
            try (InputStream in = stream) {
                target.set(readBoundedUtf8(in));
            } catch (IOException ignored) {
                // Pipe closed during forced termination.
            }
        });
    }

    private static void awaitProcessExitQuietly(Process process) {
        try {
            process.waitFor(2L, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static void joinQuietly(Thread thread) {
        try {
            thread.join(2_000L);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static boolean joinQuietlyFlag(Thread thread) {
        try {
            thread.join(2_000L);
            return false;
        } catch (InterruptedException ignored) {
            return true;
        }
    }

    private static void closeQuietly(Closeable closeable) {
        try {
            closeable.close();
        } catch (IOException ignored) {
            // Best-effort test helper stream cleanup.
        }
    }
}
