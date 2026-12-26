package io.github.jaeseongs95.opermand.desktop.preflight;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Objects;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureClassifier;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureException;

/**
 * Preflight checker for {@code /tmp} and {@code /tmp/.X11-unix} prior to starting {@code Xvnc}
 * . Detects non-sticky {@code /tmp} (for example {@code 0755} instead of
 * {@code 1777}) and non-writable or improperly permissioned {@code .X11-unix} socket directories,
 * classifying failures as {@code DESKTOP_XVNC_START_FAILED} with an actionable diagnostic message.
 */
public final class X11PreflightCheck {

    private static final Logger LOG = LoggerFactory.getLogger(X11PreflightCheck.class);
    private static final String TMP_DIR_LABEL = "/tmp";
    private static final String X11_UNIX_DIR_LABEL = "/tmp/.X11-unix";
    private static final int STICKY_BIT = 0x200;
    private static final int MODE_1777 = 0x3FF;
    private static final int MODE_MASK = 0xFFF;

    private final Path tmpDir;
    private final DesktopFailureClassifier classifier;
    private final ModeProbe modeProbe;
    private final AccessProbe accessProbe;

    /**
     * Returns the fixed POSIX system X11 socket root ({@code /tmp}) solely for read-only
     * sticky-bit and {@code .X11-unix} preflight checks; never used
     * for creating temporary files.
     */
    public static Path systemX11TmpRoot() {
        return Path.of("/").resolve("tmp");
    }

    /** Result of inspecting POSIX/Unix permission bits for a directory. */
    public sealed interface ModeResult permits ModeResult.PosixMode, ModeResult.NonPosix {
        record PosixMode(int mode) implements ModeResult {
        }

        record NonPosix() implements ModeResult {
        }
    }

    /** Strategy reading raw Unix mode bits when supported by the underlying file store. */
    @FunctionalInterface
    public interface ModeProbe {
        ModeResult probe(Path path) throws IOException;
    }

    /** Strategy checking directory write and search/execute access. */
    @FunctionalInterface
    public interface AccessProbe {
        boolean isWritableAndExecutable(Path path);
    }

    public X11PreflightCheck(DesktopFailureClassifier classifier) {
        this(systemX11TmpRoot(), classifier, X11PreflightCheck::probeUnixMode, X11PreflightCheck::defaultAccess);
    }

    public X11PreflightCheck(Path tmpDir, DesktopFailureClassifier classifier) {
        this(tmpDir, classifier, X11PreflightCheck::probeUnixMode, X11PreflightCheck::defaultAccess);
    }

    public X11PreflightCheck(Path tmpDir, DesktopFailureClassifier classifier, ModeProbe modeProbe) {
        this(tmpDir, classifier, modeProbe, X11PreflightCheck::defaultAccess);
    }

    public X11PreflightCheck(Path tmpDir, DesktopFailureClassifier classifier, ModeProbe modeProbe, AccessProbe accessProbe) {
        this.tmpDir = Objects.requireNonNull(tmpDir, "tmpDir");
        this.classifier = Objects.requireNonNull(classifier, "classifier");
        this.modeProbe = Objects.requireNonNull(modeProbe, "modeProbe");
        this.accessProbe = Objects.requireNonNull(accessProbe, "accessProbe");
    }

    /** Verifies {@code tmpDir} and {@code tmpDir/.X11-unix} before launching Xvnc. */
    public void verify() {
        BasicFileAttributes tmpAttrs = readDirAttributesOrFail(tmpDir, TMP_DIR_LABEL, false);
        if (tmpAttrs == null || !tmpAttrs.isDirectory() || tmpAttrs.isSymbolicLink() || tmpAttrs.isOther()) {
            throw new DesktopFailureException(
                classifier.x11PreflightFailed("Directory " + TMP_DIR_LABEL + " does not exist or is not a directory.")
            );
        }
        if (!accessProbe.isWritableAndExecutable(tmpDir)) {
            throw new DesktopFailureException(
                classifier.x11PreflightFailed("Directory " + TMP_DIR_LABEL + " is not writable.")
            );
        }
        verifyPosixMode(tmpDir, true);

        Path x11UnixDir = tmpDir.resolve(".X11-unix");
        BasicFileAttributes x11Attrs = readDirAttributesOrFail(x11UnixDir, X11_UNIX_DIR_LABEL, true);
        if (x11Attrs != null) {
            if (!x11Attrs.isDirectory() || x11Attrs.isSymbolicLink() || x11Attrs.isOther()) {
                throw new DesktopFailureException(
                    classifier.x11PreflightFailed(X11_UNIX_DIR_LABEL + " exists but is not a directory.")
                );
            }
            if (!accessProbe.isWritableAndExecutable(x11UnixDir)) {
                throw new DesktopFailureException(
                    classifier.x11PreflightFailed(X11_UNIX_DIR_LABEL + " is not writable.")
                );
            }
            verifyPosixMode(x11UnixDir, false);
        }
    }

    private BasicFileAttributes readDirAttributesOrFail(Path path, String label, boolean allowMissing) {
        try {
            return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException missing) {
            if (allowMissing) {
                return null;
            }
            throw new DesktopFailureException(
                classifier.x11PreflightFailed("Directory " + label + " does not exist or is not a directory."),
                missing
            );
        } catch (IOException ex) {
            LOG.warn("Failed to inspect directory attributes for {}", label, ex);
            throw new DesktopFailureException(
                classifier.x11PreflightFailed("Could not inspect directory " + label + "."),
                ex
            );
        }
    }

    /** Maps a remote or local Xvnc launch error into a safe {@code DESKTOP_XVNC_START_FAILED} diagnostic. */
    public DesktopFailureException classifyLaunchFailure(String rawReason) {
        String safe = classifier.sanitizeDetail(rawReason);
        return new DesktopFailureException(classifier.x11PreflightFailed(safe));
    }

    private void verifyPosixMode(Path path, boolean isTmpRoot) {
        String label = directoryLabel(isTmpRoot);
        ModeResult result;
        try {
            result = modeProbe.probe(path);
        } catch (IOException ex) {
            LOG.warn("Failed to inspect directory mode for {}", label, ex);
            throw new DesktopFailureException(
                classifier.x11PreflightFailed("Could not inspect permissions for " + label + "."),
                ex
            );
        }
        if (result instanceof ModeResult.PosixMode(int rawMode)) {
            int mode = rawMode & MODE_MASK;
            if ((mode & STICKY_BIT) == 0) {
                throw new DesktopFailureException(
                    classifier.x11PreflightFailed(
                        label + " is missing sticky bit (mode " + formatOctal(mode) + ")."
                    )
                );
            }
            if (mode != MODE_1777) {
                throw new DesktopFailureException(
                    classifier.x11PreflightFailed(
                        label + " has mode " + formatOctal(mode) + " instead of 1777."
                    )
                );
            }
        }
    }

    private static String directoryLabel(boolean isTmpRoot) {
        return isTmpRoot ? TMP_DIR_LABEL : X11_UNIX_DIR_LABEL;
    }

    private static ModeResult probeUnixMode(Path path) throws IOException {
        Set<String> views = path.getFileSystem().supportedFileAttributeViews();
        if (!views.contains("unix") || !Files.getFileStore(path).supportsFileAttributeView("posix")) {
            return new ModeResult.NonPosix();
        }
        Object attr = Files.getAttribute(path, "unix:mode", LinkOption.NOFOLLOW_LINKS);
        if (attr instanceof Integer mode) {
            return new ModeResult.PosixMode(mode);
        }
        return new ModeResult.NonPosix();
    }

    private static boolean defaultAccess(Path path) {
        return Files.isWritable(path) && Files.isExecutable(path);
    }

    private static String formatOctal(int mode) {
        return String.format(java.util.Locale.ROOT, "%04o", mode & MODE_MASK);
    }
}
