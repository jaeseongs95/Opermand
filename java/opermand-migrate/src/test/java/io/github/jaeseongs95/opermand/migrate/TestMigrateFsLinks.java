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
            Process p = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J", link.toAbsolutePath().toString(), target.toAbsolutePath().toString())
                .redirectErrorStream(true)
                .start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(p.waitFor(10, TimeUnit.SECONDS)).isTrue();
            assertThat(p.exitValue()).as("mklink /J output: %s", out).isZero();
            return link;
        }
    }
}
