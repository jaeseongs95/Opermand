package io.github.jaeseongs95.opermand.migrate;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;

import io.github.jaeseongs95.opermand.testing.TestFsLinks;

/**
 * Compatibility facade delegating directory-link and NTFS junction helpers to {@link TestFsLinks}.
 */
public final class TestMigrateFsLinks {

    static final int MAX_MKLINK_OUTPUT_BYTES = TestFsLinks.MAX_MKLINK_OUTPUT_BYTES;

    private TestMigrateFsLinks() {
    }

    public static Path createDirectoryLink(Path link, Path target) throws IOException, InterruptedException {
        return TestFsLinks.createDirectoryLink(link, target);
    }

    public static Path createNtfsJunction(Path link, Path target) throws IOException, InterruptedException {
        return TestFsLinks.createNtfsJunction(link, target);
    }

    static Path resolveCmdExe(String systemRoot) throws IOException {
        try {
            return TestFsLinks.resolveWindowsCmdExe(systemRoot);
        } catch (IllegalArgumentException ex) {
            throw new IOException(ex.getMessage(), ex);
        }
    }

    static String validateMklinkPath(Path path, String label) {
        return TestFsLinks.validateJunctionPath(path, label);
    }

    static String readBoundedStream(InputStream in) throws IOException {
        return TestFsLinks.readBoundedUtf8(in);
    }
}
