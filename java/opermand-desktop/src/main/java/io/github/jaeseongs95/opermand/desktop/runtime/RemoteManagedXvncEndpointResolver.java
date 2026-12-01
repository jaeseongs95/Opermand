package io.github.jaeseongs95.opermand.desktop.runtime;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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

    private static final int MAX_CAPTURE_BYTES = 4096;
    private static final int MIN_TCP_PORT = 1;
    private static final int MAX_TCP_PORT = 65_535;
    private static final Pattern LABELED_PORT = Pattern.compile("(?:^|\\R)RFB_PORT=(\\d{1,5})(?:\\R|$)");
    private static final Pattern PLAIN_PORT = Pattern.compile("^\\s*(\\d{1,5})\\s*$");

    private final RemoteExecutor remoteExecutor;
    private final TargetSource targetSource;
    private final DesktopFailureClassifier classifier;
    private final DesktopRuntimeSettings settings;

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
    public int resolveLoopbackRfbPort(Target target, String sessionId, CancelSource cancel) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(cancel, "cancel");

        if (!(target.desktop() instanceof DesktopSettings.ManagedXvnc xvnc)) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_NOT_CONFIGURED, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        }

        ResolvedTarget resolved = requireTarget(target.id());
        TargetRevision expectedRevision = resolved.revision();
        RemoteTarget remoteTarget = new RemoteTarget(target.id(), expectedRevision, target.writeProfile(), AccessMode.READ_WRITE);
        ExecutionLimits limits = new ExecutionLimits(
            settings.connectTimeout(),
            settings.stopGrace(),
            ExecutionLimits.DEFAULT_OUTPUT_PER_STREAM
        );
        PreparedCommand command = new PreparedCommand(buildLaunchCommand(xvnc.geometry()), StdinBytes.none(), CommandKind.COMMAND);
        ExecutionControl control = new ExecutionControl(cancel, () -> verifyTargetRevision(target.id(), expectedRevision));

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

        return interpretOutcome(report.outcome(), capture);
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

    private int interpretOutcome(ExecutionOutcome outcome, BoundedCapture capture) {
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
            return parseRfbPort(capture.stdoutText());
        }
        String safeStderr = classifier.sanitizeDetail(capture.stderrText());
        String detail = !safeStderr.isEmpty() ? safeStderr : describeNonZeroExit(outcome.exit());
        throw new DesktopFailureException(classifier.x11PreflightFailed(detail));
    }

    private int parseRfbPort(String stdout) {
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
                return port;
            }
        }
        throw new DesktopFailureException(
            classifier.x11PreflightFailed("Remote Xvnc did not report a valid RFB port.")
        );
    }

    private static String describeNonZeroExit(ExitStatus exit) {
        return switch (exit) {
            case ExitStatus.Exited exited -> exited.code() == 127
                ? "Xvnc executable is not installed on the target host."
                : "Remote Xvnc exited with status " + exited.code() + ".";
            case ExitStatus.Signaled ignored -> "Remote Xvnc was terminated by a signal before becoming ready.";
            case ExitStatus.NoExit ignored -> "Remote Xvnc terminated before reporting a display port.";
        };
    }

    private static String buildLaunchCommand(DesktopGeometry geometry) {
        return String.format(
            Locale.ROOT,
            "sh -c 'command -v Xvnc >/dev/null 2>&1 || exit 127; "
                + "d=10; while [ \"$d\" -le 99 ]; do "
                + "if [ ! -e \"/tmp/.X${d}-lock\" ] && [ ! -S \"/tmp/.X11-unix/X${d}\" ]; then "
                + "p=$((5900 + d)); "
                + "nohup Xvnc \":${d}\" -geometry %dx%d -depth 24 -localhost yes -rfbport \"${p}\" -SecurityTypes None >/dev/null 2>&1 </dev/null & "
                + "pid=$!; sleep 0.2; "
                + "if kill -0 \"$pid\" 2>/dev/null; then printf \"RFB_PORT=%%s\\n\" \"$p\"; exit 0; fi; "
                + "fi; d=$((d + 1)); done; exit 1'",
            geometry.width(),
            geometry.height()
        );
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
