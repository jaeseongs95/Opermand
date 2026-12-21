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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import io.github.jaeseongs95.opermand.client.fs.SafeFilesystem;

/**
 * OS-neutral EAFP directory-link test fixture for {@code opermand-client}.
 */
public final class TestClientFsLinks {

    private static final int MAX_MKLINK_OUTPUT_BYTES = 65_536;
    private static final String CMD_METACHARS = "&|^%!;,=<>\"";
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
        Process p = new ProcessBuilder(cmdExe.toString(), "/d", "/c", "mklink", "/J", linkAbs, targetAbs)
            .redirectErrorStream(true)
            .start();
        AtomicReference<String> outRef = new AtomicReference<>("");
        Thread drainer = Thread.ofVirtual().start(() -> {
            try (InputStream in = p.getInputStream()) {
                outRef.set(readBoundedUtf8(in));
            } catch (IOException ignored) {
                // Pipe closed during forced termination.
            }
        });
        try {
            p.getOutputStream().close();
            boolean finished = p.waitFor(10, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                p.waitFor(2, TimeUnit.SECONDS);
            }
            drainer.join(2_000L);
            String out = outRef.get();
            assertThat(finished).as("mklink /J timed out; output: %s", out).isTrue();
            assertThat(p.exitValue()).as("mklink /J output: %s", out).isZero();
            return link;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw ex;
        } finally {
            if (p.isAlive()) {
                p.destroyForcibly();
            }
            drainer.interrupt();
            closeQuietly(p.getOutputStream());
            closeQuietly(p.getInputStream());
            closeQuietly(p.getErrorStream());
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
        if (value.charAt(0) == '-') {
            throw new IllegalArgumentException("Junction " + label + " path must not start with a dash");
        }
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            int type = Character.getType(ch);
            if (Character.isISOControl(ch)
                || type == Character.FORMAT
                || type == Character.LINE_SEPARATOR
                || type == Character.PARAGRAPH_SEPARATOR
                || CMD_METACHARS.indexOf(ch) >= 0) {
                throw new IllegalArgumentException("Junction " + label + " path contains disallowed cmd.exe character");
            }
        }
    }

    private static Path resolveWindowsCmdExe() throws IOException {
        String systemRoot = System.getenv("SystemRoot");
        if (systemRoot == null || systemRoot.isBlank()) {
            systemRoot = System.getenv("WINDIR");
        }
        if (systemRoot == null || systemRoot.isBlank()) {
            systemRoot = "C:\\Windows";
        }
        String trimmed = systemRoot.trim();
        SAFE_FS.validatePathSyntax(trimmed);
        if (trimmed.length() < 3 || !SafeFilesystem.isAsciiLetter(trimmed.charAt(0)) || trimmed.charAt(1) != ':'
            || (trimmed.charAt(2) != '\\' && trimmed.charAt(2) != '/')) {
            throw new IllegalArgumentException("SystemRoot must be a rooted Windows path");
        }
        Path cmdExe = Path.of(trimmed, "System32", "cmd.exe").toAbsolutePath().normalize();
        SAFE_FS.validatePathSyntax(cmdExe);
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

    private static String readBoundedUtf8(InputStream in) throws IOException {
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
