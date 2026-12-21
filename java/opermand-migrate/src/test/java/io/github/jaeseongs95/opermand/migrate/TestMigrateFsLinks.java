package io.github.jaeseongs95.opermand.migrate;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * OS-neutral EAFP directory-link test fixture for {@code opermand-migrate}.
 */
public final class TestMigrateFsLinks {

    private TestMigrateFsLinks() {
    }

    public static Path createDirectoryLink(Path link, Path target) throws IOException, InterruptedException {
        try {
            Files.createSymbolicLink(link, target);
            return link;
        } catch (UnsupportedOperationException | IOException e) {
            Path storeProbe = link.toAbsolutePath().getParent();
            while (storeProbe != null && !Files.exists(storeProbe)) {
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
        String linkAbs = requireSafeMklinkArgument(link.toAbsolutePath().toString(), "link");
        String targetAbs = requireSafeMklinkArgument(target.toAbsolutePath().toString(), "target");
        Path cmdExe = resolveCmdExe();
        Process p = new ProcessBuilder(cmdExe.toString(), "/c", "mklink", "/J", linkAbs, targetAbs)
            .redirectErrorStream(true)
            .start();
        CompletableFuture<String> outFuture = CompletableFuture.supplyAsync(() -> readStreamUtf8(p.getInputStream()));
        boolean finished = false;
        try {
            finished = p.waitFor(10, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                throw new IOException("mklink /J timed out after 10s: " + readBoundedOutput(outFuture));
            }
            String out = readBoundedOutput(outFuture);
            assertThat(p.exitValue()).as("mklink /J output: %s", out).isZero();
            return link;
        } catch (InterruptedException e) {
            p.destroyForcibly();
            Thread.currentThread().interrupt();
            throw e;
        } finally {
            if (!outFuture.isDone()) {
                outFuture.cancel(true);
            }
            if (!finished) {
                p.destroyForcibly();
            }
        }
    }

    private static Path resolveCmdExe() throws IOException {
        String systemRoot = System.getenv("SystemRoot");
        if (systemRoot == null || systemRoot.isBlank()) {
            throw new IOException("SystemRoot environment variable is unavailable for locating cmd.exe");
        }
        Path cmdExe = Path.of(systemRoot, "System32", "cmd.exe").toAbsolutePath().normalize();
        if (!Files.isRegularFile(cmdExe, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("cmd.exe is not a regular file at " + cmdExe);
        }
        return cmdExe;
    }

    private static String requireSafeMklinkArgument(String value, String label) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c == 0x7F || ";,=&|^%!\"()<>".indexOf(c) >= 0) {
                throw new IllegalArgumentException("Unsafe character for mklink /J in " + label);
            }
        }
        return value;
    }

    private static String readStreamUtf8(InputStream in) {
        try (in) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read helper process stream", e);
        }
    }

    private static String readBoundedOutput(CompletableFuture<String> future) {
        try {
            return future.get(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "<interrupted>";
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            return "<unavailable: " + e.getClass().getSimpleName() + ">";
        }
    }
}
