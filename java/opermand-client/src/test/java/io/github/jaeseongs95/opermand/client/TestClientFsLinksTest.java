package io.github.jaeseongs95.opermand.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import io.github.jaeseongs95.opermand.client.fs.SafeFilesystem;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("SEC")
class TestClientFsLinksTest {

    @VeridgerCase("SSH_PORTAL-TC-SEC-0378")
    @Test
    @DisplayName("validateJunctionPath rejects cmd metacharacters, control/format code points, and leading dashes")
    void validateJunctionPathRejectsMetacharsControlsAndDashes() {
        List<String> disallowed = List.of(
            "C:\\tmp\\a&b",
            "C:\\tmp\\a|b",
            "C:\\tmp\\a^b",
            "C:\\tmp\\a<b",
            "C:\\tmp\\a>b",
            "C:\\tmp\\a%PATH%",
            "C:\\tmp\\a!b",
            "C:\\tmp\\a\"b",
            "C:\\tmp\\a(b",
            "C:\\tmp\\a)b",
            "C:\\tmp\\a;b",
            "C:\\tmp\\a,b",
            "C:\\tmp\\a=b",
            "C:\\tmp\\a\rb",
            "C:\\tmp\\a\nb",
            "C:\\tmp\\a\0b",
            "C:\\tmp\\a\u001Fb",
            "C:\\tmp\\a\u007Fb",
            "C:\\tmp\\a\u200Bb",
            "C:\\tmp\\a\u2028b",
            "C:\\tmp\\a\u2029b",
            "C:\\tmp\\a\uD834\uDD73b",
            "-flag",
            (char) 0x2013 + "flag",
            (char) 0x2014 + "flag",
            (char) 0x2015 + "flag",
            "   "
        );
        for (String bad : disallowed) {
            assertThatThrownBy(() -> TestClientFsLinks.validateJunctionPath(TestClientFsLinks.syntheticPath(bad), "link"))
                .as("validateJunctionPath(%s)", bad)
                .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> TestClientFsLinks.validateJunctionPath(null, "link"))
            .isInstanceOf(IllegalArgumentException.class);
        Path validPath = java.nio.file.Path.of("dir-ok");
        assertThat(TestClientFsLinks.validateJunctionPath(validPath, "link"))
            .isEqualTo(validPath.toAbsolutePath().normalize().toString());
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0379")
    @Test
    @DisplayName("resolveWindowsCmdExe requires SystemRoot strictly and rejects extended, traversal, and trailing-dot roots")
    void resolveWindowsCmdExeRequiresStrictSystemRoot() {
        for (String missing : new String[]{null, "", "   "}) {
            assertThatThrownBy(() -> TestClientFsLinks.resolveWindowsCmdExe(missing))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("SystemRoot");
        }
        for (String unsafe : List.of(
            "\\\\?\\C:\\Windows",
            "\\\\.\\C:\\Windows",
            "\\\\server\\share\\Windows",
            "\\/server\\share\\Windows",
            "/\\server\\share\\Windows",
            "C:\\..\\Windows",
            "C:\\Windows.",
            "C:\\Win \\sub",
            "C:Windows"
        )) {
            assertThatThrownBy(() -> TestClientFsLinks.resolveWindowsCmdExe(unsafe))
                .as("resolveWindowsCmdExe(%s)", unsafe)
                .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0380")
    @Test
    @DisplayName("readBoundedUtf8 caps captured output at MAX_MKLINK_OUTPUT_BYTES while draining stream to EOF")
    void readBoundedUtf8CapsOutputAndDrainsToEof() throws IOException {
        byte[] payload = "x".repeat(TestClientFsLinks.MAX_MKLINK_OUTPUT_BYTES + 8_192).getBytes(StandardCharsets.UTF_8);
        InputStream tracking = new ByteArrayInputStream(payload);
        String captured = TestClientFsLinks.readBoundedUtf8(tracking);
        assertThat(captured.getBytes(StandardCharsets.UTF_8)).hasSize(TestClientFsLinks.MAX_MKLINK_OUTPUT_BYTES);
        assertThat(tracking.read()).isEqualTo(-1);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0381")
    @Test
    @DisplayName("SafeFilesystem rejects dangling directory link created via TestClientFsLinks")
    void danglingDirectoryLinkIsRejectedWithoutFollow(@TempDir Path tempDir) throws Exception {
        Path target = Files.createDirectory(tempDir.resolve("ephemeral-target"));
        Path link = tempDir.resolve("dangling-link");
        TestClientFsLinks.createDirectoryLink(link, target);
        try {
            Files.delete(target);
            SafeFilesystem fs = new SafeFilesystem();
            assertThatThrownBy(() -> fs.rejectReparsePoint(link, true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Symbolic link or reparse point rejected");
            assertThat(fs.isSafeRegularFile(link)).isFalse();
        } finally {
            Files.deleteIfExists(link);
        }
    }
}
