package io.github.jaeseongs95.opermand.migrate;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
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
            if (!Files.getFileStore(target).supportsFileAttributeView("acl")
                || FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
                throw e;
            }
            return createNtfsJunction(link, target);
        }
    }

    /** Creates an unprivileged Windows NTFS junction through the single isolated fixture boundary. */
    public static Path createNtfsJunction(Path link, Path target) throws IOException, InterruptedException {
        Process p = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J", link.toAbsolutePath().toString(), target.toAbsolutePath().toString())
            .redirectErrorStream(true)
            .start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        boolean finished = p.waitFor(10, TimeUnit.SECONDS);
        if (!finished) {
            p.destroyForcibly();
        }
        assertThat(finished).as("mklink /J completed within timeout: %s", out).isTrue();
        assertThat(p.exitValue()).as("mklink /J output: %s", out).isZero();
        return link;
    }
}
