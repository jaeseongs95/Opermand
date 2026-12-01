package io.github.jaeseongs95.opermand.ssh.exec;

import static org.assertj.core.api.Assertions.assertThat;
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
import io.github.jaeseongs95.opermand.app.remote.SshSettings;
import io.github.jaeseongs95.opermand.app.remote.StdinBytes;
import io.github.jaeseongs95.opermand.app.remote.StreamEnd;
import io.github.jaeseongs95.opermand.app.remote.StreamOpenResult;
import io.github.jaeseongs95.opermand.app.remote.StreamRequest;
import io.github.jaeseongs95.opermand.app.remote.TransferFailureCause;
import io.github.jaeseongs95.opermand.app.remote.UnconfirmedCause;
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
import io.github.jaeseongs95.opermand.ssh.session.ChannelOpening;
import io.github.jaeseongs95.opermand.ssh.session.TestChannelLeases;
import io.github.jaeseongs95.opermand.ssh.sftp.TransferWatch;
import io.github.jaeseongs95.opermand.ssh.testkit.AdapterFixture;
import io.github.jaeseongs95.opermand.ssh.testkit.EmbeddedSshServer;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import org.apache.sshd.client.channel.ChannelExec;
import org.apache.sshd.client.channel.ClientChannelEvent;
import org.apache.sshd.client.future.DefaultOpenFuture;
import org.apache.sshd.client.future.OpenFuture;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.channel.exception.SshChannelOpenException;
import org.apache.sshd.common.future.DefaultCloseFuture;
import org.apache.sshd.common.session.ConnectionService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.core.task.TaskExecutor;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.util.unit.DataSize;

@Timeout(60)
class ExecBoundaryTest {

    private static final RemoteTarget TARGET = new RemoteTarget(
        new TargetId("exec-host"), TargetRevision.of("a".repeat(64)), new ProfileAlias("main"), AccessMode.READ_WRITE);
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-01T12:00:00Z"), ZoneOffset.UTC);

    // ---- SupervisedExecChannel ----

    @Test
    @DisplayName("SupervisedExecChannel configures PTY when requested and normalizes exit signals")
    void supervisedExecChannelPtyAndExitSignals() throws Exception {
        SupervisedExecChannel.Events noop = new SupervisedExecChannel.Events() {
            @Override public void channelConfirmed() {}
            @Override public void requestWritten() {}
            @Override public void replyReceived(boolean accepted) {}
            @Override public void outputArrived() {}
        };
        SupervisedExecChannel pty = new SupervisedExecChannel("echo hi", noop, true);
        assertThat(pty.isUsePty()).isTrue();
        assertThat(pty.getPtyType()).isEqualTo("xterm-256color");
        assertThat(pty.getPtyColumns()).isEqualTo(200);
        assertThat(pty.getPtyLines()).isEqualTo(50);

        assertThat(pty.exit()).isInstanceOf(ExitStatus.NoExit.class);

        setExitSignal(pty, "SIGKILL");
        assertThat(pty.exit()).isEqualTo(new ExitStatus.Signaled("KILL"));

        setExitSignal(pty, "invalid-signal!");
        assertThat(pty.exit()).isEqualTo(new ExitStatus.Signaled("UNKNOWN"));

        Field started = SupervisedExecChannel.class.getDeclaredField("requestStarted");
        started.setAccessible(true);
        started.setBoolean(pty, true);
        assertThat(pty.abandonIfNotSent()).isFalse();
    }

    private static void setExitSignal(ChannelExec channel, String signal) throws Exception {
        Class<?> c = channel.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField("exitSignalHolder");
                f.setAccessible(true);
                Object holder = f.get(channel);
                holder.getClass().getMethod("set", Object.class).invoke(holder, signal);
                return;
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            }
        }
        throw new AssertionError("exitSignalHolder field not found");
    }

    // ---- ExecOutcomes ----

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
        public ScheduledFuture<?> schedule(Runnable task, Instant startTime) {
            actions.add(task);
            return (ScheduledFuture<?>) Proxy.newProxyInstance(
                ScheduledFuture.class.getClassLoader(),
                new Class<?>[] {ScheduledFuture.class},
                (p, m, a) -> switch (m.getName()) {
                    case "cancel" -> true;
                    case "isCancelled", "isDone" -> false;
                    default -> null;
                });
        }

        @Override public ScheduledFuture<?> schedule(Runnable t, org.springframework.scheduling.Trigger tr) { throw new UnsupportedOperationException(); }
        @Override public ScheduledFuture<?> scheduleAtFixedRate(Runnable t, Instant s, Duration p) { throw new UnsupportedOperationException(); }
        @Override public ScheduledFuture<?> scheduleAtFixedRate(Runnable t, Duration p) { throw new UnsupportedOperationException(); }
        @Override public ScheduledFuture<?> scheduleWithFixedDelay(Runnable t, Instant s, Duration d) { throw new UnsupportedOperationException(); }
        @Override public ScheduledFuture<?> scheduleWithFixedDelay(Runnable t, Duration d) { throw new UnsupportedOperationException(); }
    }

    private static ClientSession stubClientSession(boolean open, ConnectionService connService, ChannelExec cleanupChannel, IOException cleanupError) {
        return (ClientSession) Proxy.newProxyInstance(
            ClientSession.class.getClassLoader(),
            new Class<?>[] {ClientSession.class},
            (p, m, a) -> switch (m.getName()) {
                case "isOpen" -> open;
                case "getService" -> connService;
                case "getProperties" -> Map.of();
                case "getParentPropertyResolver" -> null;
                case "createExecChannel" -> {
                    if (cleanupError != null) {
                        throw cleanupError;
                    }
                    yield cleanupChannel;
                }
                case "close" -> new DefaultCloseFuture("stub", new Object());
                default -> null;
            });
    }

    private static ConnectionService failingConnectionService(Throwable toThrow) {
        return (ConnectionService) Proxy.newProxyInstance(
            ConnectionService.class.getClassLoader(),
            new Class<?>[] {ConnectionService.class},
            (p, m, a) -> {
                if ("registerChannel".equals(m.getName())) {
                    throw toThrow;
                }
                return null;
            });
    }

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
            req, f -> new SinkResult.Accepted(), new ExecutionControl(new CancelSource(), () -> { }),
            handle.lease(), new TimelineRecorder(FIXED_CLOCK), new RecordingScheduler(new ArrayList<>()),
            Runnable::run, FIXED_CLOCK, new ChannelSignals(), AdapterFixture.defaultSettings(), new ExecOutcomes());

        ExecutionOutcome outcome = sup.run();
        assertThat(outcome.reason()).isEqualTo(ExecutionReason.CHANNEL_OPEN_FAILED);
        assertThat(outcome.failure().code()).isEqualTo(ExecutionErrorCode.SSH_CHANNEL_OPEN_FAILED);
        assertThat(handle.retired()).isTrue();
    }

    @Test
    @DisplayName("ExecSupervisor handles openFailed rejection, dead-session loss, post-write open failure, reply timeout, and rejected executor")
    void execSupervisorInternalLifecycleAndErrorPaths() throws Exception {
        ConnectionService conn = (ConnectionService) Proxy.newProxyInstance(
            ConnectionService.class.getClassLoader(),
            new Class<?>[] {ConnectionService.class},
            (p, m, a) -> switch (m.getName()) {
                case "registerChannel" -> 1;
                case "getSession" -> null;
                default -> null;
            });

        // 1. openFailed with wrapped SshChannelOpenException -> openRejected + CHANNEL_OPEN_FAILED
        ClientSession liveSession = stubClientSession(true, conn, null, null);
        TestChannelLeases.Handle h1 = TestChannelLeases.create(liveSession, false, 1, FIXED_CLOCK);
        ExecSupervisor sup1 = new ExecSupervisor(
            new RemoteExecution(TARGET, new PreparedCommand("echo 1", StdinBytes.none(), CommandKind.COMMAND),
                new ExecutionLimits(Duration.ofSeconds(5), Duration.ofMillis(100), DataSize.ofKilobytes(64)), ExecReply.AWAITED),
            f -> new SinkResult.Accepted(), new ExecutionControl(new CancelSource(), () -> { }),
            h1.lease(), new TimelineRecorder(FIXED_CLOCK), new RecordingScheduler(new ArrayList<>()), Runnable::run, FIXED_CLOCK,
            new ChannelSignals(), AdapterFixture.defaultSettings(), new ExecOutcomes());

        Method openFailed = ExecSupervisor.class.getDeclaredMethod("openFailed", Exception.class);
        openFailed.setAccessible(true);
        openFailed.invoke(sup1, new IOException("wrapped", new SshChannelOpenException(1, 2, "refused")));
        // Closing lease after 1 rejection with limit 1 retires the pooled session
        h1.lease().close();
        assertThat(h1.retired()).isTrue();
        // Calling openFailed and requestWritten after DONE are no-ops
        openFailed.invoke(sup1, new IOException("second"));
        sup1.requestWritten();

        // 2. openFailed on dead session with request already started -> sessionLost + settleNow()
        ClientSession deadSession = stubClientSession(false, conn, null, null);
        TestChannelLeases.Handle h2 = TestChannelLeases.create(deadSession, false, 3, FIXED_CLOCK);
        ExecSupervisor sup2 = new ExecSupervisor(
            new RemoteExecution(TARGET, new PreparedCommand("echo 2", StdinBytes.none(), CommandKind.COMMAND),
                new ExecutionLimits(Duration.ofSeconds(5), Duration.ofMillis(100), DataSize.ofKilobytes(64)), ExecReply.NOT_AWAITED),
            f -> new SinkResult.Accepted(), new ExecutionControl(new CancelSource(), () -> { }),
            h2.lease(), new TimelineRecorder(FIXED_CLOCK), new RecordingScheduler(new ArrayList<>()), Runnable::run, FIXED_CLOCK,
            new ChannelSignals(), AdapterFixture.defaultSettings(), new ExecOutcomes());
        Field chField = ExecSupervisor.class.getDeclaredField("channel");
        chField.setAccessible(true);
        SupervisedExecChannel ch2 = (SupervisedExecChannel) chField.get(sup2);
        Field reqStarted = SupervisedExecChannel.class.getDeclaredField("requestStarted");
        reqStarted.setAccessible(true);
        reqStarted.setBoolean(ch2, true);
        openFailed.invoke(sup2, new IOException("transport dropped"));
        assertThat(h2.retired()).isTrue();

        // 3. requestWritten with rejecting executor + ProcessTreeKill + replyTimedOut + signalLater + forceClose + settleIfRunning
        List<Runnable> scheduled = new CopyOnWriteArrayList<>();
        TaskExecutor rejecting = task -> {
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
            treeReq, f -> new SinkResult.Accepted(), new ExecutionControl(new CancelSource(), () -> { }),
            h3.lease(), new TimelineRecorder(FIXED_CLOCK), new RecordingScheduler(scheduled), rejecting, FIXED_CLOCK,
            new ChannelSignals(), AdapterFixture.defaultSettings(), new ExecOutcomes());
        sup3.requestWritten();
        for (Runnable r : new ArrayList<>(scheduled)) {
            r.run();
        }
        Method replyTimedOut = ExecSupervisor.class.getDeclaredMethod("replyTimedOut");
        replyTimedOut.setAccessible(true);
        replyTimedOut.invoke(sup3);
        Method forceClose = ExecSupervisor.class.getDeclaredMethod("forceClose");
        forceClose.setAccessible(true);
        forceClose.invoke(sup3);
        Method signalLater = ExecSupervisor.class.getDeclaredMethod("signalLater", String.class);
        signalLater.setAccessible(true);
        signalLater.invoke(sup3, ChannelSignals.KILL);
        Method settleIfRunning = ExecSupervisor.class.getDeclaredMethod("settleIfRunning");
        settleIfRunning.setAccessible(true);
        settleIfRunning.invoke(sup3);

        Method closeQuietly = ExecSupervisor.class.getDeclaredMethod("closeQuietly", java.io.Closeable.class);
        closeQuietly.setAccessible(true);
        closeQuietly.invoke(sup3, new Object[] {null});
        closeQuietly.invoke(sup3, (java.io.Closeable) () -> {
            throw new IOException("pipe closed");
        });

        // 4. requestStop before requestWritten with DEADLINE and CANCEL -> notDispatched
        TestChannelLeases.Handle h4 = TestChannelLeases.create(liveSession, false, 3, FIXED_CLOCK);
        ExecSupervisor sup4 = new ExecSupervisor(
            new RemoteExecution(TARGET, new PreparedCommand("echo 4", StdinBytes.none(), CommandKind.COMMAND),
                new ExecutionLimits(Duration.ofSeconds(5), Duration.ofMillis(90), DataSize.ofKilobytes(64)), ExecReply.NOT_AWAITED),
            f -> new SinkResult.Accepted(), new ExecutionControl(new CancelSource(), () -> { }),
            h4.lease(), new TimelineRecorder(FIXED_CLOCK), new RecordingScheduler(new ArrayList<>()), Runnable::run, FIXED_CLOCK,
            new ChannelSignals(), AdapterFixture.defaultSettings(), new ExecOutcomes());
        Method requestStop = ExecSupervisor.class.getDeclaredMethod("requestStop", StopReason.class);
        requestStop.setAccessible(true);
        requestStop.invoke(sup4, StopReason.DEADLINE);
        requestStop.invoke(sup4, StopReason.CANCEL);
        // Second settle() call after DONE is a no-op
        Method settleMethod = ExecSupervisor.class.getDeclaredMethod("settle", ExecutionOutcome.class);
        settleMethod.setAccessible(true);
        settleMethod.invoke(sup4, ExecutionOutcome.exited(0, List.of()));
        // Calling beginStopProcedure and scheduleClosing twice exercises idempotency guards
        Method beginStop = ExecSupervisor.class.getDeclaredMethod("beginStopProcedure");
        beginStop.setAccessible(true);
        assertThat(beginStop.invoke(sup4)).isEqualTo(true);
        assertThat(beginStop.invoke(sup4)).isEqualTo(false);
        Method schedClosing = ExecSupervisor.class.getDeclaredMethod("scheduleClosing", Duration.class);
        schedClosing.setAccessible(true);
        schedClosing.invoke(sup4, Duration.ofMillis(50));
        Method notDispatchedReason = ExecSupervisor.class.getDeclaredMethod("notDispatchedReason", StopReason.class);
        notDispatchedReason.setAccessible(true);
        assertThat(notDispatchedReason.invoke(sup4, StopReason.CANCEL)).isEqualTo(ExecutionReason.CANCEL);
        assertThatThrownBy(() -> notDispatchedReason.invoke(sup4, StopReason.INPUT_FAILED))
            .hasCauseInstanceOf(IllegalStateException.class);

        // 5. run() with pre-cancelled control settles before channel.open()
        CancelSource preCancel = new CancelSource();
        preCancel.cancel();
        ConnectionService okReg = (ConnectionService) Proxy.newProxyInstance(
            ConnectionService.class.getClassLoader(),
            new Class<?>[] {ConnectionService.class},
            (p, m, a) -> switch (m.getName()) {
                case "registerChannel" -> 1L;
                case "getSession" -> liveSession;
                default -> null;
            });
        ClientSession preCancelSess = stubClientSession(true, okReg, null, null);
        ExecSupervisor supPreCancel = new ExecSupervisor(
            new RemoteExecution(TARGET, new PreparedCommand("echo 5", StdinBytes.none(), CommandKind.COMMAND),
                new ExecutionLimits(Duration.ofSeconds(5), Duration.ofMillis(50), DataSize.ofKilobytes(64)), ExecReply.NOT_AWAITED),
            f -> new SinkResult.Accepted(), new ExecutionControl(preCancel, () -> { }),
            TestChannelLeases.create(preCancelSess, false, 3, FIXED_CLOCK).lease(), new TimelineRecorder(FIXED_CLOCK),
            new RecordingScheduler(new ArrayList<>()), Runnable::run, FIXED_CLOCK,
            new ChannelSignals(), AdapterFixture.defaultSettings(), new ExecOutcomes());
        assertThat(supPreCancel.run().reason()).isEqualTo(ExecutionReason.CANCEL);

        // 6. replyTimedOut when replyAnswered == true in RUNNING phase is a no-op
        ExecSupervisor supReplied = new ExecSupervisor(
            new RemoteExecution(TARGET, new PreparedCommand("echo 6", StdinBytes.none(), CommandKind.COMMAND),
                new ExecutionLimits(Duration.ofSeconds(5), Duration.ofMillis(50), DataSize.ofKilobytes(64)), ExecReply.AWAITED),
            f -> new SinkResult.Accepted(), new ExecutionControl(new CancelSource(), () -> { }),
            TestChannelLeases.create(liveSession, false, 3, FIXED_CLOCK).lease(), new TimelineRecorder(FIXED_CLOCK),
            new RecordingScheduler(new ArrayList<>()), task -> { }, FIXED_CLOCK,
            new ChannelSignals(), AdapterFixture.defaultSettings(), new ExecOutcomes());
        supReplied.requestWritten();
        supReplied.replyReceived(true);
        replyTimedOut.invoke(supReplied);
    }

    @Test
    @DisplayName("ExecSupervisor runProcessTreeKill records confirmation for exit 0/3 and handles non-zero/IO errors")
    void execSupervisorProcessTreeKillVariants() throws Exception {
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
            ExecSupervisor sup = new ExecSupervisor(req, f -> new SinkResult.Accepted(), new ExecutionControl(new CancelSource(), () -> { }),
                TestChannelLeases.create(sess, false, 3, FIXED_CLOCK).lease(), new TimelineRecorder(FIXED_CLOCK),
                new RecordingScheduler(new ArrayList<>()), Runnable::run, FIXED_CLOCK,
                new ChannelSignals(), AdapterFixture.defaultSettings(), new ExecOutcomes());
            Method runKill = ExecSupervisor.class.getDeclaredMethod("runProcessTreeKill", PreparedCommand.class);
            runKill.setAccessible(true);
            runKill.invoke(sup, cleanupCmd);

            Field confirmed = ExecSupervisor.class.getDeclaredField("processTreeCleanupConfirmed");
            confirmed.setAccessible(true);
            boolean expected = code != null && (code == 0 || code == 3);
            assertThat(confirmed.getBoolean(sup)).as("exit code " + code).isEqualTo(expected);
        }

        ClientSession failingSess = stubClientSession(true, failingConnectionService(new IOException()), null, new IOException("no channel"));
        PreparedCommand cleanupCmd = new PreparedCommand("taskkill", StdinBytes.none(), CommandKind.COMMAND);
        RemoteExecution req = new RemoteExecution(TARGET, new PreparedCommand("cmd", StdinBytes.none(), CommandKind.COMMAND),
            new ExecutionLimits(Duration.ofSeconds(5), Duration.ofMillis(50), DataSize.ofKilobytes(64)),
            ExecReply.NOT_AWAITED, new RemoteStopPolicy.ProcessTreeKill(cleanupCmd));
        ExecSupervisor sup = new ExecSupervisor(req, f -> new SinkResult.Accepted(), new ExecutionControl(new CancelSource(), () -> { }),
            TestChannelLeases.create(failingSess, false, 3, FIXED_CLOCK).lease(), new TimelineRecorder(FIXED_CLOCK),
            new RecordingScheduler(new ArrayList<>()), Runnable::run, FIXED_CLOCK,
            new ChannelSignals(), AdapterFixture.defaultSettings(), new ExecOutcomes());
        Method runKill = ExecSupervisor.class.getDeclaredMethod("runProcessTreeKill", PreparedCommand.class);
        runKill.setAccessible(true);
        runKill.invoke(sup, cleanupCmd);
        Field confirmed = ExecSupervisor.class.getDeclaredField("processTreeCleanupConfirmed");
        confirmed.setAccessible(true);
        assertThat(confirmed.getBoolean(sup)).isFalse();
    }

    // ---- StreamSession & MinaRemoteStreamExecutor boundary tests ----

    @Test
    @DisplayName("StreamSession maps registerChannel failures, reply silence/cancel/close, initial stdin errors, and release timeouts")
    void streamSessionBoundaryAndFailurePaths() throws Exception {
        StreamRequest req = new StreamRequest(
            TARGET,
            new PreparedCommand("cat", new StdinBytes("hello".getBytes(StandardCharsets.UTF_8)), CommandKind.COMMAND),
            new ExecutionLimits(Duration.ofSeconds(2), Duration.ofMillis(30), DataSize.ofKilobytes(64)),
            ExecReply.AWAITED);

        ThreadPoolTaskScheduler realSched = new ThreadPoolTaskScheduler();
        realSched.setPoolSize(2);
        realSched.initialize();
        try {
            ChannelOpening opening = new ChannelOpening(realSched, Clock.systemUTC());

            // 1. registerChannel fails on live session -> Refused(CHANNEL_OPEN_FAILED)
            ClientSession liveFail = stubClientSession(true, failingConnectionService(new IOException("reg fail")), null, null);
            TestChannelLeases.Handle hLive = TestChannelLeases.create(liveFail, false, 3, FIXED_CLOCK);
            StreamSession ssLive = new StreamSession(req, hLive.lease(), opening,
                new RecordingScheduler(new ArrayList<>()), FIXED_CLOCK, new ChannelSignals(), AdapterFixture.defaultSettings());
            assertThat(ssLive.open(new ExecutionControl(new CancelSource(), () -> { })))
                .isEqualTo(new StreamOpenResult.Refused(TransferFailureCause.CHANNEL_OPEN_FAILED));

            // 2. registerChannel fails on dead session -> sessionLost + Refused(TRANSPORT_LOST)
            ClientSession deadFail = stubClientSession(false, failingConnectionService(new RuntimeException("dead")), null, null);
            TestChannelLeases.Handle hDead = TestChannelLeases.create(deadFail, false, 3, FIXED_CLOCK);
            StreamSession ssDead = new StreamSession(req, hDead.lease(), opening,
                new RecordingScheduler(new ArrayList<>()), FIXED_CLOCK, new ChannelSignals(), AdapterFixture.defaultSettings());
            assertThat(ssDead.open(new ExecutionControl(new CancelSource(), () -> { })))
                .isEqualTo(new StreamOpenResult.Refused(TransferFailureCause.TRANSPORT_LOST));
            assertThat(hDead.retired()).isTrue();

            // 3. decide() for Rejected, Stopped (post-write), Lost (pre-write & post-write)
            Method decide = StreamSession.class.getDeclaredMethod("decide", ChannelOpening.Outcome.class, TransferWatch.class);
            decide.setAccessible(true);
            StreamSession ss = new StreamSession(req, TestChannelLeases.create(liveFail, false, 3, FIXED_CLOCK).lease(), opening,
                realSched, Clock.systemUTC(), new ChannelSignals(), AdapterFixture.defaultSettings());
            try (TransferWatch watch = new TransferWatch(realSched, Clock.systemUTC(), Duration.ofSeconds(5), new CancelSource())) {
                assertThat(decide.invoke(ss, new ChannelOpening.Outcome.Rejected(), watch))
                    .isEqualTo(new StreamOpenResult.Refused(TransferFailureCause.CHANNEL_OPEN_FAILED));
                assertThat(decide.invoke(ss, new ChannelOpening.Outcome.Lost(), watch))
                    .isEqualTo(new StreamOpenResult.Refused(TransferFailureCause.TRANSPORT_LOST));
            }

            StreamSession ssPost = new StreamSession(req, TestChannelLeases.create(liveFail, false, 3, FIXED_CLOCK).lease(), opening,
                realSched, Clock.systemUTC(), new ChannelSignals(), AdapterFixture.defaultSettings());
            Field chF = StreamSession.class.getDeclaredField("channel");
            chF.setAccessible(true);
            SupervisedExecChannel ch = (SupervisedExecChannel) chF.get(ssPost);
            Field rsF = SupervisedExecChannel.class.getDeclaredField("requestStarted");
            rsF.setAccessible(true);
            rsF.setBoolean(ch, true);
            try (TransferWatch watch = new TransferWatch(realSched, Clock.systemUTC(), Duration.ofSeconds(5), new CancelSource())) {
                assertThat(decide.invoke(ssPost, new ChannelOpening.Outcome.Stopped(TransferFailureCause.CANCELLED), watch))
                    .isEqualTo(new StreamOpenResult.Refused(TransferFailureCause.CANCELLED));
                assertThat(decide.invoke(ssPost, new ChannelOpening.Outcome.Lost(), watch))
                    .isEqualTo(new StreamOpenResult.Unconfirmed(new UnconfirmedCause.TransportLost()));
            }

            // 4. afterOpen: SILENT, STOPPED, CLOSED
            Method afterOpen = StreamSession.class.getDeclaredMethod("afterOpen", TransferWatch.class);
            afterOpen.setAccessible(true);

            SshSettings fastReply = new SshSettings(Duration.ofSeconds(5), Duration.ofSeconds(5), 3, Duration.ofSeconds(30),
                Duration.ofMillis(20), 4, 3, AdapterFixture.defaultSettings().hostKeyMode(), AdapterFixture.defaultSettings().knownHosts());
            StreamSession ssSilent = new StreamSession(req, TestChannelLeases.create(liveFail, false, 3, FIXED_CLOCK).lease(), opening,
                realSched, Clock.systemUTC(), new ChannelSignals(), fastReply);
            try (TransferWatch watch = new TransferWatch(realSched, Clock.systemUTC(), Duration.ofSeconds(5), new CancelSource())) {
                assertThat(afterOpen.invoke(ssSilent, watch))
                    .isEqualTo(new StreamOpenResult.Unconfirmed(new UnconfirmedCause.TransportLost()));
            }

            CancelSource cancelNow = new CancelSource();
            cancelNow.cancel();
            StreamSession ssStopped = new StreamSession(req, TestChannelLeases.create(liveFail, false, 3, FIXED_CLOCK).lease(), opening,
                realSched, Clock.systemUTC(), new ChannelSignals(), AdapterFixture.defaultSettings());
            try (TransferWatch watch = new TransferWatch(realSched, Clock.systemUTC(), Duration.ofSeconds(5), cancelNow)) {
                assertThat(afterOpen.invoke(ssStopped, watch))
                    .isEqualTo(new StreamOpenResult.Refused(TransferFailureCause.CANCELLED));
            }

            StreamSession ssClosed = new StreamSession(req, TestChannelLeases.create(liveFail, false, 3, FIXED_CLOCK).lease(), opening,
                realSched, Clock.systemUTC(), new ChannelSignals(), AdapterFixture.defaultSettings());
            SupervisedExecChannel chClosed = (SupervisedExecChannel) chF.get(ssClosed);
            chClosed.close(true);
            try (TransferWatch watch = new TransferWatch(realSched, Clock.systemUTC(), Duration.ofSeconds(5), new CancelSource())) {
                assertThat(afterOpen.invoke(ssClosed, watch))
                    .isEqualTo(new StreamOpenResult.Unconfirmed(new UnconfirmedCause.TransportLost()));
            }

            // 5. writeInitialInput IOException (without watch fired -> Unconfirmed, and with watch fired -> Refused)
            Method writeInit = StreamSession.class.getDeclaredMethod("writeInitialInput", TransferWatch.class);
            writeInit.setAccessible(true);
            StreamSession ssWriteFail = new StreamSession(req, TestChannelLeases.create(liveFail, false, 3, FIXED_CLOCK).lease(), opening,
                realSched, Clock.systemUTC(), new ChannelSignals(), AdapterFixture.defaultSettings());
            SupervisedExecChannel chWf = (SupervisedExecChannel) chF.get(ssWriteFail);
            setInvertedIn(chWf, new OutputStream() {
                @Override public void write(int b) throws IOException { throw new IOException("broken"); }
                @Override public void write(byte[] b, int off, int len) throws IOException { throw new IOException("broken"); }
            });
            try (TransferWatch watch = new TransferWatch(realSched, Clock.systemUTC(), Duration.ofSeconds(5), new CancelSource())) {
                assertThat(writeInit.invoke(ssWriteFail, watch))
                    .isEqualTo(new StreamOpenResult.Unconfirmed(new UnconfirmedCause.TransportLost()));
            }
            try (TransferWatch watch = new TransferWatch(realSched, Clock.systemUTC(), Duration.ofSeconds(5), cancelNow)) {
                assertThat(writeInit.invoke(ssWriteFail, watch))
                    .isEqualTo(new StreamOpenResult.Refused(TransferFailureCause.CANCELLED));
            }

            // 5b. awaitReply interrupted -> restores interrupt flag and returns Refused(CANCELLED)
            StreamSession ssIntReply = new StreamSession(req, TestChannelLeases.create(liveFail, false, 3, FIXED_CLOCK).lease(), opening,
                realSched, Clock.systemUTC(), new ChannelSignals(), AdapterFixture.defaultSettings());
            try (TransferWatch watch = new TransferWatch(realSched, Clock.systemUTC(), Duration.ofSeconds(5), new CancelSource())) {
                Thread.currentThread().interrupt();
                assertThat(afterOpen.invoke(ssIntReply, watch))
                    .isEqualTo(new StreamOpenResult.Refused(TransferFailureCause.CANCELLED));
                assertThat(Thread.interrupted()).isTrue();
            }

            // 6. release() interrupted -> restores interrupt flag and settles; second settle() is a no-op
            StreamRequest tinyGrace = new StreamRequest(TARGET, new PreparedCommand("x", StdinBytes.none(), CommandKind.COMMAND),
                new ExecutionLimits(Duration.ofMillis(50), Duration.ofMillis(10), DataSize.ofKilobytes(16)), ExecReply.NOT_AWAITED);
            StreamSession ssTimeout = new StreamSession(tinyGrace, TestChannelLeases.create(liveFail, false, 3, FIXED_CLOCK).lease(), opening,
                new RecordingScheduler(new ArrayList<>()), FIXED_CLOCK, new ChannelSignals(), AdapterFixture.defaultSettings());
            Field closeTimeoutF = StreamSession.class.getDeclaredField("closeTimeout");
            closeTimeoutF.setAccessible(true);
            closeTimeoutF.set(ssTimeout, Duration.ofMillis(10));
            Thread.currentThread().interrupt();
            StreamEnd interruptedEnd = ssTimeout.release();
            assertThat(Thread.interrupted()).isTrue();
            assertThat(interruptedEnd.reason()).isEqualTo(ExecutionReason.CANCEL);
            Method settleSs = StreamSession.class.getDeclaredMethod("settle");
            settleSs.setAccessible(true);
            settleSs.invoke(ssTimeout);

            // 6b. release() when scheduler never completes settles on TimeoutException
            StreamSession ssWaitTimeout = new StreamSession(tinyGrace, TestChannelLeases.create(liveFail, false, 3, FIXED_CLOCK).lease(), opening,
                new RecordingScheduler(new ArrayList<>()), FIXED_CLOCK, new ChannelSignals(), AdapterFixture.defaultSettings());
            closeTimeoutF.set(ssWaitTimeout, Duration.ofMillis(10));
            assertThat(ssWaitTimeout.release().reason()).isEqualTo(ExecutionReason.CANCEL);

            // 6c. openRegistered when channel.open() throws RuntimeException -> closes channel and returns notSent()
            StreamSession ssOpenThrow = new StreamSession(req, TestChannelLeases.create(liveFail, false, 3, FIXED_CLOCK).lease(), opening,
                realSched, Clock.systemUTC(), new ChannelSignals(), AdapterFixture.defaultSettings());
            Method openReg = StreamSession.class.getDeclaredMethod("openRegistered", ExecutionControl.class);
            openReg.setAccessible(true);
            assertThat(openReg.invoke(ssOpenThrow, new ExecutionControl(new CancelSource(), () -> { })))
                .isEqualTo(new StreamOpenResult.Refused(TransferFailureCause.CHANNEL_OPEN_FAILED));

            Method closeQuietly = StreamSession.class.getDeclaredMethod("closeQuietly", java.io.Closeable.class);
            closeQuietly.setAccessible(true);
            closeQuietly.invoke(null, new Object[] {null});
            closeQuietly.invoke(null, (java.io.Closeable) () -> {
                throw new IOException("close fail");
            });
        } finally {
            realSched.shutdown();
        }
    }

    private static void setInvertedIn(ChannelExec channel, OutputStream stream) throws Exception {
        Class<?> c = channel.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField("invertedIn");
                f.setAccessible(true);
                f.set(channel, stream);
                return;
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            }
        }
        throw new AssertionError("invertedIn field not found");
    }

    @Test
    @DisplayName("MinaRemoteStreamExecutor refuses pre-cancelled requests and pool connect failures")
    void streamExecutorPreCancelAndPoolRefusals() throws Exception {
        try (AdapterFixture adapter = AdapterFixture.start(AdapterFixture.defaultSettings())) {
            CancelSource cancelled = new CancelSource();
            cancelled.cancel();
            StreamRequest req = AdapterFixture.streamOf("unknown-profile", "echo hi",
                new ExecutionLimits(Duration.ofSeconds(5), Duration.ofMillis(100), DataSize.ofKilobytes(64)), ExecReply.NOT_AWAITED);
            assertThat(adapter.streams().open(req, new ExecutionControl(cancelled, () -> { })))
                .isEqualTo(new StreamOpenResult.Refused(TransferFailureCause.CANCELLED));

            assertThat(adapter.streams().open(req, AdapterFixture.control()))
                .isEqualTo(new StreamOpenResult.Refused(TransferFailureCause.CONNECT_FAILED));
        }
    }
}
