package io.github.jaeseongs95.opermand.migrate;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.store.storage.PrivateFileVault;

/**
 * OS-neutral EAFP directory-link test fixture for {@code opermand-migrate}.
 */
public final class TestMigrateFsLinks {

    static final int MAX_MKLINK_OUTPUT_BYTES = 65_536;
    private static final String CMD_METACHARS = "&|^<>%!\"();,=";

    private TestMigrateFsLinks() {
    }

    public static Path createDirectoryLink(Path link, Path target) throws IOException, InterruptedException {
        try {
            Files.createSymbolicLink(link, target);
            return link;
        } catch (UnsupportedOperationException | IOException e) {
            Path storeProbe = link.toAbsolutePath().normalize().getParent();
            while (storeProbe != null && !Files.exists(storeProbe, LinkOption.NOFOLLOW_LINKS)) {
                storeProbe = storeProbe.getParent();
            }
            if (storeProbe == null) {
                throw e;
            }
            FileStore store = Files.getFileStore(storeProbe);
            if (!store.supportsFileAttributeView("acl") || store.supportsFileAttributeView("posix")) {
                throw e;
            }
            return createNtfsJunction(link, target);
        }
    }

    /** Creates an unprivileged Windows NTFS junction through the single isolated fixture boundary. */
    public static Path createNtfsJunction(Path link, Path target) throws IOException, InterruptedException {
        String linkAbs = validateMklinkPath(link, "link");
        String targetAbs = validateMklinkPath(target, "target");
        Path cmdExe = resolveCmdExe(System.getenv("SystemRoot"));
        Process p = new ProcessBuilder(cmdExe.toString(), "/d", "/c", "mklink", "/J", linkAbs, targetAbs)
            .start();
        AtomicReference<String> stdoutRef = new AtomicReference<>("");
        AtomicReference<String> stderrRef = new AtomicReference<>("");
        Thread stdoutDrainer = Thread.ofVirtual().start(() -> stdoutRef.set(readStreamSafely(p.getInputStream())));
        Thread stderrDrainer = Thread.ofVirtual().start(() -> stderrRef.set(readStreamSafely(p.getErrorStream())));
        boolean finished = false;
        try {
            closeQuietly(p.getOutputStream());
            finished = p.waitFor(10, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                awaitProcessExitQuietly(p);
            }
            joinQuietly(stdoutDrainer, 2_000L);
            joinQuietly(stderrDrainer, 2_000L);
            String stdout = stdoutRef.get();
            String stderr = stderrRef.get();
            if (!finished) {
                throw new IOException("mklink /J timed out after 10s; stdout=" + stdout + " stderr=" + stderr);
            }
            assertThat(p.exitValue())
                .as("mklink /J failed (exit=%s); stdout=%s stderr=%s", p.exitValue(), stdout, stderr)
                .isZero();
            BasicFileAttributes attrs = Files.readAttributes(link, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            assertThat(attrs.isOther() || attrs.isSymbolicLink())
                .as("expected created NTFS junction at %s", link)
                .isTrue();
            return link;
        } catch (InterruptedException e) {
            p.destroyForcibly();
            awaitProcessExitQuietly(p);
            Thread.currentThread().interrupt();
            throw e;
        } finally {
            if (!finished || p.isAlive()) {
                p.destroyForcibly();
                awaitProcessExitQuietly(p);
            }
            stdoutDrainer.interrupt();
            stderrDrainer.interrupt();
            closeQuietly(p.getOutputStream());
            closeQuietly(p.getInputStream());
            closeQuietly(p.getErrorStream());
            joinQuietly(stdoutDrainer, 1_000L);
            joinQuietly(stderrDrainer, 1_000L);
        }
    }

    static Path resolveCmdExe(String systemRoot) throws IOException {
        if (systemRoot == null || systemRoot.isBlank()) {
            throw new IOException("SystemRoot environment variable is unavailable for locating cmd.exe");
        }
        String trimmed = systemRoot.trim();
        if (Utf8Text.hasInvalidOrHiddenCharacters(trimmed) || PrivateFileVault.isUncOrDevicePath(trimmed)) {
            throw new IOException("SystemRoot must be a safe local Windows path");
        }
        if (trimmed.length() < 3 || !isAsciiLetter(trimmed.charAt(0)) || trimmed.charAt(1) != ':'
            || (trimmed.charAt(2) != '\\' && trimmed.charAt(2) != '/')) {
            throw new IOException("SystemRoot must be a rooted Windows path");
        }
        Path cmdExe = Path.of(trimmed, "System32", "cmd.exe").toAbsolutePath().normalize();
        if (PrivateFileVault.isUncOrDevicePath(cmdExe)) {
            throw new IOException("Resolved cmd.exe path is unsafe: " + cmdExe);
        }
        if (!Files.isRegularFile(cmdExe, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("cmd.exe is not a regular file at " + cmdExe);
        }
        return cmdExe;
    }

    static String validateMklinkPath(Path path, String label) {
        if (path == null) {
            throw new IllegalArgumentException("mklink /J " + label + " path must not be null");
        }
        requireSafeMklinkArgument(path.toString(), label);
        String normalizedAbs = path.toAbsolutePath().normalize().toString();
        return requireSafeMklinkArgument(normalizedAbs, label);
    }

    private static String requireSafeMklinkArgument(String value, String label) {
        if (value.isBlank()) {
            throw new IllegalArgumentException("mklink /J " + label + " path must not be blank");
        }
        if (value.charAt(0) == '-') {
            throw new IllegalArgumentException("mklink /J " + label + " path must not start with '-'");
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            int type = Character.getType(c);
            if (c <= 0x1F || c == 0x7F || Character.isISOControl(c)
                || type == Character.FORMAT || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR
                || CMD_METACHARS.indexOf(c) >= 0) {
                throw new IllegalArgumentException("Unsafe character for mklink /J in " + label);
            }
        }
        return value;
    }

    static String readBoundedStream(InputStream in) throws IOException {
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

    private static String readStreamSafely(InputStream in) {
        try (in) {
            return readBoundedStream(in);
        } catch (IOException e) {
            return "<stream error: " + e.getClass().getSimpleName() + ">";
        }
    }

    private static boolean isAsciiLetter(char ch) {
        return (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z');
    }

    private static void awaitProcessExitQuietly(Process process) {
        try {
            process.waitFor(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void joinQuietly(Thread thread, long timeoutMs) {
        try {
            thread.join(timeoutMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void closeQuietly(Closeable closeable) {
        try {
            closeable.close();
        } catch (IOException ignored) {
            // Best-effort helper stream cleanup.
        }
    }
}
