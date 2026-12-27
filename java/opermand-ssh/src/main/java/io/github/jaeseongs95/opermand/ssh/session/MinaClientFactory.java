package io.github.jaeseongs95.opermand.ssh.session;

import io.github.jaeseongs95.opermand.app.remote.SshSettings;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.auth.password.PasswordIdentityProvider;
import org.apache.sshd.client.config.hosts.HostConfigEntryResolver;
import org.apache.sshd.client.keyverifier.ServerKeyVerifier;
import org.apache.sshd.common.keyprovider.KeyIdentityProvider;
import org.apache.sshd.core.CoreModuleProperties;

/**
 * Makes the MINA client of one connection, started and set up the way the adapter needs it: the fixed algorithm lists, the heartbeat of 2.x (15 s, three unanswered
 * heartbeats close the session), the host key verifier and the identity providers of the connection, and no file of the machine (no {@code ~/.ssh/config}, no default
 * key). One client per connection: its verifier and identities belong to the hops of that connection, so two connections never share a credential by accident.
 */
public final class MinaClientFactory {

    /** The request a heartbeat sends: OpenSSH answers it (with failure, which still proves the server is alive), as in 2.x. */
    static final String HEARTBEAT_REQUEST = "keepalive@openssh.com";

    private final SshSettings settings;
    private final SshAlgorithmPolicy algorithms;

    public MinaClientFactory(SshSettings settings, SshAlgorithmPolicy algorithms) {
        this.settings = settings;
        this.algorithms = algorithms;
    }

    /** A started client; the caller stops it when the connection ends. */
    SshClient newClient(ServerKeyVerifier verifier, PasswordIdentityProvider passwords, KeyIdentityProvider keys) {
        SshClient client = SshClient.setUpDefaultClient();
        algorithms.apply(client);
        CoreModuleProperties.HEARTBEAT_REQUEST.set(client, HEARTBEAT_REQUEST);
        CoreModuleProperties.HEARTBEAT_INTERVAL.set(client, settings.heartbeatInterval());
        CoreModuleProperties.HEARTBEAT_NO_REPLY_MAX.set(client, settings.heartbeatNoReplyMax());
        // The exec reply is asked for per channel (SupervisedExecChannel), not for the whole client.
        client.setServerKeyVerifier(verifier);
        client.setHostConfigEntryResolver(HostConfigEntryResolver.EMPTY);
        client.setPasswordIdentityProvider(passwords);
        client.setKeyIdentityProvider(keys);
        client.start();
        return client;
    }

    /**
     * Restores the current thread's interrupt status when {@code error} represents thread interruption surfaced as a
     * non-timeout {@link InterruptedIOException} or wrapping an {@link InterruptedException}.
     *
     * @return {@code true} if the interrupt flag was restored
     */
    public static boolean restoreIfInterrupted(Throwable error) {
        int depth = 0;
        for (Throwable cur = error; cur != null && depth < 32; cur = cur.getCause(), depth++) {
            if (cur instanceof InterruptedException
                || (cur instanceof InterruptedIOException && !(cur instanceof SocketTimeoutException))) {
                Thread.currentThread().interrupt();
                return true;
            }
        }
        return false;
    }
}
