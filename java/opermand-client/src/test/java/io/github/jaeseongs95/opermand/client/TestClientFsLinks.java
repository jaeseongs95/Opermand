package io.github.jaeseongs95.opermand.client;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileStore;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import io.github.jaeseongs95.opermand.client.fs.SafeFilesystem;

/**
 * OS-neutral EAFP directory-link test fixture for {@code opermand-client}.
 */
public final class TestClientFsLinks {

    static final int MAX_MKLINK_OUTPUT_BYTES = 65_536;
    private static final String CMD_METACHARS = "&|^<>%!\"();,=";
    private static final SafeFilesystem SAFE_FS = new SafeFilesystem();

    private TestClientFsLinks() {
    }

    public static Path createDirectoryLink(Path link, Path target) throws IOException, InterruptedException {
        try {
            Files.createSymbolicLink(link, target);
            return link;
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

    public static Path createNtfsJunction(Path link, Path target) throws IOException, InterruptedException {
        String linkAbs = validateJunctionPath(link, "link");
        String targetAbs = validateJunctionPath(target, "target");
        Path cmdExe = resolveWindowsCmdExe();
        Process p = new ProcessBuilder(cmdExe.toString(), "/d", "/c", "mklink", "/J", linkAbs, targetAbs).start();
        AtomicReference<String> outRef = new AtomicReference<>("");
        AtomicReference<String> errRef = new AtomicReference<>("");
        Thread stdoutDrainer = startDrainer(p.getInputStream(), outRef);
        Thread stderrDrainer = startDrainer(p.getErrorStream(), errRef);
        try {
            p.getOutputStream().close();
            boolean finished = p.waitFor(10, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                p.waitFor(2, TimeUnit.SECONDS);
                closeQuietly(p.getInputStream());
                closeQuietly(p.getErrorStream());
                stdoutDrainer.interrupt();
                stderrDrainer.interrupt();
            }
            stdoutDrainer.join(2_000L);
            stderrDrainer.join(2_000L);
            String combined = "stdout=" + outRef.get() + ", stderr=" + errRef.get();
            assertThat(finished).as("mklink /J timed out; %s", combined).isTrue();
            assertThat(p.exitValue()).as("mklink /J failed; %s", combined).isZero();
            BasicFileAttributes attrs = Files.readAttributes(link, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            assertThat(attrs.isDirectory() && (attrs.isOther() || attrs.isSymbolicLink()))
                .as("Expected NTFS junction at %s (dir=%s, other=%s, symlink=%s)",
                    link, attrs.isDirectory(), attrs.isOther(), attrs.isSymbolicLink())
                .isTrue();
            return link;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw ex;
        } finally {
            boolean wasInterrupted = Thread.interrupted();
            try {
                if (p.isAlive()) {
                    p.destroyForcibly();
                    try {
                        p.waitFor(2, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                        wasInterrupted = true;
                    }
                }
                closeQuietly(p.getOutputStream());
                closeQuietly(p.getInputStream());
                closeQuietly(p.getErrorStream());
                stdoutDrainer.interrupt();
                stderrDrainer.interrupt();
                wasInterrupted |= joinQuietly(stdoutDrainer);
                wasInterrupted |= joinQuietly(stderrDrainer);
            } finally {
                if (wasInterrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private static Thread startDrainer(InputStream stream, AtomicReference<String> target) {
        return Thread.ofVirtual().start(() -> {
            try (InputStream in = stream) {
                target.set(readBoundedUtf8(in));
            } catch (IOException ignored) {
                // Pipe closed during forced termination.
            }
        });
    }

    private static boolean joinQuietly(Thread thread) {
        try {
            thread.join(2_000L);
            return false;
        } catch (InterruptedException ignored) {
            return true;
        }
    }

    /**
     * Returns a synthetic {@link Path} whose {@link Path#toString()} yields {@code rawPath} without invoking
     * platform path parsers. This allows NTFS alternate data stream strings to be tested on both Windows
     * and POSIX while failing immediately if any I/O or filesystem method runs before lexical validation.
     */
    public static Path syntheticPath(String rawPath) {
        return (Path) Proxy.newProxyInstance(
            Path.class.getClassLoader(),
            new Class<?>[]{Path.class},
            (proxy, method, args) -> {
                if ("toString".equals(method.getName())) {
                    return rawPath;
                }
                throw new AssertionError("Unexpected Path operation before lexical validation: " + method.getName());
            }
        );
    }

    public static String validateJunctionPath(Path path, String label) {
        if (path == null) {
            throw new IllegalArgumentException("Junction " + label + " path must not be null");
        }
        String raw = path.toString();
        rejectCmdMetachars(raw, label);
        String abs = path.toAbsolutePath().normalize().toString();
        rejectCmdMetachars(abs, label);
        return abs;
    }

    private static void rejectCmdMetachars(String value, String label) {
        if (value.isBlank()) {
            throw new IllegalArgumentException("Junction " + label + " path must not be blank");
        }
        int firstCp = value.codePointAt(0);
        if (firstCp == '-' || (firstCp >= '\u2013' && firstCp <= '\u2015')) {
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
                throw new IllegalArgumentException("Junction " + label + " path contains disallowed cmd.exe character");
            }
        });
    }

    static Path resolveWindowsCmdExe() throws IOException {
        return resolveWindowsCmdExe(System.getenv("SystemRoot"));
    }

    static Path resolveWindowsCmdExe(String systemRoot) throws IOException {
        if (systemRoot == null || systemRoot.isBlank()) {
            throw new IOException("SystemRoot environment variable is required to resolve cmd.exe");
        }
        String trimmed = systemRoot.trim();
        SAFE_FS.validatePathSyntax(trimmed);
        if (trimmed.length() < 3 || !SafeFilesystem.isAsciiLetter(trimmed.charAt(0)) || trimmed.charAt(1) != ':'
            || (trimmed.charAt(2) != '\\' && trimmed.charAt(2) != '/')) {
            throw new IllegalArgumentException("SystemRoot must be a rooted Windows path");
        }
        String normalizedRoot = trimmed.replace('/', '\\');
        while (normalizedRoot.endsWith("\\") && normalizedRoot.length() > 3) {
            normalizedRoot = normalizedRoot.substring(0, normalizedRoot.length() - 1);
        }
        if (normalizedRoot.length() > 3) {
            for (String segment : normalizedRoot.substring(3).split("\\\\", -1)) {
                if (segment.isEmpty()) {
                    continue;
                }
                int lastCp = Character.codePointBefore(segment, segment.length());
                if (lastCp == '.' || Character.isWhitespace(lastCp) || Character.isSpaceChar(lastCp)) {
                    throw new IllegalArgumentException("SystemRoot segment must not end with a dot or whitespace");
                }
            }
        }
        Path cmdExe = Path.of(normalizedRoot, "System32", "cmd.exe").toAbsolutePath().normalize();
        SAFE_FS.validatePathSyntax(cmdExe);
        SAFE_FS.rejectSymlinkChain(cmdExe);
        SAFE_FS.rejectReparsePoint(cmdExe, false);
        if (!Files.isRegularFile(cmdExe, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Expected System32\\cmd.exe not found at: " + cmdExe);
        }
        return cmdExe;
    }

    private static FileStore resolveFileStore(Path target, Path link) throws IOException {
        FileStore found = findAncestorFileStore(target);
        return found != null ? found : findAncestorFileStore(link);
    }

    private static FileStore findAncestorFileStore(Path start) throws IOException {
        if (start == null) {
            return null;
        }
        Path cursor = start.toAbsolutePath().normalize();
        while (cursor != null) {
            try {
                return Files.getFileStore(cursor);
            } catch (NoSuchFileException missing) {
                cursor = cursor.getParent();
            }
        }
        return null;
    }

    static String readBoundedUtf8(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int total = 0;
        int read;
        while ((read = in.read(buf)) != -1) {
            if (total < MAX_MKLINK_OUTPUT_BYTES) {
                int keep = Math.min(read, MAX_MKLINK_OUTPUT_BYTES - total);
                out.write(buf, 0, keep);
                total += keep;
            }
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static void closeQuietly(java.io.Closeable closeable) {
        try {
            closeable.close();
        } catch (IOException ignored) {
            // Best-effort test helper stream cleanup.
        }
    }
}
