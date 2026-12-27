package io.github.jaeseongs95.opermand.desktop.rfb;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import javax.imageio.ImageIO;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.shinyhut.vernacular.client.VernacularClient;
import com.shinyhut.vernacular.client.VernacularConfig;
import com.shinyhut.vernacular.client.VncSession;
import com.shinyhut.vernacular.client.exceptions.AuthenticationFailedException;
import com.shinyhut.vernacular.client.exceptions.AuthenticationRequiredException;
import com.shinyhut.vernacular.client.exceptions.InvalidMessageException;
import com.shinyhut.vernacular.client.exceptions.NoSupportedSecurityTypesException;
import com.shinyhut.vernacular.client.exceptions.SecurityTypeFailedException;
import com.shinyhut.vernacular.client.exceptions.UnknownMessageTypeException;
import com.shinyhut.vernacular.client.exceptions.UnsupportedEncodingException;
import com.shinyhut.vernacular.client.exceptions.UnsupportedProtocolVersionException;
import com.shinyhut.vernacular.client.exceptions.VncException;
import com.shinyhut.vernacular.client.rendering.ImageBuffer;

import io.github.jaeseongs95.opermand.desktop.model.DesktopFailure;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureClassifier;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureException;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFrame;
import io.github.jaeseongs95.opermand.desktop.model.RfbClientPort;
import io.github.jaeseongs95.opermand.desktop.model.RfbSessionOptions;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopAction;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopActions;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopReadiness;
import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionAttempt;

/**
 * {@link RfbClientPort} backed by {@code io.xpipe:vernacular:1.21}. All Vernacular types remain strictly encapsulated
 * inside {@code desktop.rfb} (stage 4 design C.1).
 */
final class VernacularRfbClient implements RfbClientPort {

    private static final Logger LOG = LoggerFactory.getLogger(VernacularRfbClient.class);
    private static final int MAX_HELD_KEYS = 256;
    private static final int POINTER_BUTTON_BITS = 8;
    private static final int TARGET_FRAMES_PER_SECOND = 2;

    private final DesktopFailureClassifier classifier;
    private final RfbSessionOptions options;
    private final int targetFramesPerSecond;
    private final Object lock = new Object();
    private final Set<Integer> heldKeys = new LinkedHashSet<>();
    private final AtomicLong frameCopyCount = new AtomicLong();

    private volatile Socket socket;
    private VernacularClient client;
    private CompletableFuture<RawSnapshot> pendingObserveFuture;
    private int observeWaiters;
    private boolean updateInProgress;
    private ImageBuffer latestBuffer;
    private long latestBufferVersion;
    private long snappedBufferVersion;
    private RawSnapshot latestFrame;
    private long geometryRevision;
    private int lastWidth;
    private int lastHeight;
    private int heldButtonsMask;
    private int pointerX;
    private int pointerY;
    private DesktopFailure fatalFailure;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Object encodeLock = new Object();
    private RawSnapshot cachedSnapshot;
    private int cachedWidth;
    private int cachedHeight;
    private int[] cachedPixels;
    private byte[] cachedPng;

    static final class RawSnapshot {
        private final int width;
        private final int height;
        private final long geometryRevision;
        private final int[] pixels;

        private RawSnapshot(int width, int height, long geometryRevision, int[] pixels) {
            this.width = width;
            this.height = height;
            this.geometryRevision = geometryRevision;
            this.pixels = pixels;
        }

        int width() {
            return width;
        }

        int height() {
            return height;
        }

        long geometryRevision() {
            return geometryRevision;
        }

        int[] pixels() {
            return pixels;
        }
    }

    VernacularRfbClient(DesktopFailureClassifier classifier, RfbSessionOptions options) {
        this(classifier, options, TARGET_FRAMES_PER_SECOND);
    }

    VernacularRfbClient(DesktopFailureClassifier classifier, RfbSessionOptions options, int targetFramesPerSecond) {
        this.classifier = Objects.requireNonNull(classifier, "classifier");
        this.options = Objects.requireNonNull(options, "options");
        if (targetFramesPerSecond < 1) {
            throw new IllegalArgumentException("targetFramesPerSecond must be positive");
        }
        this.targetFramesPerSecond = targetFramesPerSecond;
    }

    void connect(Socket connectedSocket) {
        Objects.requireNonNull(connectedSocket, "connectedSocket");
        GuardedRfbSocket guardedSocket;
        try {
            guardedSocket = new GuardedRfbSocket(
                connectedSocket,
                classifier,
                options.allowNoneSecurity(),
                options.maxPixels(),
                this::onFramebufferUpdateStart
            );
        } catch (IOException ex) {
            DesktopFailureException failure = new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_TRANSPORT_FAILED, false, ExecutionAttempt.UNKNOWN, ""),
                ex
            );
            try {
                closeQuietSocket(connectedSocket);
            } catch (RuntimeException | Error closeEx) {
                failure.addSuppressed(closeEx);
            }
            throw failure;
        } catch (RuntimeException | Error ex) {
            try {
                closeQuietSocket(connectedSocket);
            } catch (RuntimeException | Error closeEx) {
                ex.addSuppressed(closeEx);
            }
            throw ex;
        }
        this.socket = guardedSocket;
        try {
            VernacularConfig config = buildVernacularConfig();
            VernacularClient vncClient = new VernacularClient(config);
            this.client = vncClient;
            guardedSocket.setSoTimeout(clampMillis(options.connectTimeout()));
            vncClient.start(guardedSocket);
            DesktopFailure failure = currentFatalFailure();
            if (failure != null) {
                throw failAndClose(failure, null);
            }
            if (!vncClient.isRunning()) {
                throw failAndClose(classifier.classify(DesktopErrorCode.DESKTOP_TRANSPORT_FAILED, false, ExecutionAttempt.UNKNOWN, ""), null);
            }
            VncSession session = vncClient.getSession();
            if (session != null) {
                long pixels = (long) session.getFramebufferWidth() * session.getFramebufferHeight();
                if (pixels <= 0 || pixels > options.maxPixels()) {
                    throw failAndClose(classifier.classify(DesktopErrorCode.DESKTOP_FRAME_LIMIT, false, ExecutionAttempt.NOT_ATTEMPTED, ""), null);
                }
            }
            guardedSocket.setSoTimeout(0);
        } catch (IOException ex) {
            throw failAndClose(classifyConnectFailure(ex), ex);
        } catch (RuntimeException | Error ex) {
            try {
                close();
            } catch (RuntimeException | Error closeEx) {
                ex.addSuppressed(closeEx);
            }
            throw ex;
        }
    }

    private VernacularConfig buildVernacularConfig() {
        VernacularConfig config = new VernacularConfig();
        config.setShared(true);
        config.setEnableExtendedClipboard(false);
        config.setTargetFramesPerSecond(targetFramesPerSecond);
        config.setUseLocalMousePointer(false);
        config.setEnableCopyrectEncoding(true);
        config.setEnableRreEncoding(true);
        config.setEnableHextileEncoding(true);
        config.setEnableZLibEncoding(false);
        config.setEnableExtendedDesktopSize(false);
        if (options.hasVncPassword()) {
            config.setPasswordSupplier(() -> {
                char[] raw = options.vncPassword().reveal();
                try {
                    return new String(raw);
                } finally {
                    Arrays.fill(raw, '\0');
                }
            });
        }
        config.setScreenUpdateListener(this::onScreenUpdate);
        config.setErrorListener(ex -> onVncError(ex, !isInitialized()));
        return config;
    }

    @Override
    public DesktopFrame observe(Duration timeout) {
        Objects.requireNonNull(timeout, "timeout");
        ensureOpen();
        RawSnapshot snapshot = awaitFrame(timeout);
        byte[] png = encodePng(snapshot);
        return new DesktopFrame(snapshot.width(), snapshot.height(), snapshot.geometryRevision(), png);
    }

    @Override
    public void sendInput(DesktopActions actions) {
        Objects.requireNonNull(actions, "actions");
        ensureOpen();
        for (DesktopAction action : actions.actions()) {
            ensureOpen();
            switch (action) {
                case DesktopAction.KeyAction key -> sendKey(key.keysym(), key.down());
                case DesktopAction.PointerAction ptr -> sendPointer(ptr.x(), ptr.y(), ptr.buttons());
                case DesktopAction.TextAction text -> sendText(text.text());
            }
        }
        DesktopFailure failure = currentFatalFailure();
        if (failure != null) {
            throw new DesktopFailureException(failure);
        }
    }

    @Override
    public boolean releaseHeldInputs() {
        VernacularClient activeClient = this.client;
        if (activeClient == null || closed.get() || currentFatalFailure() != null || !activeClient.isRunning()) {
            synchronized (lock) {
                heldKeys.clear();
                heldButtonsMask = 0;
            }
            return false;
        }
        int[] keysToRelease;
        int buttonsToRelease;
        int x;
        int y;
        synchronized (lock) {
            keysToRelease = heldKeys.stream().mapToInt(Integer::intValue).toArray();
            heldKeys.clear();
            buttonsToRelease = heldButtonsMask;
            heldButtonsMask = 0;
            x = pointerX;
            y = pointerY;
        }
        for (int keysym : keysToRelease) {
            activeClient.updateKey(keysym, false);
        }
        if (buttonsToRelease != 0) {
            activeClient.moveMouse(x, y);
            for (int bit = 0; bit < POINTER_BUTTON_BITS; bit++) {
                if ((buttonsToRelease & (1 << bit)) != 0) {
                    activeClient.updateMouseButton(bit + 1, false);
                }
            }
        }
        return true;
    }

    @Override
    public DesktopReadiness readState(Instant observedAt) {
        Objects.requireNonNull(observedAt, "observedAt");
        return DesktopReadiness.transportReady(observedAt);
    }

    @Override
    public boolean isClosed() {
        VernacularClient activeClient = this.client;
        return closed.get() || currentFatalFailure() != null || activeClient == null || !activeClient.isRunning();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        Throwable failure = null;
        try {
            VernacularClient activeClient = this.client;
            if (activeClient != null) {
                try {
                    releaseInternalBeforeStop(activeClient);
                } catch (RuntimeException | Error ex) {
                    failure = ex;
                } finally {
                    try {
                        activeClient.stop();
                    } catch (RuntimeException | Error stopEx) {
                        if (failure != null) {
                            failure.addSuppressed(stopEx);
                        } else {
                            failure = stopEx;
                        }
                    }
                }
            }
        } finally {
            Socket activeSocket = this.socket;
            if (activeSocket != null && !activeSocket.isClosed()) {
                try {
                    activeSocket.close();
                } catch (IOException ex) {
                    LOG.debug("Ignoring non-fatal socket close error after RFB stop", ex);
                } catch (RuntimeException | Error ex) {
                    if (failure != null) {
                        failure.addSuppressed(ex);
                    } else {
                        failure = ex;
                    }
                }
            }
            synchronized (lock) {
                updateInProgress = false;
                if (pendingObserveFuture != null && !pendingObserveFuture.isDone()) {
                    pendingObserveFuture.completeExceptionally(
                        new DesktopFailureException(
                            classifier.classify(DesktopErrorCode.DESKTOP_TRANSPORT_CLOSED, false, ExecutionAttempt.UNKNOWN, "")
                        )
                    );
                    pendingObserveFuture = null;
                }
            }
        }
        if (failure instanceof Error error) {
            throw error;
        }
        if (failure != null) {
            throw (RuntimeException) failure;
        }
    }

    DesktopFailure classifyConnectFailure(IOException ex) {
        if (ex instanceof GuardedRfbSocket.RfbGuardException guarded) {
            return guarded.failure();
        }
        if (ex instanceof SocketTimeoutException) {
            return classifier.startTimeout();
        }
        return classifier.classify(DesktopErrorCode.DESKTOP_TRANSPORT_FAILED, false, ExecutionAttempt.UNKNOWN, "");
    }

    private DesktopFailureException failAndClose(DesktopFailure failure, Throwable cause) {
        DesktopFailureException primary = cause == null ? new DesktopFailureException(failure) : new DesktopFailureException(failure, cause);
        try {
            close();
        } catch (RuntimeException | Error closeEx) {
            primary.addSuppressed(closeEx);
        }
        return primary;
    }

    private void releaseInternalBeforeStop(VernacularClient activeClient) {
        if (!activeClient.isRunning()) {
            synchronized (lock) {
                heldKeys.clear();
                heldButtonsMask = 0;
            }
            return;
        }
        int[] keysToRelease;
        int buttonsToRelease;
        synchronized (lock) {
            keysToRelease = heldKeys.stream().mapToInt(Integer::intValue).toArray();
            heldKeys.clear();
            buttonsToRelease = heldButtonsMask;
            heldButtonsMask = 0;
        }
        for (int keysym : keysToRelease) {
            activeClient.updateKey(keysym, false);
        }
        if (buttonsToRelease != 0) {
            for (int bit = 0; bit < POINTER_BUTTON_BITS; bit++) {
                if ((buttonsToRelease & (1 << bit)) != 0) {
                    activeClient.updateMouseButton(bit + 1, false);
                }
            }
        }
    }

    private void sendKey(int keysym, boolean down) {
        synchronized (lock) {
            if (down && !heldKeys.contains(keysym) && heldKeys.size() >= MAX_HELD_KEYS) {
                throw new DesktopFailureException(
                    classifier.classify(DesktopErrorCode.DESKTOP_KEY_LIMIT, false, ExecutionAttempt.UNKNOWN, "")
                );
            }
            if (down) {
                heldKeys.add(keysym);
            } else {
                heldKeys.remove(keysym);
            }
        }
        client.updateKey(keysym, down);
    }

    private void sendPointer(int x, int y, int buttons) {
        int previousMask;
        synchronized (lock) {
            previousMask = heldButtonsMask;
            heldButtonsMask = buttons;
            pointerX = x;
            pointerY = y;
        }
        client.moveMouse(x, y);
        for (int bit = 0; bit < POINTER_BUTTON_BITS; bit++) {
            int bitMask = 1 << bit;
            boolean wasPressed = (previousMask & bitMask) != 0;
            boolean nowPressed = (buttons & bitMask) != 0;
            if (wasPressed != nowPressed) {
                client.updateMouseButton(bit + 1, nowPressed);
            }
        }
    }

    private void sendText(String text) {
        int offset = 0;
        while (offset < text.length()) {
            int codePoint = text.codePointAt(offset);
            offset += Character.charCount(codePoint);
            int keysym = mapCodePointToKeysym(codePoint);
            sendKey(keysym, true);
            sendKey(keysym, false);
        }
    }

    private static int mapCodePointToKeysym(int codePoint) {
        if (codePoint == '\n') {
            return 0xff0d;
        }
        if (codePoint == '\t') {
            return 0xff09;
        }
        if (codePoint < 256) {
            return codePoint;
        }
        return 0x1000000 + codePoint;
    }

    void onFramebufferUpdateStart() {
        synchronized (lock) {
            updateInProgress = true;
        }
    }

    void attachForTest(VernacularClient activeClient, Socket activeSocket) {
        this.client = activeClient;
        this.socket = activeSocket;
    }

    int observeWaiters() {
        synchronized (lock) {
            return observeWaiters;
        }
    }

    boolean isUpdateInProgress() {
        synchronized (lock) {
            return updateInProgress;
        }
    }

    RawSnapshot awaitFrame(Duration timeout) {
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("Observe timeout must be positive");
        }
        CompletableFuture<RawSnapshot> waiter;
        synchronized (lock) {
            if (fatalFailure != null) {
                throw new DesktopFailureException(fatalFailure);
            }
            if (closed.get()) {
                throw new DesktopFailureException(
                    classifier.classify(DesktopErrorCode.DESKTOP_TRANSPORT_CLOSED, false, ExecutionAttempt.UNKNOWN, "")
                );
            }
            if (latestFrame != null && snappedBufferVersion == latestBufferVersion) {
                return latestFrame;
            }
            if (latestBuffer != null && !updateInProgress) {
                RawSnapshot snapshot = copyBuffer(latestBuffer, geometryRevision);
                latestFrame = snapshot;
                snappedBufferVersion = latestBufferVersion;
                return snapshot;
            }
            observeWaiters++;
            if (pendingObserveFuture == null || pendingObserveFuture.isDone()) {
                pendingObserveFuture = new CompletableFuture<>();
            }
            waiter = pendingObserveFuture;
        }
        try {
            return waiter.get(clampDurationToLongMillis(timeout), TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            throw new DesktopFailureException(classifier.operationTimeout(), ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_TRANSPORT_CLOSED, false, ExecutionAttempt.UNKNOWN, ""),
                ex
            );
        } catch (ExecutionException ex) {
            if (ex.getCause() instanceof DesktopFailureException failureEx) {
                throw failureEx;
            }
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_CAPTURE_UNAVAILABLE, false, ExecutionAttempt.UNKNOWN, ""),
                ex.getCause()
            );
        } finally {
            synchronized (lock) {
                observeWaiters = Math.max(0, observeWaiters - 1);
                if (observeWaiters == 0 && pendingObserveFuture == waiter && !waiter.isDone()) {
                    pendingObserveFuture = null;
                }
            }
        }
    }

    long frameCopyCount() {
        return frameCopyCount.get();
    }

    void onScreenUpdate(ImageBuffer buffer) {
        int width = buffer.getWidth();
        int height = buffer.getHeight();
        long pixelsCount = (long) width * height;
        if (width < 1 || height < 1 || pixelsCount > options.maxPixels()) {
            DesktopFailure limitFailure = classifier.classify(DesktopErrorCode.DESKTOP_FRAME_LIMIT, false, ExecutionAttempt.UNKNOWN, "");
            failAsync(limitFailure);
            // Avoid calling close()/activeClient.stop() on the Vernacular event thread, which would self-join.
            Socket activeSocket = this.socket;
            if (activeSocket != null && !activeSocket.isClosed()) {
                closeQuietSocket(activeSocket);
            }
            return;
        }
        synchronized (lock) {
            updateInProgress = false;
            if (width != lastWidth || height != lastHeight) {
                geometryRevision++;
                lastWidth = width;
                lastHeight = height;
            }
            latestBuffer = buffer;
            latestBufferVersion++;
            if (observeWaiters > 0 || (pendingObserveFuture != null && !pendingObserveFuture.isDone())) {
                RawSnapshot snapshot = copyBuffer(buffer, geometryRevision);
                latestFrame = snapshot;
                snappedBufferVersion = latestBufferVersion;
                if (pendingObserveFuture != null && !pendingObserveFuture.isDone()) {
                    pendingObserveFuture.complete(snapshot);
                    pendingObserveFuture = null;
                }
            }
        }
    }

    private RawSnapshot copyBuffer(ImageBuffer buffer, long revision) {
        int width = buffer.getWidth();
        int height = buffer.getHeight();
        int[] raw = buffer.getBuffer();
        int[] copy = Arrays.copyOf(raw, width * height);
        frameCopyCount.incrementAndGet();
        return new RawSnapshot(width, height, revision, copy);
    }

    private void onVncError(VncException ex, boolean duringStartup) {
        if (closed.get()) {
            return;
        }
        DesktopFailure failure = mapVncException(ex, duringStartup);
        failAsync(failure);
    }

    private void failAsync(DesktopFailure failure) {
        synchronized (lock) {
            updateInProgress = false;
            if (fatalFailure == null) {
                fatalFailure = failure;
            }
            if (pendingObserveFuture != null && !pendingObserveFuture.isDone()) {
                pendingObserveFuture.completeExceptionally(new DesktopFailureException(fatalFailure));
                pendingObserveFuture = null;
            }
        }
    }

    private DesktopFailure mapVncException(VncException ex, boolean duringStartup) {
        Throwable cause = ex.getCause();
        if (cause instanceof GuardedRfbSocket.RfbGuardException guarded) {
            return guarded.failure();
        }
        if (ex instanceof UnsupportedProtocolVersionException) {
            return classifier.classify(DesktopErrorCode.DESKTOP_UNSUPPORTED_RFB_VERSION, false, ExecutionAttempt.NOT_ATTEMPTED, "");
        }
        if (ex instanceof NoSupportedSecurityTypesException || ex instanceof SecurityTypeFailedException) {
            return classifier.classify(DesktopErrorCode.DESKTOP_UNSUPPORTED_SECURITY, false, ExecutionAttempt.NOT_ATTEMPTED, "");
        }
        if (ex instanceof AuthenticationFailedException || ex instanceof AuthenticationRequiredException) {
            return classifier.classify(DesktopErrorCode.DESKTOP_AUTH_FAILED, false, ExecutionAttempt.NOT_ATTEMPTED, "");
        }
        switch (ex) {
            case UnsupportedEncodingException _ -> { return classifier.classify(DesktopErrorCode.DESKTOP_UNSUPPORTED_ENCODING, false, ExecutionAttempt.UNKNOWN, ""); }
            case UnknownMessageTypeException _ -> { return classifier.classify(DesktopErrorCode.DESKTOP_UNSUPPORTED_MESSAGE, false, ExecutionAttempt.UNKNOWN, ""); }
            case InvalidMessageException _ -> { return classifier.classify(DesktopErrorCode.DESKTOP_INVALID_FRAME, false, ExecutionAttempt.UNKNOWN, ""); }
            default -> {
            }
        }
        if (cause instanceof SocketTimeoutException) {
            return duringStartup ? classifier.startTimeout() : classifier.operationTimeout();
        }
        if (cause instanceof EOFException) {
            return classifier.classify(DesktopErrorCode.DESKTOP_TRANSPORT_CLOSED, false, ExecutionAttempt.UNKNOWN, "");
        }
        return classifier.classify(DesktopErrorCode.DESKTOP_TRANSPORT_FAILED, false, ExecutionAttempt.UNKNOWN, "");
    }

    private boolean isInitialized() {
        VernacularClient activeClient = this.client;
        return activeClient != null && activeClient.getSession() != null && activeClient.getSession().getPixelFormat() != null;
    }

    private DesktopFailure currentFatalFailure() {
        synchronized (lock) {
            return fatalFailure;
        }
    }

    private void ensureOpen() {
        if (closed.get()) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_TRANSPORT_CLOSED, false, ExecutionAttempt.UNKNOWN, "")
            );
        }
        DesktopFailure failure = currentFatalFailure();
        if (failure != null) {
            throw new DesktopFailureException(failure);
        }
        if (client == null || !client.isRunning()) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_TRANSPORT_CLOSED, false, ExecutionAttempt.UNKNOWN, "")
            );
        }
    }

    private byte[] encodePng(RawSnapshot snapshot) {
        int width = snapshot.width();
        int height = snapshot.height();
        int[] pixels = snapshot.pixels();
        synchronized (encodeLock) {
            if (cachedPng != null && (cachedSnapshot == snapshot
                || (cachedWidth == width && cachedHeight == height && Arrays.equals(cachedPixels, pixels)))) {
                cachedSnapshot = snapshot;
                return cachedPng;
            }
        }
        java.awt.image.DataBufferInt dataBuffer = new java.awt.image.DataBufferInt(pixels, pixels.length);
        java.awt.image.WritableRaster raster = java.awt.image.Raster.createPackedRaster(
            dataBuffer,
            width,
            height,
            width,
            new int[]{0x00FF0000, 0x0000FF00, 0x000000FF},
            null
        );
        java.awt.image.DirectColorModel colorModel = new java.awt.image.DirectColorModel(24, 0x00FF0000, 0x0000FF00, 0x000000FF);
        BufferedImage image = new BufferedImage(colorModel, raster, false, null);
        pngEncodeCount.incrementAndGet();
        try (ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(1024, width * height / 4))) {
            if (!ImageIO.write(image, "png", out)) {
                throw new DesktopFailureException(
                    classifier.classify(DesktopErrorCode.DESKTOP_CAPTURE_UNAVAILABLE, false, ExecutionAttempt.UNKNOWN, "")
                );
            }
            byte[] encoded = out.toByteArray();
            synchronized (encodeLock) {
                cachedSnapshot = snapshot;
                cachedWidth = width;
                cachedHeight = height;
                cachedPixels = pixels;
                cachedPng = encoded;
            }
            return encoded;
        } catch (IOException ex) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_CAPTURE_UNAVAILABLE, false, ExecutionAttempt.UNKNOWN, ""),
                ex
            );
        }
    }

    private static void closeQuietSocket(Socket socket) {
        try {
            socket.close();
        } catch (IOException ex) {
            LOG.debug("Ignoring socket close failure on guarded RFB socket setup", ex);
        }
    }

    private final java.util.concurrent.atomic.AtomicInteger pngEncodeCount = new java.util.concurrent.atomic.AtomicInteger();

    int pngEncodeCount() {
        return pngEncodeCount.get();
    }

    private static int clampMillis(Duration duration) {
        return VernacularRfbClientFactory.clampDurationToIntMillis(duration);
    }

    private static long clampDurationToLongMillis(Duration duration) {
        try {
            return Math.max(1L, duration.toMillis());
        } catch (ArithmeticException overflow) {
            return duration.isNegative() ? 1L : Long.MAX_VALUE;
        }
    }
}
