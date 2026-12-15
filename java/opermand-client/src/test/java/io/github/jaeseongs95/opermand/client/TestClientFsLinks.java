package io.github.jaeseongs95.opermand.client;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * OS-neutral EAFP directory-link test fixture for {@code opermand-client}.
 */
public final class TestClientFsLinks {

    private TestClientFsLinks() {
    }

    public static Path createDirectoryLink(Path link, Path target) throws IOException, InterruptedException {
        try {
            Files.createSymbolicLink(link, target);
            return link;
        } catch (UnsupportedOperationException | IOException e) {
            if (!Files.getFileStore(target).supportsFileAttributeView("acl")
                || FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
                throw e;
            }
            return createNtfsJunction(link, target);
        }
    }

    public static Path createNtfsJunction(Path link, Path target) throws IOException, InterruptedException {
        Process p = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J", link.toAbsolutePath().toString(), target.toAbsolutePath().toString())
            .redirectErrorStream(true)
            .start();
        AtomicReference<String> outRef = new AtomicReference<>("");
        Thread drainer = Thread.ofVirtual().start(() -> {
            try (InputStream in = p.getInputStream()) {
                outRef.set(new String(in.readAllBytes(), StandardCharsets.UTF_8));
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
     * platform path parsers (so NTFS alternate data stream strings can be tested on Windows as well as POSIX)
     * and fails immediately if any I/O or filesystem method is called before lexical path validation.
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

    private static void closeQuietly(java.io.Closeable closeable) {
        try {
            closeable.close();
        } catch (IOException ignored) {
            // Best-effort test helper stream cleanup.
        }
    }
}
