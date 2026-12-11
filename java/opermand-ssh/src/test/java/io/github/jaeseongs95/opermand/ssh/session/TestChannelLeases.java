package io.github.jaeseongs95.opermand.ssh.session;

import java.time.Clock;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.session.ClientSession;

/** Test helper creating real {@link ChannelLease} instances backed by a stub {@link ClientSession}. */
public final class TestChannelLeases {

    private TestChannelLeases() {
    }

    public static Handle create(ClientSession session, boolean tty, int rejectionLimit, Clock clock) {
        return create(session, tty, 8, rejectionLimit, clock);
    }

    public static Handle create(ClientSession session, boolean tty, int permits, int rejectionLimit, Clock clock) {
        AtomicInteger unfitCount = new AtomicInteger();
        SshClient dummyClient = new SshClient() {
            @Override
            public void stop() {
            }
        };
        PooledSession pooled = new PooledSession(session, dummyClient, tty, permits, rejectionLimit, clock, p -> unfitCount.incrementAndGet());
        pooled.tryAcquirePermit();
        return new Handle(new ChannelLease(pooled), pooled, unfitCount);
    }

    public record Handle(ChannelLease lease, PooledSession pooled, AtomicInteger unfitCount) {
        public boolean retired() {
            return pooled.retired();
        }
    }
}
