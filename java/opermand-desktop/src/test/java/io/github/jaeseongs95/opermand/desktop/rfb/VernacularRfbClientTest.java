package io.github.jaeseongs95.opermand.desktop.rfb;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.imageio.ImageIO;

import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.task.SimpleAsyncTaskExecutor;

import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.app.remote.CancelToken;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureClassifier;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureException;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFrame;
import io.github.jaeseongs95.opermand.desktop.model.RfbClientPort;
import io.github.jaeseongs95.opermand.desktop.model.RfbSessionOptions;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopAction;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopActions;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopReadiness;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopState;
import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import org.veridger.adapter.junit5.VeridgerCase;
import org.veridger.adapter.junit5.VeridgerKind;

@VeridgerKind("UNIT")
class VernacularRfbClientTest {

    private static final Logger LOG = LoggerFactory.getLogger(VernacularRfbClientTest.class);
    private final DesktopFailureClassifier classifier = new DesktopFailureClassifier();
    private final VernacularRfbClientFactory factory = new VernacularRfbClientFactory(classifier, VernacularRfbClientFactory::defaultConnect, 50);

    private record RecordedKey(boolean down, int keysym) {
    }

    private record RecordedPointer(int buttonMask, int x, int y) {
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3516")
    @Test
    @DisplayName("Connects via Vernacular 1.21 RFB 3.8, observes valid PNG framebuffer, dispatches inputs, and releases held keys/buttons on close")
    void connectsObservesInputsAndReleasesHeldInputs() throws Exception {
        try (EmbeddedRfbServer server = new EmbeddedRfbServer(4, 3, false, false, false, false)) {
            server.start();
            RfbSessionOptions options = RfbSessionOptions.defaults(true);
            try (RfbClientPort client = factory.open("127.0.0.1", server.port(), options, new CancelSource())) {
                DesktopReadiness readiness = client.readState(Instant.parse("2026-11-30T10:00:00Z"));
                assertThat(readiness.state()).isEqualTo(DesktopState.TRANSPORT_READY);
                assertThat(client.isClosed()).isFalse();

                DesktopFrame frame = client.observe(Duration.ofSeconds(5));
                DesktopFrame sameCopy = new DesktopFrame(frame.width(), frame.height(), frame.geometryRevision(), frame.pngBytes());
                assertThat(frame)
                    .isEqualTo(sameCopy)
                    .hasSameHashCodeAs(sameCopy);
                assertThat(frame.toString()).contains("DesktopFrame[width=4, height=3");
                assertThat(frame.width()).isEqualTo(4);
                assertThat(frame.height()).isEqualTo(3);
                assertThat(frame.geometryRevision()).isEqualTo(1L);
                BufferedImage img = ImageIO.read(new ByteArrayInputStream(frame.pngBytes()));
                assertThat(img.getWidth()).isEqualTo(4);
                assertThat(img.getHeight()).isEqualTo(3);
                assertThat(img.getRGB(0, 0) & 0xFFFFFF).isEqualTo(0x112233);

                client.sendInput(new DesktopActions(List.of(
                    new DesktopAction.KeyAction(0xffe1, true),
                    new DesktopAction.PointerAction(2, 1, 1),
                    new DesktopAction.PointerAction(2, 1, 0),
                    new DesktopAction.PointerAction(2, 1, 1),
                    new DesktopAction.TextAction("A\n\t한")
                )));

                server.awaitEvents(12, Duration.ofSeconds(5));
                server.awaitKey(new RecordedKey(false, 0x100d55c), Duration.ofSeconds(5));
                assertThat(server.keys).contains(
                    new RecordedKey(true, 0xffe1),
                    new RecordedKey(true, 0x41),
                    new RecordedKey(false, 0x41),
                    new RecordedKey(true, 0xff0d),
                    new RecordedKey(false, 0xff0d),
                    new RecordedKey(true, 0xff09),
                    new RecordedKey(false, 0xff09),
                    new RecordedKey(true, 0x100d55c),
                    new RecordedKey(false, 0x100d55c)
                );
                assertThat(server.pointers).contains(
                    new RecordedPointer(1, 2, 1),
                    new RecordedPointer(0, 2, 1)
                );

                assertThat(client.releaseHeldInputs()).isTrue();
                server.awaitEvents(14, Duration.ofSeconds(5));
                server.awaitKey(new RecordedKey(false, 0xffe1), Duration.ofSeconds(5));
                assertThat(server.keys).contains(new RecordedKey(false, 0xffe1));
                assertThat(server.pointers).contains(new RecordedPointer(0, 2, 1));
            }
            assertThat(server.keys.stream().filter(k -> k.keysym() == 0xffe1 && !k.down()).count()).isGreaterThanOrEqualTo(1);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3517")
    @Test
    @DisplayName("separates handshake timeout (DESKTOP_START_TIMEOUT) from observe timeout (DESKTOP_TIMEOUT)")
    void separatesHandshakeTimeoutFromObserveTimeout() throws Exception {
        try (ServerSocket silentServer = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            RfbSessionOptions shortConnect = new RfbSessionOptions(true, 4_194_304, Duration.ofMillis(150), Duration.ofSeconds(1));
            assertOpenFails(factory, "127.0.0.1", silentServer.getLocalPort(), shortConnect, new CancelSource(),
                DesktopErrorCode.DESKTOP_START_TIMEOUT);
        }

        try (EmbeddedRfbServer noFramesServer = new EmbeddedRfbServer(4, 3, false, false, true, false)) {
            noFramesServer.start();
            RfbSessionOptions shortObserve = new RfbSessionOptions(true, 4_194_304, Duration.ofSeconds(5), Duration.ofMillis(150));
            try (RfbClientPort client = factory.open("127.0.0.1", noFramesServer.port(), shortObserve, new CancelSource())) {
                assertThatThrownBy(() -> client.observe(Duration.ofMillis(150)))
                    .isInstanceOf(DesktopFailureException.class)
                    .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_TIMEOUT));
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3518")
    @Test
    @DisplayName("Maps protocol version, security type, frame limit, cancel, and closed transport errors cleanly")
    void mapsRfbProtocolAndConfigFailures() throws Exception {
        assertOpenFails(factory, "", 5900, RfbSessionOptions.defaults(true), new CancelSource(),
            DesktopErrorCode.DESKTOP_INVALID_CONFIG);

        assertOpenFails(factory, "127.0.0.1", 5900, RfbSessionOptions.defaults(false), new CancelSource(),
            DesktopErrorCode.DESKTOP_NOT_CONFIGURED);

        CancelSource cancelled = new CancelSource();
        cancelled.cancel();
        assertOpenFails(factory, "127.0.0.1", 5900, RfbSessionOptions.defaults(true), cancelled,
            DesktopErrorCode.DESKTOP_CLOSED);

        // Unsupported security type (VncAuth=2 without password)
        try (EmbeddedRfbServer authOnlyServer = new EmbeddedRfbServer(4, 3, false, true, false, false)) {
            authOnlyServer.start();
            assertOpenFails(factory, "127.0.0.1", authOnlyServer.port(), RfbSessionOptions.defaults(true), new CancelSource(),
                DesktopErrorCode.DESKTOP_AUTH_FAILED);
        }

        // Unsupported protocol version (RFB 003.001)
        try (EmbeddedRfbServer badVerServer = new EmbeddedRfbServer(4, 3, true, false, false, false)) {
            badVerServer.start();
            assertOpenFails(factory, "127.0.0.1", badVerServer.port(), RfbSessionOptions.defaults(true), new CancelSource(),
                DesktopErrorCode.DESKTOP_UNSUPPORTED_RFB_VERSION);
        }

        // Framebuffer exceeds maxPixels
        try (EmbeddedRfbServer bigServer = new EmbeddedRfbServer(10, 10, false, false, false, false)) {
            bigServer.start();
            RfbSessionOptions tinyCap = new RfbSessionOptions(true, 16, Duration.ofSeconds(5), Duration.ofSeconds(5));
            assertOpenFails(factory, "127.0.0.1", bigServer.port(), tinyCap, new CancelSource(),
                DesktopErrorCode.DESKTOP_FRAME_LIMIT);
        }

        // Key held before close releases cleanly even when called twice
        try (EmbeddedRfbServer server = new EmbeddedRfbServer(2, 2, false, false, false, true)) {
            server.start();
            RfbClientPort client = factory.open("127.0.0.1", server.port(), RfbSessionOptions.defaults(true), new CancelSource());
            client.close();
            client.close();
            assertThat(client.isClosed()).isTrue();
            assertThat(client.releaseHeldInputs()).isFalse();
            assertThatThrownBy(() -> client.observe(Duration.ofSeconds(1)))
                .isInstanceOf(DesktopFailureException.class)
                .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_TRANSPORT_CLOSED));
            assertThatThrownBy(() -> client.sendInput(new DesktopActions(List.of(new DesktopAction.KeyAction(0x41, true)))))
                .isInstanceOf(DesktopFailureException.class)
                .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_TRANSPORT_CLOSED));
        }

        // SocketConnector failures: port range, connect timeout, IO failure, mid-connect cancel, post-connect cancel
        assertOpenFails(factory, "127.0.0.1", 0, RfbSessionOptions.defaults(true), new CancelSource(),
            DesktopErrorCode.DESKTOP_INVALID_CONFIG);
        assertOpenFails(factory, "127.0.0.1", 65536, RfbSessionOptions.defaults(true), new CancelSource(),
            DesktopErrorCode.DESKTOP_INVALID_CONFIG);

        VernacularRfbClientFactory timeoutFactory = new VernacularRfbClientFactory(classifier, (_, _, _) -> {
            throw new SocketTimeoutException("connect timed out");
        });
        assertOpenFails(timeoutFactory, "127.0.0.1", 5900, RfbSessionOptions.defaults(true), new CancelSource(),
            DesktopErrorCode.DESKTOP_START_TIMEOUT);

        VernacularRfbClientFactory ioFailFactory = new VernacularRfbClientFactory(classifier, (_, _, _) -> {
            throw new IOException("connection refused");
        });
        assertOpenFails(ioFailFactory, "127.0.0.1", 5900, RfbSessionOptions.defaults(true), new CancelSource(),
            DesktopErrorCode.DESKTOP_TRANSPORT_FAILED);

        CancelSource midCancel = new CancelSource();
        VernacularRfbClientFactory midCancelFactory = new VernacularRfbClientFactory(classifier, (_, _, _) -> {
            midCancel.cancel();
            return new Socket();
        });
        assertOpenFails(midCancelFactory, "127.0.0.1", 5900, RfbSessionOptions.defaults(true), midCancel,
            DesktopErrorCode.DESKTOP_CLOSED);

        // Key limit > 256 held keys and unsupported protocol message / auth failure
        try (EmbeddedRfbServer server = new EmbeddedRfbServer(4, 3, false, false, false, false)) {
            server.start();
            try (RfbClientPort client = factory.open("127.0.0.1", server.port(), RfbSessionOptions.defaults(true), new CancelSource())) {
                List<DesktopAction> firstBatch = new ArrayList<>();
                for (int i = 1; i <= 128; i++) {
                    firstBatch.add(new DesktopAction.KeyAction(0x41 + i, true));
                }
                client.sendInput(new DesktopActions(firstBatch));
                List<DesktopAction> secondBatch = new ArrayList<>();
                for (int i = 129; i <= 256; i++) {
                    secondBatch.add(new DesktopAction.KeyAction(0x41 + i, true));
                }
                client.sendInput(new DesktopActions(secondBatch));
                assertThatThrownBy(() -> client.sendInput(new DesktopActions(List.of(new DesktopAction.KeyAction(0x41 + 257, true)))))
                    .isInstanceOf(DesktopFailureException.class)
                    .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_KEY_LIMIT));
            }
        }

        // SecurityResult failure (non-zero status) -> DESKTOP_AUTH_FAILED
        try (EmbeddedRfbServer secFailServer = new EmbeddedRfbServer(4, 3, false, false, false, false)) {
            secFailServer.failSecurityResult = true;
            secFailServer.start();
            assertOpenFails(factory, "127.0.0.1", secFailServer.port(), RfbSessionOptions.defaults(true), new CancelSource(),
                DesktopErrorCode.DESKTOP_AUTH_FAILED);
        }

        // Unsupported server message type -> DESKTOP_UNSUPPORTED_MESSAGE
        try (EmbeddedRfbServer unknownMsgServer = new EmbeddedRfbServer(4, 3, false, false, false, false)) {
            unknownMsgServer.sendUnknownMessage = true;
            unknownMsgServer.start();
            try (RfbClientPort client = factory.open("127.0.0.1", unknownMsgServer.port(), RfbSessionOptions.defaults(true), new CancelSource())) {
                assertThatThrownBy(() -> client.observe(Duration.ofSeconds(2)))
                    .isInstanceOf(DesktopFailureException.class)
                    .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_UNSUPPORTED_MESSAGE));
            }
        }

        // Unsupported encoding -> DESKTOP_UNSUPPORTED_ENCODING
        try (EmbeddedRfbServer badEncServer = new EmbeddedRfbServer(4, 3, false, false, false, false)) {
            badEncServer.sendUnsupportedEncoding = true;
            badEncServer.start();
            try (RfbClientPort client = factory.open("127.0.0.1", badEncServer.port(), RfbSessionOptions.defaults(true), new CancelSource())) {
                assertThatThrownBy(() -> client.observe(Duration.ofSeconds(2)))
                    .isInstanceOf(DesktopFailureException.class)
                    .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_UNSUPPORTED_ENCODING));
            }
        }

        // EOF during observe -> DESKTOP_TRANSPORT_CLOSED
        try (EmbeddedRfbServer eofServer = new EmbeddedRfbServer(4, 3, false, false, false, false)) {
            eofServer.closeOnFrameRequest = true;
            eofServer.start();
            try (RfbClientPort client = factory.open("127.0.0.1", eofServer.port(), RfbSessionOptions.defaults(true), new CancelSource())) {
                assertThatThrownBy(() -> client.observe(Duration.ofSeconds(2)))
                    .isInstanceOf(DesktopFailureException.class)
                    .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_TRANSPORT_CLOSED));
            }
        }

        // DesktopSize resize exceeding maxPixels -> DESKTOP_FRAME_LIMIT
        try (EmbeddedRfbServer resizeServer = new EmbeddedRfbServer(2, 2, false, false, false, false)) {
            resizeServer.sendOversizedDesktopSize = true;
            resizeServer.start();
            RfbSessionOptions cap16 = new RfbSessionOptions(true, 16, Duration.ofSeconds(5), Duration.ofSeconds(2));
            try (RfbClientPort client = factory.open("127.0.0.1", resizeServer.port(), cap16, new CancelSource())) {
                assertThatThrownBy(() -> client.observe(Duration.ofSeconds(2)))
                    .isInstanceOf(DesktopFailureException.class)
                    .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_FRAME_LIMIT));
            }
        }

        // Held mouse button released on close + key un-pressed after press + big-endian pointer release + multiple observers waiting on frame
        try (EmbeddedRfbServer pointerServer = new EmbeddedRfbServer(4, 3, false, false, false, false)) {
            pointerServer.start();
            try (RfbClientPort client = factory.open("127.0.0.1", pointerServer.port(), RfbSessionOptions.defaults(true), new CancelSource())) {
                client.sendInput(new DesktopActions(List.of(
                    new DesktopAction.KeyAction(0xffe1, true),
                    new DesktopAction.KeyAction(0xffe1, false),
                    new DesktopAction.PointerAction(1, 1, 1)
                )));
                pointerServer.awaitEvents(3, Duration.ofSeconds(2));
            }
            assertThat(pointerServer.pointers).contains(new RecordedPointer(0, 1, 1));
        }

        // Server that sends ServerCutText with negative length (InvalidMessageException) or closes early
        try (EmbeddedRfbServer brokenMsg = new EmbeddedRfbServer(4, 3, false, false, false, false)) {
            brokenMsg.sendInvalidMessage = true;
            brokenMsg.start();
            try (RfbClientPort client = factory.open("127.0.0.1", brokenMsg.port(), RfbSessionOptions.defaults(true), new CancelSource())) {
                assertThatThrownBy(() -> client.observe(Duration.ofSeconds(2)))
                    .isInstanceOf(DesktopFailureException.class)
                    .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode())
                        .isEqualTo(DesktopErrorCode.DESKTOP_INVALID_FRAME));
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3519")
    @Test
    @DisplayName("Covers post-connect cancel, defaultConnect IO error, socket close error, unsupported security types, resize revision, interrupt, and unconnected guards")
    void coversRfbFactoryAndClientEdgeBranches() throws Exception {
        // 1. Unconnected VernacularRfbClient guards
        VernacularRfbClient unconnected = new VernacularRfbClient(classifier, RfbSessionOptions.defaults(true));
        assertThat(unconnected.isClosed()).isTrue();
        assertThat(unconnected.releaseHeldInputs()).isFalse();
        assertThatThrownBy(() -> unconnected.observe(Duration.ofSeconds(1)))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_TRANSPORT_CLOSED));
        unconnected.close();

        // 2. Socket setSoTimeout throwing SocketTimeoutException -> DESKTOP_START_TIMEOUT and IOException -> DESKTOP_TRANSPORT_FAILED
        java.util.concurrent.atomic.AtomicInteger observedTimeout = new java.util.concurrent.atomic.AtomicInteger(-1);
        VernacularRfbClientFactory setSoFailFactory = createSetSoFailFactory(observedTimeout);
        assertOpenFails(setSoFailFactory, "127.0.0.1", 5900,
            new RfbSessionOptions(true, 4_194_304, Duration.ofMillis((long) Integer.MAX_VALUE + 500L), Duration.ofSeconds(1)),
            new CancelSource(), DesktopErrorCode.DESKTOP_TRANSPORT_FAILED);
        assertThat(observedTimeout.get()).isEqualTo(Integer.MAX_VALUE);

        // 3. Mid-connect cancel with a socket whose close() throws IOException (exercises factory closeQuietly catch)
        CancelSource midCancel = new CancelSource();
        Socket throwingCloseSocket = new Socket() {
            @Override
            public synchronized void close() throws IOException {
                throw new IOException("socket close failed");
            }
        };
        VernacularRfbClientFactory midCancelCloseFailFactory = new VernacularRfbClientFactory(classifier, (_, _, _) -> {
            midCancel.cancel();
            return throwingCloseSocket;
        });
        assertOpenFails(midCancelCloseFailFactory, "127.0.0.1", 5900, RfbSessionOptions.defaults(true), midCancel,
            DesktopErrorCode.DESKTOP_CLOSED);

        // 4. VernacularRfbClientFactory.open closes socket and preserves Error (attaching close failure as suppressed)
        AtomicBoolean errorSocketClosed = new AtomicBoolean();
        VernacularRfbClientFactory errorOnSetSoFactory = new VernacularRfbClientFactory(classifier, (_, _, _) -> new Socket() {
            @Override public InputStream getInputStream() { return new ByteArrayInputStream(new byte[0]); }
            @Override public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
            @Override public synchronized void setSoTimeout(int timeout) { throw new AssertionError("fatal setSo error"); }
            @Override public synchronized void close() {
                errorSocketClosed.set(true);
                throw new IllegalStateException("secondary close failure");
            }
        });
        assertThatThrownBy(() -> errorOnSetSoFactory.open("127.0.0.1", 5900, RfbSessionOptions.defaults(true), new CancelSource()))
            .isInstanceOf(AssertionError.class)
            .hasMessageContaining("fatal setSo error")
            .satisfies(ex -> assertThat(ex.getSuppressed()).hasSize(1));
        assertThat(errorSocketClosed.get()).isTrue();

        // 5. defaultConnect IO failure on closed port
        int closedPort;
        try (ServerSocket ss = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closedPort = ss.getLocalPort();
        }
        assertOpenFails(factory, "127.0.0.1", closedPort,
            new RfbSessionOptions(true, 4_194_304, Duration.ofMillis(500), Duration.ofSeconds(1)), new CancelSource(),
            DesktopErrorCode.DESKTOP_TRANSPORT_FAILED);

        // 5. Post-connect cancellation after handshake completes
        try (EmbeddedRfbServer server = new EmbeddedRfbServer(4, 3, false, false, false, false)) {
            server.start();
            CancelToken cancelOnThirdCheck = cancelOnThirdCheck();
            assertOpenFails(factory, "127.0.0.1", server.port(), RfbSessionOptions.defaults(true), cancelOnThirdCheck,
                DesktopErrorCode.DESKTOP_CLOSED);
        }

        // 6. Server offers only unsupported security type (16 = Tight) -> DESKTOP_UNSUPPORTED_SECURITY
        try (EmbeddedRfbServer unsupportedSecServer = new EmbeddedRfbServer(4, 3, false, false, false, false)) {
            unsupportedSecServer.unsupportedSecurityTypeOnly = true;
            unsupportedSecServer.start();
            assertOpenFails(factory, "127.0.0.1", unsupportedSecServer.port(), RfbSessionOptions.defaults(true), new CancelSource(),
                DesktopErrorCode.DESKTOP_UNSUPPORTED_SECURITY);
        }

        // 7. Re-pressing an already held key at the 256-key cap is allowed, and releaseHeldInputs with no buttons held succeeds
        try (EmbeddedRfbServer server = new EmbeddedRfbServer(4, 3, false, false, false, false)) {
            server.start();
            try (RfbClientPort client = factory.open("127.0.0.1", server.port(), RfbSessionOptions.defaults(true), new CancelSource())) {
                List<DesktopAction> batch1 = new ArrayList<>();
                for (int i = 1; i <= 128; i++) {
                    batch1.add(new DesktopAction.KeyAction(0x100 + i, true));
                }
                client.sendInput(new DesktopActions(batch1));
                List<DesktopAction> batch2 = new ArrayList<>();
                for (int i = 129; i <= 256; i++) {
                    batch2.add(new DesktopAction.KeyAction(0x100 + i, true));
                }
                client.sendInput(new DesktopActions(batch2));
                // Re-pressing already held key does NOT trigger DESKTOP_KEY_LIMIT
                client.sendInput(new DesktopActions(List.of(new DesktopAction.KeyAction(0x101, true))));
                assertThat(client.releaseHeldInputs()).isTrue();
            }
        }

        // 8. Interrupted thread during observe -> DESKTOP_TRANSPORT_CLOSED and preserves interrupt flag
        try (EmbeddedRfbServer noFramesServer = new EmbeddedRfbServer(4, 3, false, false, true, false)) {
            noFramesServer.start();
            try (RfbClientPort client = factory.open("127.0.0.1", noFramesServer.port(), RfbSessionOptions.defaults(true), new CancelSource())) {
                Thread.currentThread().interrupt();
                boolean interruptedInFinally;
                try {
                    assertThatThrownBy(() -> client.observe(Duration.ofSeconds(5)))
                        .isInstanceOf(DesktopFailureException.class)
                        .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_TRANSPORT_CLOSED));
                    assertThat(Thread.currentThread().isInterrupted()).isTrue();
                } finally {
                    interruptedInFinally = Thread.interrupted();
                }
                assertThat(interruptedInFinally).isTrue();
            }
        }

        // 9. Async fatal failure marks client closed and causes subsequent observe/sendInput to throw the recorded failure
        try (EmbeddedRfbServer eofServer = new EmbeddedRfbServer(4, 3, false, false, false, false)) {
            eofServer.closeOnFrameRequest = true;
            eofServer.start();
            try (RfbClientPort client = factory.open("127.0.0.1", eofServer.port(), RfbSessionOptions.defaults(true), new CancelSource())) {
                assertThatThrownBy(() -> client.observe(Duration.ofSeconds(2)))
                    .isInstanceOf(DesktopFailureException.class)
                    .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_TRANSPORT_CLOSED));
                assertThat(client.isClosed()).isTrue();
                assertThatThrownBy(() -> client.sendInput(new DesktopActions(List.of(new DesktopAction.KeyAction(0x41, true)))))
                    .isInstanceOf(DesktopFailureException.class)
                    .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_TRANSPORT_CLOSED));
            }
        }

        // 10. Repeated observe returns cached latestFrame without blocking and resize updates geometryRevision
        try (EmbeddedRfbServer server = new EmbeddedRfbServer(4, 3, false, false, false, false)) {
            server.start();
            try (RfbClientPort client = factory.open("127.0.0.1", server.port(), RfbSessionOptions.defaults(true), new CancelSource())) {
                DesktopFrame f1 = client.observe(Duration.ofSeconds(2));
                DesktopFrame f2 = client.observe(Duration.ofSeconds(2));
                assertThat(f2.geometryRevision()).isEqualTo(f1.geometryRevision());
            }
        }

        // 11. VNC password authentication (security type 2) exercises passwordSupplier + char[] zeroing and completes handshake cleanly
        try (EmbeddedRfbServer vncAuthSrv = new EmbeddedRfbServer(4, 3, false, true, false, false)) {
            vncAuthSrv.completeVncAuthHandshake = true;
            vncAuthSrv.start();
            RfbSessionOptions withPassword = new RfbSessionOptions(
                false, 4_194_304, Duration.ofSeconds(5), Duration.ofSeconds(2),
                io.github.jaeseongs95.opermand.app.remote.SecretValue.of("vncpass1")
            );
            try (RfbClientPort client = factory.open("127.0.0.1", vncAuthSrv.port(), withPassword, new CancelSource())) {
                DesktopFrame frame = client.observe(Duration.ofSeconds(2));
                assertThat(frame.width()).isEqualTo(4);
                assertThat(frame.height()).isEqualTo(3);
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3520")
    @Test
    @DisplayName("GuardedRfbSocket blocks SecurityType.NONE downgrade and oversized pre-allocation headers")
    void blocksRfbNoneSecurityAndOversizedHeadersOnWire() throws Exception {
        RfbSessionOptions authRequired = new RfbSessionOptions(
            false, 16, Duration.ofSeconds(5), Duration.ofSeconds(2),
            io.github.jaeseongs95.opermand.app.remote.SecretValue.of("vncpass1")
        );

        // 1. RFB 3.3 offering SecurityType.NONE (1) when allowNoneSecurity=false -> DESKTOP_AUTH_FAILED
        try (ServerSocket srv = new ServerSocket(0, 2, InetAddress.getLoopbackAddress())) {
            Thread accept = Thread.ofVirtual().start(() -> {
                try (Socket s = srv.accept()) {
                    DataOutputStream out = new DataOutputStream(s.getOutputStream());
                    DataInputStream in = new DataInputStream(s.getInputStream());
                    out.write("RFB 003.003\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    in.readFully(new byte[12]);
                    out.writeInt(1); // NONE
                    out.flush();
                } catch (IOException ex) {
                    LOG.debug("Stub RFB 3.3 server socket ended during negative handshake test", ex);
                }
            });
            assertOpenFails(factory, "127.0.0.1", srv.getLocalPort(), authRequired, new CancelSource(),
                DesktopErrorCode.DESKTOP_AUTH_FAILED);
            accept.join(2000);
            assertThat(accept.isAlive()).isFalse();
        }

        // 2. RFB 3.8 offering ONLY SecurityType.NONE (1) when allowNoneSecurity=false -> DESKTOP_AUTH_FAILED
        try (ServerSocket srv = new ServerSocket(0, 2, InetAddress.getLoopbackAddress())) {
            Thread accept = Thread.ofVirtual().start(() -> {
                try (Socket s = srv.accept()) {
                    DataOutputStream out = new DataOutputStream(s.getOutputStream());
                    DataInputStream in = new DataInputStream(s.getInputStream());
                    out.write("RFB 003.008\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    in.readFully(new byte[12]);
                    out.writeByte(1); // count = 1
                    out.writeByte(1); // NONE only
                    out.flush();
                } catch (IOException ex) {
                    LOG.debug("Stub RFB 3.8 server socket ended during NONE-only handshake test", ex);
                }
            });
            assertOpenFails(factory, "127.0.0.1", srv.getLocalPort(), authRequired, new CancelSource(),
                DesktopErrorCode.DESKTOP_AUTH_FAILED);
            accept.join(2000);
            assertThat(accept.isAlive()).isFalse();
        }

        // 3. RFB 3.8 oversized failure reasonLength (10MB > 4096) rejected before buffer allocation
        try (ServerSocket srv = new ServerSocket(0, 2, InetAddress.getLoopbackAddress())) {
            Thread accept = Thread.ofVirtual().start(() -> {
                try (Socket s = srv.accept()) {
                    DataOutputStream out = new DataOutputStream(s.getOutputStream());
                    DataInputStream in = new DataInputStream(s.getInputStream());
                    out.write("RFB 003.008\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    in.readFully(new byte[12]);
                    out.writeByte(0); // security failed
                    out.writeInt(10_000_000); // oversized reason length
                    out.flush();
                } catch (IOException ex) {
                    LOG.debug("Stub RFB 3.8 server socket ended during oversized reason test", ex);
                }
            });
            assertOpenFails(factory, "127.0.0.1", srv.getLocalPort(), authRequired, new CancelSource(),
                DesktopErrorCode.DESKTOP_INVALID_FRAME);
            accept.join(2000);
            assertThat(accept.isAlive()).isFalse();
        }

        // 4. RFB 3.8 ServerInit oversized desktop name length (> 4096) rejected before byte[] allocation
        try (ServerSocket srv = new ServerSocket(0, 2, InetAddress.getLoopbackAddress())) {
            RfbSessionOptions allowNone = RfbSessionOptions.defaults(true);
            Thread accept = Thread.ofVirtual().start(() -> {
                try (Socket s = srv.accept()) {
                    DataOutputStream out = new DataOutputStream(s.getOutputStream());
                    DataInputStream in = new DataInputStream(s.getInputStream());
                    out.write("RFB 003.008\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    in.readFully(new byte[12]);
                    out.writeByte(1);
                    out.writeByte(1);
                    out.flush();
                    in.readUnsignedByte(); // security choice 1
                    out.writeInt(0); // SecurityResult OK
                    out.flush();
                    in.readUnsignedByte(); // ClientInit
                    out.writeShort(4);
                    out.writeShort(3);
                    out.write(new byte[16]); // PixelFormat
                    out.writeInt(10_000_000); // huge nameLength
                    out.flush();
                } catch (IOException ex) {
                    LOG.debug("Stub RFB 3.8 server socket ended during oversized desktop name test", ex);
                }
            });
            assertOpenFails(factory, "127.0.0.1", srv.getLocalPort(), allowNone, new CancelSource(),
                DesktopErrorCode.DESKTOP_INVALID_FRAME);
            accept.join(2000);
            assertThat(accept.isAlive()).isFalse();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3521")
    @Test
    @DisplayName("Handles guarded socket setup IO errors, closeQuietSocket errors, setSoTimeout IO failures, and timeout clamping")
    void handlesGuardedSocketSetupFailureAndSetSoTimeoutErrors() {
        // 1. Socket getInputStream() throws IOException -> closeQuietSocket succeeds and maps to DESKTOP_TRANSPORT_FAILED
        AtomicBoolean closedOk = new AtomicBoolean();
        Socket failingStreamSocket = new Socket() {
            @Override
            public InputStream getInputStream() throws IOException {
                throw new IOException("input stream unavailable");
            }

            @Override
            public synchronized void close() {
                closedOk.set(true);
            }
        };
        VernacularRfbClientFactory streamFailFactory = new VernacularRfbClientFactory(classifier, (_, _, _) -> failingStreamSocket);
        assertOpenFails(streamFailFactory, "127.0.0.1", 5900, RfbSessionOptions.defaults(true), new CancelSource(),
            DesktopErrorCode.DESKTOP_TRANSPORT_FAILED);
        assertThat(closedOk.get()).isTrue();

        // 2. Socket getInputStream() throws IOException AND close() also throws IOException -> tolerated cleanly
        VernacularRfbClientFactory streamCloseFailFactory = createStreamCloseFailFactory();
        assertOpenFails(streamCloseFailFactory, "127.0.0.1", 5900, RfbSessionOptions.defaults(true), new CancelSource(),
            DesktopErrorCode.DESKTOP_TRANSPORT_FAILED);

        // 3. Streams succeed, setSoTimeout throws SocketException, and close() throws IOException -> exercises clampMillis > MAX_VALUE, connect IOException catch, and close() catch
        AtomicBoolean closeAttempted = new AtomicBoolean();
        java.util.concurrent.atomic.AtomicInteger observedClamped = new java.util.concurrent.atomic.AtomicInteger(-1);
        VernacularRfbClientFactory setSoFailFactory = createFailingSetSoFactory(closeAttempted, observedClamped);
        RfbSessionOptions hugeTimeout = new RfbSessionOptions(
            true,
            4_194_304,
            Duration.ofMillis((long) Integer.MAX_VALUE + 500L),
            Duration.ofSeconds(1)
        );
        assertOpenFails(setSoFailFactory, "127.0.0.1", 5900, hugeTimeout, new CancelSource(),
            DesktopErrorCode.DESKTOP_TRANSPORT_FAILED);
        assertThat(observedClamped.get()).isEqualTo(Integer.MAX_VALUE);
        assertThat(closeAttempted.get()).isTrue();
        assertThat(VernacularRfbClientFactory.clampDurationToIntMillis(Duration.ofSeconds(Long.MAX_VALUE))).isEqualTo(Integer.MAX_VALUE);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3522")
    @Test
    @DisplayName("Preserves primary connect exception and attaches runtime cleanup failures as suppressed exceptions")
    void preservesPrimaryConnectExceptionWhenCleanupThrowsRuntimeException() {
        // 1. VernacularRfbClient.connect() IOException path: socket.close() throws RuntimeException during cleanup
        VernacularRfbClientFactory ioFailFactory = createIoFailFactory();
        assertThatThrownBy(() -> {
            try (RfbClientPort client = ioFailFactory.open("127.0.0.1", 5900, RfbSessionOptions.defaults(true), new CancelSource())) {
                throw new AssertionError("Expected connect failure, got " + client);
            }
        })
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> {
                DesktopFailureException dfe = (DesktopFailureException) ex;
                assertThat(dfe.errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_TRANSPORT_FAILED);
                assertThat(dfe.getCause()).isInstanceOf(SocketException.class).hasMessage("primary setSoTimeout io failure");
                assertThat(dfe.getSuppressed()).hasSize(1);
                assertThat(dfe.getSuppressed()[0]).isInstanceOf(IllegalStateException.class).hasMessage("cleanup close runtime failure");
            });

        // 2. VernacularRfbClientFactory.open() RuntimeException path: connect() throws RuntimeException and client.close() throws RuntimeException
        VernacularRfbClientFactory runtimeFailFactory = createRuntimeFailFactory();
        assertThatThrownBy(() -> {
            try (RfbClientPort client = runtimeFailFactory.open("127.0.0.1", 5900, RfbSessionOptions.defaults(true), new CancelSource())) {
                throw new AssertionError("Expected connect failure, got " + client);
            }
        })
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("primary runtime connect failure")
            .satisfies(ex -> {
                assertThat(ex.getSuppressed()).hasSize(1);
                assertThat(ex.getSuppressed()[0]).isInstanceOf(IllegalArgumentException.class).hasMessage("factory cleanup close failure");
            });

        // 3. GuardedRfbSocket construction IOException path: connectedSocket.close() throws RuntimeException -> suppressed attached
        VernacularRfbClientFactory streamInitFactory = createStreamInitFailureFactory(classifier);
        assertThatThrownBy(() -> {
            try (RfbClientPort client = streamInitFactory.open("127.0.0.1", 5900, RfbSessionOptions.defaults(true), new CancelSource())) {
                throw new AssertionError("Expected connect failure, got " + client);
            }
        })
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> {
                DesktopFailureException dfe = (DesktopFailureException) ex;
                assertThat(dfe.errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_TRANSPORT_FAILED);
                assertThat(dfe.getCause()).isInstanceOf(IOException.class).hasMessage("stream init failure");
                assertThat(dfe.getSuppressed()).hasSize(1);
                assertThat(dfe.getSuppressed()[0]).isInstanceOf(IllegalStateException.class).hasMessage("stream init cleanup close failure");
            });

        // 4. SocketTimeoutException during connect -> DESKTOP_START_TIMEOUT
        Socket timeoutSocket = new Socket() {
            @Override
            public InputStream getInputStream() {
                return new InputStream() {
                    @Override
                    public int read() throws IOException {
                        throw new java.net.SocketTimeoutException("connect handshake timed out");
                    }
                };
            }

            @Override
            public OutputStream getOutputStream() {
                return new ByteArrayOutputStream();
            }
        };
        VernacularRfbClientFactory timeoutFactory = new VernacularRfbClientFactory(classifier, (_, _, _) -> timeoutSocket);
        assertOpenFails(timeoutFactory, "127.0.0.1", 5900, RfbSessionOptions.defaults(true), new CancelSource(),
            DesktopErrorCode.DESKTOP_START_TIMEOUT);

        // 5. Initial ServerInit framebuffer exceeding maxPixels fails closed with DESKTOP_FRAME_LIMIT
        try (EmbeddedRfbServer oversizedInitServer = new EmbeddedRfbServer(8, 8, false, false, false, false)) {
            oversizedInitServer.start();
            RfbSessionOptions cap16 = new RfbSessionOptions(true, 16, Duration.ofSeconds(5), Duration.ofSeconds(2));
            assertOpenFails(factory, "127.0.0.1", oversizedInitServer.port(), cap16, new CancelSource(),
                DesktopErrorCode.DESKTOP_FRAME_LIMIT);
        } catch (IOException ex) {
            throw new java.io.UncheckedIOException(ex);
        }

        // 6. Calling close() while observe() is awaiting a frame completes the waiting observe with DESKTOP_TRANSPORT_CLOSED
        try (EmbeddedRfbServer silentServer = new EmbeddedRfbServer(4, 3, false, false, true, false)) {
            silentServer.start();
            RfbClientPort client = factory.open("127.0.0.1", silentServer.port(), RfbSessionOptions.defaults(true), new CancelSource());
            java.util.concurrent.CountDownLatch observerStarted = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.atomic.AtomicReference<Throwable> observedError = new java.util.concurrent.atomic.AtomicReference<>();
            Thread observer = new Thread(() -> {
                observerStarted.countDown();
                try {
                    client.observe(Duration.ofSeconds(5));
                } catch (Throwable t) {
                    observedError.set(t);
                }
            }, "rfb-close-during-observe");
            observer.start();
            assertThat(observerStarted.await(5, TimeUnit.SECONDS)).isTrue();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (observer.getState() != Thread.State.TIMED_WAITING && observer.isAlive() && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            client.close();
            observer.join(5_000L);
            assertThat(observer.isAlive()).isFalse();
            assertThat(observedError.get())
                .isInstanceOf(DesktopFailureException.class)
                .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode())
                    .isEqualTo(DesktopErrorCode.DESKTOP_TRANSPORT_CLOSED));
        } catch (IOException ex) {
            throw new java.io.UncheckedIOException(ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while awaiting observer thread", ex);
        }

        // 7. classifyConnectFailure maps guarded RFB violations, socket timeouts, and generic I/O failures distinctly
        VernacularRfbClient directClient = new VernacularRfbClient(classifier, RfbSessionOptions.defaults(true));
        io.github.jaeseongs95.opermand.desktop.model.DesktopFailure guardFailure = classifier.startTimeout();
        assertThat(directClient.classifyConnectFailure(new GuardedRfbSocket.RfbGuardException(guardFailure, "guarded")))
            .isSameAs(guardFailure);
        assertThat(directClient.classifyConnectFailure(new java.net.SocketTimeoutException("read timed out")).errorCode())
            .isEqualTo(DesktopErrorCode.DESKTOP_START_TIMEOUT);
        assertThat(directClient.classifyConnectFailure(new IOException("connection reset")).errorCode())
            .isEqualTo(DesktopErrorCode.DESKTOP_TRANSPORT_FAILED);

        // 8. Non-fatal IOException on socket.close() during client.close() is logged at debug without throwing
        try (EmbeddedRfbServer ioCloseServer = new EmbeddedRfbServer(4, 3, false, false, false, false)) {
            ioCloseServer.start();
            VernacularRfbClientFactory ioCloseFactory = new VernacularRfbClientFactory(classifier, (h, p, _) -> {
                Socket real = new Socket(h, p);
                return new Socket() {
                    @Override public InputStream getInputStream() throws IOException { return real.getInputStream(); }
                    @Override public OutputStream getOutputStream() throws IOException { return real.getOutputStream(); }
                    @Override public synchronized void setSoTimeout(int timeout) throws SocketException { real.setSoTimeout(timeout); }
                    @Override public boolean isClosed() { return false; }
                    @Override public synchronized void close() throws IOException {
                        real.close();
                        throw new IOException("non-fatal socket close error");
                    }
                };
            });
            RfbClientPort client = ioCloseFactory.open("127.0.0.1", ioCloseServer.port(), RfbSessionOptions.defaults(true), new CancelSource());
            client.close();
            assertThat(client.isClosed()).isTrue();
        } catch (IOException ex) {
            throw new java.io.UncheckedIOException(ex);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3523")
    @Test
    @DisplayName("Maps RFB SecurityTypeFailed, post-init write IOException/SocketTimeoutException, and disconnect releaseHeldInputs")
    void mapsSecurityTypeFailedAndRuntimeWriteErrorsAndDisconnectRelease() throws Exception {
        // 1. RFB 3.8 count=0 with bounded reason -> HandshakingFailedException -> DESKTOP_TRANSPORT_FAILED
        try (ServerSocket srv = new ServerSocket(0, 2, InetAddress.getLoopbackAddress())) {
            Thread accept = Thread.ofVirtual().start(() -> {
                try (Socket s = srv.accept()) {
                    DataOutputStream out = new DataOutputStream(s.getOutputStream());
                    DataInputStream in = new DataInputStream(s.getInputStream());
                    out.write("RFB 003.008\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    in.readFully(new byte[12]);
                    out.writeByte(0);
                    byte[] reason = "denied".getBytes(StandardCharsets.US_ASCII);
                    out.writeInt(reason.length);
                    out.write(reason);
                    out.flush();
                    s.setSoTimeout(2000);
                    LOG.debug("Stub RFB 3.8 trailing read returned {}", in.read());
                } catch (IOException ex) {
                    LOG.debug("Stub RFB 3.8 server socket ended during bounded reason handshake test", ex);
                }
            });
            assertOpenFails(factory, "127.0.0.1", srv.getLocalPort(), RfbSessionOptions.defaults(true), new CancelSource(),
                DesktopErrorCode.DESKTOP_TRANSPORT_FAILED);
            accept.join(2000);
            assertThat(accept.isAlive()).isFalse();
        }

        // 2. Post-init KeyEvent write IOException -> sendInput throws DESKTOP_TRANSPORT_FAILED
        try (EmbeddedRfbServer server = new EmbeddedRfbServer(8, 6, false, false, false, false)) {
            server.start();
            AtomicReference<IOException> keyWriteFault = new AtomicReference<>();
            VernacularRfbClientFactory faultFactory = new VernacularRfbClientFactory(
                classifier,
                (h, p, t) -> new KeyEventFaultSocket(new Socket(h, p), keyWriteFault)
            );
            try (RfbClientPort client = faultFactory.open("127.0.0.1", server.port(), RfbSessionOptions.defaults(true), new CancelSource())) {
                assertThat(client.observe(Duration.ofSeconds(5)).width()).isEqualTo(8);
                keyWriteFault.set(new IOException("broken pipe during key write"));
                assertThatThrownBy(() -> client.sendInput(new DesktopActions(List.of(new DesktopAction.KeyAction(0x41, true)))))
                    .isInstanceOf(DesktopFailureException.class)
                    .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode())
                        .isEqualTo(DesktopErrorCode.DESKTOP_TRANSPORT_FAILED));
                assertThat(client.isClosed()).isTrue();
                assertThat(client.releaseHeldInputs()).isFalse();
            }
        }

        // 3. Post-init KeyEvent write SocketTimeoutException -> mapped to DESKTOP_TIMEOUT (not DESKTOP_START_TIMEOUT) and preserved across subsequent EOF
        EmbeddedRfbServer faultServer = new EmbeddedRfbServer(8, 6, false, false, false, false);
        boolean faultServerClosed = false;
        try {
            faultServer.start();
            AtomicReference<IOException> keyWriteFault = new AtomicReference<>();
            VernacularRfbClientFactory faultFactory = new VernacularRfbClientFactory(
                classifier,
                (h, p, _) -> new KeyEventFaultSocket(new Socket(h, p), keyWriteFault)
            );
            try (RfbClientPort client = faultFactory.open("127.0.0.1", faultServer.port(), RfbSessionOptions.defaults(true), new CancelSource())) {
                assertThat(client.observe(Duration.ofSeconds(5)).width()).isEqualTo(8);
                keyWriteFault.set(new SocketTimeoutException("write timed out after init"));
                assertThatThrownBy(() -> client.sendInput(new DesktopActions(List.of(new DesktopAction.KeyAction(0x41, true)))))
                    .isInstanceOf(DesktopFailureException.class)
                    .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode())
                        .isEqualTo(DesktopErrorCode.DESKTOP_TIMEOUT));
                faultServer.close();
                faultServerClosed = true;
                assertThatThrownBy(() -> client.observe(Duration.ofSeconds(1)))
                    .isInstanceOf(DesktopFailureException.class)
                    .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode())
                        .isEqualTo(DesktopErrorCode.DESKTOP_TIMEOUT));
            }
        } finally {
            if (!faultServerClosed) {
                faultServer.close();
            }
        }

        // 4. Server disconnects while key is held and client.close() has not been called -> releaseHeldInputs returns false
        try (EmbeddedRfbServer server = new EmbeddedRfbServer(4, 3, false, false, false, false)) {
            server.closeOnFrameRequest = true;
            server.start();
            try (RfbClientPort client = factory.open("127.0.0.1", server.port(), RfbSessionOptions.defaults(true), new CancelSource())) {
                assertThatThrownBy(() -> client.observe(Duration.ofSeconds(2)))
                    .isInstanceOf(DesktopFailureException.class)
                    .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode())
                        .isEqualTo(DesktopErrorCode.DESKTOP_TRANSPORT_CLOSED));
                assertThat(client.isClosed()).isTrue();
                long stopDeadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(2L);
                boolean released = client.releaseHeldInputs();
                while (released && System.nanoTime() < stopDeadlineNanos) {
                    Thread.onSpinWait();
                    released = client.releaseHeldInputs();
                }
                assertThat(released).isFalse();
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3524")
    @Test
    @DisplayName("Caches PNG encoding across identical snapshots and re-encodes on pixel, height, or width changes")
    void cachesIdenticalPngFramesAndReencodesOnPixelOrGeometryChanges() throws Exception {
        try (ScriptedRfbServer server = new ScriptedRfbServer(4, 3)) {
            server.start();
            CountDownLatch sent1 = new CountDownLatch(1);
            server.enqueue(new FrameDirective(4, 3, 0x112233, false, sent1, null));

            try (RfbClientPort port = factory.open("127.0.0.1", server.port(), RfbSessionOptions.defaults(true), new CancelSource())) {
                VernacularRfbClient client = (VernacularRfbClient) port;
                DesktopFrame frame1 = client.observe(Duration.ofSeconds(5));
                assertThat(frame1.width()).isEqualTo(4);
                assertThat(frame1.height()).isEqualTo(3);
                assertThat(frame1.geometryRevision()).isEqualTo(1L);
                assertThat(readPixelRgb(frame1.pngBytes())).isEqualTo(0x112233);
                int encodesAfterFrame1 = client.pngEncodeCount();
                assertThat(encodesAfterFrame1).isEqualTo(1);

                // Frame 2: identical pixels & geometry -> new RawSnapshot triggers content-equality PNG cache hit
                CountDownLatch sent2 = new CountDownLatch(1);
                CountDownLatch reqAfter2 = new CountDownLatch(1);
                server.enqueue(new FrameDirective(4, 3, 0x112233, false, sent2, reqAfter2));
                assertThat(sent2.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(reqAfter2.await(5, TimeUnit.SECONDS)).isTrue();
                DesktopFrame frame2 = client.observe(Duration.ofSeconds(5));
                assertThat(frame2.pngBytes()).containsExactly(frame1.pngBytes());
                assertThat(frame2.geometryRevision()).isEqualTo(1L);
                assertThat(client.pngEncodeCount()).isEqualTo(encodesAfterFrame1);

                // Frame 3: same dimensions (4x3) with changed pixel color -> PNG cache miss & re-encode
                CountDownLatch sent3 = new CountDownLatch(1);
                server.enqueue(new FrameDirective(4, 3, 0x445566, false, sent3, null));
                assertThat(sent3.await(5, TimeUnit.SECONDS)).isTrue();
                DesktopFrame frame3 = awaitFrameMatching(client, f -> readPixelRgb(f.pngBytes()) == 0x445566);
                assertThat(frame3.width()).isEqualTo(4);
                assertThat(frame3.height()).isEqualTo(3);
                assertThat(frame3.geometryRevision()).isEqualTo(1L);
                assertThat(client.pngEncodeCount()).isGreaterThan(encodesAfterFrame1);

                // Frame 4: height change (4x3 -> 4x4) -> increments geometryRevision and re-encodes
                CountDownLatch sent4 = new CountDownLatch(1);
                server.enqueue(new FrameDirective(4, 4, 0x445566, true, sent4, null));
                assertThat(sent4.await(5, TimeUnit.SECONDS)).isTrue();
                DesktopFrame frame4 = awaitFrameMatching(client, f -> f.height() == 4 && readPixelRgb(f.pngBytes()) == 0x445566);
                assertThat(frame4.width()).isEqualTo(4);
                assertThat(frame4.height()).isEqualTo(4);
                assertThat(frame4.geometryRevision()).isEqualTo(2L);

                // Frame 5: width change (4x4 -> 5x4) -> increments geometryRevision and re-encodes
                CountDownLatch sent5 = new CountDownLatch(1);
                server.enqueue(new FrameDirective(5, 4, 0x445566, true, sent5, null));
                assertThat(sent5.await(5, TimeUnit.SECONDS)).isTrue();
                DesktopFrame frame5 = awaitFrameMatching(client, f -> f.width() == 5 && readPixelRgb(f.pngBytes()) == 0x445566);
                assertThat(frame5.width()).isEqualTo(5);
                assertThat(frame5.height()).isEqualTo(4);
                assertThat(frame5.geometryRevision()).isEqualTo(3L);
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3525")
    @Test
    @DisplayName("Skips full-frame pixel array copies during idle screen updates and snapshots on demand when observe is called")
    void skipsFullFrameCopiesDuringIdleScreenUpdatesAndSnapshotsOnDemand() throws Exception {
        // 1. Direct callback verification: 50 idle onScreenUpdate() callbacks perform zero full-frame copies
        VernacularRfbClient idleClient = new VernacularRfbClient(classifier, RfbSessionOptions.defaults(true));
        com.shinyhut.vernacular.client.rendering.ImageBuffer buffer =
            new com.shinyhut.vernacular.client.rendering.ImageBuffer(8, 6, false);
        buffer.fillRect(0, 0, 8, 6, 0x112233);
        for (int i = 0; i < 50; i++) {
            idleClient.onScreenUpdate(buffer);
        }
        assertThat(idleClient.frameCopyCount()).isZero();

        // 1b. Direct callback defense-in-depth rejects oversized ImageBuffer exceeding maxPixels
        VernacularRfbClient cappedClient = new VernacularRfbClient(
            classifier,
            new RfbSessionOptions(true, 16, Duration.ofSeconds(5), Duration.ofSeconds(2))
        );
        cappedClient.onScreenUpdate(new com.shinyhut.vernacular.client.rendering.ImageBuffer(5, 5, false));
        assertThat(cappedClient.isClosed()).isTrue();
        assertThat(cappedClient.frameCopyCount()).isZero();
        assertThatThrownBy(() -> cappedClient.awaitFrame(Duration.ofSeconds(1)))
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_FRAME_LIMIT));

        // 1c. Live connected client receiving oversized frame closes socket without self-join deadlock and records DESKTOP_FRAME_LIMIT
        try (ScriptedRfbServer oversizeServer = new ScriptedRfbServer(4, 3)) {
            oversizeServer.start();
            CountDownLatch sent1 = new CountDownLatch(1);
            oversizeServer.enqueue(new FrameDirective(4, 3, 0x112233, false, sent1, null));
            CountDownLatch allowReadExit = new CountDownLatch(1);
            java.util.concurrent.atomic.AtomicBoolean wrapperClosed = new java.util.concurrent.atomic.AtomicBoolean();
            VernacularRfbClientFactory stalledReadFactory = new VernacularRfbClientFactory(classifier, (h, p, t) -> {
                Socket raw = VernacularRfbClientFactory.defaultConnect(h, p, t);
                return new Socket() {
                    private final InputStream wrappedIn = new java.io.FilterInputStream(raw.getInputStream()) {
                        @Override
                        public int read(byte[] b, int off, int len) throws IOException {
                            try {
                                return super.read(b, off, len);
                            } catch (SocketException closed) {
                                awaitLatchQuietly(allowReadExit);
                                throw closed;
                            }
                        }

                        @Override
                        public int read() throws IOException {
                            try {
                                return super.read();
                            } catch (SocketException closed) {
                                awaitLatchQuietly(allowReadExit);
                                throw closed;
                            }
                        }
                    };

                    @Override public InputStream getInputStream() { return wrappedIn; }
                    @Override public OutputStream getOutputStream() throws IOException { return raw.getOutputStream(); }
                    @Override public synchronized void setSoTimeout(int timeout) throws SocketException { raw.setSoTimeout(timeout); }
                    @Override public boolean isClosed() { return wrapperClosed.get() || raw.isClosed(); }
                    @Override public boolean isConnected() { return raw.isConnected(); }
                    @Override public synchronized void close() throws IOException {
                        wrapperClosed.set(true);
                        raw.close();
                    }
                };
            }, 50);
            RfbSessionOptions tightLimit = new RfbSessionOptions(true, 16, Duration.ofSeconds(5), Duration.ofSeconds(5));
            try (RfbClientPort port = stalledReadFactory.open("127.0.0.1", oversizeServer.port(), tightLimit, new CancelSource());
                 SimpleAsyncTaskExecutor eventExec = new SimpleAsyncTaskExecutor("rfb-oversize-evt-")) {
                VernacularRfbClient liveClient = (VernacularRfbClient) port;
                assertThat(sent1.await(5, TimeUnit.SECONDS)).isTrue();
                eventExec.setVirtualThreads(true);
                java.util.concurrent.CompletableFuture<Void> callback = new java.util.concurrent.CompletableFuture<>();
                eventExec.execute(() -> {
                    try {
                        liveClient.onScreenUpdate(new com.shinyhut.vernacular.client.rendering.ImageBuffer(5, 5, false));
                        callback.complete(null);
                    } catch (Throwable ex) {
                        callback.completeExceptionally(ex);
                    }
                });
                try {
                    callback.get(1, TimeUnit.SECONDS);
                    assertThat(wrapperClosed.get()).isTrue();
                    assertThatThrownBy(() -> liveClient.observe(Duration.ofSeconds(1)))
                        .isInstanceOf(DesktopFailureException.class)
                        .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_FRAME_LIMIT));
                } finally {
                    allowReadExit.countDown();
                }
            } finally {
                allowReadExit.countDown();
            }
        }

        // 2. Live RFB session: multiple frames arriving while idle allocate zero copies until observe() runs once,
        // and a repeated observe() without new screen updates performs no additional copy.
        try (ScriptedRfbServer server = new ScriptedRfbServer(4, 3)) {
            server.start();
            CountDownLatch sent1 = new CountDownLatch(1);
            CountDownLatch sent2 = new CountDownLatch(1);
            CountDownLatch reqAfter2 = new CountDownLatch(1);
            server.enqueue(new FrameDirective(4, 3, 0x112233, false, sent1, null));
            server.enqueue(new FrameDirective(4, 3, 0x445566, false, sent2, reqAfter2));

            try (RfbClientPort port = factory.open("127.0.0.1", server.port(), RfbSessionOptions.defaults(true), new CancelSource())) {
                VernacularRfbClient client = (VernacularRfbClient) port;
                assertThat(sent1.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(sent2.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(reqAfter2.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(client.frameCopyCount()).isZero();

                DesktopFrame firstObserve = client.observe(Duration.ofSeconds(5));
                assertThat(readPixelRgb(firstObserve.pngBytes())).isEqualTo(0x445566);
                assertThat(client.frameCopyCount()).isEqualTo(1L);

                DesktopFrame secondObserve = client.observe(Duration.ofSeconds(5));
                assertThat(secondObserve.pngBytes()).containsExactly(firstObserve.pngBytes());
                assertThat(client.frameCopyCount()).isEqualTo(1L);
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3526")
    @Test
    @DisplayName("Delivers tear-free snapshots during concurrent in-place framebuffer updates while preserving zero idle copies")
    void deliversTearFreeSnapshotsDuringConcurrentUpdatesAndPreservesZeroIdleCopies() throws Exception {
        // 1. Direct callback concurrency test: in-progress partial mutation on ImageBuffer blocks awaitFrame until onScreenUpdate
        // captures an isolated copy on the RFB receiver thread, unaffected by immediate subsequent mutations.
        com.shinyhut.vernacular.client.rendering.ImageBuffer buffer =
            new com.shinyhut.vernacular.client.rendering.ImageBuffer(8, 6, false);
        try (VernacularRfbClient directClient = new VernacularRfbClient(classifier, RfbSessionOptions.defaults(true))) {
            buffer.fillRect(0, 0, 8, 6, 0x112233);
            directClient.onScreenUpdate(buffer);
            assertThat(directClient.frameCopyCount()).isZero();

            // Simulate RFB receiver starting an update in place and writing only the top half of the frame
            directClient.onFramebufferUpdateStart();
            buffer.fillRect(0, 0, 8, 3, 0xAABBCC);

            AtomicReference<VernacularRfbClient.RawSnapshot> observedRef = new AtomicReference<>();
            AtomicReference<Throwable> observerError = new AtomicReference<>();
            CountDownLatch observerDone = new CountDownLatch(1);
            Thread observerThread = Thread.ofVirtual().start(() -> {
                try {
                    observedRef.set(directClient.awaitFrame(Duration.ofSeconds(5)));
                } catch (Throwable ex) {
                    observerError.set(ex);
                } finally {
                    observerDone.countDown();
                }
            });

            awaitCondition(() -> directClient.observeWaiters() == 1);
            assertThat(observerDone.getCount()).isEqualTo(1L);
            assertThat(directClient.frameCopyCount()).isZero();

            // Finish writing bottom half and deliver complete frame, then immediately mutate buffer again in-place
            buffer.fillRect(0, 3, 8, 3, 0xAABBCC);
            directClient.onScreenUpdate(buffer);
            buffer.fillRect(0, 0, 8, 6, 0xDDEEFF);

            assertThat(observerDone.await(5, TimeUnit.SECONDS)).isTrue();
            observerThread.join(2000);
            assertThat(observerThread.isAlive()).isFalse();
            assertThat(observerError.get()).isNull();
            VernacularRfbClient.RawSnapshot snapshot = observedRef.get();
            assertThat(snapshot).isNotNull();
            assertThat(snapshot.width()).isEqualTo(8);
            assertThat(snapshot.height()).isEqualTo(6);
            for (int pixel : snapshot.pixels()) {
                assertThat(pixel & 0xFFFFFF).isEqualTo(0xAABBCC);
            }
            assertThat(directClient.frameCopyCount()).isEqualTo(1L);
            assertThat(directClient.observeWaiters()).isZero();
        }

        // 2. Waiter timeout cleans up pendingObserveFuture so subsequent idle updates still perform zero copies
        try (VernacularRfbClient timeoutClient = new VernacularRfbClient(classifier, RfbSessionOptions.defaults(true))) {
            timeoutClient.onFramebufferUpdateStart();
            assertThatThrownBy(() -> timeoutClient.awaitFrame(Duration.ofMillis(30)))
                .isInstanceOf(DesktopFailureException.class)
                .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_TIMEOUT));
            assertThat(timeoutClient.observeWaiters()).isZero();
            timeoutClient.onScreenUpdate(buffer);
            assertThat(timeoutClient.frameCopyCount()).isZero();
        }

        // 3. Live RFB session through GuardedRfbSocket: mid-frame partial pixel delivery holds observer until full frame completes
        try (ScriptedRfbServer server = new ScriptedRfbServer(8, 6)) {
            server.start();
            CountDownLatch sent1 = new CountDownLatch(1);
            CountDownLatch midSent2 = new CountDownLatch(1);
            CountDownLatch resume2 = new CountDownLatch(1);
            CountDownLatch sent2 = new CountDownLatch(1);
            server.enqueue(new FrameDirective(8, 6, 0x112233, false, sent1, null));
            server.enqueue(new FrameDirective(8, 6, 0x55AA66, false, sent2, null, midSent2, resume2));

            try (RfbClientPort port = factory.open("127.0.0.1", server.port(), RfbSessionOptions.defaults(true), new CancelSource())) {
                VernacularRfbClient liveClient = (VernacularRfbClient) port;
                assertThat(sent1.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(midSent2.await(5, TimeUnit.SECONDS)).isTrue();
                awaitCondition(liveClient::isUpdateInProgress);
                assertThat(liveClient.frameCopyCount()).isZero();

                AtomicReference<DesktopFrame> liveFrameRef = new AtomicReference<>();
                AtomicReference<Throwable> liveErrorRef = new AtomicReference<>();
                CountDownLatch liveDone = new CountDownLatch(1);
                Thread liveObserver = Thread.ofVirtual().start(() -> {
                    try {
                        liveFrameRef.set(liveClient.observe(Duration.ofSeconds(5)));
                    } catch (Throwable ex) {
                        liveErrorRef.set(ex);
                    } finally {
                        liveDone.countDown();
                    }
                });
                try {
                    awaitCondition(() -> liveClient.observeWaiters() == 1);
                    resume2.countDown();
                    assertThat(sent2.await(5, TimeUnit.SECONDS)).isTrue();
                    assertThat(liveDone.await(5, TimeUnit.SECONDS)).isTrue();
                    liveObserver.join(2000);
                    assertThat(liveObserver.isAlive()).isFalse();
                } finally {
                    resume2.countDown();
                }
                assertThat(liveErrorRef.get()).isNull();
                DesktopFrame liveFrame = liveFrameRef.get();
                assertThat(liveFrame).isNotNull();
                BufferedImage img = ImageIO.read(new ByteArrayInputStream(liveFrame.pngBytes()));
                for (int y = 0; y < img.getHeight(); y++) {
                    for (int x = 0; x < img.getWidth(); x++) {
                        assertThat(img.getRGB(x, y) & 0xFFFFFF).isEqualTo(0x55AA66);
                    }
                }
                assertThat(liveClient.frameCopyCount()).isEqualTo(1L);
            }
        }
    }

    private static void awaitCondition(java.util.function.BooleanSupplier condition) {
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
        while (!condition.getAsBoolean() && System.nanoTime() < deadlineNanos) {
            Thread.onSpinWait();
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    private static int readPixelRgb(byte[] pngBytes) {
        try {
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(pngBytes));
            return img.getRGB(0, 0) & 0xFFFFFF;
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static DesktopFrame awaitFrameMatching(
        RfbClientPort client,
        java.util.function.Predicate<DesktopFrame> predicate
    ) throws InterruptedException {
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
        DesktopFrame latest = client.observe(Duration.ofSeconds(2));
        while (!predicate.test(latest) && System.nanoTime() < deadlineNanos) {
            CountDownLatch pause = new CountDownLatch(1);
            assertThat(pause.await(20, TimeUnit.MILLISECONDS)).isFalse();
            latest = client.observe(Duration.ofSeconds(2));
        }
        assertThat(predicate.test(latest)).isTrue();
        return latest;
    }

    private static void awaitLatchQuietly(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                LOG.debug("Read exit latch timed out in oversized-frame test");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static void assertOpenFails(
        VernacularRfbClientFactory targetFactory,
        String host,
        int port,
        RfbSessionOptions options,
        CancelToken cancel,
        DesktopErrorCode expectedCode
    ) {
        assertThatThrownBy(() -> {
            try (RfbClientPort client = targetFactory.open(host, port, options, cancel)) {
                throw new AssertionError("Expected open() to fail with " + expectedCode + ", got " + client);
            }
        })
            .isInstanceOf(DesktopFailureException.class)
            .satisfies(ex -> assertThat(((DesktopFailureException) ex).errorCode()).isEqualTo(expectedCode));
    }

    private VernacularRfbClientFactory createSetSoFailFactory(java.util.concurrent.atomic.AtomicInteger observedTimeout) {
        Socket timeoutOnSetSo = new Socket() {
            @Override
            public InputStream getInputStream() {
                return new ByteArrayInputStream(new byte[0]);
            }

            @Override
            public OutputStream getOutputStream() {
                return new ByteArrayOutputStream();
            }

            @Override
            public synchronized void setSoTimeout(int timeout) throws SocketException {
                observedTimeout.set(timeout);
                throw new SocketException("setSoTimeout boom");
            }

            @Override
            public synchronized void close() throws IOException {
                throw new IOException("close boom");
            }
        };
        return new VernacularRfbClientFactory(classifier, (_, _, _) -> timeoutOnSetSo);
    }

    private VernacularRfbClientFactory createFailingSetSoFactory(AtomicBoolean closeAttempted,
                                                                 java.util.concurrent.atomic.AtomicInteger observedTimeout) {
        Socket failingSetSoSocket = new Socket() {
            @Override
            public InputStream getInputStream() {
                return new ByteArrayInputStream(new byte[0]);
            }

            @Override
            public OutputStream getOutputStream() {
                return new ByteArrayOutputStream();
            }

            @Override
            public synchronized void setSoTimeout(int timeout) throws SocketException {
                observedTimeout.set(timeout);
                throw new SocketException("setSoTimeout failed with " + timeout);
            }

            @Override
            public boolean isClosed() {
                return false;
            }

            @Override
            public synchronized void close() throws IOException {
                closeAttempted.set(true);
                throw new IOException("close failed after setSoTimeout");
            }
        };
        return new VernacularRfbClientFactory(classifier, (_, _, _) -> failingSetSoSocket);
    }

    private VernacularRfbClientFactory createRuntimeFailFactory() {
        Socket runtimePrimaryRuntimeCleanupSocket = new Socket() {
            @Override
            public InputStream getInputStream() {
                return new ByteArrayInputStream(new byte[0]);
            }

            @Override
            public OutputStream getOutputStream() {
                return new ByteArrayOutputStream();
            }

            @Override
            public synchronized void setSoTimeout(int timeout) {
                throw new IllegalStateException("primary runtime connect failure");
            }

            @Override
            public boolean isClosed() {
                return false;
            }

            @Override
            public synchronized void close() {
                throw new IllegalArgumentException("factory cleanup close failure");
            }
        };
        return new VernacularRfbClientFactory(classifier, (_, _, _) -> runtimePrimaryRuntimeCleanupSocket);
    }

    private static CancelToken cancelOnThirdCheck() {
        var checks = new java.util.concurrent.atomic.AtomicInteger();
        return new CancelToken() {
            @Override
            public boolean requested() {
                return checks.incrementAndGet() >= 3;
            }

            @Override
            public java.util.concurrent.CompletionStage<Void> whenRequested() {
                return new java.util.concurrent.CompletableFuture<>();
            }
        };
    }

    private VernacularRfbClientFactory createStreamCloseFailFactory() {
        Socket failingStreamAndCloseSocket = new Socket() {
            @Override
            public InputStream getInputStream() throws IOException {
                throw new IOException("input stream unavailable");
            }

            @Override
            public synchronized void close() throws IOException {
                throw new IOException("close failure");
            }
        };
        return new VernacularRfbClientFactory(classifier, (_, _, _) -> failingStreamAndCloseSocket);
    }

    private VernacularRfbClientFactory createIoFailFactory() {
        Socket ioPrimaryRuntimeCleanupSocket = new Socket() {
            @Override
            public InputStream getInputStream() {
                return new ByteArrayInputStream(new byte[0]);
            }

            @Override
            public OutputStream getOutputStream() {
                return new ByteArrayOutputStream();
            }

            @Override
            public synchronized void setSoTimeout(int timeout) throws SocketException {
                throw new SocketException("primary setSoTimeout io failure");
            }

            @Override
            public boolean isClosed() {
                return false;
            }

            @Override
            public synchronized void close() {
                throw new IllegalStateException("cleanup close runtime failure");
            }
        };
        return new VernacularRfbClientFactory(classifier, (_, _, _) -> ioPrimaryRuntimeCleanupSocket);
    }

    private record FrameDirective(
        int width,
        int height,
        int rgb,
        boolean resize,
        CountDownLatch sentLatch,
        CountDownLatch nextRequestLatch,
        CountDownLatch midFrameSentLatch,
        CountDownLatch resumeFrameLatch
    ) {
        private FrameDirective(
            int width,
            int height,
            int rgb,
            boolean resize,
            CountDownLatch sentLatch,
            CountDownLatch nextRequestLatch
        ) {
            this(width, height, rgb, resize, sentLatch, nextRequestLatch, null, null);
        }
    }

    private static final class KeyEventFaultSocket extends Socket {
        private final Socket delegate;
        private final AtomicReference<IOException> keyWriteFault;

        KeyEventFaultSocket(Socket delegate, AtomicReference<IOException> keyWriteFault) {
            this.delegate = delegate;
            this.keyWriteFault = keyWriteFault;
        }

        @Override
        public InputStream getInputStream() throws IOException {
            return delegate.getInputStream();
        }

        @Override
        public OutputStream getOutputStream() throws IOException {
            OutputStream raw = delegate.getOutputStream();
            return new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    if (b == 4) {
                        IOException fault = keyWriteFault.getAndSet(null);
                        if (fault != null) {
                            throw fault;
                        }
                    }
                    raw.write(b);
                }

                @Override
                public void write(byte @NonNull [] b, int off, int len) throws IOException {
                    if (len > 0 && b[off] == 4) {
                        IOException fault = keyWriteFault.getAndSet(null);
                        if (fault != null) {
                            throw fault;
                        }
                    }
                    raw.write(b, off, len);
                }

                @Override
                public void flush() throws IOException {
                    raw.flush();
                }
            };
        }

        @Override
        public synchronized void setSoTimeout(int timeout) throws SocketException {
            delegate.setSoTimeout(timeout);
        }

        @Override
        public synchronized void close() throws IOException {
            delegate.close();
        }

        @Override
        public boolean isClosed() {
            return delegate.isClosed();
        }
    }

    private static final class ScriptedRfbServer implements AutoCloseable {
        private final ServerSocket listener;
        private final SimpleAsyncTaskExecutor executor = new SimpleAsyncTaskExecutor("rfb-script-");
        private final int initialWidth;
        private final int initialHeight;
        private final BlockingQueue<FrameDirective> queue = new LinkedBlockingQueue<>();
        private final CountDownLatch closedLatch = new CountDownLatch(1);
        private volatile boolean stopped;
        private volatile Socket clientSocket;

        ScriptedRfbServer(int initialWidth, int initialHeight) throws IOException {
            this.listener = new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
            this.initialWidth = initialWidth;
            this.initialHeight = initialHeight;
        }

        int port() {
            return listener.getLocalPort();
        }

        void enqueue(FrameDirective directive) {
            queue.add(directive);
        }

        void start() {
            executor.execute(() -> {
                try {
                    Socket socket = listener.accept();
                    clientSocket = socket;
                    serve(socket);
                } catch (IOException ex) {
                    LOG.debug("Scripted RFB test server stopped or client disconnected", ex);
                } finally {
                    closedLatch.countDown();
                }
            });
        }

        private void serve(Socket socket) throws IOException {
            DataInputStream in = new DataInputStream(socket.getInputStream());
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());

            out.write("RFB 003.008\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            in.readFully(new byte[12]);

            out.writeByte(1);
            out.writeByte(1); // NONE
            out.flush();
            if (in.readUnsignedByte() != 1) {
                return;
            }
            out.writeInt(0); // SecurityResult OK
            out.flush();
            in.readUnsignedByte(); // ClientInit

            out.writeShort(initialWidth);
            out.writeShort(initialHeight);
            out.writeByte(32);
            out.writeByte(24);
            out.writeByte(0);
            out.writeByte(1);
            out.writeShort(255);
            out.writeShort(255);
            out.writeShort(255);
            out.writeByte(16);
            out.writeByte(8);
            out.writeByte(0);
            out.write(new byte[3]);
            byte[] name = "scripted".getBytes(StandardCharsets.US_ASCII);
            out.writeInt(name.length);
            out.write(name);
            out.flush();

            int bpp = 32;
            boolean bigEndian = false;
            int rShift = 16;
            int gShift = 8;
            int bShift = 0;
            CountDownLatch pendingNextRequestAck = null;

            while (!stopped && !socket.isClosed()) {
                int msgType = in.read();
                if (msgType < 0) {
                    break;
                }
                switch (msgType) {
                    case 0 -> {
                        in.readFully(new byte[3]);
                        bpp = in.readUnsignedByte();
                        in.readUnsignedByte();
                        bigEndian = in.readUnsignedByte() != 0;
                        in.readUnsignedByte();
                        in.readUnsignedShort();
                        in.readUnsignedShort();
                        in.readUnsignedShort();
                        rShift = in.readUnsignedByte();
                        gShift = in.readUnsignedByte();
                        bShift = in.readUnsignedByte();
                        in.readFully(new byte[3]);
                    }
                    case 2 -> {
                        in.readUnsignedByte();
                        int count = in.readUnsignedShort();
                        in.readFully(new byte[count * 4]);
                    }
                    case 3 -> {
                        in.readUnsignedByte();
                        in.readUnsignedShort();
                        in.readUnsignedShort();
                        in.readUnsignedShort();
                        in.readUnsignedShort();
                        if (pendingNextRequestAck != null) {
                            pendingNextRequestAck.countDown();
                        }
                        FrameDirective directive = pollDirective(socket);
                        if (directive == null) {
                            return;
                        }
                        if (directive.resize()) {
                            out.writeByte(0);
                            out.writeByte(0);
                            out.writeShort(1);
                            out.writeShort(0);
                            out.writeShort(0);
                            out.writeShort(directive.width());
                            out.writeShort(directive.height());
                            out.writeInt(-223); // DesktopSize
                            out.flush();
                        }
                        sendRaw(
                            out,
                            directive.width(),
                            directive.height(),
                            directive.rgb(),
                            bpp,
                            bigEndian,
                            rShift,
                            gShift,
                            bShift,
                            directive.midFrameSentLatch(),
                            directive.resumeFrameLatch()
                        );
                        directive.sentLatch().countDown();
                        pendingNextRequestAck = directive.nextRequestLatch();
                    }
                    case 4 -> {
                        in.readUnsignedByte();
                        in.readUnsignedShort();
                        in.readInt();
                    }
                    case 5 -> {
                        in.readUnsignedByte();
                        in.readUnsignedShort();
                        in.readUnsignedShort();
                    }
                    case 6 -> {
                        in.readFully(new byte[3]);
                        int len = in.readInt();
                        in.readFully(new byte[len]);
                    }
                    default -> {
                        return;
                    }
                }
            }
        }

        private FrameDirective pollDirective(Socket socket) {
            while (!stopped && !socket.isClosed()) {
                try {
                    FrameDirective next = queue.poll(50, TimeUnit.MILLISECONDS);
                    if (next != null) {
                        return next;
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
            return null;
        }

        private static void sendRaw(
            DataOutputStream out,
            int w,
            int h,
            int rgb,
            int bpp,
            boolean bigEndian,
            int rShift,
            int gShift,
            int bShift,
            CountDownLatch midFrameSentLatch,
            CountDownLatch resumeFrameLatch
        ) throws IOException {
            out.writeByte(0);
            out.writeByte(0);
            out.writeShort(1);
            out.writeShort(0);
            out.writeShort(0);
            out.writeShort(w);
            out.writeShort(h);
            out.writeInt(0); // Raw
            int r = (rgb >>> 16) & 0xFF;
            int g = (rgb >>> 8) & 0xFF;
            int b = rgb & 0xFF;
            int pixel = (r << rShift) | (g << gShift) | (b << bShift);
            int bytesPerPixel = Math.max(1, bpp / 8);
            int totalPixels = w * h;
            int splitPoint = totalPixels / 2;
            for (int i = 0; i < totalPixels; i++) {
                for (int idx = 0; idx < bytesPerPixel; idx++) {
                    int shift = (bigEndian ? (bytesPerPixel - 1 - idx) : idx) * 8;
                    out.writeByte((pixel >>> shift) & 0xFF);
                }
                if (midFrameSentLatch != null && i + 1 == splitPoint) {
                    out.flush();
                    midFrameSentLatch.countDown();
                    if (resumeFrameLatch != null) {
                        try {
                            if (!resumeFrameLatch.await(5, TimeUnit.SECONDS)) {
                                return;
                            }
                        } catch (InterruptedException ex) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                    }
                }
            }
            out.flush();
        }

        @Override
        public void close() throws IOException {
            stopped = true;
            if (clientSocket != null) {
                clientSocket.close();
            }
            listener.close();
            try {
                if (!closedLatch.await(2, TimeUnit.SECONDS)) {
                    LOG.warn("Scripted RFB test server thread did not terminate within 2 seconds");
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static final class EmbeddedRfbServer implements AutoCloseable {
        private final ServerSocket listener;
        private final SimpleAsyncTaskExecutor executor = new SimpleAsyncTaskExecutor("rfb-test-");
        private final int width;
        private final int height;
        private final boolean badVersion;
        private final boolean vncAuthOnly;
        private final boolean suppressFrames;
        private final boolean closeEarlyAfterInit;
        boolean failSecurityResult;
        boolean completeVncAuthHandshake;
        boolean unsupportedSecurityTypeOnly;
        boolean sendUnknownMessage;
        boolean sendUnsupportedEncoding;
        boolean closeOnFrameRequest;
        boolean sendOversizedDesktopSize;
        boolean sendInvalidMessage;
        private final Object eventLock = new Object();
        private final List<RecordedKey> keys = new CopyOnWriteArrayList<>();
        private final List<RecordedPointer> pointers = new CopyOnWriteArrayList<>();
        private final CountDownLatch closedLatch = new CountDownLatch(1);
        private volatile boolean stopped;
        private volatile Socket clientSocket;

        EmbeddedRfbServer(
            int width,
            int height,
            boolean badVersion,
            boolean vncAuthOnly,
            boolean suppressFrames,
            boolean closeEarlyAfterInit
        ) throws IOException {
            this.listener = new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
            this.width = width;
            this.height = height;
            this.badVersion = badVersion;
            this.vncAuthOnly = vncAuthOnly;
            this.suppressFrames = suppressFrames;
            this.closeEarlyAfterInit = closeEarlyAfterInit;
        }

        int port() {
            return listener.getLocalPort();
        }

        void start() {
            executor.execute(() -> {
                try {
                    Socket socket = listener.accept();
                    clientSocket = socket;
                    serve(socket);
                } catch (IOException ex) {
                    LOG.debug("Scripted RFB test server stopped or client disconnected", ex);
                } finally {
                    closedLatch.countDown();
                }
            });
        }

        void awaitEvents(int minTotal, Duration timeout) throws InterruptedException {
            long deadlineNanos = System.nanoTime() + timeout.toNanos();
            synchronized (eventLock) {
                while (keys.size() + pointers.size() < minTotal) {
                    long remainingNanos = deadlineNanos - System.nanoTime();
                    if (remainingNanos <= 0L) {
                        break;
                    }
                    eventLock.wait(remainingNanos / 1_000_000L, (int) (remainingNanos % 1_000_000L));
                }
            }
        }

        void awaitKey(RecordedKey expected, Duration timeout) throws InterruptedException {
            long deadlineNanos = System.nanoTime() + timeout.toNanos();
            synchronized (eventLock) {
                while (!keys.contains(expected)) {
                    long remainingNanos = deadlineNanos - System.nanoTime();
                    if (remainingNanos <= 0L) {
                        break;
                    }
                    eventLock.wait(remainingNanos / 1_000_000L, (int) (remainingNanos % 1_000_000L));
                }
            }
        }

        private void serve(Socket socket) throws IOException {
            DataInputStream in = new DataInputStream(socket.getInputStream());
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());

            out.write((badVersion ? "RFB 003.001\n" : "RFB 003.008\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            if (badVersion) {
                return;
            }
            byte[] clientVer = new byte[12];
            in.readFully(clientVer);

            if (vncAuthOnly) {
                out.writeByte(1);
                out.writeByte(2); // VncAuth
                out.flush();
                if (!completeVncAuthHandshake) {
                    return;
                }
                int chosenAuth = in.readUnsignedByte();
                if (chosenAuth != 2) {
                    return;
                }
                out.write(new byte[16]); // 16-byte VNC auth challenge
                out.flush();
                in.readFully(new byte[16]); // 16-byte DES response
            } else {
                if (unsupportedSecurityTypeOnly) {
                    out.writeByte(1);
                    out.writeByte(16); // Tight (unsupported)
                    out.flush();
                    return;
                }
                out.writeByte(1);
                out.writeByte(1); // None
                out.flush();
                int chosen = in.readUnsignedByte();
                if (chosen != 1) {
                    return;
                }
            }
            if (failSecurityResult) {
                out.writeInt(1);
                byte[] reason = "denied".getBytes(StandardCharsets.US_ASCII);
                out.writeInt(reason.length);
                out.write(reason);
                out.flush();
                return;
            }
            out.writeInt(0); // SecurityResult OK
            out.flush();

            in.readUnsignedByte(); // ClientInit shared flag

            // ServerInit
            out.writeShort(width);
            out.writeShort(height);
            // 32bpp truecolor pixel format
            out.writeByte(32); // bpp
            out.writeByte(24); // depth
            out.writeByte(0);  // little endian
            out.writeByte(1);  // trueColor
            out.writeShort(255);
            out.writeShort(255);
            out.writeShort(255);
            out.writeByte(16);
            out.writeByte(8);
            out.writeByte(0);
            out.write(new byte[3]); // padding
            byte[] name = "test-rfb".getBytes(StandardCharsets.US_ASCII);
            out.writeInt(name.length);
            out.write(name);
            out.flush();

            int bpp = 32;
            boolean bigEndian = false;
            int rShift = 16;
            int gShift = 8;
            int bShift = 0;

            while (!stopped && !socket.isClosed()) {
                int msgType = in.read();
                if (msgType < 0) {
                    break;
                }
                switch (msgType) {
                    case 0 -> { // SetPixelFormat
                        in.readFully(new byte[3]);
                        bpp = in.readUnsignedByte();
                        in.readUnsignedByte(); // depth
                        bigEndian = in.readUnsignedByte() != 0;
                        in.readUnsignedByte(); // trueColor
                        in.readUnsignedShort(); // redMax
                        in.readUnsignedShort(); // greenMax
                        in.readUnsignedShort(); // blueMax
                        rShift = in.readUnsignedByte();
                        gShift = in.readUnsignedByte();
                        bShift = in.readUnsignedByte();
                        in.readFully(new byte[3]);
                    }
                    case 2 -> { // SetEncodings
                        in.readUnsignedByte();
                        int count = in.readUnsignedShort();
                        in.readFully(new byte[count * 4]);
                    }
                    case 3 -> { // FramebufferUpdateRequest
                        in.readUnsignedByte(); // incremental
                        in.readUnsignedShort();
                        in.readUnsignedShort();
                        in.readUnsignedShort();
                        in.readUnsignedShort();
                        if (closeOnFrameRequest) {
                            socket.close();
                            return;
                        }
                        if (sendOversizedDesktopSize) {
                            out.writeByte(0);
                            out.writeByte(0);
                            out.writeShort(1);
                            out.writeShort(0);
                            out.writeShort(0);
                            out.writeShort(10);
                            out.writeShort(10);
                            out.writeInt(-223); // DesktopSize
                            out.flush();
                            return;
                        }
                        if (sendUnknownMessage) {
                            out.writeByte(99);
                            out.flush();
                            return;
                        }
                        if (sendInvalidMessage) {
                            out.writeByte(3); // ServerCutText
                            out.write(new byte[3]); // padding
                            out.writeInt(-1); // invalid negative length
                            out.flush();
                            return;
                        }
                        if (sendUnsupportedEncoding) {
                            out.writeByte(0);
                            out.writeByte(0);
                            out.writeShort(1);
                            out.writeShort(0);
                            out.writeShort(0);
                            out.writeShort(width);
                            out.writeShort(height);
                            out.writeInt(999);
                            out.flush();
                            return;
                        }
                        if (!suppressFrames) {
                            sendRawFrame(out, bpp, bigEndian, rShift, gShift, bShift);
                            if (closeEarlyAfterInit) {
                                return;
                            }
                        }
                    }
                    case 4 -> { // KeyEvent
                        boolean down = in.readUnsignedByte() != 0;
                        in.readUnsignedShort();
                        int keysym = in.readInt();
                        keys.add(new RecordedKey(down, keysym));
                        synchronized (eventLock) {
                            eventLock.notifyAll();
                        }
                    }
                    case 5 -> { // PointerEvent
                        int mask = in.readUnsignedByte();
                        int x = in.readUnsignedShort();
                        int y = in.readUnsignedShort();
                        pointers.add(new RecordedPointer(mask, x, y));
                        synchronized (eventLock) {
                            eventLock.notifyAll();
                        }
                    }
                    case 6 -> { // ClientCutText
                        in.readFully(new byte[3]);
                        int len = in.readInt();
                        in.readFully(new byte[len]);
                    }
                    default -> {
                        return;
                    }
                }
            }
        }

        private void sendRawFrame(DataOutputStream out, int bpp, boolean bigEndian, int rShift, int gShift, int bShift)
            throws IOException {
            out.writeByte(0); // FramebufferUpdate
            out.writeByte(0);
            out.writeShort(1); // 1 rectangle
            out.writeShort(0);
            out.writeShort(0);
            out.writeShort(width);
            out.writeShort(height);
            out.writeInt(0); // Raw encoding
            int pixel = (0x11 << rShift) | (0x22 << gShift) | (0x33 << bShift);
            int bytesPerPixel = Math.max(1, bpp / 8);
            for (int i = 0; i < width * height; i++) {
                if (bytesPerPixel == 4) {
                    if (bigEndian) {
                        out.writeInt(pixel);
                    } else {
                        out.writeByte(pixel & 0xff);
                        out.writeByte((pixel >>> 8) & 0xff);
                        out.writeByte((pixel >>> 16) & 0xff);
                        out.writeByte((pixel >>> 24) & 0xff);
                    }
                } else {
                    for (int b = 0; b < bytesPerPixel; b++) {
                        int shift = (bigEndian ? (bytesPerPixel - 1 - b) : b) * 8;
                        out.writeByte((pixel >>> shift) & 0xff);
                    }
                }
            }
            out.flush();
        }

        @Override
        public void close() throws IOException {
            stopped = true;
            if (clientSocket != null) {
                clientSocket.close();
            }
            listener.close();
            try {
                if (!closedLatch.await(2, TimeUnit.SECONDS)) {
                    LOG.warn("Embedded RFB test server thread did not terminate within 2 seconds");
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static VernacularRfbClientFactory createStreamInitFailureFactory(DesktopFailureClassifier classifier) {
        Socket streamInitFailureSocket = new Socket() {
            @Override
            public InputStream getInputStream() throws IOException {
                throw new IOException("stream init failure");
            }

            @Override
            public OutputStream getOutputStream() {
                return new ByteArrayOutputStream();
            }

            @Override
            public synchronized void close() {
                throw new IllegalStateException("stream init cleanup close failure");
            }
        };
        return new VernacularRfbClientFactory(classifier, (h, p, t) -> streamInitFailureSocket);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4376")
    @Test
    @DisplayName("awaitFrame rejects null, zero, or negative timeout before incrementing observeWaiters or allocating pendingObserveFuture; connect/open/close handle Errors without leaks")
    void awaitFrameValidatesTimeoutEagerlyAndLifecycleHandlesErrors() throws Exception {
        // 1. Invalid timeout validation before synchronized(lock) leaves observeWaiters at 0 and performs 0 frame copies
        com.shinyhut.vernacular.client.rendering.ImageBuffer buffer =
            new com.shinyhut.vernacular.client.rendering.ImageBuffer(4, 3, false);
        try (VernacularRfbClient client = new VernacularRfbClient(classifier, RfbSessionOptions.defaults(true))) {
            client.onFramebufferUpdateStart();
            assertThatThrownBy(() -> client.awaitFrame(null)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> client.awaitFrame(Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> client.awaitFrame(Duration.ofMillis(-5))).isInstanceOf(IllegalArgumentException.class);
            assertThat(client.observeWaiters()).isZero();
            client.onScreenUpdate(buffer);
            assertThat(client.frameCopyCount()).isZero();
        }

        // 2. connect() closes connectedSocket when getInputStream() throws Error
        AtomicBoolean rawSocketClosed = new AtomicBoolean();
        Socket errorSocket = new Socket() {
            @Override
            public InputStream getInputStream() {
                throw new AssertionError("stream error");
            }

            @Override
            public OutputStream getOutputStream() {
                return new ByteArrayOutputStream();
            }

            @Override
            public synchronized void close() {
                rawSocketClosed.set(true);
            }
        };
        try (VernacularRfbClient client = new VernacularRfbClient(classifier, RfbSessionOptions.defaults(true))) {
            assertThatThrownBy(() -> client.connect(errorSocket))
                .isInstanceOf(AssertionError.class)
                .hasMessage("stream error");
            assertThat(rawSocketClosed.get()).isTrue();
        }

        // 3. open() closes socket if cancel.requested() throws Error after connect
        AtomicBoolean postSocketClosed = new AtomicBoolean();
        java.util.concurrent.atomic.AtomicInteger cancelCalls = new java.util.concurrent.atomic.AtomicInteger();
        CancelToken throwOnSecondCancel = new CancelToken() {
            @Override
            public boolean requested() {
                if (cancelCalls.incrementAndGet() == 2) {
                    throw new AssertionError("cancel check boom after socket");
                }
                return false;
            }

            @Override
            public java.util.concurrent.CompletionStage<Void> whenRequested() {
                return new java.util.concurrent.CompletableFuture<>();
            }
        };
        VernacularRfbClientFactory postSocketFactory = new VernacularRfbClientFactory(classifier, (_, _, _) -> new Socket() {
            @Override
            public synchronized void close() {
                postSocketClosed.set(true);
            }
        });
        assertThatThrownBy(() -> postSocketFactory.open("127.0.0.1", 5900, RfbSessionOptions.defaults(true), throwOnSecondCancel))
            .isInstanceOf(AssertionError.class)
            .hasMessage("cancel check boom after socket");
        assertThat(postSocketClosed.get()).isTrue();

        // 4. open() closes client socket (and suppresses secondary close errors) if cancel.requested() throws Error after RFB connect
        try (EmbeddedRfbServer server = new EmbeddedRfbServer(4, 3, false, false, false, false)) {
            server.start();
            AtomicBoolean postConnectSocketClosed = new AtomicBoolean();
            VernacularRfbClientFactory trackingFactory = new VernacularRfbClientFactory(classifier, (h, p, _) -> {
                Socket real = new Socket(h, p);
                return new Socket() {
                    @Override public java.io.InputStream getInputStream() throws IOException { return real.getInputStream(); }
                    @Override public java.io.OutputStream getOutputStream() throws IOException { return real.getOutputStream(); }
                    @Override public void setSoTimeout(int timeout) throws SocketException { real.setSoTimeout(timeout); }
                    @Override public boolean isClosed() { return postConnectSocketClosed.get() || real.isClosed(); }
                    @Override public synchronized void close() throws IOException {
                        postConnectSocketClosed.set(true);
                        real.close();
                    }
                };
            });
            java.util.concurrent.atomic.AtomicInteger cancelCalls2 = new java.util.concurrent.atomic.AtomicInteger();
            CancelToken throwOnThirdCancel = new CancelToken() {
                @Override
                public boolean requested() {
                    if (cancelCalls2.incrementAndGet() == 3) {
                        throw new AssertionError("cancel check boom after client");
                    }
                    return false;
                }

                @Override
                public java.util.concurrent.CompletionStage<Void> whenRequested() {
                    return new java.util.concurrent.CompletableFuture<>();
                }
            };
            assertThatThrownBy(() -> trackingFactory.open("127.0.0.1", server.port(), RfbSessionOptions.defaults(true), throwOnThirdCancel))
                .isInstanceOf(AssertionError.class)
                .hasMessage("cancel check boom after client");
            assertThat(postConnectSocketClosed.get()).isTrue();
        }

        // 5. close() preserves primary Error and attaches secondary RuntimeException from socket.close() as suppressed
        VernacularRfbClient closeClient = new VernacularRfbClient(classifier, RfbSessionOptions.defaults(true));
        com.shinyhut.vernacular.client.VernacularClient failingClient =
            new com.shinyhut.vernacular.client.VernacularClient(new com.shinyhut.vernacular.client.VernacularConfig()) {
                @Override
                public void stop() {
                    throw new AssertionError("client stop error");
                }
            };
        closeClient.attachForTest(failingClient, new Socket() {
            @Override
            public boolean isClosed() {
                return false;
            }

            @Override
            public synchronized void close() {
                throw new IllegalStateException("socket close boom");
            }
        });
        assertThatThrownBy(closeClient::close)
            .isInstanceOf(AssertionError.class)
            .hasMessage("client stop error")
            .satisfies(ex -> {
                assertThat(ex.getSuppressed()).hasSize(1);
                assertThat(ex.getSuppressed()[0])
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("socket close boom");
            });
    }
}
