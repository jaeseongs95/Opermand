package io.github.jaeseongs95.opermand.client;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;

import io.github.jaeseongs95.opermand.testing.TestFsLinks;

/**
 * Compatibility facade delegating directory-link and NTFS junction helpers to {@link TestFsLinks}.
 */
public final class TestClientFsLinks {

    static final int MAX_MKLINK_OUTPUT_BYTES = TestFsLinks.MAX_MKLINK_OUTPUT_BYTES;

    private TestClientFsLinks() {
    }

    public static Path createDirectoryLink(Path link, Path target) throws IOException, InterruptedException {
        return TestFsLinks.createDirectoryLink(link, target);
    }

    public static Path createNtfsJunction(Path link, Path target) throws IOException, InterruptedException {
        return TestFsLinks.createNtfsJunction(link, target);
    }

    public static Path syntheticPath(String rawPath) {
        return TestFsLinks.syntheticPath(rawPath);
    }

    public static String validateJunctionPath(Path path, String label) {
        return TestFsLinks.validateJunctionPath(path, label);
    }

    static Path resolveWindowsCmdExe() throws IOException {
        return TestFsLinks.resolveWindowsCmdExe();
    }

    static Path resolveWindowsCmdExe(String systemRoot) throws IOException {
        return TestFsLinks.resolveWindowsCmdExe(systemRoot);
    }

    static String readBoundedUtf8(InputStream in) throws IOException {
        return TestFsLinks.readBoundedUtf8(in);
    }
}
