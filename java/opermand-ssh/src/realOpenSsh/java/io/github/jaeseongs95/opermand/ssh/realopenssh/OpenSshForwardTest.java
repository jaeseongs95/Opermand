package io.github.jaeseongs95.opermand.ssh.realopenssh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.app.remote.ExecutionControl;
import io.github.jaeseongs95.opermand.app.remote.ExecutionLimits;
import io.github.jaeseongs95.opermand.app.remote.ForwardHandle;
import io.github.jaeseongs95.opermand.app.remote.ForwardOpenResult;
import io.github.jaeseongs95.opermand.app.remote.ForwardRequest;
import io.github.jaeseongs95.opermand.app.remote.TransferFailureCause;
import io.github.jaeseongs95.opermand.domain.operation.CleanupState;
import io.github.jaeseongs95.opermand.ssh.testkit.EchoTarget;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.util.unit.DataSize;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * The local forward and the streamed command of the product (stage 3 design 2.2;
 * ) against a real OpenSSH server, on the Linux and the Windows runner alike. The server connects to a target on its own loopback: a {@code direct-tcpip} channel of
 * the real {@code sshd} to an echo service of the test JVM, and a real command (not a scripted one) whose standard streams the test reads and writes.
 *
 * <p>The races of the open (a cancel or a time limit while the server holds the answer) are cases of the embedded server (ForwardTest, StreamTest): a real server cannot be made
 * to hold an answer for as long as the test needs, and a target that never answers is not the same on every network. What only a real server shows is here: that the
 * channel really carries bytes, that the server really closes its side when the owner releases, and what a real {@code sshd} does with the signals of a stop.
 *
 * <p>They run only through the Gradle task {@code realOpenSshTest}.
 */
@VeridgerKind("INT")
@Timeout(300)
class OpenSshForwardTest {

    private static final Duration WAIT = Duration.ofSeconds(60);
    private static final byte[] LOOPBACK = {127, 0, 0, 1};
    private static final byte[] BYTES = {0, (byte) 255, 13, 10, (byte) 128, 'x'};

    @TempDir
    Path root;

    private final OpenSshTarget target = OpenSshTarget.fromSystemProperties();

    private static ExecutionLimits limits() {
        return new ExecutionLimits(Duration.ofSeconds(60), Duration.ofMillis(10_000), DataSize.ofMegabytes(1));
    }

    private static ExecutionControl control() {
        return new ExecutionControl(new CancelSource(), () -> { });
    }

    private static ForwardHandle opened(ForwardOpenResult result) {
        assertThat(result).as("the forward opened: %s", result).isInstanceOf(ForwardOpenResult.Opened.class);
        return ((ForwardOpenResult.Opened) result).handle();
    }

    private static Socket connectTo(int port) throws IOException {
        Socket socket = new Socket(InetAddress.getByAddress(LOOPBACK), port);
        socket.setSoTimeout((int) WAIT.toMillis());
        return socket;
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0773")
    @Test
    @DisplayName("a real sshd carries a forward to a target on its own loopback, and the release confirms the channel, the listener and the target connection closed")
    void aForwardCarriesBytesAndIsReleased() throws Exception {
        try (EchoTarget echo = EchoTarget.start(); RealAdapter real = RealAdapter.start(target, root)) {
            int port;
            try (ForwardHandle handle = opened(real.forwarder().open(new ForwardRequest(real.remote(), "127.0.0.1", echo.port(), limits()), control()))) {
                port = handle.localPort();

                try (Socket client = connectTo(port)) {
                    client.getOutputStream().write(BYTES);
                    client.getOutputStream().flush();
                    assertThat(client.getInputStream().readNBytes(BYTES.length)).as("the echo came back through the real channel").isEqualTo(BYTES);
                }

                assertThat(handle.release()).isEqualTo(CleanupState.COMPLETE);
                echo.endedConnections().await(1, WAIT);
                assertThatThrownBy(() -> {
                    try (Socket probe = connectTo(port)) {
                        assertThat(probe.isConnected()).as("released listener must refuse connection").isFalse();
                    }
                }).as("no listener").isInstanceOf(ConnectException.class);
                assertThat(handle.release()).isEqualTo(CleanupState.COMPLETE);
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0774")
    @Test
    @DisplayName("a real sshd closes the target connection of a forward that nobody used, and a target that refuses is Refused(CHANNEL_OPEN_FAILED) with the session kept")
    void aForwardNobodyUsedAndATargetThatRefuses() throws Exception {
        try (EchoTarget echo = EchoTarget.start(); RealAdapter real = RealAdapter.start(target, root)) {
            try (ForwardHandle idle = opened(real.forwarder().open(new ForwardRequest(real.remote(), "127.0.0.1", echo.port(), limits()), control()))) {
                echo.acceptedConnections().await(1, WAIT);

                assertThat(idle.release()).isEqualTo(CleanupState.COMPLETE);
                echo.endedConnections().await(1, WAIT);
            }

            ForwardOpenResult refused = real.forwarder().open(new ForwardRequest(real.remote(), "127.0.0.1", EchoTarget.refusedPort(), limits()), control());
            if (target.platform() == OpenSshTarget.Platform.LINUX) {
                assertThat(refused).as("sshd of Linux answers a refused target at the open").isEqualTo(new ForwardOpenResult.Refused(TransferFailureCause.CHANNEL_OPEN_FAILED));
            } else if (refused instanceof ForwardOpenResult.Opened(ForwardHandle lateHandle)) {
                // Observed on the Windows runner (runs 44904063661 and 44904514533): OpenSSH for Windows confirms the channel although its connection to the target failed, and
                // then neither sends data nor closes the channel (a read of 60 s saw nothing). So the refusal is not visible at the open on this server, and the owner cannot
                // tell the forward from a working one that is silent. What the adapter owes is that the release still closes it and says so.
                try (lateHandle) {
                    assertThat(lateHandle.release()).as("the channel that the Windows server left open is closed and confirmed").isEqualTo(CleanupState.COMPLETE);
                }
            } else {
                assertThat(refused).isEqualTo(new ForwardOpenResult.Refused(TransferFailureCause.CHANNEL_OPEN_FAILED));
            }
            try (ForwardHandle next = opened(real.forwarder().open(new ForwardRequest(real.remote(), "127.0.0.1", echo.port(), limits()), control()))) {
                assertThat(next.release()).as("the session that carried the refused forward still carries the next").isEqualTo(CleanupState.COMPLETE);
            }
        }
    }
}
