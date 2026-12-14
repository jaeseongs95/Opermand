package io.github.jaeseongs95.opermand.desktop.rfb;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.jaeseongs95.opermand.app.remote.CancelToken;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureClassifier;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureException;
import io.github.jaeseongs95.opermand.desktop.model.RfbClientFactory;
import io.github.jaeseongs95.opermand.desktop.model.RfbClientPort;
import io.github.jaeseongs95.opermand.desktop.model.RfbSessionOptions;
import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionAttempt;

/**
 * {@link RfbClientFactory} creating {@link VernacularRfbClient} connections over TCP loopback sockets.
 */
public final class VernacularRfbClientFactory implements RfbClientFactory {

    private static final Logger LOG = LoggerFactory.getLogger(VernacularRfbClientFactory.class);

    private final DesktopFailureClassifier classifier;
    private final SocketConnector socketConnector;

    /** Opens a TCP socket with the given connect timeout. */
    @FunctionalInterface
    public interface SocketConnector {
        Socket connect(String host, int port, Duration timeout) throws IOException;
    }

    public VernacularRfbClientFactory(DesktopFailureClassifier classifier) {
        this(classifier, VernacularRfbClientFactory::defaultConnect);
    }

    public VernacularRfbClientFactory(DesktopFailureClassifier classifier, SocketConnector socketConnector) {
        this.classifier = Objects.requireNonNull(classifier, "classifier");
        this.socketConnector = Objects.requireNonNull(socketConnector, "socketConnector");
    }

    @Override
    public RfbClientPort open(String host, int port, RfbSessionOptions options, CancelToken cancel) {
        Objects.requireNonNull(host, "host");
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(cancel, "cancel");
        if (host.isBlank() || port < 1 || port > 65535) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_INVALID_CONFIG, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        }
        if (!options.allowNoneSecurity() && !options.hasVncPassword()) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_NOT_CONFIGURED, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        }
        if (cancel.requested()) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_CLOSED, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        }
        Socket socket;
        try {
            socket = socketConnector.connect(host, port, options.connectTimeout());
        } catch (SocketTimeoutException ex) {
            throw new DesktopFailureException(classifier.startTimeout(), ex);
        } catch (IOException ex) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_TRANSPORT_FAILED, false, ExecutionAttempt.NOT_ATTEMPTED, ""),
                ex
            );
        }
        if (cancel.requested()) {
            closeQuietly(socket);
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_CLOSED, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        }
        VernacularRfbClient client = new VernacularRfbClient(classifier, options);
        try {
            client.connect(socket);
        } catch (RuntimeException ex) {
            try {
                client.close();
            } catch (RuntimeException closeEx) {
                ex.addSuppressed(closeEx);
            }
            throw ex;
        }
        if (cancel.requested()) {
            client.close();
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_CLOSED, false, ExecutionAttempt.UNKNOWN, "")
            );
        }
        return client;
    }

    private static Socket defaultConnect(String host, int port, Duration timeout) throws IOException {
        Socket socket = new Socket();
        int timeoutMs = (int) Math.min(Integer.MAX_VALUE, Math.max(1L, timeout.toMillis()));
        try {
            socket.connect(new InetSocketAddress(host, port), timeoutMs);
            return socket;
        } catch (IOException | RuntimeException ex) {
            try {
                closeQuietly(socket);
            } catch (RuntimeException closeEx) {
                ex.addSuppressed(closeEx);
            }
            throw ex;
        }
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ex) {
            LOG.debug("Ignoring socket close failure during failed or cancelled connect cleanup", ex);
        }
    }
}
