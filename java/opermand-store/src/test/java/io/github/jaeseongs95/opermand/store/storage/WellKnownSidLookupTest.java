package io.github.jaeseongs95.opermand.store.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.UserPrincipal;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.jaeseongs95.opermand.store.TestStorage;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * TC-D0140-01..03: regression tests for well-known Windows SID resolution (stderr separation, timeout, no silent English fallback, no error caching) and locale-independent
 * owner-only ACL creation.
 */
@VeridgerKind("SEC")
class WellKnownSidLookupTest {

    @TempDir
    Path directory;

    @VeridgerCase("SSH_PORTAL-TC-SEC-0604")
    @Test
    @DisplayName("TC-D0140-03: malformed SID input is rejected immediately without invoking PowerShell or polluting the cache")
    void rejectsMalformedSidWithoutCaching() {
        assertThatThrownBy(() -> TestStorage.resolveWellKnownSid("not-a-sid"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("SID");
        assertThatThrownBy(() -> TestStorage.resolveWellKnownSid("S-1-1-0'; whoami; '"))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0605")
    @Test
    @Tag("fs-acl")
    @DisplayName("TC-D0140-03: well-known Windows SIDs resolve to UserPrincipals on an ACL store and unknown SIDs fail fast without silent fallback or cache pollution")
    void resolvesWellKnownSidsAndFailsFastOnUnknownSid() throws IOException {
        TestStorage.requireAbility("acl", Files.getFileStore(directory).supportsFileAttributeView("acl"),
            "the file store of the test folder has no acl view (it is a posix store)");

        assertThat(TestStorage.resolveCmdExecutable(System.getenv("SystemRoot")))
            .endsWith(Path.of("System32", "cmd.exe"));

        for (String sid : List.of("S-1-1-0", "S-1-3-4", "S-1-5-18", "S-1-5-32-544")) {
            UserPrincipal principal = TestStorage.lookupBySid(directory, sid);
            assertThat(principal).as("resolved principal for %s", sid).isNotNull();
            assertThat(principal.getName()).isNotBlank();
            // Repeat call hits the cache and returns an equal principal.
            assertThat(TestStorage.lookupBySid(directory, sid)).isEqualTo(principal);
        }

        // Valid SID syntax that cannot be translated to an NTAccount must fail fast (no silent fallback) and must not cache the failure.
        String unmappedSid = "S-1-5-21-999999999-999999999-999999999-999999";
        assertThatThrownBy(() -> TestStorage.resolveWellKnownSid(unmappedSid))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining(unmappedSid);
        assertThatThrownBy(() -> TestStorage.resolveWellKnownSid(unmappedSid))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining(unmappedSid);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0606")
    @Test
    @Tag("fs-acl")
    @DisplayName("TC-D0140-03: stderr output from a subprocess never pollutes stdout in resolveWellKnownSid")
    void stderrIsIsolatedFromStdout() throws IOException {
        TestStorage.requireAbility("acl", Files.getFileStore(directory).supportsFileAttributeView("acl"),
            "the file store of the test folder has no acl view (it is a posix store)");
        String expected = TestStorage.resolveWellKnownSid("S-1-1-0");
        // Bypass cache and force the real subprocess to emit a diagnostic line on stderr.
        TestStorage.SidLookupProbeResult probe = TestStorage.resolveWellKnownSidUncachedWithStderrProbeResult("S-1-1-0");
        assertThat(probe.stderr()).contains("noise-on-stderr");
        assertThat(probe.stdout())
            .isEqualTo(expected)
            .doesNotContain("noise-on-stderr")
            .doesNotContain("\n")
            .doesNotContain("\r")
            .isNotBlank();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0607")
    @Test
    @DisplayName("TestStorage.readStreamUtf8 bounds retained output to 64 KiB and marks truncation")
    void readStreamUtf8BoundsLargeStreams() {
        byte[] large = new byte[70 * 1024];
        java.util.Arrays.fill(large, (byte) 'x');
        String read = TestStorage.readStreamUtf8(new java.io.ByteArrayInputStream(large));
        assertThat(read).contains("truncated after 65536 bytes");
        assertThat(read.length()).isLessThan(66 * 1024);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0608")
    @Test
    @DisplayName("TestStorage junction helper rejects unset SystemRoot, relative/unsafe SystemRoot, all cmd/batch metacharacters, and walks up existing ancestors")
    void junctionHelperRejectsUnsafeSystemRootAndMetacharacters(@TempDir Path dir) throws IOException {
        assertThatThrownBy(() -> TestStorage.resolveCmdExecutable(null))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("SystemRoot");
        assertThatThrownBy(() -> TestStorage.resolveCmdExecutable("   "))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("SystemRoot");
        assertThatThrownBy(() -> TestStorage.resolveCmdExecutable("Windows"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("absolute");
        assertThatThrownBy(() -> TestStorage.resolveCmdExecutable("C:\\bad&root"))
            .isInstanceOf(IllegalArgumentException.class);
        for (String badRoot : List.of(
            "\\\\?\\C:\\Windows",
            "//127.0.0.1/c$/Windows",
            "\\/127.0.0.1/c$/Windows",
            "C:\\Win\u200Bdows",
            "C:\\Win\u202Edows",
            "C:\\Win\u2028dows",
            " C:\\Windows"
        )) {
            assertThatThrownBy(() -> TestStorage.resolveCmdExecutable(badRoot))
                .as("unsafe SystemRoot %s", badRoot)
                .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(TestStorage.fileStoreOfExistingAncestor(dir.resolve("missing").resolve("deep").resolve("target")))
            .isNotNull();

        assertThatThrownBy(() -> TestStorage.createNtfsJunction(dir.resolve("bad&link"), dir))
            .isInstanceOf(IllegalArgumentException.class);
        Path safeTarget = dir.resolve("target");
        for (String bad : List.of("a&b", "a|b", "a^b", "a<b", "a>b", "a%b", "a!b", "a\"b", "a(b", "a)b", "a;b", "a,b", "a=b", "a\tb", "a\rb", "a\nb", "a\0b", "a\u001Fb", "a\u007Fb", "a\u200Bb", "a\u2028b", "-lead", "\u2013lead")) {
            String rawPath = bad.equals("-lead") || bad.equals("\u2013lead") ? bad : "C:\\tmp\\" + bad;
            Path wrapped = (Path) java.lang.reflect.Proxy.newProxyInstance(
                Path.class.getClassLoader(),
                new Class<?>[] {Path.class},
                (p, method, _) -> switch (method.getName()) {
                    case "toAbsolutePath", "normalize" -> p;
                    case "toString" -> rawPath;
                    default -> throw new AssertionError("Unexpected Path call: " + method.getName());
                }
            );
            assertThatThrownBy(() -> TestStorage.createNtfsJunction(wrapped, safeTarget))
                .as("metacharacter input %s", bad)
                .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
