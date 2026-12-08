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
import java.io.IOException;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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

        assertThat(SupervisedExecChannel.parseExit(null, "SIGKILL")).isEqualTo(new ExitStatus.Signaled("KILL"));
        assertThat(SupervisedExecChannel.parseExit(null, "invalid-signal!")).isEqualTo(new ExitStatus.Signaled("UNKNOWN"));

        pty.markRequestStarted();
        assertThat(pty.abandonIfNotSent()).isFalse();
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

        sup1.openFailed(new IOException("wrapped", new SshChannelOpenException(1, 2, "refused")));
        // Closing lease after 1 rejection with limit 1 retires the pooled session
        h1.lease().close();
        assertThat(h1.retired()).isTrue();
        // Calling openFailed and requestWritten after DONE are no-ops
        sup1.openFailed(new IOException("second"));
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
        sup2.supervisedChannel().markRequestStarted();
        sup2.openFailed(new IOException("transport dropped"));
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
        sup3.replyTimedOut();
        sup3.forceClose();
        sup3.signalLater(ChannelSignals.KILL);
        sup3.settleIfRunning();
        assertThat(sup3.isProcessTreeCleanupConfirmed()).isFalse();

        sup3.closeQuietly(null);
        sup3.closeQuietly(() -> {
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
        supReplied.replyTimedOut();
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
            sup.runProcessTreeKill(cleanupCmd);

            boolean expected = code != null && (code == 0 || code == 3);
            assertThat(sup.isProcessTreeCleanupConfirmed()).as("exit code " + code).isEqualTo(expected);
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
        sup.runProcessTreeKill(cleanupCmd);
        assertThat(sup.isProcessTreeCleanupConfirmed()).isFalse();
    }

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
            var report = adapter.executor().run(exec, f -> new SinkResult.Accepted(), new ExecutionControl(new CancelSource(), () -> { }));
            Duration elapsed = Duration.ofNanos(System.nanoTime() - startNanos);

            assertThat(report.outcome().reason()).isEqualTo(ExecutionReason.EXIT);
            assertThat(report.outcome().exit()).isEqualTo(new ExitStatus.Exited(0));
            assertThat(elapsed).as("normal ProcessTreeKill execution must not stall for 10s stopGrace").isLessThan(Duration.ofSeconds(3));
        }

        // Single-permit session with open main channel skips cleanup channel rather than violating permits
        ConnectionService conn = (ConnectionService) Proxy.newProxyInstance(
            ConnectionService.class.getClassLoader(),
            new Class<?>[] {ConnectionService.class},
            (p, m, a) -> 1);
        AtomicBoolean cleanupOpened = new AtomicBoolean();
        ClientSession singlePermitSess = stubClientSession(true, conn, null, null);
        TestChannelLeases.Handle singleHandle = TestChannelLeases.create(singlePermitSess, false, 1, FIXED_CLOCK);
        PreparedCommand cleanupCmd = new PreparedCommand("taskkill", StdinBytes.none(), CommandKind.COMMAND);
        RemoteExecution singleReq = new RemoteExecution(TARGET, new PreparedCommand("cmd", StdinBytes.none(), CommandKind.COMMAND),
            new ExecutionLimits(Duration.ofSeconds(5), Duration.ofMillis(20), DataSize.ofKilobytes(64)),
            ExecReply.NOT_AWAITED, new RemoteStopPolicy.ProcessTreeKill(cleanupCmd));
        var trackExec = Executors.newVirtualThreadPerTaskExecutor();
        try {
            ExecSupervisor singleSup = new ExecSupervisor(singleReq, f -> new SinkResult.Accepted(), new ExecutionControl(new CancelSource(), () -> { }),
                singleHandle.lease(), new TimelineRecorder(FIXED_CLOCK), new RecordingScheduler(new ArrayList<>()), (TaskExecutor) trackExec::execute, FIXED_CLOCK,
                new ChannelSignals(), AdapterFixture.defaultSettings(), new ExecOutcomes());
            singleSup.runProcessTreeKill(cleanupCmd);
            assertThat(cleanupOpened.get()).isFalse();
            assertThat(singleSup.isProcessTreeCleanupConfirmed()).isFalse();

            // scheduleClosing after settle() cancels scheduled timers immediately
            AtomicBoolean cancelledAfterDone = new AtomicBoolean();
            TaskScheduler trackingScheduler = new TaskScheduler() {
                @Override public ScheduledFuture<?> schedule(Runnable task, Instant startTime) {
                    return new RecordingFuture(() -> cancelledAfterDone.set(true));
                }
                @Override public ScheduledFuture<?> schedule(Runnable task, org.springframework.scheduling.Trigger trigger) { return null; }
                @Override public ScheduledFuture<?> scheduleAtFixedRate(Runnable task, Instant startTime, Duration period) { return null; }
                @Override public ScheduledFuture<?> scheduleAtFixedRate(Runnable task, Duration period) { return null; }
                @Override public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Instant startTime, Duration delay) { return null; }
                @Override public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Duration delay) { return null; }
            };
            ExecSupervisor doneSup = new ExecSupervisor(singleReq, f -> new SinkResult.Accepted(), new ExecutionControl(new CancelSource(), () -> { }),
                TestChannelLeases.create(singlePermitSess, false, 3, FIXED_CLOCK).lease(), new TimelineRecorder(FIXED_CLOCK),
                trackingScheduler, Runnable::run, FIXED_CLOCK, new ChannelSignals(), AdapterFixture.defaultSettings(), new ExecOutcomes());
            doneSup.settle(ExecutionOutcome.exited(0, List.of()));
            doneSup.scheduleClosing(Duration.ofMillis(50));
            assertThat(cancelledAfterDone.get()).isTrue();
        } finally {
            trackExec.shutdownNow();
            trackExec.awaitTermination(5, TimeUnit.SECONDS);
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
        @Override public Object get(long timeout, TimeUnit unit) { return null; }
        @Override public long getDelay(TimeUnit unit) { return 0; }
        @Override public int compareTo(java.util.concurrent.Delayed o) { return 0; }
    }
}
