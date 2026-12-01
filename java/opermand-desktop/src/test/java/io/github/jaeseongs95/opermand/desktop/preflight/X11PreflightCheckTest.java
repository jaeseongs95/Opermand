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

class X11PreflightCheckTest {

    private final DesktopFailureClassifier classifier = new DesktopFailureClassifier();

    @Test
    @DisplayName("detects non-sticky 0755 /tmp and classifies as DESKTOP_XVNC_START_FAILED with actionable message")
    void rejectsNonStickyTmpDirectory(@TempDir Path root) {
        X11PreflightCheck check = new X11PreflightCheck(
            root,
            classifier,
            path -> new X11PreflightCheck.ModeResult.PosixMode(0755)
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

    @Test
    @DisplayName("rejects world-writable 0777 /tmp without sticky bit")
    void rejectsWorldWritableWithoutStickyBit(@TempDir Path root) {
        X11PreflightCheck check = new X11PreflightCheck(
            root,
            classifier,
            path -> new X11PreflightCheck.ModeResult.PosixMode(0777)
        );

        assertThatThrownBy(check::verify)
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> {
                DesktopFailureException failure = (DesktopFailureException) ex;
                assertThat(failure.diagnosticCode()).isEqualTo("DESKTOP_XVNC_START_FAILED");
                assertThat(failure.diagnosticMessage()).contains("sticky bit").contains("0777");
            });
    }

    @Test
    @DisplayName("rejects restrictive /tmp/.X11-unix permissions when /tmp is 1777")
    void rejectsNonStickyOrRestrictiveX11SocketDir(@TempDir Path root) throws IOException {
        Path x11Dir = Files.createDirectory(root.resolve(".X11-unix"));
        X11PreflightCheck check = new X11PreflightCheck(
            root,
            classifier,
            path -> path.equals(x11Dir)
                ? new X11PreflightCheck.ModeResult.PosixMode(01755)
                : new X11PreflightCheck.ModeResult.PosixMode(01777)
        );

        assertThatThrownBy(check::verify)
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> {
                DesktopFailureException failure = (DesktopFailureException) ex;
                assertThat(failure.diagnosticCode()).isEqualTo("DESKTOP_XVNC_START_FAILED");
                assertThat(failure.diagnosticMessage()).contains(".X11-unix").contains("1777");
            });
    }

    @Test
    @DisplayName("passes when /tmp and /tmp/.X11-unix have 1777 permissions")
    void passesWhenTmpAndX11UnixHave1777(@TempDir Path root) throws IOException {
        Files.createDirectory(root.resolve(".X11-unix"));
        X11PreflightCheck check = new X11PreflightCheck(
            root,
            classifier,
            path -> new X11PreflightCheck.ModeResult.PosixMode(01777)
        );

        check.verify();
    }

    @Test
    @DisplayName("rejects missing tmp directory, regular file as tmp, or file in place of .X11-unix")
    void rejectsMissingDirAndNonDirectoryX11Unix(@TempDir Path root) throws IOException {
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
            path -> new X11PreflightCheck.ModeResult.NonPosix()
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
                ? new X11PreflightCheck.ModeResult.PosixMode(0755)
                : new X11PreflightCheck.ModeResult.PosixMode(01777)
        );
        assertThatThrownBy(badX11Mode::verify)
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).diagnosticMessage()).contains("sticky bit"));

        X11PreflightCheck restrictiveTmp = new X11PreflightCheck(
            x11Parent,
            classifier,
            path -> new X11PreflightCheck.ModeResult.PosixMode(01755)
        );
        assertThatThrownBy(restrictiveTmp::verify)
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).diagnosticMessage()).contains("instead of 1777"));

        // Mode with sticky + 0777 plus extra setgid bit (03777) is rejected as not 1777
        X11PreflightCheck setgidTmp = new X11PreflightCheck(
            x11Parent,
            classifier,
            path -> new X11PreflightCheck.ModeResult.PosixMode(03777)
        );
        assertThatThrownBy(setgidTmp::verify)
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).diagnosticMessage()).contains("3777").contains("instead of 1777"));

        // Non-POSIX mode probe passes when directories exist and are writable
        new X11PreflightCheck(x11Parent, classifier, path -> new X11PreflightCheck.ModeResult.NonPosix()).verify();

        X11PreflightCheck defaultTmp = new X11PreflightCheck(classifier);
        assertThat(defaultTmp).isNotNull();

        X11PreflightCheck nonWritableTmp = new X11PreflightCheck(
            x11Parent,
            classifier,
            path -> new X11PreflightCheck.ModeResult.PosixMode(01777),
            path -> false
        );
        assertThatThrownBy(nonWritableTmp::verify)
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).diagnosticCode()).isEqualTo("DESKTOP_XVNC_START_FAILED"));

        X11PreflightCheck nonWritableX11 = new X11PreflightCheck(
            x11Parent,
            classifier,
            path -> new X11PreflightCheck.ModeResult.PosixMode(01777),
            path -> !path.endsWith(".X11-unix")
        );
        assertThatThrownBy(nonWritableX11::verify)
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).diagnosticMessage()).contains(".X11-unix"));
    }

    @Test
    @DisplayName("IOException during mode probe and raw launch failure sanitize internal details")
    void handlesModeProbeIoExceptionAndSanitizesLaunchFailure(@TempDir Path root) {
        X11PreflightCheck ioFailCheck = new X11PreflightCheck(
            root,
            classifier,
            path -> {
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

    @Test
    @Tag("fs-posix")
    @DisplayName("real POSIX filesystem permissions detect 0755 vs 1777 on tmp and .X11-unix")
    void realPosixPermissionsCheck(@TempDir Path root) throws IOException {
        Path tmp = Files.createDirectory(root.resolve("tmp"));
        Files.setAttribute(tmp, "unix:mode", 0755, LinkOption.NOFOLLOW_LINKS);
        X11PreflightCheck check = new X11PreflightCheck(tmp, classifier);

        assertThatThrownBy(check::verify)
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).diagnosticCode()).isEqualTo("DESKTOP_XVNC_START_FAILED"));

        Files.setAttribute(tmp, "unix:mode", 01777, LinkOption.NOFOLLOW_LINKS);
        Path x11Dir = Files.createDirectory(tmp.resolve(".X11-unix"));
        Files.setAttribute(x11Dir, "unix:mode", 0555, LinkOption.NOFOLLOW_LINKS);
        assertThatThrownBy(check::verify)
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).diagnosticCode()).isEqualTo("DESKTOP_XVNC_START_FAILED"));

        Files.setAttribute(x11Dir, "unix:mode", 01777, LinkOption.NOFOLLOW_LINKS);
        check.verify();
    }
}
