package io.github.jaeseongs95.opermand.desktop.runtime;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.jaeseongs95.opermand.app.output.StreamFrame;
import io.github.jaeseongs95.opermand.app.output.StreamKind;
import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.app.remote.CommandKind;
import io.github.jaeseongs95.opermand.app.remote.ExecReply;
import io.github.jaeseongs95.opermand.app.remote.ExecutionControl;
import io.github.jaeseongs95.opermand.app.remote.ExecutionLimits;
import io.github.jaeseongs95.opermand.app.remote.ExecutionReport;
import io.github.jaeseongs95.opermand.app.remote.OutputSink;
import io.github.jaeseongs95.opermand.app.remote.PreparedCommand;
import io.github.jaeseongs95.opermand.app.remote.RemoteExecution;
import io.github.jaeseongs95.opermand.app.remote.RemoteExecutor;
import io.github.jaeseongs95.opermand.app.remote.RemoteTarget;
import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.app.remote.SinkResult;
import io.github.jaeseongs95.opermand.app.remote.StdinBytes;
import io.github.jaeseongs95.opermand.app.target.TargetSource;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureClassifier;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureException;
import io.github.jaeseongs95.opermand.desktop.session.DesktopRuntimeSettings;
import io.github.jaeseongs95.opermand.desktop.session.DesktopSessionCoordinator;
import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.error.DispatchFailure;
import io.github.jaeseongs95.opermand.domain.error.DispatchReason;
import io.github.jaeseongs95.opermand.domain.error.DispatchRefusedException;
import io.github.jaeseongs95.opermand.domain.error.DispatchStage;
import io.github.jaeseongs95.opermand.domain.error.ExecutionAttempt;
import io.github.jaeseongs95.opermand.domain.error.ExecutionErrorCode;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionOutcome;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionReason;
import io.github.jaeseongs95.opermand.domain.operation.ExitStatus;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.DesktopGeometry;
import io.github.jaeseongs95.opermand.domain.target.DesktopSettings;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.domain.target.TargetLookup;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;

/**
 * Resolves a managed Linux {@code Xvnc} loopback RFB endpoint on the target host by launching
 * {@code Xvnc} over the live {@link RemoteExecutor} and parsing the reported loopback RFB port.
 */
public final class RemoteManagedXvncEndpointResolver implements DesktopSessionCoordinator.ManagedXvncEndpointResolver {

    private static final Logger LOG = LoggerFactory.getLogger(RemoteManagedXvncEndpointResolver.class);
    private static final int MAX_CAPTURE_BYTES = 4096;
    private static final int MIN_TCP_PORT = 1;
    private static final int MAX_TCP_PORT = 65_535;
    private static final int VNC_PASSWORD_LENGTH = 8;
    private static final String VNC_PASSWORD_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    private static final Pattern LABELED_PORT = Pattern.compile("(?:^|\\R)RFB_PORT=(\\d{1,5})(?:\\R|$)");
    private static final Pattern LABELED_DISPLAY = Pattern.compile("(?:^|\\R)XVNC_DISPLAY=(\\d{1,3})(?:\\R|$)");
    private static final Pattern LABELED_PID = Pattern.compile("(?:^|\\R)XVNC_PID=(\\d{1,10})(?:\\R|$)");
    private static final Pattern LABELED_AUTH_DIR = Pattern.compile("(?:^|\\R)XVNC_AUTH_DIR=([^\\r\\n]+)(?:\\R|$)");
    private static final Pattern SAFE_AUTH_DIR = Pattern.compile("^/(?:tmp|var/tmp|run/user/\\d+)/\\.opermand-vnc-[A-Za-z0-9._-]+$");
    private static final Pattern PLAIN_PORT = Pattern.compile("^\\s*(\\d{1,5})\\s*$");

    private final RemoteExecutor remoteExecutor;
    private final TargetSource targetSource;
    private final DesktopFailureClassifier classifier;
    private final DesktopRuntimeSettings settings;
    private final SecureRandom secureRandom = new SecureRandom();

    public RemoteManagedXvncEndpointResolver(
        RemoteExecutor remoteExecutor,
        TargetSource targetSource,
        DesktopFailureClassifier classifier,
        DesktopRuntimeSettings settings
    ) {
        this.remoteExecutor = Objects.requireNonNull(remoteExecutor, "remoteExecutor");
        this.targetSource = Objects.requireNonNull(targetSource, "targetSource");
        this.classifier = Objects.requireNonNull(classifier, "classifier");
        this.settings = Objects.requireNonNull(settings, "settings");
    }

    @Override
    public boolean performsRemoteX11Preflight() {
        return true;
    }

    @Override
    public int resolveLoopbackRfbPort(Target target, String sessionId, CancelSource cancel) {
        return resolveEndpoint(target, sessionId, cancel).rfbPort();
    }

    @Override
    public DesktopSessionCoordinator.ManagedXvncEndpoint resolveEndpoint(Target target, String sessionId, CancelSource cancel) {
        return resolveEndpointInternal(target, null, sessionId, cancel);
    }

    @Override
    public DesktopSessionCoordinator.ManagedXvncEndpoint resolveEndpoint(
        Target target,
        TargetRevision expectedRevision,
        String sessionId,
        CancelSource cancel
    ) {
        Objects.requireNonNull(expectedRevision, "expectedRevision");
        return resolveEndpointInternal(target, expectedRevision, sessionId, cancel);
    }

    private DesktopSessionCoordinator.ManagedXvncEndpoint resolveEndpointInternal(
        Target target,
        TargetRevision expectedRevision,
        String sessionId,
        CancelSource cancel
    ) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(cancel, "cancel");

        if (!(target.desktop() instanceof DesktopSettings.ManagedXvnc xvnc)) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_NOT_CONFIGURED, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        }

        ResolvedTarget resolved = requireTarget(target.id());
        if (expectedRevision != null && !resolved.revision().equals(expectedRevision)) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_STALE_TARGET, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        }
        TargetRevision boundRevision = expectedRevision != null ? expectedRevision : resolved.revision();
        RemoteTarget remoteTarget = new RemoteTarget(target.id(), boundRevision, target.writeProfile(), AccessMode.READ_WRITE);
        ExecutionLimits limits = new ExecutionLimits(
            settings.connectTimeout(),
            settings.stopGrace(),
            ExecutionLimits.DEFAULT_OUTPUT_PER_STREAM
        );
        SecretValue vncPassword = generateEphemeralVncPassword();
        byte[] stdinPayload = buildPasswordStdin(vncPassword);
        PreparedCommand command = new PreparedCommand(buildLaunchCommand(xvnc.geometry()), new StdinBytes(stdinPayload), CommandKind.COMMAND);
        java.util.Arrays.fill(stdinPayload, (byte) 0);
        ExecutionControl control = new ExecutionControl(cancel, () -> verifyTargetRevision(target.id(), boundRevision));

        BoundedCapture capture = new BoundedCapture();
        ExecutionReport report;
        try {
            report = remoteExecutor.run(new RemoteExecution(remoteTarget, command, limits, ExecReply.AWAITED), capture, control);
        } catch (DispatchRefusedException ex) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_STALE_TARGET, false, ExecutionAttempt.NOT_ATTEMPTED, ""),
                ex
            );
        }

        return interpretOutcome(report.outcome(), capture, vncPassword);
    }

    @Override
    public void releaseEndpoint(Target target, DesktopSessionCoordinator.ManagedXvncEndpoint endpoint) {
        releaseEndpoint(target, null, endpoint);
    }

    @Override
    public void releaseEndpoint(
        Target target,
        TargetRevision targetRevision,
        DesktopSessionCoordinator.ManagedXvncEndpoint endpoint
    ) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(endpoint, "endpoint");
        boolean hasProcess = endpoint.pid() > 0 && endpoint.displayNumber() >= 10 && endpoint.displayNumber() <= 99;
        String safeAuthDir = sanitizeAuthDir(endpoint.authDir());
        if (!hasProcess && safeAuthDir.isEmpty()) {
            return;
        }
        TargetLookup lookup = targetSource.lookup(target.id());
        RemoteTarget remoteTarget;
        if (lookup instanceof TargetLookup.Found found) {
            Target current = found.target().target();
            remoteTarget = new RemoteTarget(current.id(), found.target().revision(), current.writeProfile(), AccessMode.READ_WRITE);
        } else if (lookup instanceof TargetLookup.Disabled) {
            TargetRevision teardownRevision = targetRevision != null ? targetRevision : TargetRevision.of("0".repeat(64));
            remoteTarget = new RemoteTarget(target.id(), teardownRevision, target.writeProfile(), AccessMode.READ_WRITE);
        } else {
            LOG.warn("Skipping remote Xvnc teardown for unregistered target {}", target.id().value());
            return;
        }
        ExecutionLimits limits = new ExecutionLimits(
            settings.connectTimeout(),
            settings.stopGrace(),
            ExecutionLimits.DEFAULT_OUTPUT_PER_STREAM
        );
        String teardownCmd = buildTeardownCommand(hasProcess ? endpoint.pid() : -1L, hasProcess ? endpoint.displayNumber() : -1, safeAuthDir);
        PreparedCommand command = new PreparedCommand(teardownCmd, StdinBytes.none(), CommandKind.COMMAND);
        CancelSource teardownCancel = new CancelSource();
        ExecutionControl control = new ExecutionControl(teardownCancel, () -> { });
        BoundedCapture capture = new BoundedCapture();
        try {
            ExecutionReport report = remoteExecutor.run(
                new RemoteExecution(remoteTarget, command, limits, ExecReply.AWAITED),
                capture,
                control
            );
            ExecutionOutcome outcome = report.outcome();
            if (outcome.reason() != ExecutionReason.EXIT
                || !(outcome.exit() instanceof ExitStatus.Exited exited)
                || exited.code() != 0) {
                LOG.warn(
                    "Remote Xvnc teardown for target {} (display={}, pid={}) did not exit cleanly: reason={}, exit={}, stderr={}",
                    target.id().value(),
                    endpoint.displayNumber(),
                    endpoint.pid(),
                    outcome.reason(),
                    outcome.exit(),
                    classifier.sanitizeDetail(capture.stderrText())
                );
            }
        } catch (RuntimeException ex) {
            LOG.warn("Remote Xvnc teardown for target {} failed: {}", target.id().value(), ex.getMessage(), ex);
        }
    }

    private ResolvedTarget requireTarget(TargetId targetId) {
        return switch (targetSource.lookup(targetId)) {
            case TargetLookup.Found found -> found.target();
            case TargetLookup.Disabled ignored -> throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_UNAVAILABLE, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
            case TargetLookup.NotRegistered ignored -> throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_NOT_FOUND, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        };
    }

    private void verifyTargetRevision(TargetId targetId, TargetRevision expectedRevision) {
        TargetLookup lookup = targetSource.lookup(targetId);
        if (!(lookup instanceof TargetLookup.Found found) || !found.target().revision().equals(expectedRevision)) {
            throw new DispatchRefusedException(
                DispatchFailure.refused(DispatchReason.TARGET_CHANGED, DispatchStage.TARGET_GUARD)
            );
        }
    }

    private DesktopSessionCoordinator.ManagedXvncEndpoint interpretOutcome(
        ExecutionOutcome outcome,
        BoundedCapture capture,
        SecretValue vncPassword
    ) {
        if (outcome.reason() == ExecutionReason.DEADLINE) {
            throw new DesktopFailureException(classifier.startTimeout());
        }
        if (outcome.reason() == ExecutionReason.CANCEL) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_CLOSED, false, ExecutionAttempt.UNKNOWN, "")
            );
        }
        if (outcome.failure().code() == ExecutionErrorCode.SSH_CONNECT_FAILED
            || outcome.reason() != ExecutionReason.EXIT) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_TUNNEL_UNAVAILABLE, true, ExecutionAttempt.UNKNOWN, "")
            );
        }
        if (outcome.exit() instanceof ExitStatus.Exited exited && exited.code() == 0) {
            return parseEndpoint(capture.stdoutText(), vncPassword);
        }
        String safeStderr = classifier.sanitizeDetail(capture.stderrText());
        String detail = !safeStderr.isEmpty() ? safeStderr : describeNonZeroExit(outcome.exit());
        throw new DesktopFailureException(classifier.x11PreflightFailed(detail));
    }

    private DesktopSessionCoordinator.ManagedXvncEndpoint parseEndpoint(String stdout, SecretValue vncPassword) {
        Matcher labeled = LABELED_PORT.matcher(stdout);
        String candidate = null;
        if (labeled.find()) {
            candidate = labeled.group(1);
        } else {
            Matcher plain = PLAIN_PORT.matcher(stdout);
            if (plain.matches()) {
                candidate = plain.group(1);
            }
        }
        if (candidate != null) {
            int port = Integer.parseInt(candidate);
            if (port >= MIN_TCP_PORT && port <= MAX_TCP_PORT) {
                int display = parseOptionalInt(LABELED_DISPLAY.matcher(stdout), 10, 99, -1);
                long pid = parseOptionalLong(LABELED_PID.matcher(stdout), 1L, 4_194_304L, -1L);
                String authDir = "";
                Matcher dirMatcher = LABELED_AUTH_DIR.matcher(stdout);
                if (dirMatcher.find()) {
                    authDir = sanitizeAuthDir(dirMatcher.group(1));
                }
                return new DesktopSessionCoordinator.ManagedXvncEndpoint(port, display, pid, vncPassword, authDir);
            }
        }
        throw new DesktopFailureException(
            classifier.x11PreflightFailed("Remote Xvnc did not report a valid RFB port.")
        );
    }

    private static int parseOptionalInt(Matcher matcher, int min, int max, int fallback) {
        if (!matcher.find()) {
            return fallback;
        }
        int parsed = Integer.parseInt(matcher.group(1));
        return parsed >= min && parsed <= max ? parsed : fallback;
    }

    private static long parseOptionalLong(Matcher matcher, long min, long max, long fallback) {
        if (!matcher.find()) {
            return fallback;
        }
        long parsed = Long.parseLong(matcher.group(1));
        return parsed >= min && parsed <= max ? parsed : fallback;
    }

    private static String sanitizeAuthDir(String candidate) {
        if (candidate == null || candidate.isBlank()) {
            return "";
        }
        String trimmed = candidate.trim();
        return SAFE_AUTH_DIR.matcher(trimmed).matches() ? trimmed : "";
    }

    private SecretValue generateEphemeralVncPassword() {
        char[] chars = new char[VNC_PASSWORD_LENGTH];
        try {
            for (int i = 0; i < chars.length; i++) {
                chars[i] = VNC_PASSWORD_ALPHABET.charAt(secureRandom.nextInt(VNC_PASSWORD_ALPHABET.length()));
            }
            return SecretValue.of(CharBuffer.wrap(chars));
        } finally {
            Arrays.fill(chars, '\0');
        }
    }

    private static byte[] buildPasswordStdin(SecretValue vncPassword) {
        char[] raw = vncPassword.reveal();
        byte[] bufferBacking = null;
        byte[] pwBytes = null;
        try {
            ByteBuffer encoded = StandardCharsets.UTF_8.encode(CharBuffer.wrap(raw));
            if (encoded.hasArray()) {
                bufferBacking = encoded.array();
            }
            pwBytes = new byte[encoded.remaining()];
            encoded.get(pwBytes);
            byte[] payload = new byte[pwBytes.length + 1];
            System.arraycopy(pwBytes, 0, payload, 0, pwBytes.length);
            payload[pwBytes.length] = '\n';
            return payload;
        } finally {
            Arrays.fill(raw, '\0');
            if (bufferBacking != null) {
                Arrays.fill(bufferBacking, (byte) 0);
            }
            if (pwBytes != null) {
                Arrays.fill(pwBytes, (byte) 0);
            }
        }
    }

    private static String describeNonZeroExit(ExitStatus exit) {
        return switch (exit) {
            case ExitStatus.Exited exited -> {
                if (exited.code() == 127) {
                    yield "Xvnc executable is not installed on the target host.";
                }
                if (exited.code() == 126) {
                    yield "vncpasswd executable is not installed on the target host (required for VncAuth).";
                }
                yield "Remote Xvnc exited with status " + exited.code() + ".";
            }
            case ExitStatus.Signaled ignored -> "Remote Xvnc was terminated by a signal before becoming ready.";
            case ExitStatus.NoExit ignored -> "Remote Xvnc terminated before reporting a display port.";
        };
    }

    private static String buildLaunchCommand(DesktopGeometry geometry) {
        return String.format(
            Locale.ROOT,
            "sh -c 'command -v Xvnc >/dev/null 2>&1 || exit 127; "
                + "command -v vncpasswd >/dev/null 2>&1 || exit 126; "
                + "[ ! -L /tmp ] && [ -d /tmp ] && [ -k /tmp ] && [ -w /tmp ] || { echo \"Remote /tmp must be a writable sticky non-symlink directory.\" >&2; exit 1; }; "
                + "if [ -L /tmp/.X11-unix ]; then echo \"Remote /tmp/.X11-unix must not be a symbolic link.\" >&2; exit 1; fi; "
                + "if [ -e /tmp/.X11-unix ]; then [ -d /tmp/.X11-unix ] && [ -k /tmp/.X11-unix ] && [ -w /tmp/.X11-unix ] || { echo \"Remote /tmp/.X11-unix must be a writable sticky directory.\" >&2; exit 1; }; fi; "
                + "IFS= read -r vncpw || exit 1; "
                + "umask 077; pwdir=$(mktemp -d \"/tmp/.opermand-vnc-XXXXXX\") || exit 1; "
                + "chmod 700 \"$pwdir\" || { rm -rf \"$pwdir\"; exit 1; }; "
                + "printf \"%%s\\n\" \"$vncpw\" | vncpasswd -f > \"$pwdir/passwd\" || { rm -rf \"$pwdir\"; exit 1; }; "
                + "chmod 600 \"$pwdir/passwd\"; "
                + "d=10; while [ \"$d\" -le 99 ]; do "
                + "if [ ! -e \"/tmp/.X${d}-lock\" ] && [ ! -S \"/tmp/.X11-unix/X${d}\" ]; then "
                + "p=$((5900 + d)); "
                + "nohup Xvnc \":${d}\" -geometry %dx%d -depth 24 -localhost yes -rfbport \"${p}\" -SecurityTypes VncAuth -rfbauth \"${pwdir}/passwd\" >/dev/null 2>&1 </dev/null & "
                + "pid=$!; sleep 0.2; "
                + "if kill -0 \"$pid\" 2>/dev/null; then printf \"RFB_PORT=%%s\\nXVNC_DISPLAY=%%s\\nXVNC_PID=%%s\\nXVNC_AUTH_DIR=%%s\\n\" \"$p\" \"$d\" \"$pid\" \"$pwdir\"; exit 0; fi; "
                + "fi; d=$((d + 1)); done; rm -rf \"$pwdir\"; exit 1'",
            geometry.width(),
            geometry.height()
        );
    }

    static String buildTeardownCommand(long pid, int display, String safeAuthDir) {
        StringBuilder script = new StringBuilder();
        if (pid > 0 && display >= 10 && display <= 99) {
            script.append("if [ -r \"/proc/").append(pid).append("/cmdline\" ] && ")
                .append("tr '\\0' ' ' < \"/proc/").append(pid).append("/cmdline\" | grep -qE 'Xvnc[[:space:]]+:").append(display).append("([[:space:]]|$)'; then ")
                .append("kill -TERM ").append(pid).append(" 2>/dev/null || true; ")
                .append("sleep 0.2; ")
                .append("if kill -0 ").append(pid).append(" 2>/dev/null; then kill -KILL ").append(pid).append(" 2>/dev/null || true; fi; ")
                .append("rm -f \"/tmp/.X").append(display).append("-lock\" \"/tmp/.X11-unix/X").append(display).append("\"; ")
                .append("fi; ");
        }
        if (!safeAuthDir.isEmpty()) {
            script.append("rm -rf -- '").append(safeAuthDir).append("'; ");
        }
        return "sh -c " + posixSingleQuote(script + "exit 0");
    }

    private static String posixSingleQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private static final class BoundedCapture implements OutputSink {
        private final ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        private final ByteArrayOutputStream stderr = new ByteArrayOutputStream();

        @Override
        public SinkResult accept(StreamFrame frame) {
            ByteArrayOutputStream target = frame.kind() == StreamKind.STDOUT ? stdout : stderr;
            byte[] data = frame.data();
            int remaining = MAX_CAPTURE_BYTES - target.size();
            if (remaining > 0 && data.length > 0) {
                target.write(data, 0, Math.min(remaining, data.length));
            }
            return new SinkResult.Accepted();
        }

        private String stdoutText() {
            return stdout.toString(StandardCharsets.UTF_8);
        }

        private String stderrText() {
            return stderr.toString(StandardCharsets.UTF_8);
        }
    }
}
