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
    private final int targetFramesPerSecond;

    /** Opens a TCP socket with the given connect timeout. */
    @FunctionalInterface
    public interface SocketConnector {
        Socket connect(String host, int port, Duration timeout) throws IOException;
    }

    public VernacularRfbClientFactory(DesktopFailureClassifier classifier) {
        this(classifier, VernacularRfbClientFactory::defaultConnect, 2);
    }

    public VernacularRfbClientFactory(DesktopFailureClassifier classifier, SocketConnector socketConnector) {
        this(classifier, socketConnector, 2);
    }

    VernacularRfbClientFactory(DesktopFailureClassifier classifier, SocketConnector socketConnector, int targetFramesPerSecond) {
        this.classifier = Objects.requireNonNull(classifier, "classifier");
        this.socketConnector = Objects.requireNonNull(socketConnector, "socketConnector");
        if (targetFramesPerSecond < 1) {
            throw new IllegalArgumentException("targetFramesPerSecond must be positive");
        }
        this.targetFramesPerSecond = targetFramesPerSecond;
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
        boolean cancelledAfterSocket;
        try {
            cancelledAfterSocket = cancel.requested();
        } catch (RuntimeException | Error ex) {
            try {
                closeQuietly(socket);
            } catch (RuntimeException | Error closeEx) {
                ex.addSuppressed(closeEx);
            }
            throw ex;
        }
        if (cancelledAfterSocket) {
            closeQuietly(socket);
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_CLOSED, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        }
        VernacularRfbClient client;
        try {
            client = new VernacularRfbClient(classifier, options, targetFramesPerSecond);
        } catch (RuntimeException | Error ex) {
            try {
                closeQuietly(socket);
            } catch (RuntimeException | Error closeEx) {
                ex.addSuppressed(closeEx);
            }
            throw ex;
        }
        try {
            client.connect(socket);
        } catch (RuntimeException | Error ex) {
            try {
                client.close();
            } catch (RuntimeException | Error closeEx) {
                ex.addSuppressed(closeEx);
            }
            throw ex;
        }
        boolean cancelledAfterConnect;
        try {
            cancelledAfterConnect = cancel.requested();
        } catch (RuntimeException | Error ex) {
            try {
                client.close();
            } catch (RuntimeException | Error closeEx) {
                ex.addSuppressed(closeEx);
            }
            throw ex;
        }
        if (cancelledAfterConnect) {
            client.close();
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_CLOSED, false, ExecutionAttempt.UNKNOWN, "")
            );
        }
        return client;
    }

    static Socket defaultConnect(String host, int port, Duration timeout) throws IOException {
        Socket socket = new Socket();
        int timeoutMs = clampDurationToIntMillis(timeout);
        try {
            socket.connect(new InetSocketAddress(host, port), timeoutMs);
            return socket;
        } catch (IOException | RuntimeException | Error ex) {
            try {
                closeQuietly(socket);
            } catch (RuntimeException | Error closeEx) {
                ex.addSuppressed(closeEx);
            }
            throw ex;
        }
    }

    static int clampDurationToIntMillis(Duration duration) {
        try {
            return (int) Math.clamp(duration.toMillis(), 1L, Integer.MAX_VALUE);
        } catch (ArithmeticException overflow) {
            return duration.isNegative() ? 1 : Integer.MAX_VALUE;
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
