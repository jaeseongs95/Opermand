package io.github.jaeseongs95.opermand.ssh.exec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.app.remote.CommandKind;
import io.github.jaeseongs95.opermand.app.remote.ExecReply;
import io.github.jaeseongs95.opermand.app.remote.ExecutionControl;
import io.github.jaeseongs95.opermand.app.remote.ExecutionLimits;
import io.github.jaeseongs95.opermand.app.remote.PreparedCommand;
import io.github.jaeseongs95.opermand.app.remote.RemoteExecution;
import io.github.jaeseongs95.opermand.app.remote.RemoteStopPolicy;
import io.github.jaeseongs95.opermand.app.remote.RemoteTarget;
import io.github.jaeseongs95.opermand.app.remote.SinkResult;
import io.github.jaeseongs95.opermand.app.remote.StdinBytes;
import io.github.jaeseongs95.opermand.domain.error.ExecutionErrorCode;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.CaptureState;
import io.github.jaeseongs95.opermand.domain.operation.CleanupState;
import io.github.jaeseongs95.opermand.domain.operation.CompletionEvidence;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionOutcome;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionReason;
import io.github.jaeseongs95.opermand.domain.operation.ExitStatus;
import io.github.jaeseongs95.opermand.domain.operation.OutputState;
import io.github.jaeseongs95.opermand.domain.operation.Reconciliation;
import io.github.jaeseongs95.opermand.domain.operation.ResultFlag;
import io.github.jaeseongs95.opermand.domain.operation.SignalDelivery;
import io.github.jaeseongs95.opermand.domain.operation.StreamCapture;
import io.github.jaeseongs95.opermand.domain.operation.Truncation;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.ssh.session.TestChannelLeases;
import io.github.jaeseongs95.opermand.ssh.testkit.AdapterFixture;
import io.github.jaeseongs95.opermand.ssh.testkit.EmbeddedSshServer;
import io.github.jaeseongs95.opermand.ssh.testkit.ScriptedCommand;
import io.github.jaeseongs95.opermand.ssh.testkit.SshTestClient;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Delayed;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import org.apache.sshd.client.channel.ChannelExec;
import org.apache.sshd.client.channel.ClientChannelEvent;
import org.apache.sshd.client.future.DefaultOpenFuture;
import org.apache.sshd.client.future.OpenFuture;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.channel.Channel;
import org.apache.sshd.common.channel.ChannelListener;
import org.apache.sshd.common.channel.exception.SshChannelOpenException;
import org.apache.sshd.common.future.DefaultCloseFuture;
import org.apache.sshd.common.session.ConnectionService;
import org.apache.sshd.core.CoreModuleProperties;
import org.apache.sshd.server.Environment;
import org.apache.sshd.server.ExitCallback;
import org.apache.sshd.server.Signal;
import org.apache.sshd.server.channel.ChannelSession;
import org.apache.sshd.server.command.Command;
import org.apache.sshd.server.command.CommandFactory;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.core.task.TaskExecutor;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.Trigger;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.util.unit.DataSize;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
@Timeout(60)
class ExecBoundaryTest {

    private static final RemoteTarget TARGET = new RemoteTarget(
        new TargetId("exec-host"), TargetRevision.of("a".repeat(64)), new ProfileAlias("main"), AccessMode.READ_WRITE);
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-01T12:00:00Z"), ZoneOffset.UTC);

    // ---- SupervisedExecChannel ----

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4177")
    @Test
    @DisplayName("SupervisedExecChannel configures PTY when requested and normalizes exit signals")
    void supervisedExecChannelPtyAndExitSignals() throws Exception {
        SupervisedExecChannel.Events noop = new SupervisedExecChannel.Events() {
            @Override public void channelConfirmed() {}
            @Override public void requestWritten() {}
            @Override public void replyReceived(boolean accepted) {}
            @Override public void outputArrived() {}
        };
        try (SupervisedExecChannel pty = new SupervisedExecChannel("echo hi", noop, true)) {
            assertThat(pty.isUsePty()).isTrue();
            assertThat(pty.getPtyType()).isEqualTo("xterm-256color");
            assertThat(pty.getPtyColumns()).isEqualTo(200);
            assertThat(pty.getPtyLines()).isEqualTo(50);

            assertThat(pty.exit()).isInstanceOf(ExitStatus.NoExit.class);

            assertThat(SupervisedExecChannel.parseExit(null, "SIGKILL")).isEqualTo(new ExitStatus.Signaled("KILL"));
            assertThat(SupervisedExecChannel.parseExit(null, "invalid-signal!")).isEqualTo(new ExitStatus.Signaled("UNKNOWN"));

            pty.markRequestStarted();
            assertThat(pty.abandonIfNotSent()).isFalse();
        }
    }

    // ---- ExecOutcomes ----

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4178")
    @Test
    @DisplayName("ExecOutcomes covers every Facts combination for stop reasons, cleanup, truncation, and capture failure")
    void execOutcomesCoversAllFactsBranches() {
        ExecOutcomes outcomes = new ExecOutcomes();
        StreamCapture ok = new StreamCapture.Captured(10, 10, 0, Truncation.COMPLETE);
        StreamCapture trunc = new StreamCapture.Captured(10, 5, 5, Truncation.TRUNCATED);
        StreamCapture notCap = new StreamCapture.NotCaptured();

        assertThat(outcomes.notDispatched(ExecutionReason.CANCEL).reason()).isEqualTo(ExecutionReason.CANCEL);
        assertThat(outcomes.notDispatched(ExecutionReason.DEADLINE).texts()).anyMatch(m -> m.contains("time limit"));

        ExecutionOutcome inputLost = outcomes.afterDispatch(new ExecOutcomes.Facts(
            new ExitStatus.NoExit(), StopReason.INPUT_FAILED, true, false, true,
            SignalDelivery.NOT_SENT, notCap, trunc, false, Duration.ofSeconds(5), true, false));
        assertThat(inputLost.reason()).isEqualTo(ExecutionReason.TRANSPORT_LOST);
        assertThat(inputLost.cleanup()).isEqualTo(CleanupState.COMPLETE);
        assertThat(inputLost.outputState()).isEqualTo(OutputState.PARTIAL);
        assertThat(inputLost.texts()).anyMatch(m -> m.contains("cut at the limit"))
            .anyMatch(m -> m.contains("not read to its end"));

        ExecutionOutcome inputExited = outcomes.afterDispatch(new ExecOutcomes.Facts(
            new ExitStatus.Exited(0), StopReason.INPUT_FAILED, true, true, false,
            SignalDelivery.REQUESTED, ok, ok, false, Duration.ofSeconds(5), true, false));
        assertThat(inputExited.reason()).isEqualTo(ExecutionReason.INPUT_FAILED);
        assertThat(inputExited.failed()).isEqualTo(ResultFlag.FAILED);
        assertThat(inputExited.evidence()).isEqualTo(new CompletionEvidence.CommandExited(0));

        ExecutionOutcome inputLive = outcomes.afterDispatch(new ExecOutcomes.Facts(
            new ExitStatus.NoExit(), StopReason.INPUT_FAILED, false, false, false,
            SignalDelivery.UNSUPPORTED, ok, ok, true, Duration.ofSeconds(5), false, false));
        assertThat(inputLive.reason()).isEqualTo(ExecutionReason.INPUT_FAILED);
        assertThat(inputLive.capture()).isEqualTo(CaptureState.FAILED);
        assertThat(inputLive.cleanup()).isEqualTo(CleanupState.INCOMPLETE);
        assertThat(inputLive.reconciliation()).isEqualTo(Reconciliation.REQUIRED);

        ExecutionOutcome treeKilled = outcomes.afterDispatch(new ExecOutcomes.Facts(
            new ExitStatus.NoExit(), StopReason.CANCEL, true, false, false,
            SignalDelivery.REQUESTED, ok, ok, false, Duration.ofSeconds(5), false, true));
        assertThat(treeKilled.cleanup()).isEqualTo(CleanupState.COMPLETE);
        assertThat(treeKilled.texts()).anyMatch(m -> m.contains("process tree cleanup"));

        ExecutionOutcome exitedWithCapFail = outcomes.afterDispatch(new ExecOutcomes.Facts(
            new ExitStatus.Exited(0), StopReason.NONE, true, false, false,
            SignalDelivery.NOT_SENT, ok, ok, true, Duration.ofSeconds(5), false, true));
        assertThat(exitedWithCapFail.failed()).isEqualTo(ResultFlag.FAILED);
        assertThat(exitedWithCapFail.outputState()).isEqualTo(OutputState.PARTIAL);
        assertThat(exitedWithCapFail.texts()).noneMatch(m -> m.contains("process tree cleanup"));

        ExecutionOutcome signaled = outcomes.afterDispatch(new ExecOutcomes.Facts(
            new ExitStatus.Signaled("TERM"), StopReason.NONE, true, true, false,
            SignalDelivery.REQUESTED, ok, ok, false, Duration.ofSeconds(5), false, false));
        assertThat(signaled.reason()).isEqualTo(ExecutionReason.EXIT);
        assertThat(signaled.failed()).isEqualTo(ResultFlag.FAILED);
        assertThat(signaled.evidence()).isInstanceOf(CompletionEvidence.NoEvidence.class);
        assertThat(signaled.outputState()).isEqualTo(OutputState.COMPLETE);

        ExecOutcomes.Facts legacyFacts = new ExecOutcomes.Facts(
            new ExitStatus.Exited(1), StopReason.DEADLINE, true, true, false,
            SignalDelivery.NOT_SENT, trunc, ok, false, Duration.ofSeconds(2), false);
        ExecutionOutcome deadlineOut = outcomes.afterDispatch(legacyFacts);
        assertThat(deadlineOut.reason()).isEqualTo(ExecutionReason.DEADLINE);
        assertThat(deadlineOut.timeout()).isNotNull();
    }

    // ---- ExecSupervisor unit boundary tests ----

    private record RecordingScheduler(List<Runnable> actions) implements TaskScheduler {
        @Override
        public @NonNull ScheduledFuture<?> schedule(@NonNull Runnable task, @NonNull Instant startTime) {
            actions.add(task);
            return (ScheduledFuture<?>) Proxy.newProxyInstance(
                ScheduledFuture.class.getClassLoader(),
                new Class<?>[] {ScheduledFuture.class},
                (p, m, a) -> switch (m.getName()) {
                    case "cancel" -> true;
                    case "isCancelled", "isDone" -> false;
                    case "equals" -> p == a[0];
                    case "hashCode" -> System.identityHashCode(p);
                    case "toString" -> "stub-future";
                    default -> null;
                });
        }

        @Override public @Nullable ScheduledFuture<?> schedule(@NonNull Runnable t, @NonNull Trigger tr) { throw new UnsupportedOperationException(); }
        @Override public @NonNull ScheduledFuture<?> scheduleAtFixedRate(@NonNull Runnable t, @NonNull Instant s, @NonNull Duration p) { throw new UnsupportedOperationException(); }
        @Override public @NonNull ScheduledFuture<?> scheduleAtFixedRate(@NonNull Runnable t, @NonNull Duration p) { throw new UnsupportedOperationException(); }
        @Override public @NonNull ScheduledFuture<?> scheduleWithFixedDelay(@NonNull Runnable t, @NonNull Instant s, @NonNull Duration d) { throw new UnsupportedOperationException(); }
        @Override public @NonNull ScheduledFuture<?> scheduleWithFixedDelay(@NonNull Runnable t, @NonNull Duration d) { throw new UnsupportedOperationException(); }
    }

    private static ClientSession stubClientSession(boolean open, ConnectionService connService, ChannelExec cleanupChannel, IOException cleanupError) {
        return (ClientSession) Proxy.newProxyInstance(
            ClientSession.class.getClassLoader(),
            new Class<?>[] {ClientSession.class},
            (p, m, a) -> switch (m.getName()) {
                case "isOpen" -> open;
                case "getService" -> connService;
                case "getProperties" -> Map.of();
                case "createExecChannel" -> {
                    if (cleanupError != null) {
                        throw cleanupError;
                    }
                    yield cleanupChannel;
                }
                case "close" -> new DefaultCloseFuture("stub", new Object());
                case "equals" -> p == a[0];
                case "hashCode" -> System.identityHashCode(p);
                case "toString" -> "stub-client-session";
                default -> null;
            });
    }

    private static ConnectionService failingConnectionService(Throwable toThrow) {
        return (ConnectionService) Proxy.newProxyInstance(
            ConnectionService.class.getClassLoader(),
            new Class<?>[] {ConnectionService.class},
            (p, m, a) -> switch (m.getName()) {
                case "registerChannel" -> throw toThrow;
                case "equals" -> p == a[0];
                case "hashCode" -> System.identityHashCode(p);
                case "toString" -> "stub-failing-conn-service";
                default -> null;
            });
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4179")
    @Test
    @DisplayName("ExecSupervisor reports channelOpenFailed and marks session lost when registerChannel throws")
    void execSupervisorRegisterChannelFailure() {
        ClientSession session = stubClientSession(false, failingConnectionService(new IOException("closed")), null, null);
        TestChannelLeases.Handle handle = TestChannelLeases.create(session, false, 3, FIXED_CLOCK);
        RemoteExecution req = new RemoteExecution(
            TARGET,
            new PreparedCommand("echo hi", StdinBytes.none(), CommandKind.COMMAND),
            new ExecutionLimits(Duration.ofSeconds(5), Duration.ofMillis(100), DataSize.ofKilobytes(64)),
            ExecReply.AWAITED);
        ExecSupervisor sup = new ExecSupervisor(
            req, _ -> new SinkResult.Accepted(), new ExecutionControl(new CancelSource(), () -> { }),
            handle.lease(), new TimelineRecorder(FIXED_CLOCK), new RecordingScheduler(new ArrayList<>()),
            Runnable::run, FIXED_CLOCK, new ChannelSignals(), AdapterFixture.defaultSettings(), new ExecOutcomes());

        ExecutionOutcome outcome = sup.run();
        assertThat(outcome.reason()).isEqualTo(ExecutionReason.CHANNEL_OPEN_FAILED);
        assertThat(outcome.failure().code()).isEqualTo(ExecutionErrorCode.SSH_CHANNEL_OPEN_FAILED);
        assertThat(handle.retired()).isTrue();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4180")
    @Test
    @DisplayName("ExecSupervisor handles openFailed rejection, dead-session loss, post-write open failure, reply timeout, and rejected executor")
    void execSupervisorInternalLifecycleAndErrorPaths() {
        ConnectionService conn = (ConnectionService) Proxy.newProxyInstance(
            ConnectionService.class.getClassLoader(),
            new Class<?>[] {ConnectionService.class},
            (p, m, a) -> switch (m.getName()) {
                case "registerChannel" -> 1;
                case "equals" -> p == a[0];
                case "hashCode" -> System.identityHashCode(p);
                case "toString" -> "stub-conn-service";
                default -> null;
            });

        // 1. openFailed with wrapped SshChannelOpenException -> openRejected + CHANNEL_OPEN_FAILED
        ClientSession liveSession = stubClientSession(true, conn, null, null);
        TestChannelLeases.Handle h1 = TestChannelLeases.create(liveSession, false, 1, FIXED_CLOCK);
        List<Runnable> scheduled1 = new ArrayList<>();
        ExecSupervisor sup1 = new ExecSupervisor(
            new RemoteExecution(TARGET, new PreparedCommand("echo 1", StdinBytes.none(), CommandKind.COMMAND),
                new ExecutionLimits(Duration.ofSeconds(5), Duration.ofMillis(100), DataSize.ofKilobytes(64)), ExecReply.AWAITED),
            _ -> new SinkResult.Accepted(), new ExecutionControl(new CancelSource(), () -> { }),
            h1.lease(), new TimelineRecorder(FIXED_CLOCK), new RecordingScheduler(scheduled1), Runnable::run, FIXED_CLOCK,
            new ChannelSignals(), AdapterFixture.defaultSettings(), new ExecOutcomes());

        sup1.openFailed(new IOException("wrapped", new SshChannelOpenException(1, 2, "refused")));
        // Closing lease after 1 rejection with limit 1 retires the pooled session
        h1.lease().close();
        assertThat(h1.retired()).isTrue();
        // Calling openFailed and requestWritten after DONE are no-ops
        assertThatCode(() -> sup1.openFailed(new IOException("second"))).doesNotThrowAnyException();
        assertThatCode(sup1::requestWritten).doesNotThrowAnyException();
        assertThat(scheduled1).isEmpty();
        assertThat(sup1.isProcessTreeCleanupConfirmed()).isFalse();

        // 2. openFailed on dead session with request already started -> sessionLost + settleNow()
        ClientSession deadSession = stubClientSession(false, conn, null, null);
        TestChannelLeases.Handle h2 = TestChannelLeases.create(deadSession, false, 3, FIXED_CLOCK);
        ExecSupervisor sup2 = new ExecSupervisor(
            new RemoteExecution(TARGET, new PreparedCommand("echo 2", StdinBytes.none(), CommandKind.COMMAND),
                new ExecutionLimits(Duration.ofSeconds(5), Duration.ofMillis(100), DataSize.ofKilobytes(64)), ExecReply.NOT_AWAITED),
            _ -> new SinkResult.Accepted(), new ExecutionControl(new CancelSource(), () -> { }),
            h2.lease(), new TimelineRecorder(FIXED_CLOCK), new RecordingScheduler(new ArrayList<>()), Runnable::run, FIXED_CLOCK,
            new ChannelSignals(), AdapterFixture.defaultSettings(), new ExecOutcomes());
        sup2.supervisedChannel().markRequestStarted();
        sup2.openFailed(new IOException("transport dropped"));
        assertThat(h2.retired()).isTrue();

        // 3. requestWritten with rejecting executor + ProcessTreeKill + replyTimedOut + signalLater + forceClose + settleIfRunning
        List<Runnable> scheduled = new CopyOnWriteArrayList<>();
        TaskExecutor rejecting = _ -> {
            throw new RejectedExecutionException("full");
        };
        RemoteExecution treeReq = new RemoteExecution(
            TARGET,
            new PreparedCommand("sleep 10", new StdinBytes("abc".getBytes(StandardCharsets.UTF_8)), CommandKind.COMMAND),
            new ExecutionLimits(Duration.ofSeconds(5), Duration.ofMillis(90), DataSize.ofKilobytes(64)),
            ExecReply.AWAITED,
            new RemoteStopPolicy.ProcessTreeKill(new PreparedCommand("kill-tree", StdinBytes.none(), CommandKind.COMMAND)));
        TestChannelLeases.Handle h3 = TestChannelLeases.create(liveSession, false, 3, FIXED_CLOCK);
        ExecSupervisor sup3 = new ExecSupervisor(
            treeReq, _ -> new SinkResult.Accepted(), new ExecutionControl(new CancelSource(), () -> { }),
            h3.lease(), new TimelineRecorder(FIXED_CLOCK), new RecordingScheduler(scheduled), rejecting, FIXED_CLOCK,
            new ChannelSignals(), AdapterFixture.defaultSettings(), new ExecOutcomes());
        sup3.requestWritten();
        for (Runnable r : new ArrayList<>(scheduled)) {
            r.run();
        }
        sup3.replyTimedOut();
        sup3.forceClose();
        sup3.signalLater(ChannelSignals.KILL);
        sup3.settleIfRunning();
        assertThat(sup3.isProcessTreeCleanupConfirmed()).isFalse();
        assertThat(sup3.supervisedChannel().isClosed()).isTrue();
        assertThat(sup3.isSettled()).isTrue();

        assertThatCode(() -> sup3.closeQuietly(null)).doesNotThrowAnyException();
        AtomicBoolean closeAttempted = new AtomicBoolean();
        assertThatCode(() -> sup3.closeQuietly(() -> {
            closeAttempted.set(true);
            throw new IOException("pipe closed");
        })).doesNotThrowAnyException();
        assertThat(closeAttempted.get()).isTrue();

        // 4. requestStop before requestWritten with DEADLINE and CANCEL -> notDispatched
        TestChannelLeases.Handle h4 = TestChannelLeases.create(liveSession, false, 3, FIXED_CLOCK);
        ExecSupervisor sup4 = new ExecSupervisor(
            new RemoteExecution(TARGET, new PreparedCommand("echo 4", StdinBytes.none(), CommandKind.COMMAND),
                new ExecutionLimits(Duration.ofSeconds(5), Duration.ofMillis(90), DataSize.ofKilobytes(64)), ExecReply.NOT_AWAITED),
            _ -> new SinkResult.Accepted(), new ExecutionControl(new CancelSource(), () -> { }),
            h4.lease(), new TimelineRecorder(FIXED_CLOCK), new RecordingScheduler(new ArrayList<>()), Runnable::run, FIXED_CLOCK,
            new ChannelSignals(), AdapterFixture.defaultSettings(), new ExecOutcomes());
        sup4.requestStop(StopReason.DEADLINE);
        sup4.requestStop(StopReason.CANCEL);
        // Second settle() call after DONE is a no-op
        sup4.settle(ExecutionOutcome.exited(0, List.of()));
        // Calling beginStopProcedure and scheduleClosing twice exercises idempotency guards
        assertThat(sup4.beginStopProcedure()).isTrue();
        assertThat(sup4.beginStopProcedure()).isFalse();
        sup4.scheduleClosing(Duration.ofMillis(50));
        assertThat(sup4.notDispatchedReason(StopReason.CANCEL)).isEqualTo(ExecutionReason.CANCEL);
        assertThatThrownBy(() -> sup4.notDispatchedReason(StopReason.INPUT_FAILED))
            .isInstanceOf(IllegalStateException.class);

        // 4b. ProcessTreeKill restores interrupt flag on InterruptedIOException, but not on SocketTimeoutException
        ClientSession interruptedCleanupSession = stubClientSession(true, conn, null, new java.io.InterruptedIOException("cleanup interrupted"));
        TestChannelLeases.Handle hInt = TestChannelLeases.create(interruptedCleanupSession, false, 3, FIXED_CLOCK);
        ExecSupervisor supInt = new ExecSupervisor(
            treeReq, _ -> new SinkResult.Accepted(), new ExecutionControl(new CancelSource(), () -> { }),
            hInt.lease(), new TimelineRecorder(FIXED_CLOCK), new RecordingScheduler(new ArrayList<>()), Runnable::run, FIXED_CLOCK,
            new ChannelSignals(), AdapterFixture.defaultSettings(), new ExecOutcomes());
        try {
            supInt.requestWritten();
            supInt.requestStop(StopReason.CANCEL);
            assertThat(Thread.interrupted()).as("InterruptedIOException must restore interrupt flag").isTrue();
            assertThat(supInt.isProcessTreeCleanupConfirmed()).isFalse();
        } finally {
            Thread.interrupted();
        }

        ClientSession timeoutCleanupSession = stubClientSession(true, conn, null, new java.net.SocketTimeoutException("cleanup timeout"));
        TestChannelLeases.Handle hTimeout = TestChannelLeases.create(timeoutCleanupSession, false, 3, FIXED_CLOCK);
        ExecSupervisor supTimeout = new ExecSupervisor(
            treeReq, _ -> new SinkResult.Accepted(), new ExecutionControl(new CancelSource(), () -> { }),
            hTimeout.lease(), new TimelineRecorder(FIXED_CLOCK), new RecordingScheduler(new ArrayList<>()), Runnable::run, FIXED_CLOCK,
            new ChannelSignals(), AdapterFixture.defaultSettings(), new ExecOutcomes());
        try {
            supTimeout.requestWritten();
            supTimeout.requestStop(StopReason.CANCEL);
            assertThat(Thread.interrupted()).as("SocketTimeoutException must not set interrupt flag").isFalse();
            assertThat(supTimeout.isProcessTreeCleanupConfirmed()).isFalse();
        } finally {
            Thread.interrupted();
        }

        // 5. run() with pre-canceled control settles before channel.open()
        CancelSource preCancel = new CancelSource();
        preCancel.cancel();
        ConnectionService okReg = (ConnectionService) Proxy.newProxyInstance(
            ConnectionService.class.getClassLoader(),
            new Class<?>[] {ConnectionService.class},
            (p, m, a) -> switch (m.getName()) {
                case "registerChannel" -> 1L;
                case "getSession" -> liveSession;
                case "equals" -> p == a[0];
                case "hashCode" -> System.identityHashCode(p);
                case "toString" -> "stub-ok-reg-service";
                default -> null;
            });
        ClientSession preCancelSess = stubClientSession(true, okReg, null, null);
        ExecSupervisor supPreCancel = new ExecSupervisor(
            new RemoteExecution(TARGET, new PreparedCommand("echo 5", StdinBytes.none(), CommandKind.COMMAND),
                new ExecutionLimits(Duration.ofSeconds(5), Duration.ofMillis(50), DataSize.ofKilobytes(64)), ExecReply.NOT_AWAITED),
            _ -> new SinkResult.Accepted(), new ExecutionControl(preCancel, () -> { }),
            TestChannelLeases.create(preCancelSess, false, 3, FIXED_CLOCK).lease(), new TimelineRecorder(FIXED_CLOCK),
            new RecordingScheduler(new ArrayList<>()), Runnable::run, FIXED_CLOCK,
            new ChannelSignals(), AdapterFixture.defaultSettings(), new ExecOutcomes());
        assertThat(supPreCancel.run().reason()).isEqualTo(ExecutionReason.CANCEL);

        // 6. replyTimedOut when replyAnswered == true in RUNNING phase is a no-op
        List<Runnable> repliedScheduled = new ArrayList<>();
        ExecSupervisor supReplied = new ExecSupervisor(
            new RemoteExecution(TARGET, new PreparedCommand("echo 6", StdinBytes.none(), CommandKind.COMMAND),
                new ExecutionLimits(Duration.ofSeconds(5), Duration.ofMillis(50), DataSize.ofKilobytes(64)), ExecReply.AWAITED),
            _ -> new SinkResult.Accepted(), new ExecutionControl(new CancelSource(), () -> { }),
            TestChannelLeases.create(liveSession, false, 3, FIXED_CLOCK).lease(), new TimelineRecorder(FIXED_CLOCK),
            new RecordingScheduler(repliedScheduled), _ -> { }, FIXED_CLOCK,
            new ChannelSignals(), AdapterFixture.defaultSettings(), new ExecOutcomes());
        supReplied.requestWritten();
        int timersBeforeTimeout = repliedScheduled.size();
        supReplied.replyReceived(true);
        assertThatCode(supReplied::replyTimedOut).doesNotThrowAnyException();
        assertThat(repliedScheduled).as("replyTimedOut after replyReceived must not start stop timers").hasSize(timersBeforeTimeout);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4181")
    @Test
    @DisplayName("ExecSupervisor runProcessTreeKill records confirmation for exit 0/3 and handles non-zero/IO errors")
    void execSupervisorProcessTreeKillVariants() {
        for (Integer code : new Integer[] {0, 3, 1, null}) {
            ChannelExec stubExec = new ChannelExec("cleanup", StandardCharsets.UTF_8, null, Map.of()) {
                @Override
                public OpenFuture open() {
                    DefaultOpenFuture f = new DefaultOpenFuture("open", new Object());
                    f.setOpened();
                    return f;
                }

                @Override
                public Set<ClientChannelEvent> waitFor(Collection<ClientChannelEvent> mask, long timeout) {
                    return EnumSet.of(ClientChannelEvent.CLOSED);
                }

                @Override
                public Integer getExitStatus() {
                    return code;
                }

                @Override
                public void close() {
                }
            };
            ClientSession sess = stubClientSession(true, failingConnectionService(new IOException()), stubExec, null);
            PreparedCommand cleanupCmd = new PreparedCommand("taskkill", StdinBytes.none(), CommandKind.COMMAND);
            RemoteExecution req = new RemoteExecution(TARGET, new PreparedCommand("cmd", StdinBytes.none(), CommandKind.COMMAND),
                new ExecutionLimits(Duration.ofSeconds(5), Duration.ofMillis(50), DataSize.ofKilobytes(64)),
                ExecReply.NOT_AWAITED, new RemoteStopPolicy.ProcessTreeKill(cleanupCmd));
            ExecSupervisor sup = new ExecSupervisor(req, _ -> new SinkResult.Accepted(), new ExecutionControl(new CancelSource(), () -> { }),
                TestChannelLeases.create(sess, false, 3, FIXED_CLOCK).lease(), new TimelineRecorder(FIXED_CLOCK),
                new RecordingScheduler(new ArrayList<>()), Runnable::run, FIXED_CLOCK,
                new ChannelSignals(), AdapterFixture.defaultSettings(), new ExecOutcomes());
            sup.runProcessTreeKill(cleanupCmd);

            boolean expected = code != null && (code == 0 || code == 3);
            assertThat(sup.isProcessTreeCleanupConfirmed()).as("exit code " + code).isEqualTo(expected);
        }

        ClientSession failingSess = stubClientSession(true, failingConnectionService(new IOException()), null, new IOException("no channel"));
        PreparedCommand cleanupCmd = new PreparedCommand("taskkill", StdinBytes.none(), CommandKind.COMMAND);
        RemoteExecution req = new RemoteExecution(TARGET, new PreparedCommand("cmd", StdinBytes.none(), CommandKind.COMMAND),
            new ExecutionLimits(Duration.ofSeconds(5), Duration.ofMillis(50), DataSize.ofKilobytes(64)),
            ExecReply.NOT_AWAITED, new RemoteStopPolicy.ProcessTreeKill(cleanupCmd));
        ExecSupervisor sup = new ExecSupervisor(req, _ -> new SinkResult.Accepted(), new ExecutionControl(new CancelSource(), () -> { }),
            TestChannelLeases.create(failingSess, false, 3, FIXED_CLOCK).lease(), new TimelineRecorder(FIXED_CLOCK),
            new RecordingScheduler(new ArrayList<>()), Runnable::run, FIXED_CLOCK,
            new ChannelSignals(), AdapterFixture.defaultSettings(), new ExecOutcomes());
        sup.runProcessTreeKill(cleanupCmd);
        assertThat(sup.isProcessTreeCleanupConfirmed()).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4182")
    @Test
    @DisplayName("ProcessTreeKill normal exit settles immediately without waiting stopGrace, respects single-permit sessions, and cancels post-settle timers")
    void processTreeKillNormalExitDoesNotWaitStopGraceAndRespectsPermits() throws Exception {
        try (EmbeddedSshServer server = EmbeddedSshServer.builder()
            .password("u", "p").script("echo quick", ScriptedCommand.exits(0, "", "")).start();
             AdapterFixture adapter = AdapterFixture.start(AdapterFixture.defaultSettings())) {
            adapter.profiles().put("target", AdapterFixture.profileFor(server, "u"));
            adapter.credentials().password("target", "p");

            RemoteTarget target = new RemoteTarget(TARGET.id(), TARGET.revision(), new ProfileAlias("target"), AccessMode.READ_WRITE);
            RemoteExecution exec = new RemoteExecution(
                target,
                new PreparedCommand("echo quick", StdinBytes.none(), CommandKind.COMMAND),
                new ExecutionLimits(Duration.ofSeconds(10), Duration.ofSeconds(10), DataSize.ofKilobytes(64)),
                ExecReply.AWAITED,
                new RemoteStopPolicy.ProcessTreeKill(new PreparedCommand("taskkill", StdinBytes.none(), CommandKind.COMMAND)));

            long startNanos = System.nanoTime();
            var report = adapter.executor().run(exec, _ -> new SinkResult.Accepted(), new ExecutionControl(new CancelSource(), () -> { }));
            Duration elapsed = Duration.ofNanos(System.nanoTime() - startNanos);

            assertThat(report.outcome().reason()).isEqualTo(ExecutionReason.EXIT);
            assertThat(report.outcome().exit()).isEqualTo(new ExitStatus.Exited(0));
            assertThat(elapsed).as("normal ProcessTreeKill execution must not stall for 10s stopGrace").isLessThan(Duration.ofSeconds(3));
        }

        // Single-permit session with open main channel skips cleanup channel rather than violating permits
        ConnectionService conn = (ConnectionService) Proxy.newProxyInstance(
            ConnectionService.class.getClassLoader(),
            new Class<?>[] {ConnectionService.class},
            (p, m, a) -> switch (m.getName()) {
                case "equals" -> p == a[0];
                case "hashCode" -> System.identityHashCode(p);
                case "toString" -> "stub-single-permit-conn";
                default -> 1;
            });
        AtomicBoolean cleanupOpened = new AtomicBoolean();
        ChannelExec confirmingCleanup = new ChannelExec("cleanup", StandardCharsets.UTF_8, null, Map.of()) {
            @Override
            public OpenFuture open() {
                DefaultOpenFuture f = new DefaultOpenFuture("open", new Object());
                f.setOpened();
                return f;
            }

            @Override
            public Set<ClientChannelEvent> waitFor(Collection<ClientChannelEvent> mask, long timeout) {
                return EnumSet.of(ClientChannelEvent.CLOSED);
            }

            @Override
            public Integer getExitStatus() {
                return 0;
            }

            @Override
            public void close() {
            }
        };
        ClientSession singlePermitSess = (ClientSession) Proxy.newProxyInstance(
            ClientSession.class.getClassLoader(),
            new Class<?>[] {ClientSession.class},
            (p, m, a) -> switch (m.getName()) {
                case "isOpen" -> true;
                case "getService" -> conn;
                case "getProperties" -> Map.of();
                case "createExecChannel" -> {
                    cleanupOpened.set(true);
                    yield confirmingCleanup;
                }
                case "close" -> new DefaultCloseFuture("stub", new Object());
                case "equals" -> p == a[0];
                case "hashCode" -> System.identityHashCode(p);
                case "toString" -> "stub-single-permit-session";
                default -> null;
            });
        TestChannelLeases.Handle singleHandle = TestChannelLeases.create(singlePermitSess, false, 1, 1, FIXED_CLOCK);
        PreparedCommand cleanupCmd = new PreparedCommand("taskkill", StdinBytes.none(), CommandKind.COMMAND);
        RemoteExecution singleReq = new RemoteExecution(TARGET, new PreparedCommand("cmd", StdinBytes.none(), CommandKind.COMMAND),
            new ExecutionLimits(Duration.ofSeconds(5), Duration.ofMillis(20), DataSize.ofKilobytes(64)),
            ExecReply.NOT_AWAITED, new RemoteStopPolicy.ProcessTreeKill(cleanupCmd));
        var trackExec = Executors.newVirtualThreadPerTaskExecutor();
        try {
            ExecSupervisor singleSup = new ExecSupervisor(singleReq, _ -> new SinkResult.Accepted(), new ExecutionControl(new CancelSource(), () -> { }),
                singleHandle.lease(), new TimelineRecorder(FIXED_CLOCK), new RecordingScheduler(new ArrayList<>()), trackExec::execute, FIXED_CLOCK,
                new ChannelSignals(), AdapterFixture.defaultSettings(), new ExecOutcomes());
            CoreModuleProperties.CHANNEL_CLOSE_TIMEOUT.set(singleSup.supervisedChannel(), Duration.ofMillis(40));
            singleSup.runProcessTreeKill(cleanupCmd);
            assertThat(cleanupOpened.get()).isFalse();
            assertThat(singleSup.isProcessTreeCleanupConfirmed()).isFalse();

            // Single-permit session whose main channel is already closed proceeds with cleanup and confirms exit 0
            TestChannelLeases.Handle closedMainHandle = TestChannelLeases.create(singlePermitSess, false, 1, 1, FIXED_CLOCK);
            ExecSupervisor closedMainSup = new ExecSupervisor(singleReq, _ -> new SinkResult.Accepted(), new ExecutionControl(new CancelSource(), () -> { }),
                closedMainHandle.lease(), new TimelineRecorder(FIXED_CLOCK), new RecordingScheduler(new ArrayList<>()), trackExec::execute, FIXED_CLOCK,
                new ChannelSignals(), AdapterFixture.defaultSettings(), new ExecOutcomes());
            closedMainSup.supervisedChannel().close(true).await(Duration.ofSeconds(5));
            closedMainSup.runProcessTreeKill(cleanupCmd);
            assertThat(cleanupOpened.get()).isTrue();
            assertThat(closedMainSup.isProcessTreeCleanupConfirmed()).isTrue();

            // scheduleClosing after settle() cancels scheduled timers immediately
            AtomicBoolean cancelledAfterDone = new AtomicBoolean();
            TaskScheduler trackingScheduler = new TaskScheduler() {
                @Override public @NonNull ScheduledFuture<?> schedule(@NonNull Runnable task, @NonNull Instant startTime) {
                    return new RecordingFuture(() -> cancelledAfterDone.set(true));
                }
                @Override public @Nullable ScheduledFuture<?> schedule(@NonNull Runnable task, @NonNull Trigger trigger) { return null; }
                @Override public @NonNull ScheduledFuture<?> scheduleAtFixedRate(@NonNull Runnable task, @NonNull Instant startTime, @NonNull Duration period) { throw new UnsupportedOperationException(); }
                @Override public @NonNull ScheduledFuture<?> scheduleAtFixedRate(@NonNull Runnable task, @NonNull Duration period) { throw new UnsupportedOperationException(); }
                @Override public @NonNull ScheduledFuture<?> scheduleWithFixedDelay(@NonNull Runnable task, @NonNull Instant startTime, @NonNull Duration delay) { throw new UnsupportedOperationException(); }
                @Override public @NonNull ScheduledFuture<?> scheduleWithFixedDelay(@NonNull Runnable task, @NonNull Duration delay) { throw new UnsupportedOperationException(); }
            };
            ExecSupervisor doneSup = new ExecSupervisor(singleReq, _ -> new SinkResult.Accepted(), new ExecutionControl(new CancelSource(), () -> { }),
                TestChannelLeases.create(singlePermitSess, false, 3, FIXED_CLOCK).lease(), new TimelineRecorder(FIXED_CLOCK),
                trackingScheduler, Runnable::run, FIXED_CLOCK, new ChannelSignals(), AdapterFixture.defaultSettings(), new ExecOutcomes());
            doneSup.settle(ExecutionOutcome.exited(0, List.of()));
            doneSup.scheduleClosing(Duration.ofMillis(50));
            assertThat(cancelledAfterDone.get()).isTrue();
        } finally {
            trackExec.shutdownNow();
            assertThat(trackExec.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4183")
    @Test
    @DisplayName("Single-permit ProcessTreeKill waits past forceClose when main channel ignores signals and runs remote cleanup")
    void singlePermitProcessTreeKillWaitsPastForceCloseAndRunsCleanup() throws Exception {
        Duration grace = Duration.ofMillis(200);
        Duration holdPastGrace = Duration.ofMillis(450);
        CountDownLatch firstOutput = new CountDownLatch(1);
        CountDownLatch ioTasksSubmitted = new CountDownLatch(3);
        CountDownLatch preCancelTimers = new CountDownLatch(2);
        CountDownLatch killTaskStarted = new CountDownLatch(1);
        AtomicBoolean cancelRequested = new AtomicBoolean();
        AtomicInteger postCancelTimers = new AtomicInteger();
        AtomicBoolean forceCloseHeldPastGrace = new AtomicBoolean();
        AtomicReference<Thread> killThread = new AtomicReference<>();
        var virtualExec = Executors.newVirtualThreadPerTaskExecutor();
        ThreadPoolTaskScheduler delegateScheduler = new ThreadPoolTaskScheduler();
        delegateScheduler.setPoolSize(4);
        delegateScheduler.setDaemon(true);
        delegateScheduler.initialize();
        try (EmbeddedSshServer server = EmbeddedSshServer.builder()
            .password("u", "p")
            .script("hang-ignore-signals", ScriptedCommand.printsThenHangs("ready\n"))
            .script("taskkill-tree", ScriptedCommand.exits(0, "", ""))
            .start();
             SshTestClient client = SshTestClient.startAcceptingAnyHostKey();
             ClientSession session = client.open(server, "u", "p")) {
            TestChannelLeases.Handle leaseHandle = TestChannelLeases.create(session, false, 1, 1, Clock.systemUTC());
            RemoteExecution exec = new RemoteExecution(
                TARGET,
                new PreparedCommand("hang-ignore-signals", StdinBytes.none(), CommandKind.COMMAND),
                new ExecutionLimits(Duration.ofSeconds(10), grace, DataSize.ofKilobytes(64)),
                ExecReply.AWAITED,
                new RemoteStopPolicy.ProcessTreeKill(new PreparedCommand("taskkill-tree", StdinBytes.none(), CommandKind.COMMAND)));

            TaskExecutor trackingExecutor = task -> {
                if (!cancelRequested.get()) {
                    ioTasksSubmitted.countDown();
                    virtualExec.execute(task);
                    return;
                }
                virtualExec.execute(() -> {
                    if (killThread.compareAndSet(null, Thread.currentThread())) {
                        killTaskStarted.countDown();
                    }
                    task.run();
                });
            };
            TaskScheduler gatingScheduler = new TaskScheduler() {
                @Override
                public @NonNull ScheduledFuture<?> schedule(@NonNull Runnable task, @NonNull Instant startTime) {
                    if (!cancelRequested.get()) {
                        preCancelTimers.countDown();
                        return delegateScheduler.schedule(task, startTime);
                    }
                    // 3rd post-cancel timer is forceClose(grace); hold it past grace after cleanup enters awaitMainChannelClosed.
                    if (postCancelTimers.incrementAndGet() == 3) {
                        return delegateScheduler.schedule(() -> {
                            try {
                                if (killTaskStarted.await(5, TimeUnit.SECONDS)) {
                                    Thread worker = killThread.get();
                                    long pollDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                                    while (worker != null
                                            && worker.getState() != Thread.State.TIMED_WAITING
                                            && worker.getState() != Thread.State.TERMINATED
                                            && System.nanoTime() < pollDeadline) {
                                        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
                                    }
                                    long releaseAt = System.nanoTime() + holdPastGrace.toNanos();
                                    while (System.nanoTime() < releaseAt && !Thread.currentThread().isInterrupted()) {
                                        long remaining = releaseAt - System.nanoTime();
                                        if (remaining > 0) {
                                            LockSupport.parkNanos(remaining);
                                        }
                                    }
                                    forceCloseHeldPastGrace.set(true);
                                }
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                            task.run();
                        }, Instant.now());
                    }
                    return delegateScheduler.schedule(task, startTime);
                }

                @Override public @Nullable ScheduledFuture<?> schedule(@NonNull Runnable task, @NonNull Trigger trigger) { return delegateScheduler.schedule(task, trigger); }
                @Override public @NonNull ScheduledFuture<?> scheduleAtFixedRate(@NonNull Runnable task, @NonNull Instant startTime, @NonNull Duration period) { return delegateScheduler.scheduleAtFixedRate(task, startTime, period); }
                @Override public @NonNull ScheduledFuture<?> scheduleAtFixedRate(@NonNull Runnable task, @NonNull Duration period) { return delegateScheduler.scheduleAtFixedRate(task, period); }
                @Override public @NonNull ScheduledFuture<?> scheduleWithFixedDelay(@NonNull Runnable task, @NonNull Instant startTime, @NonNull Duration delay) { return delegateScheduler.scheduleWithFixedDelay(task, startTime, delay); }
                @Override public @NonNull ScheduledFuture<?> scheduleWithFixedDelay(@NonNull Runnable task, @NonNull Duration delay) { return delegateScheduler.scheduleWithFixedDelay(task, delay); }
            };

            CancelSource cancel = new CancelSource();
            ExecSupervisor sup = new ExecSupervisor(
                exec,
                _ -> {
                    firstOutput.countDown();
                    return new SinkResult.Accepted();
                },
                new ExecutionControl(cancel, () -> { }),
                leaseHandle.lease(),
                new TimelineRecorder(Clock.systemUTC()),
                gatingScheduler,
                trackingExecutor,
                Clock.systemUTC(),
                new ChannelSignals(),
                AdapterFixture.defaultSettings(),
                new ExecOutcomes());

            CompletableFuture<ExecutionOutcome> running = CompletableFuture.supplyAsync(sup::run, virtualExec);
            assertThat(firstOutput.await(10, TimeUnit.SECONDS)).as("initial output arrived").isTrue();
            assertThat(ioTasksSubmitted.await(10, TimeUnit.SECONDS)).as("main I/O tasks submitted").isTrue();
            assertThat(preCancelTimers.await(10, TimeUnit.SECONDS)).as("pre-cancel timers scheduled").isTrue();

            cancelRequested.set(true);
            cancel.cancel();

            ExecutionOutcome outcome = running.get(15, TimeUnit.SECONDS);
            assertThat(forceCloseHeldPastGrace.get()).as("forceClose was deterministically held past stopGrace").isTrue();
            assertThat(outcome.reason()).isEqualTo(ExecutionReason.CANCEL);
            assertThat(outcome.cleanup()).isEqualTo(CleanupState.COMPLETE);
            assertThat(sup.isProcessTreeCleanupConfirmed()).isTrue();
            assertThat(server.startedCommands().snapshot()).contains("hang-ignore-signals", "taskkill-tree");
        } finally {
            delegateScheduler.shutdown();
            virtualExec.shutdownNow();
            assertThat(virtualExec.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4184")
    @Test
    @DisplayName("ProcessTreeKill cancellation waits for active cleanup confirmation even after the main channel closes and output drains")
    void processTreeKillCancelWaitsForCleanupAfterMainChannelCloses() throws Exception {
        CountDownLatch cleanupStarted = new CountDownLatch(1);
        CountDownLatch releaseCleanup = new CountDownLatch(1);
        var virtualExec = Executors.newVirtualThreadPerTaskExecutor();
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setDaemon(true);
        scheduler.initialize();
        try (EmbeddedSshServer server = EmbeddedSshServer.builder()
                .password("u", "p")
                .script("work-int", ScriptedCommand.endsOnSignal(Signal.INT, 130))
                .customize(sshd -> {
                    CommandFactory original = sshd.getCommandFactory();
                    sshd.setCommandFactory((channel, command) -> {
                        if ("cleanup-tree".equals(command)) {
                            return new Command() {
                                private ExitCallback callback;

                                @Override public void setInputStream(InputStream in) { }
                                @Override public void setOutputStream(OutputStream out) { }
                                @Override public void setErrorStream(OutputStream err) { }
                                @Override public void setExitCallback(ExitCallback cb) { this.callback = cb; }

                                @Override
                                public void start(ChannelSession ch, Environment env) {
                                    cleanupStarted.countDown();
                                    virtualExec.execute(() -> {
                                        try {
                                            assertThat(releaseCleanup.await(15, TimeUnit.SECONDS)).isTrue();
                                        } catch (InterruptedException e) {
                                            Thread.currentThread().interrupt();
                                        } finally {
                                            callback.onExit(0);
                                        }
                                    });
                                }

                                @Override public void destroy(ChannelSession ch) { }
                            };
                        }
                        return original.createCommand(channel, command);
                    });
                })
                .start();
             SshTestClient client = SshTestClient.startAcceptingAnyHostKey();
             ClientSession session = client.open(server, "u", "p")) {
            TestChannelLeases.Handle leaseHandle = TestChannelLeases.create(session, false, 8, 3, Clock.systemUTC());
            RemoteExecution exec = new RemoteExecution(
                TARGET,
                new PreparedCommand("work-int", StdinBytes.none(), CommandKind.COMMAND),
                new ExecutionLimits(Duration.ofSeconds(15), Duration.ofSeconds(5), DataSize.ofKilobytes(64)),
                ExecReply.NOT_AWAITED,
                new RemoteStopPolicy.ProcessTreeKill(new PreparedCommand("cleanup-tree", StdinBytes.none(), CommandKind.COMMAND)));

            AtomicInteger submittedTasks = new AtomicInteger();
            CountDownLatch ioDrained = new CountDownLatch(3);
            TaskExecutor trackingExecutor = task -> {
                int id = submittedTasks.incrementAndGet();
                virtualExec.execute(() -> {
                    try {
                        task.run();
                    } finally {
                        if (id <= 3) {
                            ioDrained.countDown();
                        }
                    }
                });
            };
            CancelSource cancel = new CancelSource();
            ExecSupervisor sup = new ExecSupervisor(
                exec,
                _ -> new SinkResult.Accepted(),
                new ExecutionControl(cancel, () -> { }),
                leaseHandle.lease(),
                new TimelineRecorder(Clock.systemUTC()),
                scheduler,
                trackingExecutor,
                Clock.systemUTC(),
                new ChannelSignals(),
                AdapterFixture.defaultSettings(),
                new ExecOutcomes());

            CompletableFuture<ExecutionOutcome> running = CompletableFuture.supplyAsync(sup::run, virtualExec);
            server.startedCommands().await(1, Duration.ofSeconds(10));

            CountDownLatch channelClosed = new CountDownLatch(1);
            sup.supervisedChannel().addChannelListener(new ChannelListener() {
                @Override
                public void channelClosed(Channel ch, Throwable reason) {
                    channelClosed.countDown();
                }
            });

            cancel.cancel();

            assertThat(cleanupStarted.await(10, TimeUnit.SECONDS)).as("cleanup command started").isTrue();
            assertThat(ioDrained.await(10, TimeUnit.SECONDS)).as("stdin and output pumps drained").isTrue();
            assertThat(channelClosed.await(10, TimeUnit.SECONDS)).as("main channel closed").isTrue();
            assertThat(running.isDone()).as("supervisor waits for active process-tree cleanup before settling").isFalse();

            releaseCleanup.countDown();
            ExecutionOutcome outcome = running.get(10, TimeUnit.SECONDS);

            assertThat(outcome.reason()).isEqualTo(ExecutionReason.CANCEL);
            assertThat(outcome.exit()).isEqualTo(new ExitStatus.Exited(130));
            assertThat(outcome.cleanup()).isEqualTo(CleanupState.COMPLETE);
            assertThat(sup.isProcessTreeCleanupConfirmed()).isTrue();
        } finally {
            releaseCleanup.countDown();
            scheduler.shutdown();
            virtualExec.shutdownNow();
            assertThat(virtualExec.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static final class RecordingFuture implements ScheduledFuture<Object> {
        private final Runnable onCancel;
        private boolean cancelled;

        RecordingFuture(Runnable onCancel) {
            this.onCancel = onCancel;
        }

        @Override public boolean cancel(boolean mayInterruptIfRunning) { cancelled = true; onCancel.run(); return true; }
        @Override public boolean isCancelled() { return cancelled; }
        @Override public boolean isDone() { return cancelled; }
        @Override public Object get() { return null; }
        @Override public Object get(long timeout, @NonNull TimeUnit unit) { return null; }
        @Override public long getDelay(@NonNull TimeUnit unit) { return 0; }
        @Override public int compareTo(@NonNull Delayed o) { return 0; }
    }
}
