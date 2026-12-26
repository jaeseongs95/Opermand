package io.github.jaeseongs95.opermand.ssh.forward;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.app.remote.ExecutionControl;
import io.github.jaeseongs95.opermand.app.remote.ExecutionLimits;
import io.github.jaeseongs95.opermand.app.remote.ForwardOpenResult;
import io.github.jaeseongs95.opermand.app.remote.ForwardRequest;
import io.github.jaeseongs95.opermand.app.remote.RemoteTarget;
import io.github.jaeseongs95.opermand.app.remote.TransferFailureCause;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.CleanupState;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.ssh.session.ChannelLease;
import io.github.jaeseongs95.opermand.ssh.session.ChannelOpening;
import io.github.jaeseongs95.opermand.ssh.session.TestChannelLeases;
import io.github.jaeseongs95.opermand.ssh.testkit.AdapterFixture;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.sshd.client.channel.ChannelDirectTcpip;
import org.apache.sshd.client.future.DefaultOpenFuture;
import org.apache.sshd.client.future.OpenFuture;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.future.CloseFuture;
import org.apache.sshd.common.util.net.SshdSocketAddress;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.core.task.TaskExecutor;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.Trigger;
import org.springframework.util.unit.DataSize;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
@Timeout(60)
class ForwardBoundaryTest {

    private static final RemoteTarget TARGET = new RemoteTarget(
        new TargetId("fwd-host"), TargetRevision.of("a".repeat(64)), new ProfileAlias("main"), AccessMode.READ_WRITE);
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-01T12:00:00Z"), ZoneOffset.UTC);

    private static ClientSession stubSession(boolean open, boolean throwOnRemoveListener,
                                             ChannelDirectTcpip directChannel, IOException createError) {
        return (ClientSession) Proxy.newProxyInstance(
            ClientSession.class.getClassLoader(),
            new Class<?>[] {ClientSession.class},
            (p, m, a) -> switch (m.getName()) {
                case "isOpen" -> open;
                case "removeSessionListener" -> {
                    if (throwOnRemoveListener) {
                        throw new RuntimeException("remove listener boom");
                    }
                    yield null;
                }
                case "createDirectTcpipChannel" -> {
                    if (createError != null) {
                        throw createError;
                    }
                    yield directChannel;
                }
                case "equals" -> p == a[0];
                case "hashCode" -> System.identityHashCode(p);
                case "toString" -> "stub-forward-session";
                default -> null;
            });
    }

    private static ChannelDirectTcpip stubDirectChannel(boolean completeCloseImmediately, IOException openError) {
        SshdSocketAddress addr = new SshdSocketAddress("127.0.0.1", 8080);
        return new ChannelDirectTcpip(addr, addr) {
            @Override
            public OpenFuture open() throws IOException {
                if (openError != null) {
                    throw openError;
                }
                DefaultOpenFuture f = new DefaultOpenFuture("open", new Object());
                f.setOpened();
                return f;
            }

            @Override
            protected org.apache.sshd.common.Closeable getInnerCloseable() {
                return new org.apache.sshd.common.util.closeable.AbstractCloseable() {
                    @Override
                    protected CloseFuture doCloseGracefully() {
                        if (completeCloseImmediately) {
                            return super.doCloseGracefully();
                        }
                        // Return an uncompleted CloseFuture so await(grace) times out and triggers close(true)
                        return new org.apache.sshd.common.future.DefaultCloseFuture("pending", new Object());
                    }
                };
            }

            @Override
            public InputStream getInvertedOut() {
                return new ByteArrayInputStream(new byte[0]);
            }

            @Override
            public OutputStream getInvertedIn() {
                return new ByteArrayOutputStream();
            }
        };
    }

    private static TaskScheduler noopScheduler() {
        return new TaskScheduler() {
            @Override public @NonNull ScheduledFuture<?> schedule(@NonNull Runnable task, @NonNull Instant startTime) {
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

    private static ChannelLease leaseOf(ClientSession session) {
        return TestChannelLeases.create(session, false, 3, FIXED_CLOCK).lease();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4190")
    @Test
    @DisplayName("LocalForward handles already-closed session on start, rejected executor, runtime error in release, and close/await failures")
    void localForwardStartReleaseAndCloseErrorPaths() throws Exception {
        AtomicInteger execCalls = new AtomicInteger();
        TaskExecutor rejectSecond = task -> {
            if (execCalls.incrementAndGet() >= 2) {
                throw new RejectedExecutionException("full");
            }
            task.run();
        };
        ServerSocket closedAcceptListener = new ServerSocket(0) {
            @Override public Socket accept() throws IOException { throw new IOException("closed"); }
        };
        ChannelDirectTcpip okCh = stubDirectChannel(true, null);
        LocalForward fwd1 = new LocalForward(leaseOf(stubSession(false, false, okCh, null)), okCh, closedAcceptListener, Duration.ofMillis(50), rejectSecond);
        fwd1.start();
        assertThat(fwd1.release()).isEqualTo(CleanupState.COMPLETE);

        ServerSocket dummyListener = new ServerSocket(0);
        LocalForward fwdBoom = new LocalForward(leaseOf(stubSession(true, true, okCh, null)), okCh, dummyListener, Duration.ofMillis(50), Runnable::run);
        assertThat(fwdBoom.release()).isEqualTo(CleanupState.INCOMPLETE);
        dummyListener.close();

        // Pending closeFuture times out -> returns INCOMPLETE; interrupted thread -> InterruptedIOException -> INCOMPLETE
        ServerSocket ls1 = new ServerSocket(0);
        ChannelDirectTcpip chPending = stubDirectChannel(false, null);
        LocalForward fwdPending = new LocalForward(leaseOf(stubSession(true, false, chPending, null)), chPending, ls1, Duration.ofMillis(30), Runnable::run);
        assertThat(fwdPending.release()).isEqualTo(CleanupState.INCOMPLETE);

        ServerSocket ls2 = new ServerSocket(0);
        ChannelDirectTcpip chInt = stubDirectChannel(false, null);
        LocalForward fwdInt = new LocalForward(leaseOf(stubSession(true, false, chInt, null)), chInt, ls2, Duration.ofSeconds(1), Runnable::run);
        Thread.currentThread().interrupt();
        assertThat(fwdInt.release()).isEqualTo(CleanupState.INCOMPLETE);
        assertThat(Thread.interrupted()).isTrue();

        ExecutorService pool = Executors.newSingleThreadExecutor();
        CountDownLatch blockTask = new CountDownLatch(1);
        CountDownLatch taskStarted = new CountDownLatch(1);
        try {
            ServerSocket blockingListener = new ServerSocket(0) {
                @Override public Socket accept() throws IOException {
                    taskStarted.countDown();
                    try {
                        if (!blockTask.await(5, TimeUnit.SECONDS)) {
                            throw new IOException("block wait timed out");
                        }
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                    throw new IOException("unblocked");
                }
            };
            LocalForward fwdTimeout = new LocalForward(leaseOf(stubSession(true, false, okCh, null)), okCh, blockingListener, Duration.ofMillis(25), pool::execute);
            fwdTimeout.start();
            assertThat(taskStarted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(fwdTimeout.release()).isEqualTo(CleanupState.INCOMPLETE);
        } finally {
            blockTask.countDown();
            pool.shutdownNow();
            assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }

        AtomicBoolean acceptedClosed = new AtomicBoolean();
        Socket closingSocket = new Socket() {
            @Override public void close() { acceptedClosed.set(true); }
            @Override public InputStream getInputStream() throws IOException { throw new IOException("bad stream"); }
            @Override public void shutdownOutput() throws IOException { throw new IOException("shutdown fail"); }
        };
        ServerSocket oneShot = new ServerSocket(0) {
            @Override public Socket accept() { return closingSocket; }
            @Override public void close() throws IOException { throw new IOException("listener close fail"); }
        };
        LocalForward fwdAlreadyClosing = new LocalForward(leaseOf(stubSession(true, false, okCh, null)), okCh, oneShot, Duration.ofMillis(30), Runnable::run);
        fwdAlreadyClosing.release();
        fwdAlreadyClosing.acceptOne();
        assertThat(acceptedClosed).isTrue();

        acceptedClosed.set(false);
        LocalForward fwdStreamErr = new LocalForward(leaseOf(stubSession(true, false, okCh, null)), okCh, oneShot, Duration.ofMillis(30), Runnable::run);
        fwdStreamErr.acceptOne();
        assertThat(acceptedClosed).as("stream failure closes accepted socket").isTrue();
        assertThat(fwdStreamErr.release()).isEqualTo(CleanupState.COMPLETE);

        AtomicBoolean spawnRan = new AtomicBoolean();
        org.assertj.core.api.Assertions.assertThatCode(() -> fwdStreamErr.spawn(() -> {
            spawnRan.set(true);
            throw new RuntimeException("pump boom");
        })).doesNotThrowAnyException();
        assertThat(spawnRan).isTrue();

        LocalForward.shutdownOutputQuietly(null);
        LocalForward.shutdownOutputQuietly(closingSocket);
        Socket closedSock = new Socket();
        closedSock.close();
        LocalForward.shutdownOutputQuietly(closedSock);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4191")
    @Test
    @DisplayName("MinaRemoteForwarder covers post-acquire cancel, channel create/open failures, start rejection, and closeQuietly")
    void minaRemoteForwarderErrorPaths() throws Exception {
        ForwardRequest req = new ForwardRequest(TARGET, "127.0.0.1", 8080,
            new ExecutionLimits(Duration.ofSeconds(5), Duration.ofMillis(50), DataSize.ofKilobytes(64)));

        try (AdapterFixture adapter = AdapterFixture.start(AdapterFixture.defaultSettings())) {
            ChannelOpening opening = new ChannelOpening(noopScheduler(), FIXED_CLOCK);
            MinaRemoteForwarder fwd = new MinaRemoteForwarder(adapter.pool(), opening, noopScheduler(), Runnable::run, FIXED_CLOCK);

            CancelSource cancelled = new CancelSource();
            cancelled.cancel();
            TestChannelLeases.Handle hCancel = TestChannelLeases.create(stubSession(true, false, null, null), false, 3, FIXED_CLOCK);
            assertThat(fwd.openOn(req, new ExecutionControl(cancelled, () -> { }), hCancel.lease()))
                .isEqualTo(new ForwardOpenResult.Refused(TransferFailureCause.CANCELLED));

            TestChannelLeases.Handle hCreateLive = TestChannelLeases.create(stubSession(true, false, null, new IOException("no ch")), false, 3, FIXED_CLOCK);
            assertThat(fwd.openOn(req, new ExecutionControl(new CancelSource(), () -> { }), hCreateLive.lease()))
                .isEqualTo(new ForwardOpenResult.Refused(TransferFailureCause.CHANNEL_OPEN_FAILED));

            TestChannelLeases.Handle hCreateDead = TestChannelLeases.create(stubSession(false, false, null, new IOException("dead")), false, 3, FIXED_CLOCK);
            assertThat(fwd.openOn(req, new ExecutionControl(new CancelSource(), () -> { }), hCreateDead.lease()))
                .isEqualTo(new ForwardOpenResult.Refused(TransferFailureCause.TRANSPORT_LOST));
            assertThat(hCreateDead.retired()).isTrue();

            ChannelDirectTcpip openFailsCh = stubDirectChannel(true, new IOException("write fail"));
            TestChannelLeases.Handle hOpenFail = TestChannelLeases.create(stubSession(true, false, openFailsCh, null), false, 3, FIXED_CLOCK);
            assertThat(fwd.openOn(req, new ExecutionControl(new CancelSource(), () -> { }), hOpenFail.lease()))
                .isEqualTo(new ForwardOpenResult.Refused(TransferFailureCause.CHANNEL_OPEN_FAILED));

            MinaRemoteForwarder rejectingFwd = new MinaRemoteForwarder(adapter.pool(), opening, noopScheduler(),
                _ -> { throw new RejectedExecutionException("busy"); }, FIXED_CLOCK);
            ChannelDirectTcpip okCh = stubDirectChannel(true, null);
            TestChannelLeases.Handle hStartFail = TestChannelLeases.create(stubSession(true, false, okCh, null), false, 3, FIXED_CLOCK);
            assertThat(rejectingFwd.openOn(req, new ExecutionControl(new CancelSource(), () -> { }), hStartFail.lease()))
                .isEqualTo(new ForwardOpenResult.Refused(TransferFailureCause.LOCAL_IO_FAILED));

            ServerSocket failingClose = new ServerSocket(0) {
                @Override public void close() throws IOException { throw new IOException("close fail"); }
            };
            MinaRemoteForwarder.closeQuietly(failingClose);

            // RuntimeException during channel open wait attaches channel.close(true) failure as suppressed
            SshdSocketAddress addr = new SshdSocketAddress("127.0.0.1", 8080);
            ChannelDirectTcpip runtimeFailChannel = runtimeFailDirectChannel(addr);
            TestChannelLeases.Handle hRuntimeFail = TestChannelLeases.create(stubSession(true, false, runtimeFailChannel, null), false, 3, FIXED_CLOCK);
            org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> fwd.openOn(req, new ExecutionControl(new CancelSource(), () -> { }), hRuntimeFail.lease())
            )
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("primary forward open runtime failure")
                .satisfies(ex -> {
                    assertThat(ex.getSuppressed()).hasSize(1);
                    assertThat(ex.getSuppressed()[0]).isInstanceOf(IllegalArgumentException.class).hasMessage("channel close runtime failure");
                });
        }
    }

    private static ChannelDirectTcpip runtimeFailDirectChannel(SshdSocketAddress addr) {
        return new ChannelDirectTcpip(addr, addr) {
            @Override
            public OpenFuture open() {
                return new DefaultOpenFuture("open", new Object()) {
                    @Override
                    public OpenFuture addListener(org.apache.sshd.common.future.SshFutureListener<OpenFuture> listener) {
                        throw new IllegalStateException("primary forward open runtime failure");
                    }
                };
            }

            @Override
            protected void preClose() {
                throw new IllegalArgumentException("channel close runtime failure");
            }
        };
    }
}
