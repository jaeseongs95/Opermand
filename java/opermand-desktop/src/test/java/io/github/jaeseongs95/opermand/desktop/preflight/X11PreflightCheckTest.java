package io.github.jaeseongs95.opermand.desktop.preflight;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureClassifier;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureException;
import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class X11PreflightCheckTest {

    private static final int MODE_0555 = 0x16D;
    private static final int MODE_0755 = 0x1ED;
    private static final int MODE_0777 = 0x1FF;
    private static final int MODE_1755 = 0x3ED;
    private static final int MODE_1777 = 0x3FF;
    private static final int MODE_3777 = 0x7FF;

    private final DesktopFailureClassifier classifier = new DesktopFailureClassifier();

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3508")
    @Test
    @DisplayName("detects non-sticky 0755 /tmp and classifies as DESKTOP_XVNC_START_FAILED with actionable message")
    void rejectsNonStickyTmpDirectory(@TempDir Path root) {
        X11PreflightCheck check = new X11PreflightCheck(
            root,
            classifier,
            _ -> new X11PreflightCheck.ModeResult.PosixMode(MODE_0755)
        );

        assertThatThrownBy(check::verify)
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> {
                DesktopFailureException failure = (DesktopFailureException) ex;
                assertThat(failure.diagnosticCode()).isEqualTo("DESKTOP_XVNC_START_FAILED");
                assertThat(failure.errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_BACKEND_UNAVAILABLE);
                assertThat(failure.diagnosticMessage())
                    .contains("1777")
                    .contains("/tmp")
                    .contains("(DESKTOP_XVNC_START_FAILED)")
                    .doesNotContain("Exception")
                    .doesNotContain("io.github.");
            });
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3509")
    @Test
    @DisplayName("rejects world-writable 0777 /tmp without sticky bit")
    void rejectsWorldWritableWithoutStickyBit(@TempDir Path root) {
        X11PreflightCheck check = new X11PreflightCheck(
            root,
            classifier,
            _ -> new X11PreflightCheck.ModeResult.PosixMode(MODE_0777)
        );

        assertThatThrownBy(check::verify)
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> {
                DesktopFailureException failure = (DesktopFailureException) ex;
                assertThat(failure.diagnosticCode()).isEqualTo("DESKTOP_XVNC_START_FAILED");
                assertThat(failure.diagnosticMessage()).contains("sticky bit").contains("0777");
            });
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3510")
    @Test
    @DisplayName("rejects restrictive /tmp/.X11-unix permissions when /tmp is 1777")
    void rejectsNonStickyOrRestrictiveX11SocketDir(@TempDir Path root) throws IOException {
        Path x11Dir = Files.createDirectory(root.resolve(".X11-unix"));
        X11PreflightCheck check = new X11PreflightCheck(
            root,
            classifier,
            path -> path.equals(x11Dir)
                ? new X11PreflightCheck.ModeResult.PosixMode(MODE_1755)
                : new X11PreflightCheck.ModeResult.PosixMode(MODE_1777)
        );

        assertThatThrownBy(check::verify)
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> {
                DesktopFailureException failure = (DesktopFailureException) ex;
                assertThat(failure.diagnosticCode()).isEqualTo("DESKTOP_XVNC_START_FAILED");
                assertThat(failure.diagnosticMessage()).contains(".X11-unix").contains("1777");
            });
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3511")
    @Test
    @DisplayName("passes when /tmp and /tmp/.X11-unix have 1777 permissions")
    void passesWhenTmpAndX11UnixHave1777(@TempDir Path root) throws IOException {
        Files.createDirectory(root.resolve(".X11-unix"));
        X11PreflightCheck check = new X11PreflightCheck(
            root,
            classifier,
            _ -> new X11PreflightCheck.ModeResult.PosixMode(MODE_1777)
        );

        check.verify();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3512")
    @Test
    @DisplayName("rejects missing tmp directory, regular file as tmp, or file in place of .X11-unix")
    void rejectsMissingDirAndNonDirectoryX11Unix(@TempDir Path root) throws Exception {
        X11PreflightCheck missing = new X11PreflightCheck(root.resolve("missing"), classifier);
        assertThatThrownBy(missing::verify)
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).diagnosticCode()).isEqualTo("DESKTOP_XVNC_START_FAILED"));

        Path fileAsTmp = Files.writeString(root.resolve("not-a-dir"), "x");
        X11PreflightCheck fileTmpCheck = new X11PreflightCheck(fileAsTmp, classifier);
        assertThatThrownBy(fileTmpCheck::verify)
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).diagnosticCode()).isEqualTo("DESKTOP_XVNC_START_FAILED"));

        // Real existing dir without POSIX (on Windows) or with POSIX 1777 (on Linux) exercises default probeUnixMode
        Path cleanTmp = Files.createDirectory(root.resolve("clean-tmp"));
        if (!cleanTmp.getFileSystem().supportedFileAttributeViews().contains("unix")) {
            new X11PreflightCheck(cleanTmp, classifier).verify();
        }

        Files.writeString(root.resolve(".X11-unix"), "not-a-dir");
        X11PreflightCheck badSocketDir = new X11PreflightCheck(
            root,
            classifier,
            _ -> new X11PreflightCheck.ModeResult.NonPosix()
        );
        assertThatThrownBy(badSocketDir::verify)
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> {
                DesktopFailureException failure = (DesktopFailureException) ex;
                assertThat(failure.diagnosticCode()).isEqualTo("DESKTOP_XVNC_START_FAILED");
                assertThat(failure.diagnosticMessage()).contains("not a directory");
            });

        Path x11Parent = Files.createDirectory(root.resolve("sub"));
        Files.createDirectory(x11Parent.resolve(".X11-unix"));
        X11PreflightCheck badX11Mode = new X11PreflightCheck(
            x11Parent,
            classifier,
            path -> path.endsWith(".X11-unix")
                ? new X11PreflightCheck.ModeResult.PosixMode(MODE_0755)
                : new X11PreflightCheck.ModeResult.PosixMode(MODE_1777)
        );
        assertThatThrownBy(badX11Mode::verify)
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).diagnosticMessage()).contains("sticky bit"));

        X11PreflightCheck restrictiveTmp = new X11PreflightCheck(
            x11Parent,
            classifier,
            _ -> new X11PreflightCheck.ModeResult.PosixMode(MODE_1755)
        );
        assertThatThrownBy(restrictiveTmp::verify)
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).diagnosticMessage()).contains("instead of 1777"));

        // Mode with sticky + 0777 plus extra setgid bit (03777) is rejected as not 1777
        X11PreflightCheck setgidTmp = new X11PreflightCheck(
            x11Parent,
            classifier,
            _ -> new X11PreflightCheck.ModeResult.PosixMode(MODE_3777)
        );
        assertThatThrownBy(setgidTmp::verify)
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).diagnosticMessage()).contains("3777").contains("instead of 1777"));

        // Non-POSIX mode probe passes when directories exist and are writable
        new X11PreflightCheck(x11Parent, classifier, _ -> new X11PreflightCheck.ModeResult.NonPosix()).verify();

        // Symlink / reparse point at X11 directory is rejected without following
        Path realTarget = Files.createDirectory(x11Parent.resolve("real-tmp-target"));
        Path linkRoot = x11Parent.resolve("link-root");
        io.github.jaeseongs95.opermand.testing.TestFsLinks.createDirectoryLink(linkRoot, realTarget);
        try {
            X11PreflightCheck symlinkTmp = new X11PreflightCheck(
                linkRoot,
                classifier,
                _ -> new X11PreflightCheck.ModeResult.PosixMode(MODE_1777)
            );
            assertThatThrownBy(symlinkTmp::verify)
                .isInstanceOf(DesktopFailureException.class)
                .satisfies(ex -> assertThat(((DesktopFailureException) ex).diagnosticCode()).isEqualTo("DESKTOP_XVNC_START_FAILED"));
        } finally {
            Files.deleteIfExists(linkRoot);
        }

        X11PreflightCheck nonWritableTmp = new X11PreflightCheck(
            x11Parent,
            classifier,
            _ -> new X11PreflightCheck.ModeResult.PosixMode(MODE_1777),
            _ -> false
        );
        assertThatThrownBy(nonWritableTmp::verify)
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).diagnosticCode()).isEqualTo("DESKTOP_XVNC_START_FAILED"));

        X11PreflightCheck nonWritableX11 = new X11PreflightCheck(
            x11Parent,
            classifier,
            _ -> new X11PreflightCheck.ModeResult.PosixMode(MODE_1777),
            path -> !path.endsWith(".X11-unix")
        );
        assertThatThrownBy(nonWritableX11::verify)
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).diagnosticMessage()).contains(".X11-unix"));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3513")
    @Test
    @DisplayName("IOException during mode probe and raw launch failure sanitize internal details")
    void handlesModeProbeIoExceptionAndSanitizesLaunchFailure(@TempDir Path root) {
        X11PreflightCheck ioFailCheck = new X11PreflightCheck(
            root,
            classifier,
            _ -> {
                throw new IOException("java.lang.SecurityException: internal");
            }
        );
        assertThatThrownBy(ioFailCheck::verify)
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> {
                DesktopFailureException failure = (DesktopFailureException) ex;
                assertThat(failure.diagnosticCode()).isEqualTo("DESKTOP_XVNC_START_FAILED");
                assertThat(failure.diagnosticMessage()).doesNotContain("SecurityException");
            });

        DesktopFailureException launchFail = ioFailCheck.classifyLaunchFailure(
            "java.lang.IllegalStateException: raw token\n\tat io.github.jaeseongs95.SecretClass.run(SecretClass.java:42)"
        );
        assertThat(launchFail.diagnosticCode()).isEqualTo("DESKTOP_XVNC_START_FAILED");
        assertThat(launchFail.diagnosticMessage())
            .contains("(DESKTOP_XVNC_START_FAILED)")
            .doesNotContain("IllegalStateException")
            .doesNotContain("SecretClass");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3514")
    @Test
    @Tag("fs-posix")
    @DisplayName("real POSIX filesystem permissions detect 0755 vs 1777 on tmp and .X11-unix")
    void realPosixPermissionsCheck(@TempDir Path root) throws IOException {
        Path tmp = Files.createDirectory(root.resolve("tmp"));
        Files.setAttribute(tmp, "unix:mode", MODE_0755, LinkOption.NOFOLLOW_LINKS);
        X11PreflightCheck check = new X11PreflightCheck(tmp, classifier);

        assertThatThrownBy(check::verify)
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).diagnosticCode()).isEqualTo("DESKTOP_XVNC_START_FAILED"));

        Files.setAttribute(tmp, "unix:mode", MODE_1777, LinkOption.NOFOLLOW_LINKS);
        Path x11Dir = Files.createDirectory(tmp.resolve(".X11-unix"));
        Files.setAttribute(x11Dir, "unix:mode", MODE_0555, LinkOption.NOFOLLOW_LINKS);
        assertThatThrownBy(check::verify)
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).diagnosticCode()).isEqualTo("DESKTOP_XVNC_START_FAILED"));

        Files.setAttribute(x11Dir, "unix:mode", MODE_1777, LinkOption.NOFOLLOW_LINKS);
        check.verify();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3515")
    @Test
    @DisplayName("deeply nested >220-char local paths never leak into diagnostics and preserve core reasons under 200-char bounding")
    void deeplyNestedPathsDoNotLeakAndPreserveDiagnosticReasons(@TempDir Path root) throws IOException {
        Path cursor = root;
        int segment = 0;
        while (cursor.toString().length() <= 220) {
            cursor = cursor.resolve("deep-nested-seg-" + (++segment) + "-padding-dir");
        }
        Path deepTmp = cursor;
        Files.createDirectories(deepTmp);
        assertThat(deepTmp.toString().length()).isGreaterThan(220);

        Path missingDeep = deepTmp.resolve("absent");
        assertThatThrownBy(() -> new X11PreflightCheck(missingDeep, classifier).verify())
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> {
                String msg = ((DesktopFailureException) ex).diagnosticMessage();
                assertThat(msg)
                    .contains("/tmp")
                    .contains("does not exist or is not a directory")
                    .doesNotContain("deep-nested-seg")
                    .doesNotContain(deepTmp.toString());
            });

        X11PreflightCheck nonWritableDeepTmp = new X11PreflightCheck(
            deepTmp,
            classifier,
            _ -> new X11PreflightCheck.ModeResult.PosixMode(MODE_1777),
            _ -> false
        );
        assertThatThrownBy(nonWritableDeepTmp::verify)
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> {
                String msg = ((DesktopFailureException) ex).diagnosticMessage();
                assertThat(msg)
                    .contains("/tmp")
                    .contains("is not writable")
                    .doesNotContain("deep-nested-seg")
                    .doesNotContain(deepTmp.toString());
            });

        Path x11File = Files.writeString(deepTmp.resolve(".X11-unix"), "not-a-dir");
        X11PreflightCheck fileX11Check = new X11PreflightCheck(
            deepTmp,
            classifier,
            _ -> new X11PreflightCheck.ModeResult.PosixMode(MODE_1777)
        );
        assertThatThrownBy(fileX11Check::verify)
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> {
                String msg = ((DesktopFailureException) ex).diagnosticMessage();
                assertThat(msg)
                    .contains("/tmp/.X11-unix")
                    .contains("not a directory")
                    .doesNotContain("deep-nested-seg")
                    .doesNotContain(x11File.toString());
            });

        Files.delete(x11File);
        Path x11Dir = Files.createDirectory(deepTmp.resolve(".X11-unix"));

        X11PreflightCheck nonWritableX11 = new X11PreflightCheck(
            deepTmp,
            classifier,
            _ -> new X11PreflightCheck.ModeResult.PosixMode(MODE_1777),
            path -> !path.equals(x11Dir)
        );
        assertThatThrownBy(nonWritableX11::verify)
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> {
                String msg = ((DesktopFailureException) ex).diagnosticMessage();
                assertThat(msg)
                    .contains("/tmp/.X11-unix")
                    .contains("is not writable")
                    .doesNotContain("deep-nested-seg")
                    .doesNotContain(x11Dir.toString());
            });

        X11PreflightCheck nonStickyX11 = new X11PreflightCheck(
            deepTmp,
            classifier,
            path -> path.equals(x11Dir)
                ? new X11PreflightCheck.ModeResult.PosixMode(MODE_0755)
                : new X11PreflightCheck.ModeResult.PosixMode(MODE_1777)
        );
        assertThatThrownBy(nonStickyX11::verify)
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> {
                String msg = ((DesktopFailureException) ex).diagnosticMessage();
                assertThat(msg)
                    .contains("/tmp/.X11-unix")
                    .contains("sticky bit")
                    .contains("0755")
                    .doesNotContain("deep-nested-seg")
                    .doesNotContain(x11Dir.toString());
            });

        X11PreflightCheck restrictiveX11 = new X11PreflightCheck(
            deepTmp,
            classifier,
            path -> path.equals(x11Dir)
                ? new X11PreflightCheck.ModeResult.PosixMode(MODE_1755)
                : new X11PreflightCheck.ModeResult.PosixMode(MODE_1777)
        );
        assertThatThrownBy(restrictiveX11::verify)
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> {
                String msg = ((DesktopFailureException) ex).diagnosticMessage();
                assertThat(msg)
                    .contains("/tmp/.X11-unix")
                    .contains("1755")
                    .contains("instead of 1777")
                    .doesNotContain("deep-nested-seg")
                    .doesNotContain(x11Dir.toString());
            });

        X11PreflightCheck ioFailX11 = new X11PreflightCheck(
            deepTmp,
            classifier,
            path -> {
                if (path.equals(x11Dir)) {
                    throw new IOException("probe failed");
                }
                return new X11PreflightCheck.ModeResult.PosixMode(MODE_1777);
            }
        );
        assertThatThrownBy(ioFailX11::verify)
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> {
                String msg = ((DesktopFailureException) ex).diagnosticMessage();
                assertThat(msg)
                    .contains("Could not inspect permissions for /tmp/.X11-unix.")
                    .doesNotContain("deep-nested-seg")
                    .doesNotContain(x11Dir.toString());
            });
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4379")
    @Test
    @DisplayName("Symlink or NTFS junction at .X11-unix child directory is rejected without following")
    void rejectsX11UnixDirectoryLink(@TempDir Path root) throws IOException, InterruptedException {
        Path tmp = Files.createDirectory(root.resolve("tmp"));
        Path outside = Files.createDirectory(root.resolve("outside-x11-target"));
        Path x11Link = tmp.resolve(".X11-unix");
        io.github.jaeseongs95.opermand.testing.TestFsLinks.createDirectoryLink(x11Link, outside);
        try {
            X11PreflightCheck check = new X11PreflightCheck(
                tmp,
                classifier,
                _ -> new X11PreflightCheck.ModeResult.PosixMode(MODE_1777)
            );
            assertThatThrownBy(check::verify)
                .isInstanceOf(DesktopFailureException.class)
                .satisfies(ex -> assertThat(((DesktopFailureException) ex).diagnosticCode()).isEqualTo("DESKTOP_XVNC_START_FAILED"));
        } finally {
            Files.deleteIfExists(x11Link);
        }
    }
}
