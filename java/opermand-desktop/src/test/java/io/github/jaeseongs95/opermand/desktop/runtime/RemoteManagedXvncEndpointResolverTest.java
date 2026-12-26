package io.github.jaeseongs95.opermand.desktop.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.slf4j.LoggerFactory;

import io.github.jaeseongs95.opermand.app.output.StreamFrame;
import io.github.jaeseongs95.opermand.app.output.StreamKind;
import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.app.remote.ExecReply;
import io.github.jaeseongs95.opermand.app.remote.ExecutionReport;
import io.github.jaeseongs95.opermand.app.remote.ExecutionTimeline;
import io.github.jaeseongs95.opermand.app.remote.RemoteExecution;
import io.github.jaeseongs95.opermand.app.remote.RemoteExecutor;
import io.github.jaeseongs95.opermand.app.target.TargetSource;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureClassifier;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureException;
import io.github.jaeseongs95.opermand.desktop.session.DesktopRuntimeSettings;
import io.github.jaeseongs95.opermand.desktop.session.DesktopSessionCoordinator;
import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionFailure;
import io.github.jaeseongs95.opermand.domain.error.ExecutionStage;
import io.github.jaeseongs95.opermand.domain.error.RemoteOutcome;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.CaptureState;
import io.github.jaeseongs95.opermand.domain.operation.CleanupState;
import io.github.jaeseongs95.opermand.domain.operation.CompletionEvidence;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionOutcome;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionReason;
import io.github.jaeseongs95.opermand.domain.operation.ExitStatus;
import io.github.jaeseongs95.opermand.domain.operation.OutputState;
import io.github.jaeseongs95.opermand.domain.operation.Reconciliation;
import io.github.jaeseongs95.opermand.domain.operation.RemoteState;
import io.github.jaeseongs95.opermand.domain.operation.ResultFlag;
import io.github.jaeseongs95.opermand.domain.operation.SignalDelivery;
import io.github.jaeseongs95.opermand.domain.operation.StreamCapture;
import io.github.jaeseongs95.opermand.domain.operation.TimeoutMs;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.AuthMethod;
import io.github.jaeseongs95.opermand.domain.target.CapacityOverride;
import io.github.jaeseongs95.opermand.domain.target.ConnectionProfile;
import io.github.jaeseongs95.opermand.domain.target.DesktopGeometry;
import io.github.jaeseongs95.opermand.domain.target.DesktopSettings;
import io.github.jaeseongs95.opermand.domain.target.PosixPythonExecutable;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.domain.target.TargetDisplayName;
import io.github.jaeseongs95.opermand.domain.target.TargetLookup;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.Toggle;
import io.github.jaeseongs95.opermand.domain.target.TtyMode;
import io.github.jaeseongs95.opermand.domain.target.WindowsRuntime;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
@ResourceLock("logback")
class RemoteManagedXvncEndpointResolverTest {

    private final Digester digester = new Sha256Digester();
    private final DesktopFailureClassifier classifier = new DesktopFailureClassifier();

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3529")
    @Test
    @DisplayName("Resolves labeled and plain RFB ports over RemoteExecutor and validates command and target guard")
    void resolvesPortsAndHandlesExecutionOutcomes(@TempDir Path tmpDir) {
        ResolvedTarget xvncResolved = resolvedTarget("linux-xvnc", new DesktopSettings.ManagedXvnc(Toggle.ON, new DesktopGeometry(1280, 720)));
        ResolvedTarget rfbResolved = resolvedTarget("linux-rfb", new DesktopSettings.AttachedRfb(Toggle.ON, 5901, DesktopGeometry.standard()));
        TargetSource source = id -> {
            if (id.equals(xvncResolved.target().id())) {
                return new TargetLookup.Found(xvncResolved);
            }
            if (id.equals(rfbResolved.target().id())) {
                return new TargetLookup.Found(rfbResolved);
            }
            return new TargetLookup.NotRegistered(id);
        };
        DesktopRuntimeSettings settings = testSettings(tmpDir);

        AtomicReference<RemoteExecution> captured = new AtomicReference<>();
        RemoteExecutor labeledExecutor = (req, sink, ctrl) -> {
            ctrl.guard().beforeDispatch();
            captured.set(req);
            sink.accept(new StreamFrame(StreamKind.STDOUT, "starting\nRFB_PORT=5910\n".getBytes(StandardCharsets.UTF_8)));
            sink.accept(new StreamFrame(StreamKind.STDERR, new byte[0]));
            return exitReport(0);
        };

        RemoteManagedXvncEndpointResolver resolver = new RemoteManagedXvncEndpointResolver(labeledExecutor, source, classifier, settings);
        DesktopSessionCoordinator.ManagedXvncEndpoint endpoint =
            resolver.resolveEndpoint(xvncResolved.target(), "session-1", new CancelSource());
        assertThat(endpoint.rfbPort()).isEqualTo(5910);
        assertThat(captured.get().reply()).isEqualTo(ExecReply.AWAITED);
        assertThat(captured.get().target().access()).isEqualTo(AccessMode.READ_WRITE);
        assertThat(captured.get().command().commandLine())
            .contains("-geometry 1280x720")
            .contains("Xvnc")
            .contains("-SecurityTypes VncAuth")
            .contains("-rfbauth")
            .doesNotContain("-SecurityTypes None");
        assertThat(captured.get().command().stdin().length()).isGreaterThanOrEqualTo(9);
        assertThat(endpoint.vncPassword()).isNotNull();
        char[] revealed = endpoint.vncPassword().reveal();
        byte[] expectedStdin = null;
        ByteBuffer encoded = null;
        try {
            encoded = StandardCharsets.UTF_8.encode(CharBuffer.wrap(revealed));
            int len = encoded.remaining();
            expectedStdin = new byte[len + 1];
            encoded.get(expectedStdin, 0, len);
            expectedStdin[len] = (byte) '\n';
            assertThat(captured.get().command().stdin().bytes()).isEqualTo(expectedStdin);
        } finally {
            Arrays.fill(revealed, '\0');
            if (encoded != null && encoded.hasArray()) {
                Arrays.fill(encoded.array(), (byte) 0);
            }
            if (expectedStdin != null) {
                Arrays.fill(expectedStdin, (byte) 0);
            }
        }

        // Plain integer port output
        RemoteManagedXvncEndpointResolver plainResolver = new RemoteManagedXvncEndpointResolver(
            (req, sink, ctrl) -> {
                sink.accept(new StreamFrame(StreamKind.STDOUT, "5915\n".getBytes(StandardCharsets.UTF_8)));
                return exitReport(0);
            },
            source, classifier, settings
        );
        assertThat(plainResolver.resolveLoopbackRfbPort(xvncResolved.target(), "session-2", new CancelSource())).isEqualTo(5915);

        // Non-ManagedXvnc target rejected as DESKTOP_NOT_CONFIGURED
        assertThatThrownBy(() -> resolver.resolveLoopbackRfbPort(rfbResolved.target(), "session-3", new CancelSource()))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_NOT_CONFIGURED));

        // Disabled and NotRegistered target lookups
        Target missingTarget = resolvedTarget("missing-xvnc", new DesktopSettings.ManagedXvnc(Toggle.ON, DesktopGeometry.standard())).target();
        assertThatThrownBy(() -> resolver.resolveLoopbackRfbPort(missingTarget, "session-4", new CancelSource()))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_NOT_FOUND));

        RemoteManagedXvncEndpointResolver disabledResolver = new RemoteManagedXvncEndpointResolver(
            labeledExecutor,
            TargetLookup.Disabled::new,
            classifier,
            settings
        );
        assertThatThrownBy(() -> disabledResolver.resolveLoopbackRfbPort(xvncResolved.target(), "session-5", new CancelSource()))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_UNAVAILABLE));

        // Target revision drift and target disappearance before dispatch -> DESKTOP_STALE_TARGET
        AtomicInteger lookupCalls = new AtomicInteger();
        ResolvedTarget mutatedXvnc = resolvedTarget("linux-xvnc", new DesktopSettings.ManagedXvnc(Toggle.ON, new DesktopGeometry(1024, 768)));
        TargetSource driftingSource = id -> lookupCalls.getAndIncrement() == 0
            ? new TargetLookup.Found(xvncResolved)
            : new TargetLookup.Found(mutatedXvnc);
        RemoteManagedXvncEndpointResolver driftResolver = new RemoteManagedXvncEndpointResolver(labeledExecutor, driftingSource, classifier, settings);
        assertThatThrownBy(() -> driftResolver.resolveLoopbackRfbPort(xvncResolved.target(), "session-6", new CancelSource()))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_STALE_TARGET));

        AtomicInteger vanishCalls = new AtomicInteger();
        TargetSource vanishingSource = id -> vanishCalls.getAndIncrement() == 0
            ? new TargetLookup.Found(xvncResolved)
            : new TargetLookup.NotRegistered(id);
        RemoteManagedXvncEndpointResolver vanishResolver = new RemoteManagedXvncEndpointResolver(labeledExecutor, vanishingSource, classifier, settings);
        assertThatThrownBy(() -> vanishResolver.resolveLoopbackRfbPort(xvncResolved.target(), "session-7", new CancelSource()))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_STALE_TARGET));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3530")
    @Test
    @DisplayName("Maps deadline, cancel, SSH failure, non-zero exit, signals, and invalid port outputs cleanly")
    void classifiesAllRemoteXvncFailureModes(@TempDir Path tmpDir) {
        ResolvedTarget xvncResolved = resolvedTarget("linux-xvnc", new DesktopSettings.ManagedXvnc(Toggle.ON, DesktopGeometry.standard()));
        TargetSource source = id -> new TargetLookup.Found(xvncResolved);
        DesktopRuntimeSettings settings = testSettings(tmpDir);

        // DEADLINE -> DESKTOP_START_TIMEOUT
        assertError(xvncResolved, source, settings, (req, sink, ctrl) -> new ExecutionReport(
            ExecutionOutcome.notDispatched(ExecutionReason.DEADLINE, List.of()), timeline()
        ), DesktopErrorCode.DESKTOP_START_TIMEOUT, "DESKTOP_START_TIMEOUT");

        // CANCEL -> DESKTOP_CLOSED
        assertError(xvncResolved, source, settings, (req, sink, ctrl) -> new ExecutionReport(
            ExecutionOutcome.notDispatched(ExecutionReason.CANCEL, List.of()), timeline()
        ), DesktopErrorCode.DESKTOP_CLOSED, "DESKTOP_CLOSED");

        // TRANSPORT_LOST -> DESKTOP_TUNNEL_UNAVAILABLE
        assertError(xvncResolved, source, settings, (req, sink, ctrl) -> new ExecutionReport(
            ExecutionOutcome.transportLost(
                new ExecutionFailure.Classified(ExecutionStage.SSH_CONNECT, ExecutionErrorCode.SSH_CONNECT_FAILED, RemoteOutcome.NOT_STARTED),
                List.of()
            ), timeline()
        ), DesktopErrorCode.DESKTOP_TUNNEL_UNAVAILABLE, "DESKTOP_TUNNEL_UNAVAILABLE");

        // Exit 127 (Xvnc missing) -> DESKTOP_XVNC_START_FAILED
        DesktopFailureException missingExe = captureError(xvncResolved, source, settings,
            (req, sink, ctrl) -> exitReport(127),
            DesktopErrorCode.DESKTOP_BACKEND_UNAVAILABLE, "DESKTOP_XVNC_START_FAILED");
        assertThat(missingExe.diagnosticMessage()).contains("Xvnc executable is not installed");

        // Exit 126 (vncpasswd missing) -> DESKTOP_XVNC_START_FAILED
        DesktopFailureException missingPasswd = captureError(xvncResolved, source, settings,
            (req, sink, ctrl) -> exitReport(126),
            DesktopErrorCode.DESKTOP_BACKEND_UNAVAILABLE, "DESKTOP_XVNC_START_FAILED");
        assertThat(missingPasswd.diagnosticMessage()).contains("vncpasswd");

        // Non-zero exit with safe stderr detail
        DesktopFailureException stderrFailure = captureError(xvncResolved, source, settings,
            (req, sink, ctrl) -> {
                sink.accept(new StreamFrame(StreamKind.STDERR, "X11 socket directory locked\n".getBytes(StandardCharsets.UTF_8)));
                return exitReport(1);
            },
            DesktopErrorCode.DESKTOP_BACKEND_UNAVAILABLE, "DESKTOP_XVNC_START_FAILED");
        assertThat(stderrFailure.diagnosticMessage()).contains("X11 socket directory locked");

        // Non-zero exit with empty stderr
        DesktopFailureException emptyStderr = captureError(xvncResolved, source, settings,
            (req, sink, ctrl) -> exitReport(2),
            DesktopErrorCode.DESKTOP_BACKEND_UNAVAILABLE, "DESKTOP_XVNC_START_FAILED");
        assertThat(emptyStderr.diagnosticMessage()).contains("status 2");

        // Signaled exit
        DesktopFailureException signaled = captureError(xvncResolved, source, settings,
            (req, sink, ctrl) -> new ExecutionReport(
                customExitOutcome(new ExitStatus.Signaled("KILL")),
                timeline()
            ), DesktopErrorCode.DESKTOP_BACKEND_UNAVAILABLE, "DESKTOP_XVNC_START_FAILED");
        assertThat(signaled.diagnosticMessage()).contains("terminated by a signal");

        // NoExit status
        DesktopFailureException noExit = captureError(xvncResolved, source, settings,
            (req, sink, ctrl) -> new ExecutionReport(
                customExitOutcome(new ExitStatus.NoExit()),
                timeline()
            ), DesktopErrorCode.DESKTOP_BACKEND_UNAVAILABLE, "DESKTOP_XVNC_START_FAILED");
        assertThat(noExit.diagnosticMessage()).contains("before reporting a display port");

        // CHANNEL_OPEN_FAILED -> DESKTOP_TUNNEL_UNAVAILABLE
        assertError(xvncResolved, source, settings, (req, sink, ctrl) -> new ExecutionReport(
            ExecutionOutcome.notDispatched(ExecutionReason.CHANNEL_OPEN_FAILED, List.of()), timeline()
        ), DesktopErrorCode.DESKTOP_TUNNEL_UNAVAILABLE, "DESKTOP_TUNNEL_UNAVAILABLE");

        // Invalid/missing/out-of-range port on exit 0 + multi-chunk oversized stream cap
        for (String badStdout : List.of("", "no-port-here", "RFB_PORT=0\n", "RFB_PORT=70000\n", "x".repeat(3000))) {
            assertError(xvncResolved, source, settings,
                (req, sink, ctrl) -> {
                    byte[] chunk = badStdout.getBytes(StandardCharsets.UTF_8);
                    sink.accept(new StreamFrame(StreamKind.STDOUT, chunk));
                    sink.accept(new StreamFrame(StreamKind.STDOUT, chunk));
                    return exitReport(0);
                },
                DesktopErrorCode.DESKTOP_BACKEND_UNAVAILABLE, "DESKTOP_XVNC_START_FAILED");
        }
    }

    private void assertError(
        ResolvedTarget resolved,
        TargetSource source,
        DesktopRuntimeSettings settings,
        RemoteExecutor executor,
        DesktopErrorCode expectedCode,
        String expectedDiagnosticCode
    ) {
        runAndAssertError(resolved, source, settings, executor, expectedCode, expectedDiagnosticCode, _ -> { });
    }

    private DesktopFailureException captureError(
        ResolvedTarget resolved,
        TargetSource source,
        DesktopRuntimeSettings settings,
        RemoteExecutor executor,
        DesktopErrorCode expectedCode,
        String expectedDiagnosticCode
    ) {
        AtomicReference<DesktopFailureException> caught = new AtomicReference<>();
        runAndAssertError(resolved, source, settings, executor, expectedCode, expectedDiagnosticCode, caught::set);
        return caught.get();
    }

    private void runAndAssertError(
        ResolvedTarget resolved,
        TargetSource source,
        DesktopRuntimeSettings settings,
        RemoteExecutor executor,
        DesktopErrorCode expectedCode,
        String expectedDiagnosticCode,
        Consumer<DesktopFailureException> inspector
    ) {
        RemoteManagedXvncEndpointResolver resolver = new RemoteManagedXvncEndpointResolver(executor, source, classifier, settings);
        assertThatThrownBy(() -> resolver.resolveLoopbackRfbPort(resolved.target(), "sess-err", new CancelSource()))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> {
                DesktopFailureException dfe = (DesktopFailureException) ex;
                assertThat(dfe.errorCode()).isEqualTo(expectedCode);
                assertThat(dfe.diagnosticCode()).isEqualTo(expectedDiagnosticCode);
                inspector.accept(dfe);
            });
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3531")
    @Test
    @DisplayName("Enforces remote /tmp symlink check, binds expectedRevision, and releases disabled targets")
    void enforcesRemoteTmpSafetyExpectedRevisionAndDisabledTeardown(@TempDir Path tmpDir) {
        ResolvedTarget currentTarget = resolvedTarget("linux-xvnc", new DesktopSettings.ManagedXvnc(Toggle.ON, DesktopGeometry.standard()));
        List<String> cmds = new java.util.concurrent.CopyOnWriteArrayList<>();
        RemoteExecutor recordingExecutor = (req, sink, ctrl) -> {
            cmds.add(req.command().commandLine());
            sink.accept(new StreamFrame(StreamKind.STDOUT,
                "RFB_PORT=5930\nXVNC_DISPLAY=30\nXVNC_PID=51000\nXVNC_AUTH_DIR=/tmp/.opermand-vnc-xyz123\n".getBytes(StandardCharsets.UTF_8)));
            return exitReport(0);
        };
        DesktopRuntimeSettings settings = testSettings(tmpDir);
        RemoteManagedXvncEndpointResolver resolver = new RemoteManagedXvncEndpointResolver(
            recordingExecutor, id -> new TargetLookup.Found(currentTarget), classifier, settings
        );
        assertThat(resolver.performsRemoteX11Preflight()).isTrue();

        io.github.jaeseongs95.opermand.domain.target.TargetRevision staleRevision =
            io.github.jaeseongs95.opermand.domain.target.TargetRevision.of("b".repeat(64));
        assertThatThrownBy(() -> resolver.resolveEndpoint(currentTarget.target(), staleRevision, "sess-stale", new CancelSource()))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_STALE_TARGET));

        DesktopSessionCoordinator.ManagedXvncEndpoint ep = resolver.resolveEndpoint(
            currentTarget.target(), currentTarget.revision(), "sess-ok", new CancelSource()
        );
        assertThat(ep.rfbPort()).isEqualTo(5930);
        String launchScript = cmds.getFirst();
        assertThat(launchScript)
            .contains("[ ! -L /tmp ] && [ -d /tmp ] && [ -k /tmp ] && [ -w /tmp ]")
            .contains("Remote /tmp must be a writable sticky non-symlink directory.")
            .contains("if [ -L /tmp/.X11-unix ]; then echo \"Remote /tmp/.X11-unix must not be a symbolic link.\" >&2; exit 1; fi;")
            .contains("if [ -e /tmp/.X11-unix ]; then [ -d /tmp/.X11-unix ] && [ -k /tmp/.X11-unix ] && [ -w /tmp/.X11-unix ]")
            .contains("\"/tmp/.opermand-vnc-XXXXXX\"")
            .doesNotContain("${TMPDIR");
        // /tmp sticky-bit preflight must run strictly before creating temporary auth directories,
        // and lstat symlink rejection must appear strictly before stat-based existence test (-e) so dangling symlinks cannot bypass it
        assertThat(launchScript.indexOf("[ -k /tmp ]"))
            .isLessThan(launchScript.indexOf("mktemp -d \"/tmp/.opermand-vnc-XXXXXX\""));
        assertThat(launchScript.indexOf("if [ -L /tmp/.X11-unix ]"))
            .isLessThan(launchScript.indexOf("if [ -e /tmp/.X11-unix ]"));

        // Rejection details for non-sticky/unsafe /tmp and dangling symlink, non-sticky, or non-writable /tmp/.X11-unix propagate as X11 preflight failures
        for (String expectedStderr : List.of(
            "Remote /tmp must be a writable sticky non-symlink directory.",
            "Remote /tmp/.X11-unix must not be a symbolic link.",
            "Remote /tmp/.X11-unix must be a writable sticky directory."
        )) {
            DesktopFailureException preflightFailure = captureError(
                currentTarget,
                id -> new TargetLookup.Found(currentTarget),
                settings,
                (req, sink, ctrl) -> {
                    sink.accept(new StreamFrame(StreamKind.STDERR, (expectedStderr + "\n").getBytes(StandardCharsets.UTF_8)));
                    return exitReport(1);
                },
                DesktopErrorCode.DESKTOP_BACKEND_UNAVAILABLE,
                "DESKTOP_XVNC_START_FAILED"
            );
            assertThat(preflightFailure.diagnosticMessage()).contains(expectedStderr);
        }

        // Release still executes remote teardown when target is disabled
        RemoteManagedXvncEndpointResolver disabledRelease = new RemoteManagedXvncEndpointResolver(
            recordingExecutor, TargetLookup.Disabled::new, classifier, settings
        );
        disabledRelease.releaseEndpoint(currentTarget.target(), currentTarget.revision(), ep);
        assertThat(cmds).hasSize(2);
        assertThat(cmds.get(1)).contains("kill -TERM 51000").contains("/tmp/.opermand-vnc-xyz123");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3532")
    @Test
    @DisplayName("Covers 2-arg releaseEndpoint, disabled null-revision fallback, unregistered skip, empty endpoint no-op, and teardown exception isolation")
    void releaseEndpointHandlesTwoArgOverloadDisabledNullRevisionUnregisteredAndExecutorFailure(@TempDir Path tmpDir) {
        ResolvedTarget currentTarget = resolvedTarget("linux-xvnc", new DesktopSettings.ManagedXvnc(Toggle.ON, DesktopGeometry.standard()));
        DesktopRuntimeSettings settings = testSettings(tmpDir);
        DesktopSessionCoordinator.ManagedXvncEndpoint fullEndpoint = new DesktopSessionCoordinator.ManagedXvncEndpoint(
            5931, 31, 51001L, io.github.jaeseongs95.opermand.app.remote.SecretValue.of("abc12345"), "/tmp/.opermand-vnc-rel01"
        );
        List<RemoteExecution> executions = new java.util.concurrent.CopyOnWriteArrayList<>();
        RemoteExecutor recordingExecutor = (req, sink, ctrl) -> {
            ctrl.guard().beforeDispatch();
            executions.add(req);
            return exitReport(0);
        };

        // Explicit null expectedRevision is rejected fail-fast
        RemoteManagedXvncEndpointResolver foundResolver = new RemoteManagedXvncEndpointResolver(
            recordingExecutor, id -> new TargetLookup.Found(currentTarget), classifier, settings
        );
        assertThatThrownBy(() -> foundResolver.resolveEndpoint(currentTarget.target(), null, "sess-null-rev", new CancelSource()))
            .isInstanceOf(NullPointerException.class);

        // 2-arg releaseEndpoint delegates to 3-arg with null revision and uses Found target's current revision
        foundResolver.releaseEndpoint(currentTarget.target(), fullEndpoint);
        assertThat(executions).hasSize(1);
        assertThat(executions.getFirst().target().revision()).isEqualTo(currentTarget.revision());
        assertThat(executions.getFirst().command().commandLine())
            .contains("kill -TERM 51001")
            .contains("/tmp/.opermand-vnc-rel01");

        // 2-arg releaseEndpoint on Disabled target falls back to zero TargetRevision when targetRevision is null
        RemoteManagedXvncEndpointResolver disabledResolver = new RemoteManagedXvncEndpointResolver(
            recordingExecutor, TargetLookup.Disabled::new, classifier, settings
        );
        disabledResolver.releaseEndpoint(currentTarget.target(), fullEndpoint);
        assertThat(executions).hasSize(2);
        assertThat(executions.get(1).target().revision().hex()).isEqualTo("0".repeat(64));

        // Unregistered target skips remote teardown cleanly without invoking RemoteExecutor
        RemoteManagedXvncEndpointResolver unregisteredResolver = new RemoteManagedXvncEndpointResolver(
            recordingExecutor, TargetLookup.NotRegistered::new, classifier, settings
        );
        unregisteredResolver.releaseEndpoint(currentTarget.target(), currentTarget.revision(), fullEndpoint);
        assertThat(executions).hasSize(2);

        // Endpoint with neither valid process nor safe authDir returns immediately without remote teardown
        DesktopSessionCoordinator.ManagedXvncEndpoint emptyEndpoint = new DesktopSessionCoordinator.ManagedXvncEndpoint(
            5931, -1, -1L, io.github.jaeseongs95.opermand.app.remote.SecretValue.of("abc12345"), "/etc/passwd"
        );
        foundResolver.releaseEndpoint(currentTarget.target(), emptyEndpoint);
        assertThat(executions).hasSize(2);

        // RuntimeException from RemoteExecutor during teardown is caught and does not propagate
        RemoteManagedXvncEndpointResolver failingTeardownResolver = new RemoteManagedXvncEndpointResolver(
            (req, sink, ctrl) -> {
                throw new IllegalStateException("ssh teardown transport lost");
            },
            id -> new TargetLookup.Found(currentTarget),
            classifier,
            settings
        );
        failingTeardownResolver.releaseEndpoint(currentTarget.target(), currentTarget.revision(), fullEndpoint);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3533")
    @Test
    @DisplayName("buildTeardownCommand emits valid POSIX single-quoted sh -c invocation without nested unescaped single quotes")
    void buildTeardownCommandEmitsValidPosixShSyntax() {
        // Full teardown (PID + display + authDir)
        String fullCmd = RemoteManagedXvncEndpointResolver.buildTeardownCommand(43210L, 22, "/tmp/.opermand-vnc-abc123");
        List<String> fullWords = parsePosixShCommandWords(fullCmd);
        assertThat(fullWords).hasSize(3);
        assertThat(fullWords.get(0)).isEqualTo("sh");
        assertThat(fullWords.get(1)).isEqualTo("-c");
        String innerFull = fullWords.get(2);
        assertThat(innerFull)
            .contains("if [ -r \"/proc/43210/cmdline\" ] && tr '\\0' ' ' < \"/proc/43210/cmdline\" | grep -qE 'Xvnc[[:space:]]+:22([[:space:]]|$)'; then ")
            .contains("kill -TERM 43210 2>/dev/null || true;")
            .contains("rm -f \"/tmp/.X22-lock\" \"/tmp/.X11-unix/X22\";")
            .contains("rm -rf -- '/tmp/.opermand-vnc-abc123';")
            .endsWith("exit 0");
        assertBalancedQuotes(innerFull);

        // Process-only teardown (no authDir)
        String procOnlyCmd = RemoteManagedXvncEndpointResolver.buildTeardownCommand(12345L, 10, "");
        List<String> procWords = parsePosixShCommandWords(procOnlyCmd);
        assertThat(procWords).hasSize(3);
        assertThat(procWords.get(2))
            .contains("grep -qE 'Xvnc[[:space:]]+:10([[:space:]]|$)'")
            .doesNotContain("rm -rf --");
        assertBalancedQuotes(procWords.get(2));

        // AuthDir-only teardown (no process)
        String authOnlyCmd = RemoteManagedXvncEndpointResolver.buildTeardownCommand(-1L, -1, "/var/tmp/.opermand-vnc-dir_1");
        List<String> authWords = parsePosixShCommandWords(authOnlyCmd);
        assertThat(authWords).hasSize(3);
        assertThat(authWords.get(2))
            .isEqualTo("rm -rf -- '/var/tmp/.opermand-vnc-dir_1'; exit 0");
        assertBalancedQuotes(authWords.get(2));

        // Verify the POSIX lexer catches unescaped nested single quotes exposing '(' outside quotes (the regression condition)
        String brokenNestedQuoteCmd = "sh -c 'grep -qE 'Xvnc[[:space:]]+:22([[:space:]]|$)'; exit 0'";
        assertThatThrownBy(() -> parsePosixShCommandWords(brokenNestedQuoteCmd))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Unquoted shell metacharacter '('");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3534")
    @Test
    @DisplayName("releaseEndpoint logs WARN on non-zero exit, signaled exit, or non-EXIT teardown outcome and stays quiet on exit 0")
    void releaseEndpointLogsWarningOnNonZeroOrFailedTeardownOutcome(@TempDir Path tmpDir) {
        ResolvedTarget currentTarget = resolvedTarget("linux-xvnc", new DesktopSettings.ManagedXvnc(Toggle.ON, DesktopGeometry.standard()));
        DesktopRuntimeSettings settings = testSettings(tmpDir);
        DesktopSessionCoordinator.ManagedXvncEndpoint endpoint = new DesktopSessionCoordinator.ManagedXvncEndpoint(
            5922, 22, 43210L, io.github.jaeseongs95.opermand.app.remote.SecretValue.of("abc12345"), "/tmp/.opermand-vnc-warn01"
        );

        Logger resolverLogger = (Logger) LoggerFactory.getLogger(RemoteManagedXvncEndpointResolver.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        resolverLogger.addAppender(appender);
        try {
            // Exit 0 -> no WARN
            RemoteManagedXvncEndpointResolver okResolver = new RemoteManagedXvncEndpointResolver(
                (req, sink, ctrl) -> exitReport(0), id -> new TargetLookup.Found(currentTarget), classifier, settings
            );
            okResolver.releaseEndpoint(currentTarget.target(), currentTarget.revision(), endpoint);
            assertThat(appender.list).noneMatch(e -> e.getLevel() == Level.WARN);

            // Non-zero exit with stderr -> logs WARN with target, display, exit, and stderr
            RemoteManagedXvncEndpointResolver exitFailResolver = new RemoteManagedXvncEndpointResolver(
                (req, sink, ctrl) -> {
                    sink.accept(new StreamFrame(StreamKind.STDERR, "permission denied removing lock\n".getBytes(StandardCharsets.UTF_8)));
                    return exitReport(2);
                },
                id -> new TargetLookup.Found(currentTarget),
                classifier,
                settings
            );
            exitFailResolver.releaseEndpoint(currentTarget.target(), currentTarget.revision(), endpoint);

            // Non-EXIT outcome (DEADLINE) -> logs WARN
            RemoteManagedXvncEndpointResolver deadlineResolver = new RemoteManagedXvncEndpointResolver(
                (req, sink, ctrl) -> new ExecutionReport(ExecutionOutcome.notDispatched(ExecutionReason.DEADLINE, List.of()), timeline()),
                id -> new TargetLookup.Found(currentTarget),
                classifier,
                settings
            );
            deadlineResolver.releaseEndpoint(currentTarget.target(), currentTarget.revision(), endpoint);

            // Signaled exit -> logs WARN
            RemoteManagedXvncEndpointResolver signaledResolver = new RemoteManagedXvncEndpointResolver(
                (req, sink, ctrl) -> new ExecutionReport(customExitOutcome(new ExitStatus.Signaled("TERM")), timeline()),
                id -> new TargetLookup.Found(currentTarget),
                classifier,
                settings
            );
            signaledResolver.releaseEndpoint(currentTarget.target(), currentTarget.revision(), endpoint);

            List<ILoggingEvent> warns = appender.list.stream().filter(e -> e.getLevel() == Level.WARN).toList();
            assertThat(warns).hasSize(3);
            assertThat(warns.get(0).getFormattedMessage())
                .contains("linux-xvnc")
                .contains("display=22")
                .contains("pid=43210")
                .contains("permission denied removing lock");
            assertThat(warns.get(1).getFormattedMessage()).contains("DEADLINE");
            assertThat(warns.get(2).getFormattedMessage()).contains("TERM");
        } finally {
            resolverLogger.detachAppender(appender);
            appender.stop();
        }
    }

    /**
     * Strict POSIX shell word tokenizer for verifying {@code sh -c <arg>} quoting structure:
     * enforces balanced single quotes, allows {@code \'} escapes outside quotes (as in {@code '\''}),
     * and rejects any unquoted shell operator or grouping token ({@code (}, {@code )}, {@code ;}, {@code |}, {@code &}).
     */
    private static List<String> parsePosixShCommandWords(String command) {
        List<String> words = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inWord = false;
        boolean inSingle = false;
        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            if (inSingle) {
                if (c == '\'') {
                    inSingle = false;
                } else {
                    current.append(c);
                }
                continue;
            }
            if (c == ' ' || c == '\t') {
                if (inWord) {
                    words.add(current.toString());
                    current.setLength(0);
                    inWord = false;
                }
                continue;
            }
            inWord = true;
            if (c == '\'') {
                inSingle = true;
            } else if (c == '\\') {
                if (i + 1 >= command.length()) {
                    throw new IllegalArgumentException("Trailing backslash in command");
                }
                current.append(command.charAt(++i));
            } else if ("();|&<>`\"$".indexOf(c) >= 0) {
                throw new IllegalArgumentException("Unquoted shell metacharacter '" + c + "' at index " + i);
            } else {
                current.append(c);
            }
        }
        if (inSingle) {
            throw new IllegalArgumentException("Unterminated single quote");
        }
        if (inWord) {
            words.add(current.toString());
        }
        return words;
    }

    private static void assertBalancedQuotes(String script) {
        char quote = 0;
        for (int i = 0; i < script.length(); i++) {
            char c = script.charAt(i);
            if (quote == '\'') {
                if (c == '\'') {
                    quote = 0;
                }
            } else if (quote == '"') {
                if (c == '\\' && i + 1 < script.length()) {
                    i++;
                } else if (c == '"') {
                    quote = 0;
                }
            } else if (c == '\'' || c == '"') {
                quote = c;
            }
        }
        assertThat(quote).as("quotes must be balanced in inner script: %s", script).isEqualTo((char) 0);
    }

    private static ExecutionReport exitReport(int exitCode) {
        return new ExecutionReport(ExecutionOutcome.exited(exitCode, List.of()), timeline());
    }

    private static ExecutionOutcome customExitOutcome(ExitStatus status) {
        return new ExecutionOutcome(
            ExecutionReason.EXIT, RemoteState.EXITED, status, SignalDelivery.NOT_SENT, CleanupState.COMPLETE,
            Reconciliation.NOT_REQUIRED, OutputState.COMPLETE, CaptureState.OK, new TimeoutMs.None(),
            new StreamCapture.NotCaptured(), new StreamCapture.NotCaptured(),
            new ExecutionFailure.Unclassified(), ResultFlag.FAILED, List.of(), new CompletionEvidence.NoEvidence()
        );
    }

    private static ExecutionTimeline timeline() {
        return ExecutionTimeline.empty();
    }

    private static DesktopRuntimeSettings testSettings(Path tmpDir) {
        return new DesktopRuntimeSettings(
            Duration.ofMinutes(15), Duration.ofMinutes(2), Duration.ofSeconds(5),
            Duration.ofSeconds(5), Duration.ofSeconds(2), 2, 1, 4_194_304, true, tmpDir
        );
    }

    private ResolvedTarget resolvedTarget(String id, DesktopSettings desktop) {
        Target target = new Target(
            new TargetId(id), TargetDisplayName.of(id),
            new ProfileAlias("read"), new ProfileAlias("write"), new ProfileAlias("rev1"),
            Toggle.ON, TargetOs.LINUX, WindowsRuntime.none(), Setting.given(PosixPythonExecutable.DEFAULT),
            new CapacityOverride.Inherited(), new CapacityOverride.Inherited(), desktop
        );
        ConnectionProfile read = new ConnectionProfile(
            "127.0.0.1", 22, "ops",
            Setting.given("SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"),
            Setting.unset(), AuthMethod.KEY, Setting.given("key-ref"),
            Setting.given("/home/ops"), AccessMode.READ_ONLY, TtyMode.NO_TTY
        );
        ConnectionProfile write = new ConnectionProfile(
            "127.0.0.1", 22, "ops",
            Setting.given("SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"),
            Setting.unset(), AuthMethod.KEY, Setting.given("key-ref"),
            Setting.given("/home/ops"), AccessMode.READ_WRITE, TtyMode.NO_TTY
        );
        return ResolvedTarget.of(target, read, write, digester);
    }
}
