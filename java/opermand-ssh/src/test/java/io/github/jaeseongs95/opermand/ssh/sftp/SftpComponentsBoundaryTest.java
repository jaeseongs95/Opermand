package io.github.jaeseongs95.opermand.ssh.sftp;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.app.remote.CancelToken;
import io.github.jaeseongs95.opermand.app.remote.DownloadRequest;
import io.github.jaeseongs95.opermand.app.remote.DownloadResult;
import io.github.jaeseongs95.opermand.app.remote.ElevationPlan;
import io.github.jaeseongs95.opermand.app.remote.ElevationRequest;
import io.github.jaeseongs95.opermand.app.remote.ElevationResult;
import io.github.jaeseongs95.opermand.app.remote.ExecutionControl;
import io.github.jaeseongs95.opermand.app.remote.ExecutionLimits;
import io.github.jaeseongs95.opermand.app.remote.ExecutionReport;
import io.github.jaeseongs95.opermand.app.remote.ExecutionTimeline;
import io.github.jaeseongs95.opermand.app.remote.FileAccess;
import io.github.jaeseongs95.opermand.app.remote.FixedRemoteCommand;
import io.github.jaeseongs95.opermand.app.remote.PathPolicyBinding;
import io.github.jaeseongs95.opermand.app.remote.PathPolicyDecision;
import io.github.jaeseongs95.opermand.app.remote.PayloadSink;
import io.github.jaeseongs95.opermand.app.remote.PayloadSource;
import io.github.jaeseongs95.opermand.app.remote.RemoteExecutor;
import io.github.jaeseongs95.opermand.app.remote.RemoteTarget;
import io.github.jaeseongs95.opermand.app.remote.SinkResult;
import io.github.jaeseongs95.opermand.app.remote.TransferFailureCause;
import io.github.jaeseongs95.opermand.app.remote.TransferLimits;
import io.github.jaeseongs95.opermand.app.remote.UnconfirmedCause;
import io.github.jaeseongs95.opermand.app.remote.UploadRequest;
import io.github.jaeseongs95.opermand.app.remote.UploadResult;
import io.github.jaeseongs95.opermand.app.storage.PayloadRead;
import io.github.jaeseongs95.opermand.domain.error.ExecutionErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionFailure;
import io.github.jaeseongs95.opermand.domain.error.ExecutionStage;
import io.github.jaeseongs95.opermand.domain.error.RemoteOutcome;
import io.github.jaeseongs95.opermand.domain.error.TransferErrorCode;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.CleanupState;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionOutcome;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionReason;
import io.github.jaeseongs95.opermand.domain.operation.ExitStatus;
import io.github.jaeseongs95.opermand.domain.operation.OverwriteMode;
import io.github.jaeseongs95.opermand.domain.path.PosixRemotePath;
import io.github.jaeseongs95.opermand.domain.path.WindowsRemotePath;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.AuthMethod;
import io.github.jaeseongs95.opermand.domain.target.CapacityOverride;
import io.github.jaeseongs95.opermand.domain.target.ConnectionProfile;
import io.github.jaeseongs95.opermand.domain.target.DesktopSettings;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.domain.target.TargetConnection;
import io.github.jaeseongs95.opermand.domain.target.TargetDisplayName;
import io.github.jaeseongs95.opermand.domain.target.TargetLookup;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.domain.target.Toggle;
import io.github.jaeseongs95.opermand.domain.target.TtyMode;
import io.github.jaeseongs95.opermand.domain.target.WindowsRuntime;
import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ReadableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.attribute.FileTime;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.sshd.client.channel.ClientChannel;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.channel.exception.SshChannelOpenException;
import org.apache.sshd.common.future.CloseFuture;
import org.apache.sshd.common.future.SshFutureListener;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.extensions.openssh.OpenSSHStatExtensionInfo;
import org.apache.sshd.sftp.client.extensions.openssh.OpenSSHStatPathExtension;
import org.apache.sshd.sftp.common.SftpConstants;
import org.apache.sshd.sftp.common.SftpException;
import org.apache.sshd.sftp.common.extensions.openssh.StatVfsExtensionParser;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.Trigger;
import org.springframework.util.unit.DataSize;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class SftpComponentsBoundaryTest {

    private static final RemoteTarget TARGET = new RemoteTarget(
        new TargetId("sftp-host"), TargetRevision.of("a".repeat(64)), new ProfileAlias("writer"), AccessMode.READ_WRITE);
    private static final Instant NOW = Instant.parse("2026-12-01T12:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @FunctionalInterface
    private interface StubMethod {
        Object invoke(Object proxy, Method method, Object[] args) throws Throwable;
    }

    private static SftpClient sftpProxy(StubMethod handler) {
        return (SftpClient) Proxy.newProxyInstance(
            SftpClient.class.getClassLoader(),
            new Class<?>[] {SftpClient.class},
            (p, m, a) -> switch (m.getName()) {
                case "equals" -> p == a[0];
                case "hashCode" -> System.identityHashCode(p);
                case "toString" -> "stub-sftp-client";
                default -> handler.invoke(p, m, a);
            });
    }

    private static ClientSession stubSession(boolean open) {
        return (ClientSession) Proxy.newProxyInstance(
            ClientSession.class.getClassLoader(),
            new Class<?>[] {ClientSession.class},
            (p, m, a) -> switch (m.getName()) {
                case "isOpen" -> open;
                case "equals" -> p == a[0];
                case "hashCode" -> System.identityHashCode(p);
                case "toString" -> "stub-session";
                default -> null;
            });
    }

    private static SessionLease stubLease(AtomicInteger discards) {
        ClientSession session = stubSession(true);
        return new SessionLease() {
            @Override public ClientSession session() { return session; }
            @Override public void discard() { discards.incrementAndGet(); }
            @Override public void close() {}
        };
    }

    private static SftpClient.Attributes regularAttrs(long size, long mtimeMillis, int perms) {
        SftpClient.Attributes a = new SftpClient.Attributes();
        a.setType(SftpConstants.SSH_FILEXFER_TYPE_REGULAR);
        a.setPermissions(SftpConstants.S_IFREG | perms);
        a.setSize(size);
        a.setModifyTime(FileTime.fromMillis(mtimeMillis));
        return a;
    }

    private static SftpClient.Attributes dirAttrs() {
        SftpClient.Attributes a = new SftpClient.Attributes();
        a.setType(SftpConstants.SSH_FILEXFER_TYPE_DIRECTORY);
        a.setPermissions(SftpConstants.S_IFDIR | 0x1ED);
        return a;
    }

    private static SftpClient.CloseableHandle dummyHandle(String path) {
        return new SftpClient.CloseableHandle(path, new byte[] {1, 2}) {
            @Override public boolean isOpen() { return true; }
            @Override public void close() {}
        };
    }

    private static TaskScheduler immediateScheduler() {
        return new TaskScheduler() {
            @Override
            public @NonNull ScheduledFuture<?> schedule(@NonNull Runnable task, @NonNull Instant startTime) {
                return (ScheduledFuture<?>) Proxy.newProxyInstance(
                    ScheduledFuture.class.getClassLoader(),
                    new Class<?>[] {ScheduledFuture.class},
                    (p, m, a) -> switch (m.getName()) {
                        case "cancel" -> true;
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
        };
    }

    // ---- FileKind ----

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4241")
    @Test
    @DisplayName("FileKind identifies regular, directory, symlink, and other entries by both POSIX mode bits and SFTP type field")
    void fileKindCoversModeBitsAndTypeField() {
        SftpClient.Attributes symByType = new SftpClient.Attributes();
        symByType.setType(SftpConstants.SSH_FILEXFER_TYPE_SYMLINK);
        assertThat(FileKind.of(symByType)).isEqualTo(FileKind.SYMBOLIC_LINK);

        SftpClient.Attributes symByMode = new SftpClient.Attributes();
        symByMode.setPermissions(SftpConstants.S_IFLNK | 0x1FF);
        assertThat(FileKind.of(symByMode)).isEqualTo(FileKind.SYMBOLIC_LINK);

        SftpClient.Attributes dirByType = new SftpClient.Attributes();
        dirByType.setType(SftpConstants.SSH_FILEXFER_TYPE_DIRECTORY);
        assertThat(FileKind.of(dirByType)).isEqualTo(FileKind.DIRECTORY);

        SftpClient.Attributes regByType = new SftpClient.Attributes();
        regByType.setType(SftpConstants.SSH_FILEXFER_TYPE_REGULAR);
        assertThat(FileKind.of(regByType)).isEqualTo(FileKind.REGULAR);

        SftpClient.Attributes fifo = new SftpClient.Attributes();
        fifo.setType(SftpConstants.SSH_FILEXFER_TYPE_FIFO);
        assertThat(FileKind.of(fifo)).isEqualTo(FileKind.OTHER);
    }

    // ---- SpaceProbe ----

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4242")
    @Test
    @DisplayName("SpaceProbe reports exhaustion only when statvfs extension succeeds with zero available blocks")
    void spaceProbeHandlesExtensionPresenceValuesAndErrors() {
        SpaceProbe probe = new SpaceProbe();

        SftpClient noExt = sftpProxy((p, m, a) -> "getServerExtensions".equals(m.getName()) ? new java.util.TreeMap<String, byte[]>() : null);
        assertThat(probe.exhausted(noExt, "/tmp")).isFalse();

        for (long avail : new long[] {0L, 42L}) {
            OpenSSHStatPathExtension statExt = (OpenSSHStatPathExtension) Proxy.newProxyInstance(
                OpenSSHStatPathExtension.class.getClassLoader(),
                new Class<?>[] {OpenSSHStatPathExtension.class},
                (p, m, a) -> switch (m.getName()) {
                    case "equals" -> p == a[0];
                    case "hashCode" -> System.identityHashCode(p);
                    case "toString" -> "stub-stat-ext";
                    default -> {
                        OpenSSHStatExtensionInfo info = new OpenSSHStatExtensionInfo();
                        info.f_bavail = avail;
                        yield info;
                    }
                });
            SftpClient withExt = sftpProxy((p, m, a) -> switch (m.getName()) {
                case "getServerExtensions" -> new java.util.TreeMap<>(Map.of(StatVfsExtensionParser.NAME, new byte[0]));
                case "getExtension" -> statExt;
                default -> null;
            });
            assertThat(probe.exhausted(withExt, "/tmp")).isEqualTo(avail == 0L);
        }

        OpenSSHStatPathExtension failingExt = (OpenSSHStatPathExtension) Proxy.newProxyInstance(
            OpenSSHStatPathExtension.class.getClassLoader(),
            new Class<?>[] {OpenSSHStatPathExtension.class},
            (p, m, a) -> switch (m.getName()) {
                case "equals" -> p == a[0];
                case "hashCode" -> System.identityHashCode(p);
                case "toString" -> "stub-failing-stat-ext";
                default -> throw new IOException("statvfs failed");
            });
        SftpClient failClient = sftpProxy((p, m, a) -> switch (m.getName()) {
            case "getServerExtensions" -> new java.util.TreeMap<>(Map.of(StatVfsExtensionParser.NAME, new byte[0]));
            case "getExtension" -> failingExt;
            default -> null;
        });
        assertThat(probe.exhausted(failClient, "/tmp")).isFalse();
    }

    // ---- TransferWatch ----

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4243")
    @Test
    @DisplayName("TransferWatch clamps negative remaining duration, handles forceCloseAfterGrace races, and polls pending cancellation")
    void transferWatchBoundaryCases() {
        // Negative remaining clamped to ZERO
        try (TransferWatch expired = new TransferWatch(immediateScheduler(), FIXED_CLOCK, Duration.ofSeconds(-5), new CancelSource())) {
            assertThat(expired.remaining()).isEqualTo(Duration.ZERO);
        }

        // Custom CancelToken where requested() is true even though whenRequested() never completed
        CancelToken lazyCancel = new CancelToken() {
            @Override public boolean requested() { return true; }
            @Override public java.util.concurrent.CompletionStage<Void> whenRequested() { return new CompletableFuture<>(); }
        };
        AtomicBoolean interrupted = new AtomicBoolean();
        try (TransferWatch watch = new TransferWatch(immediateScheduler(), FIXED_CLOCK, Duration.ofSeconds(10), lazyCancel)) {
            watch.interruptWith(() -> interrupted.set(true));
            assertThat(watch.stopRequested()).contains(TransferFailureCause.CANCELLED);
            assertThat(interrupted).isTrue();
            // Registering another interrupt after already fired runs immediately while armed
            AtomicBoolean immediate = new AtomicBoolean();
            watch.interruptWith(() -> immediate.set(true));
            assertThat(immediate).isTrue();
            // After disarm, interruptWith does not invoke action
            watch.disarm();
            AtomicBoolean afterDisarm = new AtomicBoolean();
            watch.interruptWith(() -> afterDisarm.set(true));
            assertThat(afterDisarm).isFalse();
        }

        // forceCloseAfterGrace: already closed vs closes right after scheduling
        try (TransferWatch watch = new TransferWatch(immediateScheduler(), FIXED_CLOCK, Duration.ofSeconds(10), new CancelSource())) {
            ClientChannel alreadyClosed = (ClientChannel) Proxy.newProxyInstance(
                ClientChannel.class.getClassLoader(),
                new Class<?>[] {ClientChannel.class},
                (p, m, a) -> switch (m.getName()) {
                    case "isClosed" -> true;
                    case "equals" -> p == a[0];
                    case "hashCode" -> System.identityHashCode(p);
                    case "toString" -> "stub-closed-channel";
                    default -> null;
                });
            watch.forceCloseAfterGrace(alreadyClosed, Duration.ofSeconds(1));

            AtomicInteger isClosedCalls = new AtomicInteger();
            ClientChannel closesMidway = (ClientChannel) Proxy.newProxyInstance(
                ClientChannel.class.getClassLoader(),
                new Class<?>[] {ClientChannel.class},
                (p, m, a) -> switch (m.getName()) {
                    case "isClosed" -> isClosedCalls.incrementAndGet() > 1;
                    case "addCloseFutureListener" -> {
                        if (a[0] instanceof SshFutureListener<?> listener) {
                            listener.operationComplete(null);
                        }
                        yield null;
                    }
                    case "equals" -> p == a[0];
                    case "hashCode" -> System.identityHashCode(p);
                    case "toString" -> "stub-closing-midway-channel";
                    default -> null;
                });
            watch.forceCloseAfterGrace(closesMidway, Duration.ofSeconds(1));
        }
    }

    // ---- SftpChannels ----

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4244")
    @Test
    @DisplayName("SftpChannels closeQuietly and closeAndAwaitQuietly handle null, zero wait, interrupted wait, and IO failures")
    void sftpChannelsCloseAndAwaitBoundaries() {
        SftpChannels channels = new SftpChannels(Duration.ofSeconds(2));
        channels.closeQuietly(null);
        channels.closeAndAwaitQuietly(null, null);

        // Client with null channel
        SftpClient nullChClient = sftpProxy((p, m, a) -> null);
        channels.closeAndAwaitQuietly(nullChClient, null);

        // Client with channel where isClosing=true and await throws InterruptedIOException, then IOException
        for (IOException err : List.of(new InterruptedIOException("interrupted"), new IOException("close wait failed"))) {
            CloseFuture cf = (CloseFuture) Proxy.newProxyInstance(
                CloseFuture.class.getClassLoader(),
                new Class<?>[] {CloseFuture.class},
                (p, m, a) -> switch (m.getName()) {
                    case "await" -> throw err;
                    case "equals" -> p == a[0];
                    case "hashCode" -> System.identityHashCode(p);
                    case "toString" -> "stub-close-future";
                    default -> false;
                });
            ClientChannel closingChannel = (ClientChannel) Proxy.newProxyInstance(
                ClientChannel.class.getClassLoader(),
                new Class<?>[] {ClientChannel.class},
                (p, m, a) -> switch (m.getName()) {
                    case "isClosed" -> false;
                    case "isClosing" -> true;
                    case "close" -> cf;
                    case "equals" -> p == a[0];
                    case "hashCode" -> System.identityHashCode(p);
                    case "toString" -> "stub-closing-channel";
                    default -> null;
                });
            SftpClient client = sftpProxy((p, m, a) -> "getClientChannel".equals(m.getName()) ? closingChannel : null);
            try (TransferWatch watch = new TransferWatch(immediateScheduler(), FIXED_CLOCK, Duration.ofMillis(500), new CancelSource())) {
                channels.closeAndAwaitQuietly(client, watch);
                if (err instanceof InterruptedIOException) {
                    assertThat(Thread.interrupted()).isTrue();
                }
            }
            // Also zero remaining wait returns early without calling await
            try (TransferWatch zeroWatch = new TransferWatch(immediateScheduler(), FIXED_CLOCK, Duration.ZERO, new CancelSource())) {
                channels.closeAndAwaitQuietly(client, zeroWatch);
            }
        }
    }

    // ---- ElevationProbe ----

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4245")
    @Test
    @DisplayName("ElevationProbe handles NotSupported target lookup outcomes, signalled/no-exit outcomes, and every failure cause")
    void elevationProbeBoundaryCases() {
        Target linuxTarget = new Target(
            TARGET.id(), TargetDisplayName.of("Linux"), new ProfileAlias("r"), new ProfileAlias("w"), new ProfileAlias("rev"),
            Toggle.ON, TargetOs.LINUX, WindowsRuntime.none(), new CapacityOverride.Inherited(), new CapacityOverride.Inherited(), new DesktopSettings.NoDesktop());
        ConnectionProfile reader = new ConnectionProfile("h", 22, "u", Setting.given("SHA256:abc"), Setting.unset(), AuthMethod.KEY, Setting.unset(), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY);
        ConnectionProfile writer = new ConnectionProfile("h", 22, "u", Setting.given("SHA256:abc"), Setting.unset(), AuthMethod.KEY, Setting.unset(), Setting.unset(), AccessMode.READ_WRITE, TtyMode.NO_TTY);
        ResolvedTarget resolvedTarget = new ResolvedTarget(linuxTarget, reader, writer, TARGET.revision(), TargetConnection.of(writer, List.of(), new Sha256Digester()));

        ElevationRequest notSupported = new ElevationRequest(TARGET, new ElevationPlan.NotSupported(), ExecutionLimits.defaults());
        ElevationProbe foundProbe = new ElevationProbe((r, s, c) -> { throw new AssertionError(); },
            id -> new TargetLookup.Found(resolvedTarget));
        assertThat(foundProbe.check(notSupported, new ExecutionControl(new CancelSource(), () -> { })))
            .isEqualTo(new ElevationResult.NotApplicable(TargetOs.LINUX));

        ElevationProbe notRegProbe = new ElevationProbe((r, s, c) -> { throw new AssertionError(); }, TargetLookup.NotRegistered::new);
        assertThat(notRegProbe.check(notSupported, new ExecutionControl(new CancelSource(), () -> { })))
            .isEqualTo(new ElevationResult.Unavailable(TransferFailureCause.CONNECT_FAILED));

        ElevationProbe disabledProbe = new ElevationProbe((r, s, c) -> { throw new AssertionError(); }, TargetLookup.Disabled::new);
        assertThat(disabledProbe.check(notSupported, new ExecutionControl(new CancelSource(), () -> { })))
            .isEqualTo(new ElevationResult.Unavailable(TransferFailureCause.CONNECT_FAILED));

        ElevationRequest winCheck = new ElevationRequest(TARGET,
            new ElevationPlan.WindowsAdministratorCheck(new FixedRemoteCommand("whoami", "whoami")), ExecutionLimits.defaults());
        ExecutionFailure connectFailure = new ExecutionFailure.Classified(ExecutionStage.SSH_CONNECT, ExecutionErrorCode.SSH_CONNECT_FAILED, RemoteOutcome.NOT_STARTED);
        ExecutionFailure ioFailure = new ExecutionFailure.Classified(ExecutionStage.SSH_EXECUTION, ExecutionErrorCode.SSH_EXECUTION_FAILED, RemoteOutcome.UNKNOWN);
        List<Map.Entry<ExecutionOutcome, ElevationResult>> cases = List.of(
            Map.entry(ExecutionOutcome.exited(0, List.of()), new ElevationResult.Granted()),
            Map.entry(ExecutionOutcome.exited(1, List.of()), new ElevationResult.Denied()),
            Map.entry(outcome(ExecutionReason.EXIT, new ExitStatus.Signaled("KILL"), new ExecutionFailure.Unclassified()),
                new ElevationResult.Unavailable(TransferFailureCause.TRANSPORT_LOST)),
            Map.entry(outcome(ExecutionReason.EXIT, new ExitStatus.NoExit(), connectFailure),
                new ElevationResult.Unavailable(TransferFailureCause.CONNECT_FAILED)),
            Map.entry(ExecutionOutcome.notDispatched(ExecutionReason.DEADLINE, List.of()), new ElevationResult.Unavailable(TransferFailureCause.DEADLINE)),
            Map.entry(ExecutionOutcome.notDispatched(ExecutionReason.CANCEL, List.of()), new ElevationResult.Unavailable(TransferFailureCause.CANCELLED)),
            Map.entry(ExecutionOutcome.notDispatched(ExecutionReason.CHANNEL_OPEN_FAILED, List.of()), new ElevationResult.Unavailable(TransferFailureCause.CHANNEL_OPEN_FAILED)),
            Map.entry(outcome(ExecutionReason.INPUT_FAILED, new ExitStatus.NoExit(), ioFailure),
                new ElevationResult.Unavailable(TransferFailureCause.LOCAL_IO_FAILED)),
            Map.entry(outcome(ExecutionReason.EXIT, new ExitStatus.NoExit(), new ExecutionFailure.Unclassified()),
                new ElevationResult.Unavailable(TransferFailureCause.TRANSPORT_LOST))
        );
        for (var entry : cases) {
            RemoteExecutor exec = (r, s, c) -> new ExecutionReport(entry.getKey(), ExecutionTimeline.empty());
            ElevationProbe probe = new ElevationProbe(exec, TargetLookup.NotRegistered::new);
            assertThat(probe.check(winCheck, new ExecutionControl(new CancelSource(), () -> { }))).isEqualTo(entry.getValue());
        }
    }

    private static ExecutionOutcome outcome(ExecutionReason reason, ExitStatus exit, ExecutionFailure failure) {
        return new ExecutionOutcome(
            reason,
            io.github.jaeseongs95.opermand.domain.operation.RemoteState.EXITED,
            exit,
            io.github.jaeseongs95.opermand.domain.operation.SignalDelivery.NOT_SENT,
            io.github.jaeseongs95.opermand.domain.operation.CleanupState.COMPLETE,
            io.github.jaeseongs95.opermand.domain.operation.Reconciliation.NOT_REQUIRED,
            io.github.jaeseongs95.opermand.domain.operation.OutputState.COMPLETE,
            io.github.jaeseongs95.opermand.domain.operation.CaptureState.OK,
            new io.github.jaeseongs95.opermand.domain.operation.TimeoutMs.None(),
            new io.github.jaeseongs95.opermand.domain.operation.StreamCapture.NotCaptured(),
            new io.github.jaeseongs95.opermand.domain.operation.StreamCapture.NotCaptured(),
            failure,
            io.github.jaeseongs95.opermand.domain.operation.ResultFlag.FAILED,
            List.of(),
            new io.github.jaeseongs95.opermand.domain.operation.CompletionEvidence.NoEvidence());
    }

    // ---- SudoSftpChannels ----

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4246")
    @Test
    @DisplayName("SudoSftpChannels covers 2-arg constructor, lookup errors, stop-before-exec, and failedStart classification")
    void sudoSftpChannelsBoundaryCases() {
        assertThat(new SudoSftpChannels.Opening.ChannelFailed().openRejected()).isFalse();
        SftpFailureClassifier classifier = new SftpFailureClassifier();

        // 1. plain.open throws SshChannelOpenException -> ChannelFailed(true) without watch, ChannelFailed(false) when watch fired
        SftpChannels rejectingPlain = new SftpChannels() {
            @Override public SftpClient open(ClientSession session) throws IOException {
                throw new IOException("open failed", new SshChannelOpenException(1, 2, "max sessions"));
            }
        };
        SudoSftpChannels sudo1 = new SudoSftpChannels(rejectingPlain, classifier);
        assertThat(sudo1.open(stubSession(true), TARGET)).isEqualTo(new SudoSftpChannels.Opening.ChannelFailed(true));
        assertThat(sudo1.open(stubSession(false), TARGET)).isInstanceOf(SudoSftpChannels.Opening.Lost.class);

        CancelSource cancelled = new CancelSource();
        cancelled.cancel();
        try (TransferWatch firedWatch = new TransferWatch(immediateScheduler(), FIXED_CLOCK, Duration.ofSeconds(5), cancelled)) {
            assertThat(sudo1.open(stubSession(true), TARGET, firedWatch)).isEqualTo(new SudoSftpChannels.Opening.ChannelFailed(false));
        }

        // 2. serverProgram throws IOException while watch fired & session open -> ChannelFailed(false); and without watch -> Lost
        SftpClient ioErrLook = sftpProxy((p, m, a) -> {
            if ("stat".equals(m.getName())) {
                throw new IOException("eof");
            }
            return null;
        });
        SudoSftpChannels sudo2 = new SudoSftpChannels(new SftpChannels() {
            @Override public SftpClient open(ClientSession session) { return ioErrLook; }
        }, classifier, target -> List.of(new SftpServerPath("/usr/lib/sftp-server")));
        assertThat(sudo2.open(stubSession(true), TARGET)).isInstanceOf(SudoSftpChannels.Opening.Lost.class);
        try (TransferWatch firedWatch = new TransferWatch(immediateScheduler(), FIXED_CLOCK, Duration.ofSeconds(5), cancelled)) {
            assertThat(sudo2.open(stubSession(true), TARGET, firedWatch)).isEqualTo(new SudoSftpChannels.Opening.ChannelFailed(false));
        }

        // 3. serverProgram skips directory, skips NO_SUCH_FILE, finds regular file, then stopRequested before exec -> ChannelFailed(false)
        SftpClient mixedLook = sftpProxy((p, m, a) -> {
            if ("stat".equals(m.getName())) {
                String path = (String) a[0];
                if (path.equals("/dir")) {
                    return dirAttrs();
                }
                if (path.equals("/missing")) {
                    throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "missing");
                }
                return regularAttrs(100, 1000, 0x1ED);
            }
            return null;
        });
        SudoSftpChannels sudo3 = new SudoSftpChannels(new SftpChannels() {
            @Override public SftpClient open(ClientSession session) { return mixedLook; }
        }, classifier, target -> List.of(new SftpServerPath("/dir"), new SftpServerPath("/missing"), new SftpServerPath("/usr/lib/sftp-server")));
        try (TransferWatch firedWatch = new TransferWatch(immediateScheduler(), FIXED_CLOCK, Duration.ofSeconds(5), cancelled)) {
            assertThat(sudo3.open(stubSession(true), TARGET, firedWatch)).isEqualTo(new SudoSftpChannels.Opening.ChannelFailed(false));
        }

        // 4. failedStart classification: dead session -> Lost, watch fired -> ChannelFailed(false), EOF -> NotStarted, InterruptedException -> re-interrupts
        assertThat(sudo3.failedStart(stubSession(false), new EOFException("eof"), null))
            .isInstanceOf(SudoSftpChannels.Opening.Lost.class);
        try (TransferWatch firedWatch = new TransferWatch(immediateScheduler(), FIXED_CLOCK, Duration.ofSeconds(5), cancelled)) {
            assertThat(sudo3.failedStart(stubSession(true), new EOFException("eof"), firedWatch))
                .isEqualTo(new SudoSftpChannels.Opening.ChannelFailed(false));
        }
        assertThat(sudo3.failedStart(stubSession(true), new EOFException("eof"), null))
            .isEqualTo(new SudoSftpChannels.Opening.NotStarted());
        InterruptedIOException iioe = new InterruptedIOException("int");
        iioe.initCause(new InterruptedException("stop"));
        assertThat(sudo3.failedStart(stubSession(true), iioe, null))
            .isEqualTo(new SudoSftpChannels.Opening.ChannelFailed(false));
        assertThat(Thread.interrupted()).isTrue();
    }

    // ---- SftpDownloader ----

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4247")
    @Test
    @DisplayName("SftpDownloader covers fstat non-regular/oversize, Windows sameFile comparison, size shrink, mid-pump stop, and post-read changes")
    void sftpDownloaderBoundaryCases() {
        SftpFailureClassifier classifier = new SftpFailureClassifier();
        RemotePathChecker checker = new RemotePathChecker((id, p) -> new PathPolicyDecision.NotApplicable(), classifier);
        SftpDownloader downloader = new SftpDownloader(checker, classifier, new SftpChannels());
        AtomicInteger discards = new AtomicInteger();
        SessionLease lease = stubLease(discards);

        DownloadRequest posixReq = new DownloadRequest(TARGET, new PosixRemotePath("/work/data.bin"), new FileAccess.Direct(),
            new PathPolicyBinding.NoRootPolicy(), new TransferLimits(Duration.ofSeconds(10), DataSize.ofBytes(10)));
        DownloadRequest winReq = new DownloadRequest(TARGET, new WindowsRemotePath("C:/work/data.bin"), new FileAccess.Direct(),
            new PathPolicyBinding.NoRootPolicy(), new TransferLimits(Duration.ofSeconds(10), DataSize.ofBytes(10)));

        PayloadSink acceptingSink = chunk -> new SinkResult.Accepted();

        try (TransferWatch watch = new TransferWatch(immediateScheduler(), FIXED_CLOCK, Duration.ofSeconds(10), new CancelSource())) {
            // 1. fstat returns directory -> UNSAFE_PATH
            SftpClient fstatDir = sftpProxy((p, m, a) -> switch (m.getName()) {
                case "lstat" -> ((String) a[0]).endsWith("data.bin") ? regularAttrs(5, 1000, 0x1A4) : dirAttrs();
                case "open" -> dummyHandle("/work/data.bin");
                case "stat" -> dirAttrs();
                default -> null;
            });
            assertThat(downloader.download(fstatDir, lease, watch, posixReq, acceptingSink))
                .isInstanceOfSatisfying(DownloadResult.Refused.class, r -> assertThat(r.code()).isEqualTo(TransferErrorCode.UNSAFE_PATH));

            // 2. fstat returns size > limit -> TooLarge
            SftpClient fstatHuge = sftpProxy((p, m, a) -> switch (m.getName()) {
                case "lstat" -> ((String) a[0]).endsWith("data.bin") ? regularAttrs(5, 1000, 0x1A4) : dirAttrs();
                case "open" -> dummyHandle("/work/data.bin");
                case "stat" -> regularAttrs(50, 1000, 0x1A4);
                default -> null;
            });
            assertThat(downloader.download(fstatHuge, lease, watch, posixReq, acceptingSink))
                .isInstanceOf(DownloadResult.TooLarge.class);

            // 3. Windows path: same size & mtime (different mode bits) succeeds, then post-read lstat shows Absent -> FILE_CHANGED
            AtomicInteger winLstatCalls = new AtomicInteger();
            SftpClient winClient = sftpProxy((p, m, a) -> switch (m.getName()) {
                case "lstat" -> {
                    String path = (String) a[0];
                    if (path.endsWith("data.bin")) {
                        if (winLstatCalls.incrementAndGet() == 1) {
                            yield regularAttrs(3, 5000, 0x1A4);
                        }
                        throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "vanished");
                    }
                    yield dirAttrs();
                }
                case "open" -> dummyHandle("/C:/work/data.bin");
                case "stat" -> regularAttrs(3, 5000, 0x180); // different mode, same size+mtime
                case "read" -> {
                    long off = (Long) a[1];
                    if (off == 0) {
                        byte[] buf = (byte[]) a[2];
                        buf[0] = 'a'; buf[1] = 'b'; buf[2] = 'c';
                        yield 3;
                    }
                    yield -1;
                }
                default -> null;
            });
            assertThat(downloader.download(winClient, lease, watch, winReq, acceptingSink))
                .isInstanceOfSatisfying(DownloadResult.Refused.class, r -> assertThat(r.code()).isEqualTo(TransferErrorCode.FILE_CHANGED));

            // 4. Windows path with different mtime -> FILE_CHANGED
            SftpClient winMtimeDiff = sftpProxy((p, m, a) -> switch (m.getName()) {
                case "lstat" -> ((String) a[0]).endsWith("data.bin") ? regularAttrs(3, 5000, 0x1A4) : dirAttrs();
                case "open" -> dummyHandle("/C:/work/data.bin");
                case "stat" -> regularAttrs(3, 9999, 0x1A4);
                default -> null;
            });
            assertThat(downloader.download(winMtimeDiff, lease, watch, winReq, acceptingSink))
                .isInstanceOfSatisfying(DownloadResult.Refused.class, r -> assertThat(r.code()).isEqualTo(TransferErrorCode.FILE_CHANGED));

            // 5. Digest count != announced size (file shrank to 1 byte) -> FILE_CHANGED
            SftpClient shrank = sftpProxy((p, m, a) -> switch (m.getName()) {
                case "lstat" -> ((String) a[0]).endsWith("data.bin") ? regularAttrs(5, 1000, 0x1A4) : dirAttrs();
                case "open" -> dummyHandle("/work/data.bin");
                case "stat" -> regularAttrs(5, 1000, 0x1A4);
                case "read" -> -1;
                default -> null;
            });
            assertThat(downloader.download(shrank, lease, watch, posixReq, acceptingSink))
                .isInstanceOfSatisfying(DownloadResult.Refused.class, r -> assertThat(r.code()).isEqualTo(TransferErrorCode.FILE_CHANGED));

            // 6. Post-read handle fstat changed -> FILE_CHANGED
            AtomicInteger statCalls = new AtomicInteger();
            SftpClient postHandleChanged = sftpProxy((p, m, a) -> switch (m.getName()) {
                case "lstat" -> ((String) a[0]).endsWith("data.bin") ? regularAttrs(2, 1000, 0x1A4) : dirAttrs();
                case "open" -> dummyHandle("/work/data.bin");
                case "stat" -> statCalls.incrementAndGet() == 1 ? regularAttrs(2, 1000, 0x1A4) : regularAttrs(2, 2000, 0x1A4);
                case "read" -> ((Long) a[1]) == 0 ? 2 : -1;
                default -> null;
            });
            assertThat(downloader.download(postHandleChanged, lease, watch, posixReq, acceptingSink))
                .isInstanceOfSatisfying(DownloadResult.Refused.class, r -> assertThat(r.code()).isEqualTo(TransferErrorCode.FILE_CHANGED));

            // 7. Post-read checker.inspect returns Refused -> DownloadResult.Refused
            AtomicInteger lstatForRefuse = new AtomicInteger();
            SftpClient postRefused = sftpProxy((p, m, a) -> switch (m.getName()) {
                case "lstat" -> {
                    String path = (String) a[0];
                    if (path.endsWith("data.bin")) {
                        if (lstatForRefuse.incrementAndGet() == 1) {
                            yield regularAttrs(2, 1000, 0x1A4);
                        }
                        throw new SftpException(SftpConstants.SSH_FX_PERMISSION_DENIED, "denied");
                    }
                    yield dirAttrs();
                }
                case "open" -> dummyHandle("/work/data.bin");
                case "stat" -> regularAttrs(2, 1000, 0x1A4);
                case "read" -> ((Long) a[1]) == 0 ? 2 : -1;
                default -> null;
            });
            assertThat(downloader.download(postRefused, lease, watch, posixReq, acceptingSink))
                .isInstanceOfSatisfying(DownloadResult.Refused.class, r -> assertThat(r.code()).isEqualTo(TransferErrorCode.PERMISSION_DENIED));
        }

        // 8. Mid-pump cancel -> Failed(CANCELLED)
        CancelSource midCancel = new CancelSource();
        try (TransferWatch watch = new TransferWatch(immediateScheduler(), FIXED_CLOCK, Duration.ofSeconds(10), midCancel)) {
            SftpClient cancelOnRead = sftpProxy((p, m, a) -> switch (m.getName()) {
                case "lstat" -> ((String) a[0]).endsWith("data.bin") ? regularAttrs(5, 1000, 0x1A4) : dirAttrs();
                case "open" -> dummyHandle("/work/data.bin");
                case "stat" -> regularAttrs(5, 1000, 0x1A4);
                case "read" -> {
                    midCancel.cancel();
                    yield 2;
                }
                default -> null;
            });
            assertThat(downloader.download(cancelOnRead, lease, watch, posixReq, acceptingSink))
                .isEqualTo(new DownloadResult.Failed(TransferFailureCause.CANCELLED));
        }
    }

    // ---- SftpUploader ----

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4248")
    @Test
    @DisplayName("SftpUploader covers pre-write stop, payload size/IO errors, readBack stop/IO errors, inheritMode fallbacks, and NoSpace detection")
    void sftpUploaderBoundaryCases() {
        SftpFailureClassifier classifier = new SftpFailureClassifier();
        RemotePathChecker checker = new RemotePathChecker((id, p) -> new PathPolicyDecision.NotApplicable(), classifier);
        AtomicReplacer replacer = new AtomicReplacer(checker, classifier, new SecureRandom(), FIXED_CLOCK);
        SpaceProbe fullSpace = new SpaceProbe() {
            @Override public boolean exhausted(SftpClient client, String directory) { return true; }
        };
        SftpChannels stubChannels = new SftpChannels() {
            @Override public SftpClient open(ClientSession session) {
                return sftpProxy((p, m, a) -> null);
            }
        };
        SftpUploader uploader = new SftpUploader(checker, replacer, classifier, stubChannels, fullSpace);
        AtomicInteger discards = new AtomicInteger();
        SessionLease lease = stubLease(discards);

        byte[] data = "abc".getBytes(StandardCharsets.UTF_8);
        Digest digest = new Sha256Digester().digest(data);
        UploadRequest req = new UploadRequest(TARGET, new PosixRemotePath("/work/out.bin"), data.length, digest,
            OverwriteMode.REPLACE, new FileAccess.Direct(), new PathPolicyBinding.NoRootPolicy(), TransferLimits.defaults());
        PayloadSource okSource = () -> new PayloadRead(Channels.newChannel(new ByteArrayInputStream(data)), data.length);

        // 1. Pre-write watch already stopped -> NotDispatched
        CancelSource preCancel = new CancelSource();
        preCancel.cancel();
        try (TransferWatch stoppedWatch = new TransferWatch(immediateScheduler(), FIXED_CLOCK, Duration.ofSeconds(10), preCancel)) {
            SftpClient absentClient = sftpProxy((p, m, a) -> {
                if ("lstat".equals(m.getName())) {
                    if (((String) a[0]).endsWith("out.bin")) {
                        throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "absent");
                    }
                    return dirAttrs();
                }
                return null;
            });
            assertThat(uploader.upload(absentClient, lease, stoppedWatch, req, okSource))
                .isEqualTo(new UploadResult.NotDispatched(TransferFailureCause.CANCELLED));
        }

        try (TransferWatch watch = new TransferWatch(immediateScheduler(), FIXED_CLOCK, Duration.ofSeconds(10), new CancelSource())) {
            SftpClient stagingClient = sftpProxy((p, m, a) -> switch (m.getName()) {
                case "lstat" -> {
                    if (((String) a[0]).endsWith("out.bin")) {
                        throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "absent");
                    }
                    yield dirAttrs();
                }
                case "open" -> dummyHandle((String) a[0]);
                default -> null;
            });

            // 2. PayloadRead size mismatch -> FILE_CHANGED
            PayloadSource wrongSize = () -> new PayloadRead(Channels.newChannel(new ByteArrayInputStream(data)), data.length + 1);
            assertThat(uploader.upload(stagingClient, lease, watch, req, wrongSize))
                .isInstanceOfSatisfying(UploadResult.Refused.class, r -> assertThat(r.code()).isEqualTo(TransferErrorCode.FILE_CHANGED));

            // 3. PayloadRead streams more bytes than announced -> FILE_CHANGED
            PayloadSource grows = () -> new PayloadRead(Channels.newChannel(new ByteArrayInputStream("abcdef".getBytes(StandardCharsets.UTF_8))), data.length);
            assertThat(uploader.upload(stagingClient, lease, watch, req, grows))
                .isInstanceOfSatisfying(UploadResult.Refused.class, r -> assertThat(r.code()).isEqualTo(TransferErrorCode.FILE_CHANGED));

            // 4. PayloadRead channel throws IOException -> LOCAL_IO_FAILED
            PayloadSource ioFailSource = () -> new PayloadRead(new ReadableByteChannel() {
                @Override public int read(ByteBuffer dst) throws IOException { throw new IOException("disk read fail"); }
                @Override public boolean isOpen() { return true; }
                @Override public void close() {}
            }, data.length);
            assertThat(uploader.upload(stagingClient, lease, watch, req, ioFailSource))
                .isEqualTo(new UploadResult.NotDispatched(TransferFailureCause.LOCAL_IO_FAILED));

            // 5. write throws PLAIN_FAILURE + spaceProbe.exhausted() == true -> STAGING_UNAVAILABLE with NoSpace
            SftpClient noSpaceClient = sftpProxy((p, m, a) -> switch (m.getName()) {
                case "lstat" -> {
                    if (((String) a[0]).endsWith("out.bin")) {
                        throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "absent");
                    }
                    yield dirAttrs();
                }
                case "open" -> dummyHandle((String) a[0]);
                case "write" -> throw new SftpException(SftpConstants.SSH_FX_FAILURE, "no space");
                default -> null;
            });
            assertThat(uploader.upload(noSpaceClient, lease, watch, req, okSource))
                .isInstanceOfSatisfying(UploadResult.Refused.class, r -> assertThat(r.code()).isEqualTo(TransferErrorCode.STAGING_UNAVAILABLE));

            // 6. inheritMode: setStat throws PERMISSION_DENIED on 2nd setStat -> Refused(PERMISSION_DENIED)
            AtomicInteger setStatCount = new AtomicInteger();
            SftpClient inheritDenied = sftpProxy((p, m, a) -> switch (m.getName()) {
                case "lstat" -> ((String) a[0]).endsWith("out.bin") ? regularAttrs(3, 1000, 0x1A4) : dirAttrs();
                case "open" -> dummyHandle((String) a[0]);
                case "setStat" -> {
                    if (setStatCount.incrementAndGet() == 2) {
                        throw new SftpException(SftpConstants.SSH_FX_PERMISSION_DENIED, "no chmod");
                    }
                    yield null;
                }
                case "read" -> {
                    if (((Long) a[1]) == 0) {
                        byte[] dst = (byte[]) a[2];
                        System.arraycopy(data, 0, dst, 0, data.length);
                        yield data.length;
                    }
                    yield -1;
                }
                default -> null;
            });
            assertThat(uploader.upload(inheritDenied, lease, watch, req, okSource))
                .isInstanceOfSatisfying(UploadResult.Refused.class, r -> assertThat(r.code()).isEqualTo(TransferErrorCode.PERMISSION_DENIED));

            // 6b. inheritMode: PLAIN_FAILURE and OTHER are tolerated (logs warning, proceeds to replace)
            for (int status : new int[] {SftpConstants.SSH_FX_FAILURE, SftpConstants.SSH_FX_OP_UNSUPPORTED}) {
                AtomicInteger ssCount = new AtomicInteger();
                SftpClient inheritWarn = sftpProxy((p, m, a) -> switch (m.getName()) {
                    case "lstat" -> ((String) a[0]).endsWith("out.bin") ? regularAttrs(3, 1000, 0x1A4) : dirAttrs();
                    case "open" -> dummyHandle((String) a[0]);
                    case "setStat" -> {
                        if (ssCount.incrementAndGet() == 2) {
                            throw new SftpException(status, "chmod unsupported");
                        }
                        yield null;
                    }
                    case "read" -> {
                        if (((Long) a[1]) == 0) {
                            byte[] dst = (byte[]) a[2];
                            System.arraycopy(data, 0, dst, 0, data.length);
                            yield data.length;
                        }
                        yield -1;
                    }
                    case "getServerExtensions" -> new java.util.TreeMap<String, byte[]>();
                    case "stat" -> regularAttrs(3, 1000, 0x1A4);
                    default -> null;
                });
                assertThat(uploader.upload(inheritWarn, lease, watch, req, okSource)).isInstanceOf(UploadResult.Published.class);
            }

            // 6c. WindowsRemotePath skips protect() and inheritMode()
            UploadRequest winUpload = new UploadRequest(TARGET, new WindowsRemotePath("C:/work/out.bin"), data.length, digest,
                OverwriteMode.REPLACE, new FileAccess.Direct(), new PathPolicyBinding.NoRootPolicy(), TransferLimits.defaults());
            SftpClient winUploadClient = sftpProxy((p, m, a) -> switch (m.getName()) {
                case "lstat" -> ((String) a[0]).endsWith("out.bin") ? regularAttrs(3, 1000, 0x1A4) : dirAttrs();
                case "open" -> dummyHandle((String) a[0]);
                case "read" -> {
                    if (((Long) a[1]) == 0) {
                        byte[] dst = (byte[]) a[2];
                        System.arraycopy(data, 0, dst, 0, data.length);
                        yield data.length;
                    }
                    yield -1;
                }
                case "getServerExtensions" -> new java.util.TreeMap<String, byte[]>();
                case "stat" -> regularAttrs(3, 1000, 0x1A4);
                default -> null;
            });
            assertThat(uploader.upload(winUploadClient, lease, watch, winUpload, okSource)).isInstanceOf(UploadResult.Published.class);

            // 7. readBack throws IOException -> Unconfirmed(TransportLost)
            SftpClient readBackFail = sftpProxy((p, m, a) -> switch (m.getName()) {
                case "lstat" -> {
                    if (((String) a[0]).endsWith("out.bin")) {
                        throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "absent");
                    }
                    yield dirAttrs();
                }
                case "open" -> dummyHandle((String) a[0]);
                case "read" -> throw new IOException("eof during verify");
                default -> null;
            });
            assertThat(uploader.upload(readBackFail, lease, watch, req, okSource))
                .isInstanceOfSatisfying(UploadResult.Unconfirmed.class, u ->
                    assertThat(u.cause()).isInstanceOf(UnconfirmedCause.TransportLost.class));
        }

        // 8. Mid-readBack cancel -> NotDispatched(CANCELLED)
        CancelSource cancelInReadBack = new CancelSource();
        try (TransferWatch watch = new TransferWatch(immediateScheduler(), FIXED_CLOCK, Duration.ofSeconds(10), cancelInReadBack)) {
            SftpClient readBackCancel = sftpProxy((p, m, a) -> switch (m.getName()) {
                case "lstat" -> {
                    if (((String) a[0]).endsWith("out.bin")) {
                        throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "absent");
                    }
                    yield dirAttrs();
                }
                case "open" -> dummyHandle((String) a[0]);
                case "read" -> {
                    cancelInReadBack.cancel();
                    yield data.length;
                }
                default -> null;
            });
            assertThat(uploader.upload(readBackCancel, lease, watch, req, okSource))
                .isEqualTo(new UploadResult.NotDispatched(TransferFailureCause.CANCELLED));
        }

        // 9. Elevated cancel cleanup uses SudoSftpChannels instead of plain channels; LocalFailure reuses open client
        AtomicInteger plainOpened = new AtomicInteger();
        AtomicInteger sudoOpened = new AtomicInteger();
        AtomicInteger removedOnClient = new AtomicInteger();
        SftpClient cleanupClient = sftpProxy((p, m, a) -> {
            if ("remove".equals(m.getName())) {
                removedOnClient.incrementAndGet();
            }
            return null;
        });
        SftpChannels countingPlain = new SftpChannels() {
            @Override public SftpClient open(ClientSession session) {
                plainOpened.incrementAndGet();
                return cleanupClient;
            }
        };
        SudoSftpChannels countingSudo = new SudoSftpChannels(countingPlain, classifier) {
            @Override public Opening open(ClientSession session, RemoteTarget target) {
                sudoOpened.incrementAndGet();
                return new Opening.Opened(cleanupClient);
            }
        };
        SftpUploader elevatedUploader = new SftpUploader(checker, replacer, classifier, countingPlain, fullSpace, countingSudo);
        UploadRequest elevatedReq = new UploadRequest(TARGET, new PosixRemotePath("/work/out.bin"),
            data.length, digest, OverwriteMode.FAIL_IF_EXISTS,
            new FileAccess.Elevated(new ElevationPlan.SudoNonInteractive(new FixedRemoteCommand("sudo-sftp", "sudo -n /usr/lib/sftp-server"))),
            new PathPolicyBinding.NoRootPolicy(), new TransferLimits(Duration.ofSeconds(10), DataSize.ofMegabytes(1)));
        CancelSource elevatedCancel = new CancelSource();
        try (TransferWatch watch = new TransferWatch(immediateScheduler(), FIXED_CLOCK, Duration.ofSeconds(10), elevatedCancel)) {
            SftpClient stopClient = sftpProxy((p, m, a) -> switch (m.getName()) {
                case "lstat" -> {
                    if (((String) a[0]).endsWith("out.bin")) {
                        throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "absent");
                    }
                    yield dirAttrs();
                }
                case "open" -> dummyHandle((String) a[0]);
                case "write" -> {
                    elevatedCancel.cancel();
                    yield null;
                }
                default -> null;
            });
            assertThat(elevatedUploader.upload(stopClient, lease, watch, elevatedReq, okSource))
                .isEqualTo(new UploadResult.NotDispatched(TransferFailureCause.CANCELLED));
            assertThat(sudoOpened.get()).isEqualTo(1);
            assertThat(plainOpened.get()).isZero();
            assertThat(removedOnClient.get()).isEqualTo(1);
        }

        // LocalFailure reuses open client directly without opening a second SFTP channel
        AtomicInteger localFailRemovedOnSameClient = new AtomicInteger();
        try (TransferWatch watch = new TransferWatch(immediateScheduler(), FIXED_CLOCK, Duration.ofSeconds(10), new CancelSource())) {
            SftpClient sameClient = sftpProxy((p, m, a) -> switch (m.getName()) {
                case "lstat" -> {
                    if (((String) a[0]).endsWith("out.bin")) {
                        throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "absent");
                    }
                    yield dirAttrs();
                }
                case "open" -> dummyHandle((String) a[0]);
                case "remove" -> {
                    localFailRemovedOnSameClient.incrementAndGet();
                    yield null;
                }
                default -> null;
            });
            PayloadSource failingSource = () -> new PayloadRead(new ReadableByteChannel() {
                @Override public int read(ByteBuffer dst) throws IOException { throw new IOException("local read failed"); }
                @Override public boolean isOpen() { return true; }
                @Override public void close() { }
            }, data.length);
            assertThat(elevatedUploader.upload(sameClient, lease, watch, elevatedReq, failingSource))
                .isEqualTo(new UploadResult.NotDispatched(TransferFailureCause.LOCAL_IO_FAILED));
            assertThat(localFailRemovedOnSameClient.get()).isEqualTo(1);
            assertThat(sudoOpened.get()).isEqualTo(1);
            assertThat(plainOpened.get()).isZero();
        }

        // 10. TransferWatch disarm() never lets interrupt run after disarm() returns, and disarmAndCheckFired() reports pre-existing or pending cancel
        AtomicInteger interruptCalls = new AtomicInteger();
        CancelSource raceCancel = new CancelSource();
        try (TransferWatch watch = new TransferWatch(immediateScheduler(), FIXED_CLOCK, Duration.ofSeconds(10), raceCancel)) {
            watch.interruptWith(interruptCalls::incrementAndGet);
            assertThat(watch.disarmAndCheckFired()).isEmpty();
            raceCancel.cancel();
            assertThat(interruptCalls.get()).isZero();
        }
        CancelToken synchronousCancel = new CancelToken() {
            @Override public boolean requested() { return true; }
            @Override public java.util.concurrent.CompletionStage<Void> whenRequested() { return new CompletableFuture<>(); }
        };
        try (TransferWatch watch = new TransferWatch(immediateScheduler(), FIXED_CLOCK, Duration.ofSeconds(10), synchronousCancel)) {
            watch.interruptWith(interruptCalls::incrementAndGet);
            assertThat(watch.disarmAndCheckFired()).contains(TransferFailureCause.CANCELLED);
            assertThat(interruptCalls.get()).isZero();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4249")
    @Test
    @DisplayName("SftpUploader aborts before replacement and cleans up via fresh channel when watch fires between staging and disarm")
    void sftpUploaderAbortsBeforeReplaceWhenWatchFiresBeforeDisarm() {
        SftpFailureClassifier classifier = new SftpFailureClassifier();
        RemotePathChecker checker = new RemotePathChecker((id, p) -> new PathPolicyDecision.NotApplicable(), classifier);
        AtomicReplacer replacer = new AtomicReplacer(checker, classifier, new SecureRandom(), FIXED_CLOCK);
        SpaceProbe spaceProbe = new SpaceProbe();
        byte[] data = "abc".getBytes(StandardCharsets.UTF_8);
        Digest digest = new Sha256Digester().digest(data);
        PayloadSource okSource = () -> new PayloadRead(Channels.newChannel(new ByteArrayInputStream(data)), data.length);

        AtomicInteger freshOpened = new AtomicInteger();
        AtomicInteger freshRemoved = new AtomicInteger();
        SftpClient cleanupClient = sftpProxy((p, m, a) -> {
            if ("remove".equals(m.getName())) {
                freshRemoved.incrementAndGet();
            }
            return null;
        });
        SftpChannels countingChannels = new SftpChannels() {
            @Override public SftpClient open(ClientSession session) {
                freshOpened.incrementAndGet();
                return cleanupClient;
            }
        };
        SftpUploader uploader = new SftpUploader(checker, replacer, classifier, countingChannels, spaceProbe);
        UploadRequest req = new UploadRequest(TARGET, new PosixRemotePath("/work/out.bin"), data.length, digest,
            OverwriteMode.FAIL_IF_EXISTS, new FileAccess.Direct(), new PathPolicyBinding.NoRootPolicy(), TransferLimits.defaults());
        AtomicInteger discards = new AtomicInteger();
        SessionLease lease = new SessionLease() {
            @Override public ClientSession session() { return stubSession(true); }
            @Override public void discard() { discards.incrementAndGet(); }
            @Override public void close() {}
        };

        CancelSource cancel = new CancelSource();
        AtomicInteger renameAttempts = new AtomicInteger();
        AtomicInteger targetLstatCount = new AtomicInteger();
        AtomicInteger readCalls = new AtomicInteger();
        try (TransferWatch watch = new TransferWatch(immediateScheduler(), FIXED_CLOCK, Duration.ofSeconds(10), cancel)) {
            SftpClient stagingClient = sftpProxy((p, m, a) -> switch (m.getName()) {
                case "lstat" -> {
                    if (((String) a[0]).endsWith("out.bin")) {
                        targetLstatCount.incrementAndGet();
                        throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "absent");
                    }
                    yield dirAttrs();
                }
                case "open" -> new SftpClient.CloseableHandle((String) a[0], new byte[] {1}) {
                    @Override public boolean isOpen() { return true; }
                    @Override public void close() {
                        // Fires watch right after staging succeeds and handle closes, before SftpUploader disarms.
                        cancel.cancel();
                    }
                };
                case "read" -> {
                    if (readCalls.getAndIncrement() == 0) {
                        byte[] dst = (byte[]) a[2];
                        int off = (Integer) a[3];
                        System.arraycopy(data, 0, dst, off, data.length);
                        yield data.length;
                    }
                    yield -1;
                }
                case "rename" -> {
                    renameAttempts.incrementAndGet();
                    throw new IOException("channel already closed");
                }
                default -> null;
            });

            UploadResult result = uploader.upload(stagingClient, lease, watch, req, okSource);
            assertThat(result).isEqualTo(new UploadResult.NotDispatched(TransferFailureCause.CANCELLED));
            assertThat(targetLstatCount.get()).as("must not enter replacer pre-replace lstat after fire").isEqualTo(1);
            assertThat(renameAttempts.get()).as("must not attempt rename after fire").isZero();
            assertThat(freshOpened.get()).isEqualTo(1);
            assertThat(freshRemoved.get()).isEqualTo(1);
            assertThat(discards.get()).isZero();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4250")
    @Test
    @DisplayName("SftpUploader handles cancellation at read-back EOF, Windows elevated cleanup fallback, and every elevated cleanup open failure")
    void sftpUploaderReadBackEofCancelAndElevatedCleanupFailureBoundaries() {
        SftpFailureClassifier classifier = new SftpFailureClassifier();
        RemotePathChecker checker = new RemotePathChecker((id, p) -> new PathPolicyDecision.NotApplicable(), classifier);
        AtomicReplacer replacer = new AtomicReplacer(checker, classifier, new SecureRandom(), FIXED_CLOCK);
        SpaceProbe spaceProbe = new SpaceProbe();
        byte[] data = "abc".getBytes(StandardCharsets.UTF_8);
        Digest digest = new Sha256Digester().digest(data);
        PayloadSource okSource = () -> new PayloadRead(Channels.newChannel(new ByteArrayInputStream(data)), data.length);

        AtomicInteger plainOpened = new AtomicInteger();
        AtomicInteger plainRemoved = new AtomicInteger();
        SftpClient plainCleanupClient = sftpProxy((p, m, a) -> {
            if ("remove".equals(m.getName())) {
                plainRemoved.incrementAndGet();
            }
            return null;
        });
        SftpChannels countingPlain = new SftpChannels() {
            @Override public SftpClient open(ClientSession session) {
                plainOpened.incrementAndGet();
                return plainCleanupClient;
            }
        };
        AtomicReference<SudoSftpChannels.Opening> sudoOpening = new AtomicReference<>();
        AtomicInteger sudoOpened = new AtomicInteger();
        SudoSftpChannels stubSudo = new SudoSftpChannels(countingPlain, classifier) {
            @Override public Opening open(ClientSession session, RemoteTarget target) {
                sudoOpened.incrementAndGet();
                return sudoOpening.get();
            }
        };
        SftpUploader uploader = new SftpUploader(checker, replacer, classifier, countingPlain, spaceProbe, stubSudo);

        // 1. Cancellation firing right at read-back EOF aborts before atomic replace and cleans up on a fresh plain channel
        AtomicInteger discards = new AtomicInteger();
        SessionLease lease = stubLease(discards);
        UploadRequest directReq = new UploadRequest(TARGET, new PosixRemotePath("/work/out.bin"), data.length, digest,
            OverwriteMode.FAIL_IF_EXISTS, new FileAccess.Direct(), new PathPolicyBinding.NoRootPolicy(), TransferLimits.defaults());
        CancelSource eofCancel = new CancelSource();
        try (TransferWatch watch = new TransferWatch(immediateScheduler(), FIXED_CLOCK, Duration.ofSeconds(10), eofCancel)) {
            SftpClient cancelAtEofClient = sftpProxy((p, m, a) -> switch (m.getName()) {
                case "lstat" -> {
                    if (((String) a[0]).endsWith("out.bin")) {
                        throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "absent");
                    }
                    yield dirAttrs();
                }
                case "open" -> dummyHandle((String) a[0]);
                case "read" -> {
                    if (((Long) a[1]) == 0) {
                        byte[] dst = (byte[]) a[2];
                        System.arraycopy(data, 0, dst, 0, data.length);
                        yield data.length;
                    }
                    eofCancel.cancel();
                    yield -1;
                }
                default -> null;
            });
            assertThat(uploader.upload(cancelAtEofClient, lease, watch, directReq, okSource))
                .isEqualTo(new UploadResult.NotDispatched(TransferFailureCause.CANCELLED));
            assertThat(plainOpened.get()).isEqualTo(1);
            assertThat(plainRemoved.get()).isEqualTo(1);
            assertThat(sudoOpened.get()).isZero();
        }

        // 2. Elevated upload with WindowsAdministratorCheck (non-sudo plan) cleans up via plain SFTP channel
        UploadRequest winAdminReq = new UploadRequest(TARGET, new WindowsRemotePath("C:/work/out.bin"), data.length, digest,
            OverwriteMode.FAIL_IF_EXISTS,
            new FileAccess.Elevated(new ElevationPlan.WindowsAdministratorCheck(new FixedRemoteCommand("admin", "whoami"))),
            new PathPolicyBinding.NoRootPolicy(), TransferLimits.defaults());
        CancelSource winCancel = new CancelSource();
        try (TransferWatch watch = new TransferWatch(immediateScheduler(), FIXED_CLOCK, Duration.ofSeconds(10), winCancel)) {
            SftpClient stopOnWrite = sftpProxy((p, m, a) -> switch (m.getName()) {
                case "lstat" -> {
                    if (((String) a[0]).endsWith("out.bin")) {
                        throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "absent");
                    }
                    yield dirAttrs();
                }
                case "open" -> dummyHandle((String) a[0]);
                case "write" -> {
                    winCancel.cancel();
                    yield null;
                }
                default -> null;
            });
            assertThat(uploader.upload(stopOnWrite, lease, watch, winAdminReq, okSource))
                .isEqualTo(new UploadResult.NotDispatched(TransferFailureCause.CANCELLED));
            assertThat(plainOpened.get()).isEqualTo(2);
            assertThat(plainRemoved.get()).isEqualTo(2);
            assertThat(sudoOpened.get()).isZero();
        }

        // 3. Elevated sudo cleanup channel Lost discards lease and reports Unconfirmed(CleanupUnconfirmed)
        UploadRequest sudoReq = new UploadRequest(TARGET, new PosixRemotePath("/work/out.bin"), data.length, digest,
            OverwriteMode.FAIL_IF_EXISTS,
            new FileAccess.Elevated(new ElevationPlan.SudoNonInteractive(new FixedRemoteCommand("sudo", "sudo -n true"))),
            new PathPolicyBinding.NoRootPolicy(), TransferLimits.defaults());
        sudoOpening.set(new SudoSftpChannels.Opening.Lost(new IOException("transport dropped")));
        CancelSource lostCancel = new CancelSource();
        try (TransferWatch watch = new TransferWatch(immediateScheduler(), FIXED_CLOCK, Duration.ofSeconds(10), lostCancel)) {
            SftpClient stopOnWrite = sftpProxy((p, m, a) -> switch (m.getName()) {
                case "lstat" -> {
                    if (((String) a[0]).endsWith("out.bin")) {
                        throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "absent");
                    }
                    yield dirAttrs();
                }
                case "open" -> dummyHandle((String) a[0]);
                case "write" -> {
                    lostCancel.cancel();
                    yield null;
                }
                default -> null;
            });
            UploadResult result = uploader.upload(stopOnWrite, lease, watch, sudoReq, okSource);
            assertThat(result).isInstanceOfSatisfying(UploadResult.Unconfirmed.class, u -> {
                assertThat(u.cleanup()).isEqualTo(CleanupState.INCOMPLETE);
                assertThat(u.cause()).isInstanceOf(UnconfirmedCause.CleanupUnconfirmed.class);
            });
            assertThat(discards.get()).isEqualTo(1);
        }

        // 4. Every non-lost elevated cleanup open failure preserves the session lease and reports CleanupUnconfirmed
        List<SudoSftpChannels.Opening> nonLostFailures = List.of(
            new SudoSftpChannels.Opening.NoServer(),
            new SudoSftpChannels.Opening.NotStarted(),
            new SudoSftpChannels.Opening.ChannelFailed(false),
            new SudoSftpChannels.Opening.LookRefused(TransferErrorCode.PERMISSION_DENIED)
        );
        for (SudoSftpChannels.Opening opening : nonLostFailures) {
            sudoOpening.set(opening);
            CancelSource failCancel = new CancelSource();
            try (TransferWatch watch = new TransferWatch(immediateScheduler(), FIXED_CLOCK, Duration.ofSeconds(10), failCancel)) {
                SftpClient stopOnWrite = sftpProxy((p, m, a) -> switch (m.getName()) {
                    case "lstat" -> {
                        if (((String) a[0]).endsWith("out.bin")) {
                            throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "absent");
                        }
                        yield dirAttrs();
                    }
                    case "open" -> dummyHandle((String) a[0]);
                    case "write" -> {
                        failCancel.cancel();
                        yield null;
                    }
                    default -> null;
                });
                UploadResult result = uploader.upload(stopOnWrite, lease, watch, sudoReq, okSource);
                assertThat(result).as(opening.getClass().getSimpleName()).isInstanceOfSatisfying(UploadResult.Unconfirmed.class, u -> {
                    assertThat(u.cleanup()).isEqualTo(CleanupState.INCOMPLETE);
                    assertThat(u.cause()).isInstanceOfSatisfying(UnconfirmedCause.CleanupUnconfirmed.class, c ->
                        assertThat(c.leftoverName()).startsWith(".opermand-").endsWith(".part"));
                });
            }
        }
        assertThat(discards.get()).isEqualTo(1);

        // 5. General (non-sudo) cleanup channel open() IOException discards the session lease and reports CleanupUnconfirmed
        SftpChannels failingPlain = new SftpChannels() {
            @Override public SftpClient open(ClientSession session) throws IOException {
                throw new IOException("cleanup channel open dropped");
            }
        };
        SftpUploader failingPlainUploader = new SftpUploader(checker, replacer, classifier, failingPlain, spaceProbe, stubSudo);
        CancelSource plainOpenFailCancel = new CancelSource();
        try (TransferWatch watch = new TransferWatch(immediateScheduler(), FIXED_CLOCK, Duration.ofSeconds(10), plainOpenFailCancel)) {
            SftpClient stopOnWrite = sftpProxy((p, m, a) -> switch (m.getName()) {
                case "lstat" -> {
                    if (((String) a[0]).endsWith("out.bin")) {
                        throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "absent");
                    }
                    yield dirAttrs();
                }
                case "open" -> dummyHandle((String) a[0]);
                case "write" -> {
                    plainOpenFailCancel.cancel();
                    yield null;
                }
                default -> null;
            });
            UploadResult result = failingPlainUploader.upload(stopOnWrite, lease, watch, directReq, okSource);
            assertThat(result).isInstanceOfSatisfying(UploadResult.Unconfirmed.class, u -> {
                assertThat(u.cleanup()).isEqualTo(CleanupState.INCOMPLETE);
                assertThat(u.cause()).isInstanceOfSatisfying(UnconfirmedCause.CleanupUnconfirmed.class, c ->
                    assertThat(c.leftoverName()).startsWith(".opermand-").endsWith(".part"));
            });
            assertThat(discards.get()).isEqualTo(2);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4251")
    @Test
    @DisplayName("GuardedSftpClient.guarding attaches cleanup RuntimeException as suppressed without masking primary IOException")
    void guardedSftpClientAttachesCleanupFailureAsSuppressed() {
        ClientChannel dummyChannel = (ClientChannel) Proxy.newProxyInstance(
            ClientChannel.class.getClassLoader(),
            new Class<?>[] {ClientChannel.class},
            (p, m, a) -> switch (m.getName()) {
                case "equals" -> p == a[0];
                case "hashCode" -> System.identityHashCode(p);
                case "toString" -> "stub-dummy-channel";
                default -> null;
            }
        );
        org.apache.sshd.client.future.OpenFuture failingFuture = (org.apache.sshd.client.future.OpenFuture) Proxy.newProxyInstance(
            org.apache.sshd.client.future.OpenFuture.class.getClassLoader(),
            new Class<?>[] {org.apache.sshd.client.future.OpenFuture.class},
            (p, m, a) -> switch (m.getName()) {
                case "cancel" -> throw new IllegalStateException("cleanup cancel failure");
                case "equals" -> p == a[0];
                case "hashCode" -> System.identityHashCode(p);
                case "toString" -> "stub-failing-open-future";
                default -> false;
            }
        );
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> GuardedSftpClient.guarding(() -> {
            GuardedSftpClient.CURRENT.set(new GuardedSftpClient.Opening(dummyChannel, failingFuture));
            throw new IOException("primary sftp open failure");
        }))
            .isInstanceOf(IOException.class)
            .hasMessage("primary sftp open failure")
            .satisfies(ex -> {
                assertThat(ex.getSuppressed()).hasSize(1);
                assertThat(ex.getSuppressed()[0]).isInstanceOf(IllegalStateException.class).hasMessage("cleanup cancel failure");
            });
    }
}
