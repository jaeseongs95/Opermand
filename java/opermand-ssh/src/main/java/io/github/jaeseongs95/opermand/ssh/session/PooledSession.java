package io.github.jaeseongs95.opermand.ssh.session;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.session.ClientSession;

/**
 * An authenticated session of the pool with the state the pool decides by: the channel permits, the leases in use, the run of channel-open refusals and the time it was
 * last used. The pool is the only owner; a {@link ChannelLease} is the only way the rest of the adapter touches it.
 */
final class PooledSession {

    private final ClientSession session;
    private final SshClient client;
    private final boolean tty;
    private final Semaphore permits;
    private final int rejectionLimit;
    private final Clock clock;
    private final Consumer<PooledSession> onUnfit;
    private final Object stateLock = new Object();
    private final AtomicInteger rejections = new AtomicInteger();
    private final AtomicBoolean stopStarted = new AtomicBoolean();
    private int leases;
    private boolean retired;
    private Instant lastUsed;

    /**
     * @param onUnfit what the pool does when the session must leave it (closed with no channel in use, or lost); called at most once per reason, from any thread
     */
    PooledSession(ClientSession session, SshClient client, boolean tty, int channelPermits, int rejectionLimit, Clock clock, Consumer<PooledSession> onUnfit) {
        this.session = session;
        this.client = client;
        this.tty = tty;
        this.permits = new Semaphore(channelPermits);
        this.rejectionLimit = rejectionLimit;
        this.clock = clock;
        this.onUnfit = onUnfit;
        this.lastUsed = clock.instant();
    }

    ClientSession session() {
        return session;
    }

    /** True when the profile of the target allocates a terminal for its commands. */
    boolean tty() {
        return tty;
    }

    /** True once the session is retired or MINA reports it closed. */
    boolean isClosedOrRetired() {
        synchronized (stateLock) {
            return retired || !session.isOpen();
        }
    }

    /** Takes a channel permit without waiting; false when retired, closed, or channel permits are exhausted. */
    boolean tryAcquirePermit() {
        synchronized (stateLock) {
            if (retired || !session.isOpen() || !permits.tryAcquire()) {
                return false;
            }
            leases++;
            lastUsed = clock.instant();
            return true;
        }
    }

    /** True when no channel uses the session and it has rested for at least {@code idle}. */
    boolean restedFor(Duration idle) {
        synchronized (stateLock) {
            return !retired && leases == 0 && !lastUsed.plus(idle).isAfter(clock.instant());
        }
    }

    /** Atomically retires the session only when idle with zero active leases. */
    boolean tryRetireIfIdle(Duration idle) {
        boolean retireNow = false;
        synchronized (stateLock) {
            if (!retired && leases == 0 && !lastUsed.plus(idle).isAfter(clock.instant())) {
                retired = true;
                retireNow = true;
            }
        }
        if (retireNow) {
            onUnfit.accept(this);
        }
        return retireNow;
    }

    void openAccepted() {
        rejections.set(0);
    }

    void openRejected() {
        rejections.incrementAndGet();
    }

    /** Gives a permit back; a session that has refused channels {@code rejectionLimit} times in a row and has no channel in use is closed. */
    void release() {
        boolean becomeUnfit = false;
        synchronized (stateLock) {
            permits.release();
            leases = Math.max(0, leases - 1);
            lastUsed = clock.instant();
            if (!retired && leases == 0 && rejections.get() >= rejectionLimit) {
                retired = true;
                becomeUnfit = true;
            }
        }
        if (becomeUnfit) {
            onUnfit.accept(this);
        }
    }

    /** The transport is lost: the session leaves the pool at once. */
    void lost() {
        unfit();
    }

    /** Marks the session as no longer usable (first call only) and tells the pool. */
    void unfit() {
        boolean first;
        synchronized (stateLock) {
            first = !retired;
            retired = true;
        }
        if (first) {
            onUnfit.accept(this);
        }
    }

    /** True once the session left the pool; a retired session is never leased again. */
    boolean retired() {
        synchronized (stateLock) {
            return retired;
        }
    }

    /** Closes the session by stopping its client; blocks up to MINA's stop wait, so it is never called from a MINA thread. */
    void stop() {
        synchronized (stateLock) {
            retired = true;
        }
        if (stopStarted.compareAndSet(false, true)) {
            client.stop();
        }
    }
}
