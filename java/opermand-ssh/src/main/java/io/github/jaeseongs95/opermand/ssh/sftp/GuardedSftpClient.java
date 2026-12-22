package io.github.jaeseongs95.opermand.ssh.sftp;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.apache.sshd.client.channel.ChannelSubsystem;
import org.apache.sshd.client.channel.ClientChannel;
import org.apache.sshd.client.future.OpenFuture;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.Closeable;
import org.apache.sshd.common.SshConstants;
import org.apache.sshd.common.channel.Channel;
import org.apache.sshd.common.future.CloseFuture;
import org.apache.sshd.common.future.DefaultCloseFuture;
import org.apache.sshd.common.future.SshFutureListener;
import org.apache.sshd.common.io.IoWriteFuture;
import org.apache.sshd.common.session.Session;
import org.apache.sshd.common.util.buffer.Buffer;
import org.apache.sshd.common.util.closeable.IoBaseCloseable;
import org.apache.sshd.common.util.io.IoUtils;
import org.apache.sshd.common.util.threads.CloseableExecutorService;
import org.apache.sshd.core.CoreModuleProperties;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.SftpErrorDataHandler;
import org.apache.sshd.sftp.client.SftpVersionSelector;
import org.apache.sshd.sftp.client.impl.DefaultSftpClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * MINA's SFTP client with one thing added: the channel that its constructor opened does not stay behind when the constructor fails. The
 * constructor of {@code DefaultSftpClient} registers the channel with the session, writes the open request and waits for the answer with
 * {@code OpenFuture.verify(SFTP_CHANNEL_OPEN_TIMEOUT)}; a wait that ends by the time limit or by an interrupt throws without closing the channel, which then stays in the
 * session (and the server, which answers later, keeps a channel and the program of an elevated one). The constructor does close the channel when the SFTP initialization
 * fails, so only the wait of the open is covered here.
 *
 * <p>What is done is what {@code ChannelOpening} does for a channel whose open the owner gave up: the open is cancelled ({@code OpenFuture.cancel}), which makes MINA close
 * the channel with a close the server receives as soon as it confirms the open. The channel is not closed at once: a channel closed before the server confirmed it is
 * forgotten by the client, and the confirmation that comes later would leave the channel open on the server. The channel and its future are noted when the client's
 * channel is opened, on the thread that runs the constructor, so nothing is shared between two openings at the same time.
 */
class GuardedSftpClient extends DefaultSftpClient {

    private static final Logger LOG = LoggerFactory.getLogger(GuardedSftpClient.class);

    /** What the constructor of this thread opened: the channel and the future of its open. */
    record Opening(ClientChannel channel, OpenFuture future) {
    }

    static final ThreadLocal<Opening> CURRENT = new ThreadLocal<>();
    /** What the caller of this thread wants done with the channel and open future of every client opened on this thread. */
    private static final ThreadLocal<Consumer<Opening>> WHEN_OPENING = new ThreadLocal<>();

    /** Work that opens SFTP channels and may throw. */
    @FunctionalInterface
    interface Work<T> {
        T run() throws IOException;
    }

    /** A creation of a client that may throw after its channel was opened. */
    @FunctionalInterface
    interface Creation<T extends SftpClient> {
        T create() throws IOException;
    }

    protected GuardedSftpClient(ClientSession session) throws IOException {
        super(session, SftpVersionSelector.CURRENT, SftpErrorDataHandler.EMPTY);
    }

    /**
     * Runs the work with a hook that is handed the channel and open future of every client channel the work opens on this thread, as soon as the open request is written and
     * before the constructor waits for the answer or runs the SFTP version handshake. A transfer uses it to cancel the open (or close the already-opened channel during
     * {@code init()}) when the owner cancels or the time limit passes, so that neither wait runs its whole {@code SFTP_CHANNEL_OPEN_TIMEOUT} after the stop.
     *
     * @param hook what to do with the opening channel and future
     * @param work opens the clients
     * @param <T> what the work returns
     * @return what the work returned
     * @throws IOException what the work threw
     */
    static <T> T whenOpening(Consumer<Opening> hook, Work<T> work) throws IOException {
        Consumer<Opening> outer = WHEN_OPENING.get();
        WHEN_OPENING.set(hook);
        try {
            return work.run();
        } finally {
            if (outer == null) {
                WHEN_OPENING.remove();
            } else {
                WHEN_OPENING.set(outer);
            }
        }
    }

    /**
     * The plain client of a session: the {@code sftp} subsystem, the version negotiated as MINA's factory does ({@code SftpVersionSelector.CURRENT}).
     *
     * @param session an authenticated session
     * @return the client; the caller closes it
     * @throws IOException when the server refuses the subsystem, does not answer in time, or the connection fails
     */
    static SftpClient open(ClientSession session) throws IOException {
        return guarding(() -> new GuardedSftpClient(session));
    }

    /**
     * Runs the creation of a client of this kind; when it throws after its channel was opened, the open is given up as the class describes.
     *
     * @param creation makes the client
     * @param <T> the kind of client
     * @return the client the creation made
     * @throws IOException what the creation threw
     */
    static <T extends SftpClient> T guarding(Creation<T> creation) throws IOException {
        CURRENT.remove();
        try {
            return creation.create();
        } catch (IOException | RuntimeException e) {
            Opening opening = CURRENT.get();
            if (opening != null) {
                try {
                    giveUp(opening);
                } catch (RuntimeException cleanupEx) {
                    e.addSuppressed(cleanupEx);
                }
            }
            throw e;
        } finally {
            CURRENT.remove();
        }
    }

    /**
     * Gives up an opening channel when the transfer stops (cancel or deadline): cancels a pending open, closes a channel that was already confirmed (for example while
     * {@code DefaultSftpClient.init()} awaits {@code SSH_FXP_VERSION}), and schedules a local forced close after {@code grace} if the peer never finishes closing it.
     */
    static void giveUp(Opening opening, TransferWatch watch, Duration grace) {
        if (opening.channel() instanceof NotedChannel noted) {
            // DefaultSftpClient's constructor calls channel.close(true) if init() throws; keep that from
            // skipping SSH_MSG_CHANNEL_CLOSE until the scheduled grace period expires.
            noted.markGracefulClosePending();
            boolean scheduled = false;
            try {
                giveUp(opening);
                watch.forceCloseAfterGrace(noted, grace, noted::forceCloseImmediately);
                scheduled = true;
            } finally {
                if (!scheduled) {
                    noted.allowForceClose();
                }
            }
            return;
        }
        giveUp(opening);
        watch.forceCloseAfterGrace(opening.channel(), grace);
    }

    private static void giveUp(Opening opening) {
        opening.future().cancel();
        if (opening.future().isOpened()) {
            // The confirmation was handled before the cancel took effect (or we are already inside DefaultSftpClient.init()): close gracefully so the peer releases it and
            // unblocks any in-flight version wait.
            opening.channel().close(false);
        }
    }

    @Override
    protected ChannelSubsystem createSftpChannelSubsystem(ClientSession session) {
        return new NotedChannel();
    }

    /** MINA's SFTP channel that notes the future of its open for {@link #guarding} and preserves graceful close during cancel. */
    protected class NotedChannel extends SftpChannelSubsystem {

        private final AtomicBoolean gracefulClosePending = new AtomicBoolean();
        private final AtomicBoolean forceCloseAllowed = new AtomicBoolean();
        private final AtomicBoolean asyncStreamsForceClosed = new AtomicBoolean();
        private final AtomicBoolean asyncStreamCloseFailed = new AtomicBoolean();
        private final AtomicBoolean gracefulCloseSent = new AtomicBoolean();
        private final AtomicBoolean closeWriteFailed = new AtomicBoolean();
        private final Object innerCloseableLock = new Object();
        private final Object closePacketLock = new Object();
        private Closeable cachedInnerCloseable;

        @Override
        public synchronized OpenFuture open() throws IOException {
            OpenFuture opening = super.open();
            Opening noted = new Opening(this, opening);
            CURRENT.set(noted);
            Consumer<Opening> hook = WHEN_OPENING.get();
            if (hook != null) {
                hook.accept(noted);
            }
            return opening;
        }

        void markGracefulClosePending() {
            gracefulClosePending.set(true);
        }

        void allowForceClose() {
            forceCloseAllowed.set(true);
        }

        void forceCloseImmediately() {
            forceCloseAllowed.set(true);
            // Mark gracefulFuture closed under closePacketLock before closing async streams so neither
            // ParallelCloseable completion nor a concurrent close(false) can emit SSH_MSG_CHANNEL_CLOSE after grace.
            markGracefulClosed();
            Throwable failure = closeAsyncStreamsOnce();
            failure = runSafely(() -> super.close(true), failure);
            rethrowIfPresent(failure);
        }

        boolean isManagedClosing() {
            Closeable current;
            synchronized (innerCloseableLock) {
                current = cachedInnerCloseable;
            }
            return current != null && current.isClosing();
        }

        boolean holdsClosePacketLock() {
            return Thread.holdsLock(closePacketLock);
        }

        private Throwable closeAsyncStreamsOnce() {
            if (!asyncStreamsForceClosed.compareAndSet(false, true)) {
                return null;
            }
            Throwable failure = closeAsyncStreamsImmediately();
            if (failure != null) {
                asyncStreamCloseFailed.set(true);
            }
            return failure;
        }

        private void markGracefulClosed() {
            synchronized (closePacketLock) {
                gracefulFuture.setClosed();
            }
        }

        private Throwable closeAsyncStreamsImmediately() {
            Throwable failure = closeSafely(asyncIn, null);
            failure = closeSafely(asyncOut, failure);
            failure = closeSafely(asyncErr, failure);
            return failure;
        }

        private static Throwable closeSafely(Closeable closeable, Throwable primary) {
            if (closeable == null) {
                return primary;
            }
            try {
                closeable.close(true);
                return primary;
            } catch (RuntimeException | Error ex) {
                return attachFailure(primary, ex);
            }
        }

        private static Throwable runSafely(Runnable action, Throwable primary) {
            try {
                action.run();
                return primary;
            } catch (RuntimeException | Error ex) {
                return attachFailure(primary, ex);
            }
        }

        private static Throwable attachFailure(Throwable primary, Throwable next) {
            if (next == null) {
                return primary;
            }
            if (primary == null) {
                return next;
            }
            if (primary != next) {
                primary.addSuppressed(next);
            }
            return primary;
        }

        private static void rethrowIfPresent(Throwable failure) {
            if (failure instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (failure instanceof Error error) {
                throw error;
            }
        }

        @Override
        protected Closeable getInnerCloseable() {
            synchronized (innerCloseableLock) {
                if (cachedInnerCloseable == null) {
                    cachedInnerCloseable = buildManagedInnerCloseable();
                }
                return cachedInnerCloseable;
            }
        }

        private Closeable buildManagedInnerCloseable() {
            return new IoBaseCloseable() {
                private final DefaultCloseFuture combined = new DefaultCloseFuture(NotedChannel.this.toString(), futureLock);
                private final AtomicBoolean gracefulPathEntered = new AtomicBoolean();
                private final AtomicBoolean immediatePathEntered = new AtomicBoolean();
                private Closeable channelClose;
                private Closeable streamClose;

                private void ensurePipeline() {
                    synchronized (innerCloseableLock) {
                        if (streamClose != null) {
                            return;
                        }
                        GracefulChannelCloseable graceful = new GracefulChannelCloseable() {
                            @Override
                            public CloseFuture close(boolean immediately) {
                                setClosing(true);
                                long recipient = getRecipient();
                                IoWriteFuture writeFuture = null;
                                boolean writeIoFailed = false;
                                RuntimeException writeRuntimeFailure = null;
                                if (immediately || recipient < 0) {
                                    markGracefulClosed();
                                } else {
                                    synchronized (closePacketLock) {
                                        if (!gracefulFuture.isClosed() && gracefulCloseSent.compareAndSet(false, true)) {
                                            Session session = getSession();
                                            if (session == null || !session.isOpen()) {
                                                gracefulFuture.setClosed();
                                            } else {
                                                Buffer buffer = session.createBuffer(SshConstants.SSH_MSG_CHANNEL_CLOSE, 16);
                                                buffer.putUInt(recipient);
                                                Duration timeout = CoreModuleProperties.CHANNEL_CLOSE_TIMEOUT.getRequired(NotedChannel.this);
                                                try {
                                                    writeFuture = session.writePacket(buffer, timeout);
                                                } catch (IOException ex) {
                                                    LOG.debug("Failed to write SSH_MSG_CHANNEL_CLOSE on channel {}; closing immediately", NotedChannel.this, ex);
                                                    writeIoFailed = true;
                                                } catch (RuntimeException ex) {
                                                    LOG.debug("Unexpected failure writing SSH_MSG_CHANNEL_CLOSE on channel {}; closing immediately", NotedChannel.this, ex);
                                                    writeRuntimeFailure = ex;
                                                }
                                            }
                                        }
                                    }
                                }
                                Throwable cleanupFailure = null;
                                if (writeIoFailed) {
                                    cleanupFailure = abortAfterCloseWriteFailure(null);
                                } else if (writeRuntimeFailure != null) {
                                    cleanupFailure = abortAfterCloseWriteFailure(writeRuntimeFailure);
                                } else if (writeFuture != null) {
                                    writeFuture.addListener(wf -> {
                                        if (wf.isWritten()) {
                                            handleClosePacketWritten(NotedChannel.this, false);
                                        } else {
                                            handleClosePacketWriteFailure(NotedChannel.this, false, wf.getException());
                                        }
                                    });
                                }
                                CloseableExecutorService executorService = getExecutorService();
                                if (executorService != null && !executorService.isShutdown()) {
                                    cleanupFailure = runSafely(executorService::shutdownNow, cleanupFailure);
                                }
                                rethrowIfPresent(cleanupFailure);
                                return gracefulFuture;
                            }

                            @Override
                            protected void handleClosePacketWriteFailure(Channel channel, boolean immediately, Throwable cause) {
                                closeWriteFailed.set(true);
                                forceCloseAllowed.set(true);
                                markGracefulClosed();
                                Throwable failure = closeAsyncStreamsOnce();
                                failure = runSafely(() -> super.handleClosePacketWriteFailure(channel, immediately, cause), failure);
                                rethrowIfPresent(failure);
                            }
                        };
                        Closeable builtChannelClose = builder()
                            .sequential(graceful, getExecutorService())
                            .run(toString(), () -> {
                                if (service != null) {
                                    service.unregisterChannel(NotedChannel.this);
                                }
                            })
                            .build();
                        builtChannelClose.addCloseFutureListener(_ -> clearAttributes());
                        Closeable builtStreamClose = builder()
                            .when(openFuture)
                            .run(toString(), () -> {
                                if (openFuture == null) {
                                    gracefulFuture.setClosed();
                                }
                                closeChannelStreamsQuietly();
                            })
                            .parallel(asyncIn, asyncOut, asyncErr)
                            .close(builtChannelClose)
                            .build();
                        channelClose = builtChannelClose;
                        streamClose = builtStreamClose;
                    }
                }

                @Override
                public boolean isClosed() {
                    return combined.isClosed();
                }

                @Override
                public boolean isClosing() {
                    return gracefulPathEntered.get() || immediatePathEntered.get();
                }

                @Override
                public void addCloseFutureListener(SshFutureListener<CloseFuture> listener) {
                    combined.addListener(listener);
                }

                @Override
                public void removeCloseFutureListener(SshFutureListener<CloseFuture> listener) {
                    combined.removeListener(listener);
                }

                @Override
                public CloseFuture close(boolean immediately) {
                    ensurePipeline();
                    boolean redirectGraceful = immediately
                        && gracefulClosePending.get()
                        && !forceCloseAllowed.get()
                        && !closeWriteFailed.get()
                        && getRecipient() >= 0
                        && !gracefulFuture.isClosed()
                        && isSessionOpen();
                    if (redirectGraceful || !immediately) {
                        if (gracefulPathEntered.compareAndSet(false, true)) {
                            streamClose.close(false).addListener(_ -> combined.setClosed());
                        }
                        return combined;
                    }
                    if (immediatePathEntered.compareAndSet(false, true)) {
                        markGracefulClosed();
                        Throwable failure;
                        try {
                            failure = closeAsyncStreamsOnce();
                        } catch (RuntimeException | Error ex) {
                            failure = ex;
                        }
                        if (asyncStreamCloseFailed.get()) {
                            Throwable streamsFailure = runSafely(NotedChannel.this::closeChannelStreamsQuietly, null);
                            failure = attachFailure(failure, streamsFailure);
                            Throwable channelFailure = runSafely(() -> channelClose.close(true).addListener(_ -> combined.setClosed()), null);
                            if (channelFailure != null) {
                                failure = attachFailure(failure, channelFailure);
                            }
                            if (failure != null) {
                                combined.setClosed();
                                state.set(State.Closed);
                                closeFuture.setClosed();
                            }
                        } else {
                            Throwable streamFailure = runSafely(() -> streamClose.close(true).addListener(_ -> combined.setClosed()), null);
                            if (streamFailure != null) {
                                failure = attachFailure(failure, streamFailure);
                            }
                            if (gracefulPathEntered.get()) {
                                Throwable channelFailure = runSafely(() -> channelClose.close(true).addListener(_ -> combined.setClosed()), null);
                                if (channelFailure != null) {
                                    failure = attachFailure(failure, channelFailure);
                                }
                            }
                            if (failure != null) {
                                combined.setClosed();
                                state.set(State.Closed);
                                closeFuture.setClosed();
                            }
                        }
                        rethrowIfPresent(failure);
                    }
                    return combined;
                }
            };
        }

        private void closeChannelStreamsQuietly() {
            IOException streamEx = IoUtils.closeQuietly(in, out, err);
            if (streamEx != null) {
                LOG.debug("Failed closing channel streams on {}", NotedChannel.this, streamEx);
            }
            IOException invertedEx = IoUtils.closeQuietly(invertedIn);
            if (invertedEx != null) {
                LOG.debug("Failed closing inverted input on {}", NotedChannel.this, invertedEx);
            }
        }

        private Throwable abortAfterCloseWriteFailure(Throwable primary) {
            closeWriteFailed.set(true);
            forceCloseAllowed.set(true);
            markGracefulClosed();
            Throwable failure = attachFailure(primary, closeAsyncStreamsOnce());
            return runSafely(() -> super.close(true), failure);
        }

        private boolean isSessionOpen() {
            Session session = getSession();
            return session != null && session.isOpen();
        }
    }
}
