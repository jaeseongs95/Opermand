package io.github.jaeseongs95.opermand.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("SEC")
class TestAclAndLinkFixturesTest {

    @VeridgerCase("SSH_PORTAL-TC-SEC-0934")
    @Test
    @DisplayName("requireSafeCmdPath rejects cmd.exe metacharacters including parentheses and all control characters")
    void rejectsUnsafeCmdCharacters(@TempDir Path tempDir) {
        for (String badChar : List.of(
            "&", "|", "^", "<", ">", "%", "!", "\"", "(", ")", ";", ",", "=", "\r", "\n", "\0", "\t", "\u001F", "\u007F"
        )) {
            Path candidate = new UnsafeLiteralPath(tempDir.toAbsolutePath() + "\\entry" + badChar + "name");
            assertThatThrownBy(() -> TestAclAndLinkFixtures.requireSafeJunctionCmdPath(candidate))
                .as("unsafe char codepoint 0x%X", (int) badChar.charAt(0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Refusing unsafe cmd.exe character");
        }
        Path safe = tempDir.resolve("plain-link-name");
        assertThat(TestAclAndLinkFixtures.requireSafeJunctionCmdPath(safe))
            .isEqualTo(safe.toAbsolutePath().normalize().toString());
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0935")
    @Test
    @DisplayName("resolveCmdExecutable refuses blank SystemRoot/WINDIR and missing cmd.exe without bare fallback")
    void refusesBareCmdFallback(@TempDir Path tempDir) throws IOException {
        assertThatThrownBy(() -> TestAclAndLinkFixtures.resolveCmdExecutable(null, null))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("refusing bare cmd.exe lookup");
        assertThatThrownBy(() -> TestAclAndLinkFixtures.resolveCmdExecutable("   ", ""))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("refusing bare cmd.exe lookup");
        assertThatThrownBy(() -> TestAclAndLinkFixtures.resolveCmdExecutable("/tmp/not-windows-root", null))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("rooted absolute Windows path");
        assertThatThrownBy(() -> TestAclAndLinkFixtures.resolveCmdExecutable("\\\\?\\C:\\Windows", null))
            .isInstanceOf(IllegalArgumentException.class);

        Path rootPath = tempDir.toAbsolutePath().getRoot();
        String rootText = rootPath == null ? "" : rootPath.toString();
        boolean windowsDriveRoot = rootText.length() >= 3
            && Character.isLetter(rootText.charAt(0))
            && rootText.charAt(1) == ':'
            && (rootText.charAt(2) == '\\' || rootText.charAt(2) == '/');
        if (windowsDriveRoot) {
            assertThatThrownBy(() -> TestAclAndLinkFixtures.resolveCmdExecutable(tempDir.toString(), null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("cmd.exe not found");

            Path system32 = Files.createDirectories(tempDir.resolve("System32"));
            Path fakeCmd = Files.writeString(system32.resolve("cmd.exe"), "stub", StandardCharsets.UTF_8);
            assertThat(TestAclAndLinkFixtures.resolveCmdExecutable(tempDir.toString(), null))
                .isEqualTo(fakeCmd.toAbsolutePath().normalize().toString());
        } else {
            assertThatThrownBy(() -> TestAclAndLinkFixtures.resolveCmdExecutable(tempDir.toString(), null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("rooted absolute Windows path");
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0936")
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

    @VeridgerCase("SSH_PORTAL-TC-SEC-0937")
    @Test
    @DisplayName("existingAncestor walks past a missing path beneath an existing directory")
    void existingAncestorHandlesMissingChild(@TempDir Path tempDir) {
        Path missing = tempDir.resolve("no-such-dir");
        assertThat(Files.exists(missing)).isFalse();
        assertThat(TestAclAndLinkFixtures.existingAncestor(missing))
            .isEqualTo(tempDir.toAbsolutePath().normalize());
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0938")
    @Test
    @DisplayName("existingAncestor walks up missing child directories to an existing ancestor")
    void existingAncestorHandlesMissingTargets(@TempDir Path tempDir) {
        Path missingDeep = tempDir.resolve("missing").resolve("nested").resolve("leaf");
        assertThat(TestAclAndLinkFixtures.existingAncestor(missingDeep))
            .isEqualTo(tempDir.toAbsolutePath().normalize());
    }

    /** Minimal wrapper allowing control/reserved characters to reach {@code requireSafeCmdPath} without OS Path parsing failure. */
    private record UnsafeLiteralPath(String raw) implements Path {
        @Override
        public @NonNull Path toAbsolutePath() {
            return this;
        }

        @Override
        public @NonNull Path normalize() {
            return this;
        }

        @Override
        public @NonNull String toString() {
            return raw;
        }

        @Override public java.nio.file.@NonNull FileSystem getFileSystem() { throw new UnsupportedOperationException(); }
        @Override public boolean isAbsolute() { return true; }
        @Override public Path getRoot() { throw new UnsupportedOperationException(); }
        @Override public Path getFileName() { throw new UnsupportedOperationException(); }
        @Override public Path getParent() { throw new UnsupportedOperationException(); }
        @Override public int getNameCount() { throw new UnsupportedOperationException(); }
        @Override public @NonNull Path getName(int index) { throw new UnsupportedOperationException(); }
        @Override public @NonNull Path subpath(int beginIndex, int endIndex) { throw new UnsupportedOperationException(); }
        @Override public boolean startsWith(@NonNull Path other) { throw new UnsupportedOperationException(); }
        @Override public boolean endsWith(@NonNull Path other) { throw new UnsupportedOperationException(); }
        @Override public @NonNull Path resolve(@NonNull Path other) { throw new UnsupportedOperationException(); }
        @Override public @NonNull Path relativize(@NonNull Path other) { throw new UnsupportedOperationException(); }
        @Override public java.net.@NonNull URI toUri() { throw new UnsupportedOperationException(); }
        @Override public @NonNull Path toRealPath(java.nio.file.LinkOption @NonNull ... options) { throw new UnsupportedOperationException(); }
        @Override public java.nio.file.@NonNull WatchKey register(java.nio.file.@NonNull WatchService watcher, java.nio.file.WatchEvent.@NonNull Kind<?> @NonNull [] events, java.nio.file.WatchEvent.@NonNull Modifier @NonNull ... modifiers) { throw new UnsupportedOperationException(); }
        @Override public int compareTo(@NonNull Path other) { throw new UnsupportedOperationException(); }
    }
}
