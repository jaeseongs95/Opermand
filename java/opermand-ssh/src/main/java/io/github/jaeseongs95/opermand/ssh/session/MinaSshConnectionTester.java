package io.github.jaeseongs95.opermand.ssh.session;

import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import io.github.jaeseongs95.opermand.app.remote.SshConnectionTester;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;

/**
 * {@link SshConnectionTester} backed by {@link SessionConnector}. Performs a single authenticated SSH handshake
 * for the profile (plus any jump chain) and stops the temporary MINA client immediately without opening a channel.
 */
@Component
public final class MinaSshConnectionTester implements SshConnectionTester {

    private static final Logger LOG = LoggerFactory.getLogger(MinaSshConnectionTester.class);

    private final SessionConnector connector;

    public MinaSshConnectionTester(SessionConnector connector) {
        this.connector = Objects.requireNonNull(connector, "connector");
    }

    @Override
    public ConnectionTestResult test(ProfileAlias alias) {
        Objects.requireNonNull(alias, "alias");
        long startedNs = System.nanoTime();
        ConnectOutcome outcome;
        try {
            outcome = connector.connect(alias);
        } catch (RuntimeException ex) {
            LOG.warn("Unexpected error testing SSH connection for profile {}", alias.value(), ex);
            ConnectFailureCause cause = ConnectFailureCause.UNREACHABLE;
            return new ConnectionTestResult.Unreachable(cause.name(), cause.ownerText());
        }
        long latencyMs = Math.max(0L, (System.nanoTime() - startedNs) / 1_000_000L);
        return switch (outcome) {
            case ConnectOutcome.Connected connected -> {
                try {
                    yield new ConnectionTestResult.Reachable(latencyMs);
                } finally {
                    connected.client().stop();
                }
            }
            case ConnectOutcome.Failed failed -> {
                ConnectFailureCause cause = failed.failure().cause();
                yield new ConnectionTestResult.Unreachable(cause.name(), cause.ownerText());
            }
        };
    }
}
