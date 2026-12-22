package io.github.jaeseongs95.opermand.ssh.sftp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;

import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.app.remote.TransferFailureCause;
import io.github.jaeseongs95.opermand.ssh.testkit.EmbeddedSshServer;
import io.github.jaeseongs95.opermand.ssh.testkit.SshTestClient;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.channel.ChannelSubsystem;
import org.apache.sshd.client.config.hosts.HostConfigEntryResolver;
import org.apache.sshd.client.future.OpenFuture;
import org.apache.sshd.client.keyverifier.AcceptAllServerKeyVerifier;
import org.apache.sshd.client.session.ClientConnectionService;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.client.session.ClientSessionImpl;
import org.apache.sshd.client.session.SessionFactory;
import org.apache.sshd.common.AttributeRepository;
import org.apache.sshd.common.Closeable;
import org.apache.sshd.common.SshConstants;
import org.apache.sshd.common.channel.Channel;
import org.apache.sshd.common.channel.ChannelAsyncOutputStream;
import org.apache.sshd.common.channel.ChannelListener;
import org.apache.sshd.common.future.CancelFuture;
import org.apache.sshd.common.future.CloseFuture;
import org.apache.sshd.common.future.DefaultCloseFuture;
import org.apache.sshd.common.future.SshFutureListener;
import org.apache.sshd.common.io.AbstractIoWriteFuture;
import org.apache.sshd.common.io.IoSession;
import org.apache.sshd.common.io.IoWriteFuture;
import org.apache.sshd.common.session.Session;
import org.apache.sshd.common.util.buffer.Buffer;
import org.apache.sshd.common.util.threads.CloseableExecutorService;
import org.apache.sshd.common.util.threads.ThreadUtils;
import org.apache.sshd.server.Environment;
import org.apache.sshd.server.ExitCallback;
import org.apache.sshd.server.channel.ChannelSession;
import org.apache.sshd.server.command.Command;
import org.apache.sshd.server.command.CommandFactory;
import org.apache.sshd.server.subsystem.SubsystemFactory;
import org.apache.sshd.sftp.SftpModuleProperties;
import org.apache.sshd.sftp.client.SftpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * The SFTP channel whose open the client gave up: MINA's client constructor waits for the answer of the server to the open of the channel for
 * {@code SFTP_CHANNEL_OPEN_TIMEOUT} and throws when it runs out, without closing the channel, which the server then confirms late and keeps. The test server holds the
 * open until the test releases it, so the late confirmation is made by the test and not by a race.
 */
@Timeout(120)
class SftpChannelLeakTest {

    private static final Logger LOG = LoggerFactory.getLogger(SftpChannelLeakTest.class);
    private static final Duration WAIT = Duration.ofSeconds(30);

    @TempDir
    Path root;

    private SshTestClient client;
    private EmbeddedSshServer server;
    private ClientSession session;

    @BeforeEach
    void connect() throws IOException {
        server = EmbeddedSshServer.builder().password(TestSessions.USER, TestSessions.PASSWORD).sftp(root).start();
        client = SshTestClient.startAcceptingAnyHostKey();
        SftpModuleProperties.SFTP_CHANNEL_OPEN_TIMEOUT.set(client.sshClient(), Duration.ofMillis(500));
        session = client.open(server, TestSessions.USER, TestSessions.PASSWORD);
    }

    @AfterEach
    void disconnect() throws IOException {
        session.close(true);
        client.close();
        server.close();
    }

    @Test
    @DisplayName("an SFTP channel whose open timed out is closed when the server confirms it late: the server gets a close and no channel is left on the live session")
    void aTimedOutOpenLeavesNoChannel() throws Exception {
        CompletableFuture<Void> release = server.holdChannelOpens();

        assertThatThrownBy(() -> new SftpChannels().open(session)).as("the server does not answer the open within 500 ms").isInstanceOf(IOException.class);
        assertThat(session.isOpen()).as("a wait that ran out is no reason to drop a live session").isTrue();
        release.complete(null);

        assertThat(server.closedChannels().await(1, WAIT)).as("the late channel is closed by the client, with a close that the server receives").hasSize(1);
        // The session still works: a new channel opens and speaks SFTP.
        try (SftpClient later = new SftpChannels().open(session)) {
            assertThat(later.stat("/").isDirectory()).isTrue();
        }
    }

    @Test
    @DisplayName("a cancel that comes while the SFTP channel is being opened ends the wait at once: it does not run the 20 seconds of SFTP_CHANNEL_OPEN_TIMEOUT, the watch says CANCELLED, and the late channel is still closed")
    void aCancelEndsTheWaitForTheOpen() throws Exception {
        SftpModuleProperties.SFTP_CHANNEL_OPEN_TIMEOUT.set(client.sshClient(), Duration.ofSeconds(20));
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setDaemon(true);
        scheduler.initialize();
        try {
            CancelSource cancel = new CancelSource();
            TransferWatch watch = new TransferWatch(scheduler, Clock.systemUTC(), Duration.ofSeconds(120), cancel);
            CompletableFuture<Void> release = server.holdChannelOpens();
            // The server has the request and holds it: the client is waiting for the answer when the cancel comes (an event, not a sleep).
            CompletableFuture<Void> cancelled = server.channelOpenRequests().whenAtLeast(1).thenAccept(_ -> cancel.cancel());
            long started = System.nanoTime();

            assertThatThrownBy(() -> new SftpChannels().open(session, watch)).isInstanceOf(IOException.class);

            assertThat(Duration.ofNanos(System.nanoTime() - started)).as("the wait ended with the cancel, not with the 20 second time limit").isLessThan(Duration.ofSeconds(10));
            cancelled.get(WAIT.toSeconds(), TimeUnit.SECONDS);
            assertThat(cancelled).isCompleted();
            assertThat(watch.fired()).contains(TransferFailureCause.CANCELLED);
            release.complete(null);
            assertThat(server.closedChannels().await(1, WAIT)).as("the channel that the server confirms late is closed").hasSize(1);
        } finally {
            scheduler.shutdown();
        }
    }

    @Test
    @DisplayName("a cancel that arrives after channel open while DefaultSftpClient.init awaits SSH_FXP_VERSION closes the channel immediately instead of waiting 20s")
    void aCancelDuringInitEndsWaitImmediatelyAndClosesChannel() throws Exception {
        SftpModuleProperties.SFTP_CHANNEL_OPEN_TIMEOUT.set(client.sshClient(), Duration.ofSeconds(20));
        CompletableFuture<Void> initStarted = new CompletableFuture<>();
        SubsystemFactory silentSftp = new SubsystemFactory() {
            @Override
            public String getName() {
                return "sftp";
            }

            @Override
            public Command createSubsystem(ChannelSession channel) {
                return new Command() {
                    @Override
                    public void setInputStream(InputStream in) {
                    }

                    @Override
                    public void setOutputStream(OutputStream out) {
                    }

                    @Override
                    public void setErrorStream(OutputStream err) {
                    }

                    @Override
                    public void setExitCallback(ExitCallback callback) {
                    }

                    @Override
                    public void start(ChannelSession sessionChannel, Environment env) {
                        initStarted.complete(null);
                    }

                    @Override
                    public void destroy(ChannelSession sessionChannel) {
                    }
                };
            }
        };
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setDaemon(true);
        scheduler.initialize();
        try (EmbeddedSshServer silentServer = EmbeddedSshServer.builder()
                .password(TestSessions.USER, TestSessions.PASSWORD)
                .customize(sshd -> sshd.setSubsystemFactories(List.of(silentSftp)))
                .start();
             ClientSession silentSession = client.open(silentServer, TestSessions.USER, TestSessions.PASSWORD)) {
            CancelSource cancel = new CancelSource();
            try (TransferWatch watch = new TransferWatch(scheduler, Clock.systemUTC(), Duration.ofSeconds(120), cancel)) {
                initStarted.thenRun(cancel::cancel);
                long started = System.nanoTime();

                assertThatThrownBy(() -> new SftpChannels(Duration.ofMillis(400)).open(silentSession, watch)).isInstanceOf(IOException.class);

                assertThat(Duration.ofNanos(System.nanoTime() - started)).as("the init wait ended promptly on cancel rather than waiting 20 seconds").isLessThan(Duration.ofSeconds(5));
                assertThat(watch.fired()).contains(TransferFailureCause.CANCELLED);
                assertThat(silentServer.closedChannels().await(1, WAIT)).hasSize(1);
            }
        } finally {
            scheduler.shutdown();
        }
    }

    @Test
    @DisplayName("DefaultSftpClient init failure calling close(true) after cancel before handleOpenSuccess runs close(false) still sends SSH_MSG_CHANNEL_CLOSE")
    void closeImmediatelyDuringInitAfterCancelStillSendsChannelClose() throws Exception {
        SftpModuleProperties.SFTP_CHANNEL_OPEN_TIMEOUT.set(client.sshClient(), Duration.ofSeconds(20));
        SubsystemFactory silentSftp = silentSftpSubsystem(new CompletableFuture<>());
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setDaemon(true);
        scheduler.initialize();
        try (EmbeddedSshServer silentServer = EmbeddedSshServer.builder()
                .password(TestSessions.USER, TestSessions.PASSWORD)
                .customize(sshd -> sshd.setSubsystemFactories(List.of(silentSftp)))
                .start();
             ClientSession silentSession = client.open(silentServer, TestSessions.USER, TestSessions.PASSWORD)) {
            CancelSource cancel = new CancelSource();
            try (TransferWatch watch = new TransferWatch(scheduler, Clock.systemUTC(), Duration.ofSeconds(120), cancel)) {
                // Simulate handleOpenSuccess having already set opened (waking DefaultSftpClient.init()) while
                // still preempted before calling channel.close(false): giveUp sees isOpened()==false and only cancels
                // the OpenFuture, then DefaultSftpClient's catch block immediately calls channel.close(true).
                assertThatThrownBy(() -> {
                    try (SftpClient opened = GuardedSftpClient.whenOpening(
                        opening -> watch.interruptWith(() -> GuardedSftpClient.giveUp(
                            new GuardedSftpClient.Opening(opening.channel(), notYetOpenedView(opening.future())),
                            watch,
                            Duration.ofSeconds(5)
                        )),
                        () -> GuardedSftpClient.guarding(() -> new GuardedSftpClient(silentSession) {
                            @Override
                            protected Buffer waitForInitResponse(CompletableFuture<Buffer> reply, Duration initializationTimeout) throws IOException {
                                cancel.cancel();
                                throw new EOFException("simulated init failure winning race over handleOpenSuccess close(false)");
                            }
                        })
                    )) {
                        fail("expected IOException during init, got %s", opened);
                    }
                }).isInstanceOf(IOException.class);

                assertThat(watch.fired()).contains(TransferFailureCause.CANCELLED);
                assertThat(silentServer.closedChannels().await(1, Duration.ofSeconds(3)))
                    .as("DefaultSftpClient's close(true) must not suppress SSH_MSG_CHANNEL_CLOSE after cancel")
                    .hasSize(1);
            }
        } finally {
            scheduler.shutdown();
        }
    }

    private static OpenFuture notYetOpenedView(OpenFuture delegate) {
        return new OpenFuture() {
            @Override
            public boolean isOpened() {
                return false;
            }

            @Override
            public Throwable getException() {
                return delegate.getException();
            }

            @Override
            public void setOpened() {
                delegate.setOpened();
            }

            @Override
            public void setException(Throwable exception) {
                delegate.setException(exception);
            }

            @Override
            public CancelFuture cancel() {
                return delegate.cancel();
            }

            @Override
            public boolean isCanceled() {
                return delegate.isCanceled();
            }

            @Override
            public CancelFuture getCancellation() {
                return delegate.getCancellation();
            }

            @Override
            public boolean isDone() {
                return delegate.isDone();
            }

            @Override
            public Object getId() {
                return delegate.getId();
            }

            @Override
            public OpenFuture addListener(SshFutureListener<OpenFuture> listener) {
                delegate.addListener(listener);
                return this;
            }

            @Override
            public OpenFuture removeListener(SshFutureListener<OpenFuture> listener) {
                delegate.removeListener(listener);
                return this;
            }

            @Override
            public OpenFuture verify(long timeoutMillis) throws IOException {
                delegate.verify(timeoutMillis);
                return this;
            }

            @Override
            public OpenFuture verify(long timeoutMillis, org.apache.sshd.common.future.CancelOption... options) throws IOException {
                delegate.verify(timeoutMillis, options);
                return this;
            }

            @Override
            public boolean await(long timeoutMillis) throws IOException {
                return delegate.await(timeoutMillis);
            }

            @Override
            public boolean await(long timeoutMillis, org.apache.sshd.common.future.CancelOption... options) throws IOException {
                return delegate.await(timeoutMillis, options);
            }

            @Override
            public boolean awaitUninterruptibly(long timeoutMillis) {
                return delegate.awaitUninterruptibly(timeoutMillis);
            }

            @Override
            public boolean awaitUninterruptibly(long timeoutMillis, org.apache.sshd.common.future.CancelOption... options) {
                return delegate.awaitUninterruptibly(timeoutMillis, options);
            }
        };
    }

    @Test
    @DisplayName("an abandoned SFTP channel whose async EOF never completes after cancel is force-closed locally after stop grace with zero post-grace close packets")
    void stalledAsyncEofAfterCancelIsStillForcedAfterGrace() throws Exception {
        CountDownLatch eofEntered = new CountDownLatch(1);
        CountDownLatch releaseEof = new CountDownLatch(1);
        CompletableFuture<Void> closed = new CompletableFuture<>();
        PacketProbe probe = new PacketProbe();
        SubsystemFactory silentSftp = silentSftpSubsystem(new CompletableFuture<>());
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setDaemon(true);
        scheduler.initialize();
        try (RecordingClient recordingClient = newRecordingClient(probe);
             EmbeddedSshServer silentServer = EmbeddedSshServer.builder()
                .password(TestSessions.USER, TestSessions.PASSWORD)
                .customize(sshd -> sshd.setSubsystemFactories(List.of(silentSftp)))
                .start();
             ClientSession silentSession = recordingClient.open(silentServer)) {
            SftpModuleProperties.SFTP_CHANNEL_OPEN_TIMEOUT.set(recordingClient.sshClient(), Duration.ofSeconds(20));
            silentSession.addChannelListener(new ChannelListener() {
                @Override
                public void channelInitialized(Channel channel) {
                    channel.addCloseFutureListener(_ -> closed.complete(null));
                }
            });
            CancelSource cancel = new CancelSource();
            try (TransferWatch watch = new TransferWatch(scheduler, Clock.systemUTC(), Duration.ofSeconds(120), cancel)) {
                assertThatThrownBy(() -> {
                    try (SftpClient opened = GuardedSftpClient.whenOpening(
                        opening -> watch.interruptWith(() -> GuardedSftpClient.giveUp(opening, watch, Duration.ofMillis(250))),
                        () -> GuardedSftpClient.guarding(() -> new GuardedSftpClient(silentSession) {
                        @Override
                        protected ChannelSubsystem createSftpChannelSubsystem(ClientSession session) {
                            return new NotedChannel() {
                                @Override
                                void forceCloseImmediately() {
                                    probe.graceFired.set(true);
                                    super.forceCloseImmediately();
                                }

                                @Override
                                protected ChannelAsyncOutputStream createAsyncInput(Session s) {
                                    return new ChannelAsyncOutputStream(this, SshConstants.SSH_MSG_CHANNEL_DATA) {
                                        private final AtomicReference<DefaultCloseFuture> pendingGraceful = new AtomicReference<>();

                                        @Override
                                        protected CloseFuture doCloseGracefully() {
                                            DefaultCloseFuture result = new DefaultCloseFuture(getChannelId(), futureLock);
                                            pendingGraceful.set(result);
                                            eofEntered.countDown();
                                            Thread.ofVirtual().start(() -> {
                                                try {
                                                    if (releaseEof.await(10, TimeUnit.SECONDS)) {
                                                        result.setClosed();
                                                    }
                                                } catch (InterruptedException ex) {
                                                    Thread.currentThread().interrupt();
                                                }
                                            });
                                            return result;
                                        }

                                        @Override
                                        protected void doCloseImmediately() {
                                            super.doCloseImmediately();
                                            // Match real ChannelAsyncOutputStream.shutdown() -> terminateFuture(), which completes the
                                            // pending graceful future synchronously when closeAsyncStreamsImmediately() runs.
                                            DefaultCloseFuture pending = pendingGraceful.get();
                                            if (pending != null) {
                                                pending.setClosed();
                                            }
                                        }
                                    };
                                }
                            };
                        }

                        @Override
                        protected Buffer waitForInitResponse(CompletableFuture<Buffer> reply, Duration initializationTimeout) throws IOException {
                            cancel.cancel();
                            try {
                                assertThat(eofEntered.await(5, TimeUnit.SECONDS)).isTrue();
                            } catch (InterruptedException ex) {
                                Thread.currentThread().interrupt();
                                throw new IOException("interrupted waiting for async EOF close hook", ex);
                            }
                            throw new EOFException("simulated init failure while async EOF stays stalled");
                        }
                        })
                    )) {
                        fail("expected IOException while async EOF stalled, got %s", opened);
                    }
                }).isInstanceOf(IOException.class);

                closed.get(5, TimeUnit.SECONDS);
                assertThat(closed).isCompleted();
                assertThat(probe.graceFired.get()).isTrue();
                assertThat(probe.closePacketsAfterGrace.get())
                    .as("forceCloseImmediately must mark gracefulFuture closed before closing async streams so no SSH_MSG_CHANNEL_CLOSE is sent after grace")
                    .isZero();
                assertThat(probe.closePackets.get())
                    .as("when async EOF stays stalled past stop grace, at most one close packet may be sent before grace expires")
                    .isLessThanOrEqualTo(1);
            }
        } finally {
            releaseEof.countDown();
            scheduler.shutdown();
        }
    }

    @Test
    @DisplayName("concurrent uninitialized getInnerCloseable, close(false), and close(true) return one instance and send exactly one SSH_MSG_CHANNEL_CLOSE")
    void concurrentGracefulAndImmediateCloseSendAtMostOneClosePacket() throws Exception {
        SubsystemFactory versionSftp = sftpVersionSubsystem();
        CommandFactory versionExec = (_, _) -> sftpVersionCommand();
        for (boolean elevated : new boolean[] {false, true}) {
            for (int round = 0; round < 5; round++) {
                PacketProbe probe = new PacketProbe();
                AtomicReference<GuardedSftpClient.NotedChannel> captured = new AtomicReference<>();
                try (RecordingClient recordingClient = newRecordingClient(probe);
                     EmbeddedSshServer versionServer = EmbeddedSshServer.builder()
                        .password(TestSessions.USER, TestSessions.PASSWORD)
                        .customize(sshd -> {
                            sshd.setSubsystemFactories(List.of(versionSftp));
                            sshd.setCommandFactory(versionExec);
                        })
                        .start();
                     ClientSession recordingSession = recordingClient.open(versionServer)) {
                    recordingSession.addChannelListener(new ChannelListener() {
                        @Override
                        public void channelInitialized(Channel channel) {
                            if (channel instanceof GuardedSftpClient.NotedChannel noted) {
                                captured.set(noted);
                            }
                        }
                    });
                    try (SftpClient _ = elevated
                        ? ExecSftpClient.open(recordingSession, "sudo -n /usr/lib/sftp-server")
                        : GuardedSftpClient.open(recordingSession)) {
                        GuardedSftpClient.NotedChannel noted = captured.get();
                        assertThat(noted).isNotNull();
                        // Deliberately do NOT call noted.getInnerCloseable() before the barrier so concurrent first initialization is exercised.
                        Set<Closeable> seenCloseables = ConcurrentHashMap.newKeySet();
                        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
                            try {
                            CyclicBarrier gracefulBarrier = new CyclicBarrier(4);
                            CyclicBarrier immediateBarrier = new CyclicBarrier(4);
                            List<Future<?>> futures = new ArrayList<>();
                            for (int i = 0; i < 4; i++) {
                                futures.add(pool.submit(() -> {
                                    try {
                                        gracefulBarrier.await(5, TimeUnit.SECONDS);
                                        seenCloseables.add(noted.getInnerCloseable());
                                        noted.close(false).await(5, TimeUnit.SECONDS);
                                    } catch (Exception ex) {
                                        throw new RuntimeException(ex);
                                    }
                                }));
                            }
                            for (int i = 0; i < 4; i++) {
                                futures.add(pool.submit(() -> {
                                    try {
                                        assertThat(probe.firstCloseSent.await(5, TimeUnit.SECONDS)).isTrue();
                                        immediateBarrier.await(5, TimeUnit.SECONDS);
                                        seenCloseables.add(noted.getInnerCloseable());
                                        noted.close(true).await(5, TimeUnit.SECONDS);
                                    } catch (Exception ex) {
                                        throw new RuntimeException(ex);
                                    }
                                }));
                            }
                            for (Future<?> future : futures) {
                                future.get(10, TimeUnit.SECONDS);
                            }
                            } finally {
                                pool.shutdownNow();
                            }
                        }
                        assertThat(seenCloseables)
                            .as("concurrent first getInnerCloseable calls must return a single cached instance (elevated=%s, round=%d)", elevated, round)
                            .hasSize(1);
                        assertThat(probe.closePackets.get())
                            .as("graceful-then-immediate concurrent close must send exactly one SSH_MSG_CHANNEL_CLOSE (elevated=%s, round=%d)", elevated, round)
                            .isEqualTo(1);
                    }
                }
            }
        }
    }

    @Test
    @DisplayName("forceCloseImmediately serializes with graceful close packet decision and prevents post-force SSH_MSG_CHANNEL_CLOSE")
    void gracefulCloseDecisionAndForceCloseAreSerialized() throws Exception {
        PacketProbe probe = new PacketProbe();
        CountDownLatch inCloseDecision = new CountDownLatch(1);
        CountDownLatch releaseCloseDecision = new CountDownLatch(1);
        CountDownLatch forceReturned = new CountDownLatch(1);
        AtomicBoolean pauseArmed = new AtomicBoolean(true);
        AtomicReference<Thread> initThreadRef = new AtomicReference<>();
        AtomicReference<GuardedSftpClient.NotedChannel> captured = new AtomicReference<>();
        SubsystemFactory silentSftp = silentSftpSubsystem(new CompletableFuture<>());
        try (RecordingClient recordingClient = newRecordingClient(probe);
             EmbeddedSshServer silentServer = EmbeddedSshServer.builder()
                .password(TestSessions.USER, TestSessions.PASSWORD)
                .customize(sshd -> sshd.setSubsystemFactories(List.of(silentSftp)))
                .start();
             ClientSession recordingSession = recordingClient.open(silentServer)) {
            SftpModuleProperties.SFTP_CHANNEL_OPEN_TIMEOUT.set(recordingClient.sshClient(), Duration.ofSeconds(20));
            try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
                try {
                    assertThatThrownBy(() -> {
                        try (SftpClient opened = GuardedSftpClient.guarding(() -> new GuardedSftpClient(recordingSession) {
                    @Override
                    protected ChannelSubsystem createSftpChannelSubsystem(ClientSession s) {
                        GuardedSftpClient.NotedChannel ch = new NotedChannel() {
                            @Override
                            public Session getSession() {
                                Session s0 = super.getSession();
                                Thread current = Thread.currentThread();
                                if (current != initThreadRef.get()
                                    && !current.getName().startsWith("force-racer")
                                    && holdsClosePacketLock()
                                    && pauseArmed.compareAndSet(true, false)) {
                                    inCloseDecision.countDown();
                                    try {
                                        assertThat(releaseCloseDecision.await(5, TimeUnit.SECONDS)).isTrue();
                                    } catch (InterruptedException ex) {
                                        Thread.currentThread().interrupt();
                                    }
                                }
                                return s0;
                            }

                            @Override
                            void forceCloseImmediately() {
                                try {
                                    super.forceCloseImmediately();
                                } finally {
                                    probe.graceFired.set(true);
                                    forceReturned.countDown();
                                }
                            }
                        };
                        captured.set(ch);
                        return ch;
                    }

                    @Override
                    protected Buffer waitForInitResponse(CompletableFuture<Buffer> reply, Duration initializationTimeout) throws IOException {
                        initThreadRef.set(Thread.currentThread());
                        GuardedSftpClient.NotedChannel ch = captured.get();
                        Future<?> graceful = pool.submit(() -> {
                            Thread.currentThread().setName("graceful-racer");
                            ch.close(false);
                        });
                        try {
                            assertThat(inCloseDecision.await(5, TimeUnit.SECONDS)).isTrue();
                            AtomicReference<Thread> forceThreadRef = new AtomicReference<>();
                            Future<?> forced = pool.submit(() -> {
                                Thread.currentThread().setName("force-racer");
                                forceThreadRef.set(Thread.currentThread());
                                ch.forceCloseImmediately();
                            });
                            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                            boolean sawBlocked = false;
                            while (System.nanoTime() < deadline && forceReturned.getCount() > 0) {
                                Thread ft = forceThreadRef.get();
                                if (ft != null && ft.getState() == Thread.State.BLOCKED) {
                                    sawBlocked = true;
                                    break;
                                }
                                Thread.onSpinWait();
                            }
                            assertThat(sawBlocked)
                                .as("force-racer must block on closePacketLock while graceful-racer holds the close decision")
                                .isTrue();
                            releaseCloseDecision.countDown();
                            graceful.get(5, TimeUnit.SECONDS);
                            forced.get(5, TimeUnit.SECONDS);
                        } catch (Exception ex) {
                            releaseCloseDecision.countDown();
                            throw new IOException("race setup failed", ex);
                        }
                        throw new EOFException("race finished");
                    }
                        })) {
                            fail("expected IOException after race, got %s", opened);
                        }
                    }).isInstanceOf(IOException.class);
                } finally {
                    releaseCloseDecision.countDown();
                    pool.shutdownNow();
                }
            }
            assertThat(probe.closePacketsAfterGrace.get())
                .as("no SSH_MSG_CHANNEL_CLOSE may be sent after forceCloseImmediately() completes")
                .isZero();
            assertThat(probe.closePackets.get())
                .as("at most one SSH_MSG_CHANNEL_CLOSE may be sent when graceful close acquires closePacketLock before forceCloseImmediately")
                .isLessThanOrEqualTo(1);
        }
    }

    @Test
    @DisplayName("forceCloseImmediately and direct close(true) tear down channel, streams, attributes, registration, and executor even when async stream close throws")
    void forceCloseImmediatelyIsolatesAsyncStreamRuntimeExceptions() throws Exception {
        AttributeRepository.AttributeKey<String> markerKey = new AttributeRepository.AttributeKey<>();
        for (boolean directCloseTrue : new boolean[] {false, true}) {
            AtomicBoolean outClosed = new AtomicBoolean();
            AtomicBoolean errClosed = new AtomicBoolean();
            AtomicBoolean inStreamClosed = new AtomicBoolean();
            AtomicBoolean outStreamClosed = new AtomicBoolean();
            AtomicBoolean errStreamClosed = new AtomicBoolean();
            AtomicBoolean invertedInClosed = new AtomicBoolean();
            CompletableFuture<Void> channelClosed = new CompletableFuture<>();
            IllegalStateException inBoom = new IllegalStateException("asyncIn close boom");
            IllegalStateException outBoom = new IllegalStateException("asyncOut close boom");
            SubsystemFactory silentSftp = silentSftpSubsystem(new CompletableFuture<>());
            try (CloseableExecutorService chanExecutor = ThreadUtils.newSingleThreadExecutor("sftp-leak-teardown");
                 EmbeddedSshServer silentServer = EmbeddedSshServer.builder()
                    .password(TestSessions.USER, TestSessions.PASSWORD)
                    .customize(sshd -> sshd.setSubsystemFactories(List.of(silentSftp)))
                    .start();
                 ClientSession silentSession = client.open(silentServer, TestSessions.USER, TestSessions.PASSWORD)) {
                SftpModuleProperties.SFTP_CHANNEL_OPEN_TIMEOUT.set(client.sshClient(), Duration.ofSeconds(20));
                AtomicReference<GuardedSftpClient.NotedChannel> captured = new AtomicReference<>();
                AtomicReference<Runnable> installStreamsRef = new AtomicReference<>(() -> { });
                AtomicReference<Runnable> actionRef = new AtomicReference<>(() -> { });
                assertThatThrownBy(() -> {
                    try (SftpClient opened = GuardedSftpClient.guarding(() -> new GuardedSftpClient(silentSession) {
                    @Override
                    protected ChannelSubsystem createSftpChannelSubsystem(ClientSession s) {
                        var ch = new NotedChannel() {
                            @Override
                            public CloseableExecutorService getExecutorService() {
                                return chanExecutor;
                            }

                            @Override
                            protected ChannelAsyncOutputStream createAsyncInput(Session sess) {
                                return new ChannelAsyncOutputStream(this, SshConstants.SSH_MSG_CHANNEL_DATA) {
                                    @Override
                                    protected void doCloseImmediately() {
                                        throw inBoom;
                                    }
                                };
                            }

                            void installFailingStreams() {
                                this.setAttribute(markerKey, "attached");
                                this.in = new InputStream() {
                                    @Override public int read() { return -1; }
                                    @Override public void close() { inStreamClosed.set(true); }
                                };
                                this.out = new OutputStream() {
                                    @Override public void write(int b) { }
                                    @Override public void close() { outStreamClosed.set(true); }
                                };
                                this.err = new OutputStream() {
                                    @Override public void write(int b) { }
                                    @Override public void close() { errStreamClosed.set(true); }
                                };
                                this.invertedIn = new OutputStream() {
                                    @Override public void write(int b) { }
                                    @Override public void close() { invertedInClosed.set(true); }
                                };
                                this.asyncOut = new org.apache.sshd.common.channel.ChannelAsyncInputStream(this) {
                                    @Override
                                    protected void doCloseImmediately() {
                                        outClosed.set(true);
                                        throw outBoom;
                                    }
                                };
                                this.asyncErr = new org.apache.sshd.common.channel.ChannelAsyncInputStream(this) {
                                    @Override
                                    protected void doCloseImmediately() {
                                        errClosed.set(true);
                                        super.doCloseImmediately();
                                    }
                                };
                            }
                        };
                        ch.addCloseFutureListener(_ -> channelClosed.complete(null));
                        captured.set(ch);
                        installStreamsRef.set(ch::installFailingStreams);
                        actionRef.set(directCloseTrue ? () -> ch.close(true) : ch::forceCloseImmediately);
                        return ch;
                    }

                    @Override
                    protected Buffer waitForInitResponse(CompletableFuture<Buffer> reply, Duration initializationTimeout) throws IOException {
                        GuardedSftpClient.NotedChannel ch = captured.get();
                        installStreamsRef.get().run();
                        assertThatThrownBy(actionRef.get()::run)
                            .isSameAs(inBoom)
                            .satisfies(ex -> assertThat(ex.getSuppressed()).contains(outBoom));
                        assertThat(outClosed.get()).isTrue();
                        assertThat(errClosed.get()).isTrue();
                        assertThat(inStreamClosed.get()).as("in stream closed (direct=%s)", directCloseTrue).isTrue();
                        assertThat(outStreamClosed.get()).as("out stream closed (direct=%s)", directCloseTrue).isTrue();
                        assertThat(errStreamClosed.get()).as("err stream closed (direct=%s)", directCloseTrue).isTrue();
                        assertThat(invertedInClosed.get()).as("invertedIn stream closed (direct=%s)", directCloseTrue).isTrue();
                        assertThat(chanExecutor.isShutdown()).as("executor shut down (direct=%s)", directCloseTrue).isTrue();
                        assertThat(silentSession.getService(ClientConnectionService.class).getChannels())
                            .as("channel unregistered from connection service (direct=%s)", directCloseTrue)
                            .doesNotContain(ch);
                        assertThat(ch.getAttribute(markerKey)).as("attributes cleared (direct=%s)", directCloseTrue).isNull();
                        assertThat(ch.getAttributesCount()).as("attribute map empty (direct=%s)", directCloseTrue).isZero();
                        assertThat(ch.isClosed()).isTrue();
                        throw new EOFException("done");
                    }
                    })) {
                        fail("expected IOException after teardown check, got %s", opened);
                    }
                }).isInstanceOf(IOException.class);
                channelClosed.get(5, TimeUnit.SECONDS);
                assertThat(channelClosed).isCompleted();
            }
        }
    }

    @Test
    @DisplayName("sync IOException and async write failure during SSH_MSG_CHANNEL_CLOSE close immediately without retrying close packet writes")
    void closePacketWriteFailureRecoversImmediatelyWithoutRetryingWrite() throws Exception {
        for (boolean asyncFailure : new boolean[] {false, true}) {
            PacketProbe probe = new PacketProbe();
            if (asyncFailure) {
                probe.asyncCloseWriteFailure.set(new IOException("simulated async close write failure"));
            } else {
                probe.syncCloseWriteFailure.set(new IOException("simulated sync close write failure"));
            }
            CompletableFuture<Void> closed = new CompletableFuture<>();
            SubsystemFactory silentSftp = silentSftpSubsystem(new CompletableFuture<>());
            ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
            scheduler.setDaemon(true);
            scheduler.initialize();
            try (RecordingClient recordingClient = newRecordingClient(probe);
                 EmbeddedSshServer silentServer = EmbeddedSshServer.builder()
                    .password(TestSessions.USER, TestSessions.PASSWORD)
                    .customize(sshd -> sshd.setSubsystemFactories(List.of(silentSftp)))
                    .start();
                ClientSession recordingSession = recordingClient.open(silentServer)) {
                SftpModuleProperties.SFTP_CHANNEL_OPEN_TIMEOUT.set(recordingClient.sshClient(), Duration.ofSeconds(20));
                recordingSession.addChannelListener(new ChannelListener() {
                    @Override
                    public void channelInitialized(Channel channel) {
                        channel.addCloseFutureListener(_ -> closed.complete(null));
                    }
                });
                CancelSource cancel = new CancelSource();
                try (TransferWatch watch = new TransferWatch(scheduler, Clock.systemUTC(), Duration.ofSeconds(120), cancel)) {
                    long started = System.nanoTime();
                    assertThatThrownBy(() -> {
                        try (SftpClient opened = GuardedSftpClient.whenOpening(
                            opening -> watch.interruptWith(() -> GuardedSftpClient.giveUp(opening, watch, Duration.ofSeconds(5))),
                            () -> GuardedSftpClient.guarding(() -> new GuardedSftpClient(recordingSession) {
                                @Override
                                protected Buffer waitForInitResponse(CompletableFuture<Buffer> reply, Duration initializationTimeout) throws IOException {
                                    cancel.cancel();
                                    throw new EOFException("simulated init failure with close write fault");
                                }
                            })
                        )) {
                            fail("expected IOException on close write fault, got %s", opened);
                        }
                    }).isInstanceOf(IOException.class);

                    closed.get(2, TimeUnit.SECONDS);
                    assertThat(Duration.ofNanos(System.nanoTime() - started))
                        .as("write failure must close locally immediately without waiting for the 5s grace (async=%s)", asyncFailure)
                        .isLessThan(Duration.ofSeconds(2));
                    assertThat(probe.closePackets.get())
                        .as("close packet write must be attempted once and never retried (async=%s)", asyncFailure)
                        .isEqualTo(1);
                }
            } finally {
                scheduler.shutdown();
            }
        }
    }

    private record RecordingClient(SshClient sshClient) implements AutoCloseable {
        ClientSession open(EmbeddedSshServer server) throws IOException {
            ClientSession s = sshClient.connect(TestSessions.USER, server.host(), server.port()).verify(SshTestClient.LIMIT).getSession();
            s.addPasswordIdentity(TestSessions.PASSWORD);
            s.auth().verify(SshTestClient.LIMIT);
            return s;
        }

        @Override
        public void close() {
            sshClient.stop();
        }
    }

    private static RecordingClient newRecordingClient(PacketProbe probe) {
        SshClient recording = SshClient.setUpDefaultClient();
        recording.setServerKeyVerifier(AcceptAllServerKeyVerifier.INSTANCE);
        recording.setHostConfigEntryResolver(HostConfigEntryResolver.EMPTY);
        // Install the recording SessionFactory BEFORE start() so IoConnector binds it.
        recording.setSessionFactory(new SessionFactory(recording) {
            @Override
            protected ClientSessionImpl doCreateSession(IoSession ioSession) throws Exception {
                return new ClientSessionImpl(getClient(), ioSession) {
                    @Override
                    public IoWriteFuture writePacket(Buffer buffer, long timeout, TimeUnit unit) throws IOException {
                        if (buffer.available() > 0 && (buffer.array()[buffer.rpos()] & 0xFF) == SshConstants.SSH_MSG_CHANNEL_CLOSE) {
                            probe.closePackets.incrementAndGet();
                            probe.firstCloseSent.countDown();
                            if (probe.graceFired.get()) {
                                probe.closePacketsAfterGrace.incrementAndGet();
                            }
                            IOException syncError = probe.syncCloseWriteFailure.get();
                            if (syncError != null) {
                                throw syncError;
                            }
                            IOException asyncError = probe.asyncCloseWriteFailure.get();
                            if (asyncError != null) {
                                return AbstractIoWriteFuture.fulfilled("simulated-close-write-failure", asyncError);
                            }
                        }
                        return super.writePacket(buffer, timeout, unit);
                    }
                };
            }
        });
        recording.start();
        return new RecordingClient(recording);
    }

    private static final class PacketProbe {
        final AtomicInteger closePackets = new AtomicInteger();
        final AtomicInteger closePacketsAfterGrace = new AtomicInteger();
        final AtomicBoolean graceFired = new AtomicBoolean();
        final CountDownLatch firstCloseSent = new CountDownLatch(1);
        final AtomicReference<IOException> syncCloseWriteFailure = new AtomicReference<>();
        final AtomicReference<IOException> asyncCloseWriteFailure = new AtomicReference<>();
    }

    private static SubsystemFactory sftpVersionSubsystem() {
        return new SubsystemFactory() {
            @Override
            public String getName() {
                return "sftp";
            }

            @Override
            public Command createSubsystem(ChannelSession channel) {
                return sftpVersionCommand();
            }
        };
    }

    private static Command sftpVersionCommand() {
        return new Command() {
            private InputStream in;
            private OutputStream out;
            private volatile boolean stopped;

            @Override
            public void setInputStream(InputStream in) {
                this.in = in;
            }

            @Override
            public void setOutputStream(OutputStream out) {
                this.out = out;
            }

            @Override
            public void setErrorStream(OutputStream err) {
            }

            @Override
            public void setExitCallback(ExitCallback callback) {
            }

            @Override
            public void start(ChannelSession sessionChannel, Environment env) {
                Thread.ofVirtual().name("sftp-version-stub").start(() -> {
                    try {
                        // Wait for client SSH_FXP_INIT before replying with SSH_FXP_VERSION so DefaultSftpClient.process()
                        // never observes VERSION before init() registers the expected request IDs.
                        byte[] header = in.readNBytes(4);
                        if (stopped || header.length < 4) {
                            return;
                        }
                        int length = ((header[0] & 0xFF) << 24)
                            | ((header[1] & 0xFF) << 16)
                            | ((header[2] & 0xFF) << 8)
                            | (header[3] & 0xFF);
                        if (length <= 0 || length > 1024 || in.readNBytes(length).length < length || stopped) {
                            return;
                        }
                        // Minimal SSH_FXP_VERSION (version 3) reply so SFTP init completes without running a filesystem backend.
                        out.write(new byte[] {0, 0, 0, 5, 2, 0, 0, 0, 3});
                        out.flush();
                    } catch (IOException ex) {
                        LOG.debug("Stub SFTP version responder stopped before handshake finished", ex);
                    }
                });
            }

            @Override
            public void destroy(ChannelSession sessionChannel) {
                stopped = true;
            }
        };
    }

    private static SubsystemFactory silentSftpSubsystem(CompletableFuture<Void> initStarted) {
        return new SubsystemFactory() {
            @Override
            public String getName() {
                return "sftp";
            }

            @Override
            public Command createSubsystem(ChannelSession channel) {
                return new Command() {
                    @Override
                    public void setInputStream(InputStream in) {
                    }

                    @Override
                    public void setOutputStream(OutputStream out) {
                    }

                    @Override
                    public void setErrorStream(OutputStream err) {
                    }

                    @Override
                    public void setExitCallback(ExitCallback callback) {
                    }

                    @Override
                    public void start(ChannelSession sessionChannel, Environment env) {
                        initStarted.complete(null);
                    }

                    @Override
                    public void destroy(ChannelSession sessionChannel) {
                    }
                };
            }
        };
    }

    @Test
    @DisplayName("an abandoned SFTP channel whose server never replies to open or close is force-closed locally after stop grace with zero post-grace close packets")
    void anUnresponsiveServerCloseIsForcedAfterGrace() throws Exception {
        PacketProbe probe = new PacketProbe();
        CompletableFuture<Void> closed = new CompletableFuture<>();
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setDaemon(true);
        scheduler.initialize();
        CompletableFuture<Void> release = server.holdChannelOpens();
        try (RecordingClient recordingClient = newRecordingClient(probe);
             ClientSession recordingSession = recordingClient.open(server)) {
            SftpModuleProperties.SFTP_CHANNEL_OPEN_TIMEOUT.set(recordingClient.sshClient(), Duration.ofSeconds(20));
            recordingSession.addChannelListener(new ChannelListener() {
                @Override
                public void channelInitialized(Channel channel) {
                    channel.addCloseFutureListener(_ -> closed.complete(null));
                }
            });
            CancelSource cancel = new CancelSource();
            try (TransferWatch watch = new TransferWatch(scheduler, Clock.systemUTC(), Duration.ofSeconds(120), cancel)) {
                server.channelOpenRequests().whenAtLeast(1).thenAccept(_ -> cancel.cancel());

                assertThatThrownBy(() -> new SftpChannels(Duration.ofMillis(300)).open(recordingSession, watch)).isInstanceOf(IOException.class);

                closed.get(5, TimeUnit.SECONDS);
                assertThat(closed)
                    .as("forceCloseAfterGrace closes the local channel after grace even while the server stays silent")
                    .isCompleted();
                assertThat(probe.closePackets.get())
                    .as("an unconfirmed open that is forced closed locally must not send SSH_MSG_CHANNEL_CLOSE")
                    .isZero();
            }
        } finally {
            release.complete(null);
            scheduler.shutdown();
        }
    }
}
