package io.github.jaeseongs95.opermand.client.fs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.UserPrincipal;
import java.util.EnumSet;
import java.util.List;
import java.util.stream.Stream;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

import io.github.jaeseongs95.opermand.client.BearerTokens;
import io.github.jaeseongs95.opermand.client.TestClientFsLinks;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("SEC")
class SafeFilesystemTest {

    private final SafeFilesystem fs = new SafeFilesystem();

    @VeridgerCase("SSH_PORTAL-TC-SEC-0382")
    @Test
    @DisplayName("validateSafePath rejects null, blank, NUL-byte, UNC, and drive-relative inputs")
    void validateSafePathRejectsBlankNullNulAndUnsafePrefixes(@TempDir Path tempDir) {
        assertThatThrownBy(() -> fs.validateSafePath((String) null))
            .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> fs.validateSafePath((Path) null))
            .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> fs.validateSafePath("   "))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("must not be blank");
        assertThatThrownBy(() -> fs.validateSafePath(Path.of("")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("must not be blank");
        assertThatThrownBy(() -> fs.validateSafePath("safe\0evil"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("NUL byte");

        Path validFile = tempDir.resolve("normal.txt");
        assertThat(fs.validateSafePath(validFile.toString())).isEqualTo(validFile.toAbsolutePath().normalize());
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0383")
    @ParameterizedTest
    @MethodSource("leadingDashPaths")
    @DisplayName("validateSafePath rejects paths starting with ASCII or Unicode dashes")
    void validateSafePathRejectsLeadingDashes(String rawPath) {
        assertThatThrownBy(() -> fs.validateSafePath(rawPath))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("must not begin with a dash");
    }

    private static Stream<String> leadingDashPaths() {
        return Stream.of("-", "-o", "--flag", (char) 0x2013 + "dash", (char) 0x2014 + "dash", (char) 0x2015 + "dash");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0384")
    @Test
    @DisplayName("validateSafePath accepts non-dash Unicode prefix above U+2015 and classifies UNC/drive-relative inputs")
    void validateSafePathUnicodeBoundaryAndUncClassifier(@TempDir Path tempDir) {
        Path aboveDashRange = fs.validateSafePath((char) 0x2016 + "marker");
        assertThat(aboveDashRange.getFileName().toString()).isEqualTo((char) 0x2016 + "marker");

        assertThat(fs.isUnsafeUncOrDriveRelative(null)).isTrue();
        assertThat(fs.isUnsafeUncOrDriveRelative("   ")).isTrue();
        assertThat(fs.isUnsafeUncOrDriveRelative("\\\\host\\share")).isTrue();
        assertThat(fs.isUnsafeUncOrDriveRelative("//host/share")).isTrue();
        assertThat(fs.isUnsafeUncOrDriveRelative("\\/host/share")).isTrue();
        assertThat(fs.isUnsafeUncOrDriveRelative("/\\host\\share")).isTrue();
        assertThat(fs.isUnsafeUncOrDriveRelative("C:relative.txt")).isTrue();
        assertThat(fs.isUnsafeUncOrDriveRelative(tempDir.resolve("safe.txt").toString())).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0385")
    @ParameterizedTest
    @ValueSource(strings = {"\\\\host\\share\\a", "//host/share/a", "\\/host/share/a", "/\\host\\share\\a"})
    @DisplayName("validateSafePath rejects standard and mixed-slash UNC paths")
    void validateSafePathRejectsUncPaths(String rawUnc) {
        assertThatThrownBy(() -> fs.validateSafePath(rawUnc))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("UNC");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0386")
    @ParameterizedTest
    @ValueSource(strings = {"C:foo", "z:bar\\baz"})
    @DisplayName("validateSafePath rejects Windows drive-relative paths")
    void validateSafePathRejectsDriveRelativePaths(String driveRelative) {
        assertThatThrownBy(() -> fs.validateSafePath(driveRelative))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("drive-relative");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0387")
    @Test
    @DisplayName("validateSafePath enforces parent traversal guards while allowing benign dot segments")
    void validateSafePathTraversalBoundaries(@TempDir Path tempDir) {
        Path parentTraversal = Path.of("dir", "..", "secret");
        assertThatThrownBy(() -> fs.validateSafePath(parentTraversal))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("traversal");

        Path dotWithDoubleDot = Path.of(".", "prefix..suffix", "file.txt");
        assertThat(fs.validateSafePath(dotWithDoubleDot)).isEqualTo(dotWithDoubleDot.toAbsolutePath().normalize());

        Path fooDoubleDot = Path.of(".", "foo..bar");
        assertThat(fs.validateSafePath(fooDoubleDot)).isEqualTo(fooDoubleDot.toAbsolutePath().normalize());

        Path dotParentTraversal = Path.of(".", "..", "secret");
        assertThatThrownBy(() -> fs.validateSafePath(dotParentTraversal))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("traversal");

        Path benignDot = Path.of(".", "child.txt");
        assertThat(fs.validateSafePath(benignDot)).isEqualTo(benignDot.toAbsolutePath().normalize());

        Path benignDoubleDotName = tempDir.resolve("version..2.txt");
        assertThat(fs.validateSafePath(benignDoubleDotName)).isEqualTo(benignDoubleDotName.toAbsolutePath().normalize());
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0388")
    @ParameterizedTest
    @ValueSource(strings = {
        "CON", "prn", "Aux", "NUL", "COM1", "COM9", "LPT1", "LPT9",
        "con.txt", "nul.log", "CON ", "NUL.", "COM1 .txt", "LPT9  ",
        "CON .txt", "CON   ", "CON...", "NUL   .log", "AUX...", "CONIN$.txt", "CONOUT$  "
    })
    @DisplayName("validateSafePath rejects reserved Windows device names including trailing spaces and dots")
    void validateSafePathRejectsReservedDeviceNames(String reservedName, @TempDir Path tempDir) {
        String rawCandidate = tempDir + "/" + reservedName + "/child.txt";
        assertThatThrownBy(() -> fs.validateSafePath(rawCandidate))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Reserved Windows device name");
        Path syntheticCandidate = TestClientFsLinks.syntheticPath(tempDir + "/" + reservedName);
        assertThatThrownBy(() -> fs.validatePathSyntax(syntheticCandidate))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Reserved Windows device name");
        if (!reservedName.endsWith(" ") && !reservedName.endsWith(".")) {
            Path pathCandidate = tempDir.resolve(reservedName);
            assertThatThrownBy(() -> fs.validateSafePath(pathCandidate))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Reserved Windows device name");
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0389")
    @Test
    @DisplayName("validatePathSyntax accepts benign dotfiles/non-reserved stems and rejects non-drive colons")
    void reservedNameBenignBoundariesAndColonRejection(@TempDir Path tempDir) {
        for (String benign : List.of(".txt", ".gitignore", "CONSOLE", "COM0", "LPT0", "CON1", "normal.txt")) {
            Path p = tempDir.resolve(benign);
            assertThat(fs.validateSafePath(p)).isEqualTo(p.toAbsolutePath().normalize());
        }
        // Leading spaces before a dot produce an empty stem and must not be misclassified as reserved;
        // a 2-letter relative directory segment must not be confused with a Windows drive prefix
        fs.validatePathSyntax(Path.of("dir", "   .txt"));
        fs.validatePathSyntax(Path.of("ab", "file.txt"));

        for (String badColon : List.of("1:/foo/bar", "ab:/foo/bar", "/C:/foo/bar", "dir/C:/foo/bar", "dir/file.txt:ads")) {
            assertThatThrownBy(() -> fs.validatePathSyntax(TestClientFsLinks.syntheticPath(badColon)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("colon");
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0390")
    @ParameterizedTest
    @ValueSource(strings = {
        "run.cmd", "RUN.BAT", "script.ps1", "hook.Vbs", "cli.js", "job.wsf", "ui.hta", "legacy.com", "screen.SCR",
        "a.pif", "b.cpl", "c.vbe", "d.jse", "e.wsh", "f.sct", "g.msi", "h.msp", "i.msc", "j.lnk",
        "k.psm1", "l.psd1", "m.reg"
    })
    @DisplayName("validateExecutableFile and rejectForbiddenScriptExtension reject script wrapper extensions")
    void rejectsForbiddenScriptExtensions(String fileName, @TempDir Path tempDir) throws IOException {
        Path script = Files.writeString(tempDir.resolve(fileName), "echo hi", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> fs.rejectForbiddenScriptExtension(script))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Script wrapper");
        assertThatThrownBy(() -> fs.validateExecutableFile(script))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Script wrapper");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0391")
    @Test
    @DisplayName("Enforces trailing-dot/space script extension guards, raw extended device prefix checks, ASCII drive letters, strict UTF-8, and mklink metacharacter validation")
    void pathSyntaxStrictUtf8AndJunctionPathValidation() {
        for (String trailing : List.of(
            "C:\\tmp\\evil.cmd.", "C:\\tmp\\evil.bat ", "C:\\tmp\\evil.ps1. ",
            "C:\\tmp\\evil.cmd" + (char) 0x00A0, "C:\\tmp\\evil.bat\u200B", "C:\\tmp\\evil.cmd\u202E", "C:\\tmp\\evil.cmd\u0009"
        )) {
            assertThatThrownBy(() -> fs.rejectForbiddenScriptExtension(TestClientFsLinks.syntheticPath(trailing)))
                .as("rejectForbiddenScriptExtension(%s)", trailing)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Script wrapper");
        }
        for (String superscriptDevice : List.of("COM" + (char) 0x00B9, "LPT" + (char) 0x00B9, "COM" + (char) 0x00B2 + ".txt", "LPT" + (char) 0x00B3)) {
            assertThatThrownBy(() -> fs.validatePathSyntax(TestClientFsLinks.syntheticPath("C:\\tmp\\" + superscriptDevice)))
                .as("validatePathSyntax(%s)", superscriptDevice)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Reserved Windows device name");
        }
        assertThatThrownBy(() -> fs.validatePathSyntax("\\\\?\\C:\\foo"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> fs.validatePathSyntax("\\\\.\\pipe\\foo"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> fs.validatePathSyntax("가:\\Windows\\System32\\cmd.exe"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SafeFilesystem.decodeStrictUtf8(new byte[]{(byte) 0xFF, (byte) 0xFE}, "test"))
            .isInstanceOf(IllegalArgumentException.class);

        for (String unsafeJunction : List.of(
            "C:\\tmp\\a&b", "C:\\tmp\\a|b", "C:\\tmp\\a^b", "C:\\tmp\\a%PATH%",
            "C:\\tmp\\a!b", "C:\\tmp\\a;b", "C:\\tmp\\a,b", "C:\\tmp\\a=b",
            "C:\\tmp\\a<b", "C:\\tmp\\a>b", "C:\\tmp\\a\"b", "C:\\tmp\\a(b", "C:\\tmp\\a)b",
            "C:\\tmp\\a\nb", "C:\\tmp\\a\rb", "C:\\tmp\\a\0b", "C:\\tmp\\a\u001Fb",
            "C:\\tmp\\a\u007Fb", "C:\\tmp\\a\u200Bb", "C:\\tmp\\a\u2028b", "C:\\tmp\\a\u2029b",
            "-flag", (char) 0x2013 + "flag", (char) 0x2014 + "flag", (char) 0x2015 + "flag"
        )) {
            assertThatThrownBy(() -> TestClientFsLinks.validateJunctionPath(TestClientFsLinks.syntheticPath(unsafeJunction), "link"))
                .as("validateJunctionPath(%s)", unsafeJunction)
                .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0392")
    @Test
    @DisplayName("validateExecutableFile enforces blank, missing, directory, and root-path guards")
    void validateExecutableFileBoundaries(@TempDir Path tempDir) throws IOException {
        assertThatThrownBy(() -> fs.validateExecutableFile((String) null))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("must not be blank");
        assertThatThrownBy(() -> fs.validateExecutableFile("   "))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("must not be blank");

        Path rootPath = tempDir.toAbsolutePath().getRoot();
        assertThatThrownBy(() -> fs.rejectForbiddenScriptExtension(rootPath))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Script wrapper");

        Path missing = tempDir.resolve("missing.exe");
        assertThatThrownBy(() -> fs.validateExecutableFile(missing.toString()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Executable file not found");

        Path subDir = Files.createDirectory(tempDir.resolve("dir-as-exe"));
        assertThatThrownBy(() -> fs.validateExecutableFile(subDir))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Expected regular file");

        Path validExe = Files.writeString(tempDir.resolve("client-bin"), "binary", StandardCharsets.UTF_8);
        assertThat(fs.validateExecutableFile(validExe.toString())).isEqualTo(validExe.toAbsolutePath().normalize());
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0393")
    @Test
    @DisplayName("readBoundedUtf8File enforces maxBytes ceiling, file type checks, and multi-chunk UTF-8 reads")
    void readBoundedUtf8FileBoundaries(@TempDir Path tempDir) throws IOException {
        Path small = Files.writeString(tempDir.resolve("exact.txt"), "0123456789abcdef", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> fs.readBoundedUtf8File(small, 0))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("positive");
        assertThatThrownBy(() -> fs.readBoundedUtf8File(small, -10))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("positive");

        Path missing = tempDir.resolve("absent.txt");
        assertThatThrownBy(() -> fs.readBoundedUtf8File(missing, 64))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Expected existing regular file");

        Path dir = Files.createDirectory(tempDir.resolve("not-a-file"));
        assertThatThrownBy(() -> fs.readBoundedUtf8File(dir, 64))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Expected regular file");

        assertThat(fs.readBoundedUtf8File(small, 16)).isEqualTo("0123456789abcdef");
        assertThatThrownBy(() -> fs.readBoundedUtf8File(small, 15))
            .isInstanceOf(SafeFilesystem.FileTooLargeException.class)
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("maximum allowed size");

        String multiChunkContent = "chunk-line-0123456789\n".repeat(450);
        Path multiChunk = Files.writeString(tempDir.resolve("multi.txt"), multiChunkContent, StandardCharsets.UTF_8);
        assertThat(fs.readBoundedUtf8File(multiChunk, 12_000)).isEqualTo(multiChunkContent);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0394")
    @Test
    @DisplayName("rejectReparsePoint, rejectSymlinkChain, and isSafeRegularFile reject directory links cross-platform")
    void rejectsDirectoryLinksCrossPlatform(@TempDir Path tempDir) throws Exception {
        Path outside = Files.createDirectory(tempDir.resolve("outside"));
        Files.writeString(outside.resolve("secret.txt"), "top-secret", StandardCharsets.UTF_8);
        Path linkDir = tempDir.resolve("linked-dir");
        createDirectoryLinkCrossPlatform(linkDir, outside);
        try {
            assertThatThrownBy(() -> fs.rejectReparsePoint(linkDir, true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Symbolic link or reparse point rejected");
            assertThatThrownBy(() -> fs.rejectSymlinkChain(linkDir.resolve("secret.txt")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("path chain rejected");
            assertThatThrownBy(() -> fs.validateSafePath(linkDir.resolve("secret.txt")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("path chain rejected");
            assertThatThrownBy(() -> fs.ensureOwnerDirectory(linkDir.resolve("nested")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("path chain rejected");
            assertThat(fs.isSafeRegularFile(linkDir)).isFalse();
        } finally {
            Files.deleteIfExists(linkDir);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0395")
    @Test
    @DisplayName("ensureOwnerDirectory, writeAtomicFsync, and atomicMoveWithRetry enforce I/O error and interruption contracts")
    void atomicWriteAndMoveRetryErrorBoundaries(@TempDir Path tempDir) throws IOException {
        Path fileBlockingDir = Files.writeString(tempDir.resolve("file-as-dir"), "x", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> fs.ensureOwnerDirectory(fileBlockingDir))
            .isInstanceOf(UncheckedIOException.class)
            .hasMessageContaining("Failed creating owner-locked directory");

        Path target = tempDir.resolve("nested").resolve("state.json");
        fs.writeAtomicFsync(target, "{\"v\":1}");
        assertThat(Files.readString(target, StandardCharsets.UTF_8)).isEqualTo("{\"v\":1}");
        fs.writeAtomicFsync(target, "{\"v\":2}");
        assertThat(Files.readString(target, StandardCharsets.UTF_8)).isEqualTo("{\"v\":2}");

        Path dirTarget = Files.createDirectory(tempDir.resolve("dir-target"));
        assertThatThrownBy(() -> fs.writeAtomicFsync(dirTarget, "fail"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Expected regular file");

        Path missingSource = tempDir.resolve("no-such-source.tmp");
        Path moveDest = tempDir.resolve("move-dest.txt");
        assertThatThrownBy(() -> fs.atomicMoveWithRetry(missingSource, moveDest))
            .isInstanceOf(NoSuchFileException.class);

        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> fs.atomicMoveWithRetry(missingSource, moveDest))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("Interrupted during atomic move retry");
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            boolean _ = Thread.interrupted();
        }

        // writeAtomicFsync cleans up its temporary file and preserves existing target content on write failure
        Path atomicDir = Files.createDirectory(tempDir.resolve("atomic-cleanup"));
        Path protectedTarget = atomicDir.resolve("durable.json");
        fs.writeAtomicFsync(protectedTarget, "{\"state\":\"original\"}");
        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> fs.writeAtomicFsync(protectedTarget, "{\"state\":\"corrupted\"}"))
                .isInstanceOf(UncheckedIOException.class)
                .hasMessageContaining("Failed atomic fsync write")
                .hasCauseInstanceOf(java.nio.channels.ClosedByInterruptException.class);
        } finally {
            boolean _ = Thread.interrupted();
        }
        assertThat(Files.readString(protectedTarget, StandardCharsets.UTF_8)).isEqualTo("{\"state\":\"original\"}");
        try (var entries = Files.list(atomicDir)) {
            assertThat(entries.toList()).containsExactly(protectedTarget);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0396")
    @Test
    @DisplayName("Every SafeFilesystem entry point blocks UNC, extended device, ADS, and reserved device names before OS I/O, and PathLockTable deduplicates live locks")
    void allEntryPointsRejectUncAdsAndReservedBeforeIoAndPathLockTableSharesLiveLocks(@TempDir Path tempDir) throws IOException {
        for (Path bad : List.of(
            Path.of("\\\\127.0.0.1\\share\\file.txt"),
            TestClientFsLinks.syntheticPath("//127.0.0.1/share/file.txt"),
            Path.of("\\/127.0.0.1/share/file.txt"),
            Path.of("/\\127.0.0.1/share/file.txt"),
            TestClientFsLinks.syntheticPath("\\\\?\\C:\\file.txt"),
            TestClientFsLinks.syntheticPath("\\\\.\\pipe\\opermand"),
            tempDir.resolve("CON"),
            tempDir.resolve("NUL"),
            tempDir.resolve("CONIN$"),
            tempDir.resolve("CONOUT$"),
            TestClientFsLinks.syntheticPath(tempDir.toAbsolutePath() + "\\state.json:ads")
        )) {
            assertThatThrownBy(() -> fs.ensureOwnerDirectory(bad)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> fs.rejectSymlinkChain(bad)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> fs.rejectReparsePoint(bad, false)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> fs.writeAtomicFsync(bad, "x")).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> fs.isSafeRegularFile(bad)).isInstanceOf(IllegalArgumentException.class);
        }

        // applyAclOwnerPermissions fails closed when neither POSIX nor ACL views are available,
        // and builds a single owner-only ALLOW entry for files and inheritable entry for directories
        assertThatThrownBy(() -> SafeFilesystem.applyAclOwnerPermissions(null, false))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("ACL");
        assertThatThrownBy(() -> SafeFilesystem.applyAclOwnerPermissions(null, true))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("ACL");
        UserPrincipal owner = () -> "opermand-owner";
        AtomicReference<List<AclEntry>> capturedAcl = new AtomicReference<>();
        AclFileAttributeView stubAcl = new AclFileAttributeView() {
            @Override public String name() { return "acl"; }
            @Override public UserPrincipal getOwner() { return owner; }
            @Override public void setOwner(UserPrincipal p) { /* no-op */ }
            @Override public List<AclEntry> getAcl() { return capturedAcl.get(); }
            @Override public void setAcl(List<AclEntry> acl) { capturedAcl.set(List.copyOf(acl)); }
        };
        SafeFilesystem.applyAclOwnerPermissions(stubAcl, false);
        assertThat(capturedAcl.get()).hasSize(1);
        assertThat(capturedAcl.get().getFirst().type()).isEqualTo(AclEntryType.ALLOW);
        assertThat(capturedAcl.get().getFirst().principal()).isEqualTo(owner);
        assertThat(capturedAcl.get().getFirst().permissions()).containsExactlyInAnyOrderElementsOf(EnumSet.allOf(AclEntryPermission.class));
        assertThat(capturedAcl.get().getFirst().flags()).isEmpty();

        SafeFilesystem.applyAclOwnerPermissions(stubAcl, true);
        assertThat(capturedAcl.get().getFirst().flags())
            .containsExactlyInAnyOrder(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT);

        // BearerTokens value record validates token, masks toString, and sanitizes exception messages without losing non-auth text
        BearerTokens token = new BearerTokens("tok-valid-123");
        assertThat(token.authorizationHeader()).isEqualTo("Bearer tok-valid-123");
        assertThat(token.toString()).isEqualTo("BearerTokens[REDACTED]").doesNotContain("tok-valid-123");
        assertThat(BearerTokens.sanitizeExceptionMessage("invalid header value: \"Bearer secret\""))
            .isEqualTo("Authentication or HTTP header validation failed");
        assertThat(BearerTokens.sanitizeExceptionMessage("Parse failed\n at line 1\r\t"))
            .isEqualTo("Parse failed  at line 1  ")
            .doesNotContain("\n", "\r", "\t");
        assertThat(BearerTokens.sanitizeExceptionMessage("plain message")).isEqualTo("plain message");

        // PathLockTable returns the same lock instance while strongly held
        PathLockTable table = new PathLockTable();
        Path key = tempDir.resolve("lock-key");
        ReentrantLock first = table.get(key);
        ReentrantLock second = table.get(key);
        assertThat(first).isSameAs(second);
        assertThat(table.approximateSize()).isEqualTo(1);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-1018")
    @Test
    @DisplayName("validatePathSyntax(Path) rejects BiDi U+202E, control characters, and outer whitespace identically to String overload")
    void validatePathSyntaxPathRejectsHiddenControlAndOuterWhitespace(@TempDir Path tempDir) {
        for (String bad : List.of(
            tempDir.toAbsolutePath() + "\\file\u202Etxt",
            tempDir.toAbsolutePath() + "\\bad\u200Bname",
            tempDir.toAbsolutePath() + "\\bad\nname",
            " " + tempDir.toAbsolutePath() + "\\lead",
            tempDir.toAbsolutePath() + "\\trail "
        )) {
            Path synthetic = TestClientFsLinks.syntheticPath(bad);
            assertThatThrownBy(() -> fs.validatePathSyntax(synthetic))
                .as("validatePathSyntax(Path: %s)", bad)
                .isInstanceOf(IllegalArgumentException.class);
        }
    }

    private static void createDirectoryLinkCrossPlatform(Path linkDir, Path targetDir) throws IOException, InterruptedException {
        io.github.jaeseongs95.opermand.client.TestClientFsLinks.createDirectoryLink(linkDir, targetDir);
    }
}
