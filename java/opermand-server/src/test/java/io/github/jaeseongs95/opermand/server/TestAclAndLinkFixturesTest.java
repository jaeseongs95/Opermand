package io.github.jaeseongs95.opermand.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TestAclAndLinkFixturesTest {

    @Test
    @DisplayName("requireSafeCmdPath rejects cmd.exe metacharacters including parentheses and all control characters")
    void rejectsUnsafeCmdCharacters(@TempDir Path tempDir) {
        for (String badChar : List.of(
            "&", "|", "^", "<", ">", "%", "!", "\"", "(", ")", ";", ",", "=", "\r", "\n", "\0", "\t", "\u001F", "\u007F"
        )) {
            Path candidate = new UnsafeLiteralPath(tempDir.toAbsolutePath() + "\\entry" + badChar + "name");
            assertThatThrownBy(() -> TestAclAndLinkFixtures.requireSafeCmdPath(candidate, "junction"))
                .as("unsafe char codepoint 0x%X", (int) badChar.charAt(0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Refusing unsafe cmd.exe character");
        }
        Path safe = tempDir.resolve("plain-link-name");
        assertThat(TestAclAndLinkFixtures.requireSafeCmdPath(safe, "junction"))
            .isEqualTo(safe.toAbsolutePath().normalize().toString());
    }

    @Test
    @DisplayName("resolveCmdExecutable refuses blank SystemRoot/WINDIR and missing cmd.exe without bare fallback")
    void refusesBareCmdFallback(@TempDir Path tempDir) throws IOException {
        assertThatThrownBy(() -> TestAclAndLinkFixtures.resolveCmdExecutable(null, null))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("refusing bare cmd.exe lookup");
        assertThatThrownBy(() -> TestAclAndLinkFixtures.resolveCmdExecutable("   ", ""))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("refusing bare cmd.exe lookup");
        assertThatThrownBy(() -> TestAclAndLinkFixtures.resolveCmdExecutable(tempDir.toString(), null))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("cmd.exe not found");

        Path system32 = Files.createDirectories(tempDir.resolve("System32"));
        Path fakeCmd = Files.writeString(system32.resolve("cmd.exe"), "stub", StandardCharsets.UTF_8);
        assertThat(TestAclAndLinkFixtures.resolveCmdExecutable(tempDir.toString(), null))
            .isEqualTo(fakeCmd.toAbsolutePath().normalize().toString());
    }

    @Test
    @DisplayName("readBoundedOutput caps retained bytes at maxBytes and marks truncated output")
    void boundsOutputAndFlagsTruncation() throws IOException {
        int limit = TestAclAndLinkFixtures.MAX_MKLINK_OUTPUT_BYTES;
        byte[] exact = "a".repeat(limit).getBytes(StandardCharsets.UTF_8);
        TestAclAndLinkFixtures.BoundedOutput exactOut =
            TestAclAndLinkFixtures.readBoundedOutput(new ByteArrayInputStream(exact), limit);
        assertThat(exactOut.truncated()).isFalse();
        assertThat(exactOut.text()).hasSize(limit);

        byte[] over = "b".repeat(limit + 128).getBytes(StandardCharsets.UTF_8);
        TestAclAndLinkFixtures.BoundedOutput overOut =
            TestAclAndLinkFixtures.readBoundedOutput(new ByteArrayInputStream(over), limit);
        assertThat(overOut.truncated()).isTrue();
        assertThat(overOut.text()).contains("truncated at " + limit + " bytes");
        assertThat(overOut.text().length()).isLessThan(over.length);
    }

    @Test
    @DisplayName("existingAncestor walks past a missing path beneath an existing directory")
    void existingAncestorHandlesMissingChild(@TempDir Path tempDir) {
        Path missing = tempDir.resolve("no-such-dir");
        assertThat(Files.exists(missing)).isFalse();
        assertThat(TestAclAndLinkFixtures.existingAncestor(missing))
            .isEqualTo(tempDir.toAbsolutePath().normalize());
    }

    @Test
    @DisplayName("existingAncestor walks up missing child directories to an existing ancestor")
    void existingAncestorHandlesMissingTargets(@TempDir Path tempDir) {
        Path missingDeep = tempDir.resolve("missing").resolve("nested").resolve("leaf");
        assertThat(TestAclAndLinkFixtures.existingAncestor(missingDeep))
            .isEqualTo(tempDir.toAbsolutePath().normalize());
    }

    /** Minimal wrapper allowing control/reserved characters to reach {@code requireSafeCmdPath} without OS Path parsing failure. */
    private static final class UnsafeLiteralPath implements Path {
        private final String raw;

        private UnsafeLiteralPath(String raw) {
            this.raw = raw;
        }

        @Override
        public Path toAbsolutePath() {
            return this;
        }

        @Override
        public Path normalize() {
            return this;
        }

        @Override
        public String toString() {
            return raw;
        }

        @Override public java.nio.file.FileSystem getFileSystem() { throw new UnsupportedOperationException(); }
        @Override public boolean isAbsolute() { return true; }
        @Override public Path getRoot() { throw new UnsupportedOperationException(); }
        @Override public Path getFileName() { throw new UnsupportedOperationException(); }
        @Override public Path getParent() { throw new UnsupportedOperationException(); }
        @Override public int getNameCount() { throw new UnsupportedOperationException(); }
        @Override public Path getName(int index) { throw new UnsupportedOperationException(); }
        @Override public Path subpath(int beginIndex, int endIndex) { throw new UnsupportedOperationException(); }
        @Override public boolean startsWith(Path other) { throw new UnsupportedOperationException(); }
        @Override public boolean endsWith(Path other) { throw new UnsupportedOperationException(); }
        @Override public Path resolve(Path other) { throw new UnsupportedOperationException(); }
        @Override public Path relativize(Path other) { throw new UnsupportedOperationException(); }
        @Override public java.net.URI toUri() { throw new UnsupportedOperationException(); }
        @Override public Path toRealPath(java.nio.file.LinkOption... options) { throw new UnsupportedOperationException(); }
        @Override public java.nio.file.WatchKey register(java.nio.file.WatchService watcher, java.nio.file.WatchEvent.Kind<?>[] events, java.nio.file.WatchEvent.Modifier... modifiers) { throw new UnsupportedOperationException(); }
        @Override public int compareTo(Path other) { throw new UnsupportedOperationException(); }
    }
}
