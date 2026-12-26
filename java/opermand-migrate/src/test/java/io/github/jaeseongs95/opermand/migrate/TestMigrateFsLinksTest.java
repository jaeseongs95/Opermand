package io.github.jaeseongs95.opermand.migrate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("SEC")
class TestMigrateFsLinksTest {

    @VeridgerCase("SSH_PORTAL-TC-SEC-0219")
    @Test
    @DisplayName("validateMklinkPath rejects all cmd/batch metacharacters, control chars, hidden format chars, blank, and leading dash for link and target")
    void rejectsUnsafeMklinkArguments(@TempDir Path tempDir) {
        List<String> unsafe = List.of(
            "a&b", "a|b", "a^b", "a<b", "a>b", "a%b", "a!b",
            "a\"b", "a(b", "a)b", "a;b", "a,b", "a=b",
            "a\rb", "a\nb", "a\tb", "a\0b", "a\u001Fb", "a\u007Fb",
            "a\u202Eb", "a\u200Bb", "a\u2028b", "a\u2029b",
            "-leading", "", "   "
        );
        for (String bad : unsafe) {
            Path synthetic = syntheticPath(bad);
            assertThatThrownBy(() -> TestMigrateFsLinks.createNtfsJunction(synthetic, tempDir))
                .as("link rejects %s", escape(bad))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> TestMigrateFsLinks.createNtfsJunction(tempDir, synthetic))
                .as("target rejects %s", escape(bad))
                .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> TestMigrateFsLinks.createNtfsJunction(null, tempDir))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TestMigrateFsLinks.createNtfsJunction(tempDir, null))
            .isInstanceOf(IllegalArgumentException.class);

        Path spaced = tempDir.resolve("dir with space");
        assertThat(TestMigrateFsLinks.validateMklinkLinkPath(spaced))
            .isEqualTo(spaced.toAbsolutePath().normalize().toString());
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0220")
    @Test
    @DisplayName("resolveCmdExe rejects missing, blank, relative, UNC, mixed-slash, hidden-char, and non-existent SystemRoot values")
    void resolvesCmdExeStrictlyFromSystemRoot(@TempDir Path tempDir) throws IOException {
        for (String badRoot : List.of(
            "", "   ", "Windows", "C:Windows",
            "\\\\host\\share", "//host/share", "\\/host/share", "/\\host/share",
            "C:\\Win\u202Edows", tempDir.resolve("missing-root").toString()
        )) {
            assertThatThrownBy(() -> TestMigrateFsLinks.resolveCmdExe(badRoot))
                .as("SystemRoot rejects %s", escape(badRoot))
                .isInstanceOf(IOException.class);
        }
        assertThatThrownBy(() -> TestMigrateFsLinks.resolveCmdExe(null))
            .isInstanceOf(IOException.class);
        FileStore store = Files.getFileStore(tempDir);
        if (store.supportsFileAttributeView("acl") && !store.supportsFileAttributeView("posix")) {
            assertThat(TestMigrateFsLinks.resolveCmdExe(System.getenv("SystemRoot")))
                .endsWith(Path.of("System32", "cmd.exe"));
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0221")
    @Test
    @DisplayName("readBoundedStream caps buffered output at 64 KiB while draining the remaining stream")
    void boundsCapturedOutputTo64KiB() throws IOException {
        byte[] oversized = "A".repeat(100_000).getBytes(StandardCharsets.UTF_8);
        try (ByteArrayInputStream in = new ByteArrayInputStream(oversized)) {
            String captured = TestMigrateFsLinks.readBoundedStream(in);
            assertThat(captured).hasSize(TestMigrateFsLinks.MAX_MKLINK_OUTPUT_BYTES);
            assertThat(in.available()).isZero();
        }
    }

    private static Path syntheticPath(String value) {
        return (Path) Proxy.newProxyInstance(
            Path.class.getClassLoader(),
            new Class<?>[]{Path.class},
            (_, method, _) -> {
                if ("toString".equals(method.getName())) {
                    return value;
                }
                throw new AssertionError("Unexpected Path invocation before lexical validation: " + method.getName());
            }
        );
    }

    private static String escape(String text) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < 0x20 || c >= 0x7F) {
                out.append(String.format("\\u%04X", (int) c));
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }
}
