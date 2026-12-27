package io.github.jaeseongs95.opermand.desktop.rfb;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Serial;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

import io.github.jaeseongs95.opermand.desktop.model.DesktopFailure;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureClassifier;
import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionAttempt;

/**
 * Inspects and constrains the RFB wire protocol prior to delegating bytes to the Vernacular client,
 * rejecting disallowed or unsupported security types, unknown messages, and unknown encodings.
 * It also rejects oversized handshake headers, clipboard payloads, and rectangles (including resize
 * pseudo-encodings exceeding {@code maxPixels}) before memory allocation occurs.
 */
final class GuardedRfbSocket extends Socket {

    static final int MAX_RFB_REASON_BYTES = 4096;
    static final int MAX_RFB_SERVER_NAME_BYTES = 4096;
    static final int MAX_SERVER_CUT_TEXT_BYTES = 1_048_576;
    static final int MAX_ZLIB_RECT_BYTES = 16_777_216;
    static final int MAX_RRE_SUBRECTS = 1_048_576;

    private static final int BANNER_LENGTH = 12;
    private static final int SECURITY_TYPE_FAILED = 0;
    private static final int SECURITY_TYPE_NONE = 1;
    private static final int SECURITY_TYPE_VNC_AUTH = 2;
    private static final int VNC_CHALLENGE_LENGTH = 16;
    private static final int SERVER_INIT_HEADER_LENGTH = 24;

    private static final int MSG_FRAMEBUFFER_UPDATE = 0;
    private static final int MSG_SET_COLOUR_MAP_ENTRIES = 1;
    private static final int MSG_BELL = 2;
    private static final int MSG_SERVER_CUT_TEXT = 3;

    private static final int ENC_RAW = 0;
    private static final int ENC_COPYRECT = 1;
    private static final int ENC_RRE = 2;
    private static final int ENC_HEXTILE = 5;
    private static final int ENC_ZLIB = 6;
    private static final int ENC_DESKTOP_SIZE = -223;
    private static final int ENC_CURSOR = -239;
    private static final int ENC_EXTENDED_DESKTOP_SIZE = -308;

    private static final int HEXTILE_RAW = 1;
    private static final int HEXTILE_BACKGROUND = 2;
    private static final int HEXTILE_FOREGROUND = 4;
    private static final int HEXTILE_ANY_SUBRECTS = 8;
    private static final int HEXTILE_SUBRECTS_COLOURED = 16;

    private static final int CLIENT_MSG_SET_PIXEL_FORMAT = 0;
    private static final int CLIENT_MSG_SET_ENCODINGS = 2;
    private static final int CLIENT_MSG_FB_UPDATE_REQUEST = 3;
    private static final int CLIENT_MSG_KEY_EVENT = 4;
    private static final int CLIENT_MSG_POINTER_EVENT = 5;
    private static final int CLIENT_MSG_CUT_TEXT = 6;
    private static final int CLIENT_MSG_SET_DESKTOP_SIZE = 251;

    private enum Phase {
        SERVER_BANNER,
        SECURITY_NEGOTIATION,
        AWAIT_CLIENT_SECURITY_CHOICE,
        VNC_AUTH_CHALLENGE,
        SECURITY_RESULT,
        SERVER_INIT,
        SERVER_MESSAGE,
        FB_RECT_HEADER,
        HEXTILE_TILE,
        STREAM_BYTES,
        TERMINAL_EOF
    }

    private enum OutPhase {
        CLIENT_BANNER,
        AWAIT_SECURITY_CHOICE,
        VNC_AUTH_RESPONSE,
        CLIENT_INIT,
        CLIENT_MESSAGE_HEADER,
        CLIENT_MESSAGE_BODY,
        UNTRACKED
    }

    static final class RfbGuardException extends IOException {

        @Serial
        private static final long serialVersionUID = 1L;
        private final transient DesktopFailure failure;

        RfbGuardException(DesktopFailure failure, String message) {
            super(message);
            this.failure = Objects.requireNonNull(failure, "failure");
        }

        DesktopFailure failure() {
            return failure;
        }
    }

    private final Socket delegate;
    private final DesktopFailureClassifier classifier;
    private final boolean allowNoneSecurity;
    private final long maxPixels;
    private final Runnable onFramebufferUpdateStart;
    private final GuardedInputStream guardedIn;
    private final GuardedOutputStream guardedOut;

    private volatile int clientMinorVersion = -1;
    private volatile int bytesPerPixel = 4;

    GuardedRfbSocket(
        Socket delegate,
        DesktopFailureClassifier classifier,
        boolean allowNoneSecurity,
        long maxPixels
    ) throws IOException {
        this(delegate, classifier, allowNoneSecurity, maxPixels, () -> { });
    }

    GuardedRfbSocket(
        Socket delegate,
        DesktopFailureClassifier classifier,
        boolean allowNoneSecurity,
        long maxPixels,
        Runnable onFramebufferUpdateStart
    ) throws IOException {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.classifier = Objects.requireNonNull(classifier, "classifier");
        this.allowNoneSecurity = allowNoneSecurity;
        this.maxPixels = maxPixels;
        this.onFramebufferUpdateStart = Objects.requireNonNull(onFramebufferUpdateStart, "onFramebufferUpdateStart");
        this.guardedIn = new GuardedInputStream(delegate.getInputStream());
        this.guardedOut = new GuardedOutputStream(delegate.getOutputStream());
    }

    @Override
    public InputStream getInputStream() {
        return guardedIn;
    }

    @Override
    public OutputStream getOutputStream() {
        return guardedOut;
    }

    @Override
    public synchronized void close() throws IOException {
        delegate.close();
    }

    @Override
    public boolean isClosed() {
        return delegate.isClosed();
    }

    @Override
    public boolean isConnected() {
        return delegate.isConnected();
    }

    @Override
    public synchronized void setSoTimeout(int timeout) throws SocketException {
        delegate.setSoTimeout(timeout);
    }

    @Override
    public synchronized int getSoTimeout() throws SocketException {
        return delegate.getSoTimeout();
    }

    @Override
    public void setTcpNoDelay(boolean on) throws SocketException {
        delegate.setTcpNoDelay(on);
    }

    @Override
    public boolean getTcpNoDelay() throws SocketException {
        return delegate.getTcpNoDelay();
    }

    @Override
    public InetAddress getInetAddress() {
        return delegate.getInetAddress();
    }

    @Override
    public int getPort() {
        return delegate.getPort();
    }

    @Override
    public int getLocalPort() {
        return delegate.getLocalPort();
    }

    @Override
    public SocketAddress getRemoteSocketAddress() {
        return delegate.getRemoteSocketAddress();
    }

    @Override
    public SocketAddress getLocalSocketAddress() {
        return delegate.getLocalSocketAddress();
    }

    @Override
    public void shutdownInput() throws IOException {
        delegate.shutdownInput();
    }

    @Override
    public void shutdownOutput() throws IOException {
        delegate.shutdownOutput();
    }

    private void updateBytesPerPixel(int bitsPerPixel) {
        if (bitsPerPixel == 8 || bitsPerPixel == 16 || bitsPerPixel == 32) {
            this.bytesPerPixel = bitsPerPixel / 8;
        }
    }

    private RfbGuardException authRejected(String detail) {
        return new RfbGuardException(
            classifier.classify(DesktopErrorCode.DESKTOP_AUTH_FAILED, false, ExecutionAttempt.UNKNOWN, ""),
            detail
        );
    }

    private RfbGuardException unsupportedSecurity(String detail) {
        return new RfbGuardException(
            classifier.classify(DesktopErrorCode.DESKTOP_UNSUPPORTED_SECURITY, false, ExecutionAttempt.NOT_ATTEMPTED, ""),
            detail
        );
    }

    private RfbGuardException unsupportedProtocolVersion() {
        return new RfbGuardException(
            classifier.classify(DesktopErrorCode.DESKTOP_UNSUPPORTED_RFB_VERSION, false, ExecutionAttempt.NOT_ATTEMPTED, ""),
            "Unsupported RFB client protocol version"
        );
    }

    private RfbGuardException unsupportedMessage(String detail) {
        return new RfbGuardException(
            classifier.classify(DesktopErrorCode.DESKTOP_UNSUPPORTED_MESSAGE, false, ExecutionAttempt.UNKNOWN, ""),
            detail
        );
    }

    private RfbGuardException unsupportedEncoding(String detail) {
        return new RfbGuardException(
            classifier.classify(DesktopErrorCode.DESKTOP_UNSUPPORTED_ENCODING, false, ExecutionAttempt.UNKNOWN, ""),
            detail
        );
    }

    private RfbGuardException frameLimitExceeded(String detail) {
        return new RfbGuardException(
            classifier.classify(DesktopErrorCode.DESKTOP_FRAME_LIMIT, false, ExecutionAttempt.UNKNOWN, ""),
            detail
        );
    }

    private RfbGuardException invalidMessage(String detail) {
        return new RfbGuardException(
            classifier.classify(DesktopErrorCode.DESKTOP_INVALID_FRAME, false, ExecutionAttempt.UNKNOWN, ""),
            detail
        );
    }

    private static int readIntBigEndian(byte[] buf, int offset) {
        return ((buf[offset] & 0xFF) << 24)
            | ((buf[offset + 1] & 0xFF) << 16)
            | ((buf[offset + 2] & 0xFF) << 8)
            | (buf[offset + 3] & 0xFF);
    }

    private static int readUnsignedShortBigEndian(byte[] buf, int offset) {
        return ((buf[offset] & 0xFF) << 8) | (buf[offset + 1] & 0xFF);
    }

    private final class GuardedInputStream extends InputStream {

        private final InputStream raw;
        private volatile Phase phase = Phase.SERVER_BANNER;
        private byte[] pending = new byte[0];
        private int pendingOffset;
        private int pendingLength;

        private long remainingStreamBytes;
        private Phase nextPhaseAfterStream = Phase.TERMINAL_EOF;
        private int remainingRectangles;

        private int hextileRectWidth;
        private int hextileRectHeight;
        private int hextileTilesX;
        private int hextileTilesY;
        private int hextileTileX;
        private int hextileTileY;
        private Phase hextileAfterRect = Phase.SERVER_MESSAGE;

        GuardedInputStream(InputStream raw) {
            this.raw = raw;
        }

        @Override
        public int read() throws IOException {
            byte[] single = new byte[1];
            int n = read(single, 0, 1);
            return n < 0 ? -1 : (single[0] & 0xFF);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            Objects.checkFromIndexSize(off, len, b.length);
            if (len == 0) {
                return 0;
            }
            while (true) {
                if (pendingOffset < pendingLength) {
                    int copy = Math.min(len, pendingLength - pendingOffset);
                    System.arraycopy(pending, pendingOffset, b, off, copy);
                    pendingOffset += copy;
                    return copy;
                }
                if (phase == Phase.STREAM_BYTES) {
                    if (remainingStreamBytes == 0L) {
                        phase = nextPhaseAfterStream;
                        continue;
                    }
                    int toRead = (int) Math.min(len, remainingStreamBytes);
                    int n = raw.read(b, off, toRead);
                    if (n < 0) {
                        if (nextPhaseAfterStream == Phase.TERMINAL_EOF) {
                            phase = Phase.TERMINAL_EOF;
                            return -1;
                        }
                        throw new EOFException("Unexpected EOF while streaming RFB payload");
                    }
                    remainingStreamBytes -= n;
                    if (remainingStreamBytes == 0L) {
                        phase = nextPhaseAfterStream;
                    }
                    return n;
                }
                if (!fillNextPhaseBuffer()) {
                    return -1;
                }
            }
        }

        private boolean fillNextPhaseBuffer() throws IOException {
            return switch (phase) {
                case SERVER_BANNER -> readServerBanner();
                case SECURITY_NEGOTIATION -> {
                    readSecurityNegotiation();
                    yield true;
                }
                case AWAIT_CLIENT_SECURITY_CHOICE -> throw invalidMessage("RFB server sent unexpected data before client security choice");
                case VNC_AUTH_CHALLENGE -> {
                    readVncAuthChallenge();
                    yield true;
                }
                case SECURITY_RESULT -> {
                    readSecurityResult();
                    yield true;
                }
                case SERVER_INIT -> {
                    readServerInit();
                    yield true;
                }
                case SERVER_MESSAGE -> readServerMessage();
                case FB_RECT_HEADER -> {
                    readFramebufferRectHeader();
                    yield true;
                }
                case HEXTILE_TILE -> {
                    readHextileTile();
                    yield true;
                }
                case STREAM_BYTES -> true;
                case TERMINAL_EOF -> false;
            };
        }

        private boolean readServerBanner() throws IOException {
            byte[] banner = readExactOrEof();
            if (banner == null) {
                return false;
            }
            stage(banner);
            phase = Phase.SECURITY_NEGOTIATION;
            return true;
        }

        private void readSecurityNegotiation() throws IOException {
            int minor = clientMinorVersion;
            if (minor < 0) {
                throw unsupportedProtocolVersion();
            }
            if (minor == 3) {
                byte[] typeBytes = readExact(4);
                int secType = readIntBigEndian(typeBytes, 0);
                if (secType == SECURITY_TYPE_FAILED) {
                    byte[] reasonHeader = readExact(4);
                    long reasonLen = Integer.toUnsignedLong(readIntBigEndian(reasonHeader, 0));
                    if (reasonLen > MAX_RFB_REASON_BYTES) {
                        throw invalidMessage("RFB connection failure reason exceeds maximum allowed size");
                    }
                    stageFailureWithReason(typeBytes, reasonHeader, reasonLen);
                    return;
                }
                if (secType == SECURITY_TYPE_NONE) {
                    if (!allowNoneSecurity) {
                        throw authRejected("RFB SecurityType NONE is disabled by policy");
                    }
                    stage(typeBytes);
                    guardedOut.enterClientInit();
                    phase = Phase.SERVER_INIT;
                    return;
                }
                if (secType == SECURITY_TYPE_VNC_AUTH) {
                    stage(typeBytes);
                    guardedOut.enterVncAuthResponse();
                    phase = Phase.VNC_AUTH_CHALLENGE;
                    return;
                }
                throw unsupportedSecurity("RFB security type is not supported by guard policy");
            }

            // RFB 3.7 or 3.8
            byte[] countBuf = readExact(1);
            int count = countBuf[0] & 0xFF;
            if (count == 0) {
                byte[] reasonHeader = readExact(4);
                long reasonLen = Integer.toUnsignedLong(readIntBigEndian(reasonHeader, 0));
                if (reasonLen > MAX_RFB_REASON_BYTES) {
                    throw invalidMessage("RFB connection failure reason exceeds maximum allowed size");
                }
                byte[] combined = new byte[5];
                combined[0] = 0;
                System.arraycopy(reasonHeader, 0, combined, 1, 4);
                stage(combined);
                enterStream(reasonLen, Phase.TERMINAL_EOF);
                return;
            }
            byte[] types = readExact(count);
            ByteArrayOutputStream filtered = new ByteArrayOutputStream(count);
            boolean sawNone = false;
            boolean sawOther = false;
            for (byte t : types) {
                int unsignedType = t & 0xFF;
                if (unsignedType == SECURITY_TYPE_NONE) {
                    sawNone = true;
                    if (allowNoneSecurity) {
                        filtered.write(unsignedType);
                    }
                } else if (unsignedType == SECURITY_TYPE_VNC_AUTH) {
                    filtered.write(unsignedType);
                } else {
                    sawOther = true;
                }
            }
            byte[] allowedTypes = filtered.toByteArray();
            if (allowedTypes.length == 0) {
                if (sawNone && !sawOther) {
                    throw authRejected("RFB server offered only unauthenticated SecurityType NONE");
                }
                throw unsupportedSecurity("RFB server offered no supported security types");
            }
            byte[] packet = new byte[1 + allowedTypes.length];
            packet[0] = (byte) allowedTypes.length;
            System.arraycopy(allowedTypes, 0, packet, 1, allowedTypes.length);
            stage(packet);
            guardedOut.awaitSecuritySelection(minor);
            phase = Phase.AWAIT_CLIENT_SECURITY_CHOICE;
        }

        private void onClientSecurityChoice(int minor, int choice) throws IOException {
            if (choice == SECURITY_TYPE_NONE) {
                if (!allowNoneSecurity) {
                    throw authRejected("RFB client attempted disallowed SecurityType NONE");
                }
                if (minor >= 8) {
                    phase = Phase.SECURITY_RESULT;
                } else {
                    guardedOut.enterClientInit();
                    phase = Phase.SERVER_INIT;
                }
            } else if (choice == SECURITY_TYPE_VNC_AUTH) {
                guardedOut.enterVncAuthResponse();
                phase = Phase.VNC_AUTH_CHALLENGE;
            } else {
                throw unsupportedSecurity("RFB client attempted unsupported security type");
            }
        }

        private void readVncAuthChallenge() throws IOException {
            byte[] challenge = readExact(VNC_CHALLENGE_LENGTH);
            stage(challenge);
            phase = Phase.SECURITY_RESULT;
        }

        private void readSecurityResult() throws IOException {
            byte[] resultBuf = readExact(4);
            int status = readIntBigEndian(resultBuf, 0);
            if (status == 0) {
                stage(resultBuf);
                guardedOut.enterClientInit();
                phase = Phase.SERVER_INIT;
                return;
            }
            if (clientMinorVersion >= 8) {
                byte[] reasonHeader = readExact(4);
                long reasonLen = Integer.toUnsignedLong(readIntBigEndian(reasonHeader, 0));
                if (reasonLen > MAX_RFB_REASON_BYTES) {
                    throw invalidMessage("RFB security failure reason exceeds maximum allowed size");
                }
                stageFailureWithReason(resultBuf, reasonHeader, reasonLen);
                return;
            }
            stage(resultBuf);
            phase = Phase.TERMINAL_EOF;
        }

        private void readServerInit() throws IOException {
            byte[] header = readExact(SERVER_INIT_HEADER_LENGTH);
            int width = readUnsignedShortBigEndian(header, 0);
            int height = readUnsignedShortBigEndian(header, 2);
            long pixels = (long) width * (long) height;
            if (width <= 0 || height <= 0 || pixels > maxPixels) {
                throw frameLimitExceeded("RFB framebuffer dimensions exceed allowed maxPixels");
            }
            updateBytesPerPixel(header[4] & 0xFF);
            long nameLength = Integer.toUnsignedLong(readIntBigEndian(header, 20));
            if (nameLength > MAX_RFB_SERVER_NAME_BYTES) {
                throw invalidMessage("RFB desktop name length exceeds maximum allowed size");
            }
            stage(header);
            enterStream(nameLength, Phase.SERVER_MESSAGE);
        }

        private boolean readServerMessage() throws IOException {
            int msgType = raw.read();
            if (msgType < 0) {
                return false;
            }
            return switch (msgType) {
                case MSG_FRAMEBUFFER_UPDATE -> {
                    byte[] rest = readExact(3);
                    int numRectangles = readUnsignedShortBigEndian(rest, 1);
                    onFramebufferUpdateStart.run();
                    stage(new byte[]{(byte) msgType, rest[0], rest[1], rest[2]});
                    remainingRectangles = numRectangles;
                    phase = numRectangles > 0 ? Phase.FB_RECT_HEADER : Phase.SERVER_MESSAGE;
                    yield true;
                }
                case MSG_SET_COLOUR_MAP_ENTRIES -> {
                    byte[] rest = readExact(5);
                    int numColours = readUnsignedShortBigEndian(rest, 3);
                    stage(new byte[]{(byte) msgType, rest[0], rest[1], rest[2], rest[3], rest[4]});
                    enterStream(6L * numColours, Phase.SERVER_MESSAGE);
                    yield true;
                }
                case MSG_BELL -> {
                    stage(new byte[]{(byte) msgType});
                    phase = Phase.SERVER_MESSAGE;
                    yield true;
                }
                case MSG_SERVER_CUT_TEXT -> {
                    byte[] rest = readExact(7);
                    int length = readIntBigEndian(rest, 3);
                    if (length < 0 || length > MAX_SERVER_CUT_TEXT_BYTES) {
                        throw invalidMessage("RFB ServerCutText length is negative or exceeds maximum allowed size");
                    }
                    byte[] header = new byte[8];
                    header[0] = (byte) msgType;
                    System.arraycopy(rest, 0, header, 1, 7);
                    stage(header);
                    enterStream(length, Phase.SERVER_MESSAGE);
                    yield true;
                }
                default -> throw unsupportedMessage("Unsupported RFB server message type: " + msgType);
            };
        }

        private void readFramebufferRectHeader() throws IOException {
            byte[] header = readExact(12);
            int width = readUnsignedShortBigEndian(header, 4);
            int height = readUnsignedShortBigEndian(header, 6);
            int encoding = readIntBigEndian(header, 8);
            remainingRectangles--;
            Phase afterRect = remainingRectangles > 0 ? Phase.FB_RECT_HEADER : Phase.SERVER_MESSAGE;
            long pixels = (long) width * (long) height;

            switch (encoding) {
                case ENC_DESKTOP_SIZE -> {
                    if (width <= 0 || height <= 0 || pixels > maxPixels) {
                        throw frameLimitExceeded("RFB DesktopSize dimensions exceed allowed maxPixels");
                    }
                    stage(header);
                    phase = afterRect;
                }
                case ENC_EXTENDED_DESKTOP_SIZE -> {
                    if (width <= 0 || height <= 0 || pixels > maxPixels) {
                        throw frameLimitExceeded("RFB ExtendedDesktopSize dimensions exceed allowed maxPixels");
                    }
                    byte[] countByte = readExact(1);
                    int numScreens = countByte[0] & 0xFF;
                    byte[] combined = new byte[13];
                    System.arraycopy(header, 0, combined, 0, 12);
                    combined[12] = countByte[0];
                    stage(combined);
                    enterStream(3L + 16L * numScreens, afterRect);
                }
                case ENC_RAW -> {
                    if (pixels > maxPixels) {
                        throw frameLimitExceeded("RFB Raw rectangle dimensions exceed allowed maxPixels");
                    }
                    stage(header);
                    enterStream(pixels * bytesPerPixel, afterRect);
                }
                case ENC_COPYRECT -> {
                    if (pixels > maxPixels) {
                        throw frameLimitExceeded("RFB CopyRect dimensions exceed allowed maxPixels");
                    }
                    stage(header);
                    enterStream(4L, afterRect);
                }
                case ENC_RRE -> {
                    if (pixels > maxPixels) {
                        throw frameLimitExceeded("RFB RRE rectangle dimensions exceed allowed maxPixels");
                    }
                    byte[] countBytes = readExact(4);
                    int numSubrects = readIntBigEndian(countBytes, 0);
                    if (numSubrects < 0 || numSubrects > MAX_RRE_SUBRECTS) {
                        throw invalidMessage("RFB RRE subrectangle count is invalid or exceeds limit");
                    }
                    byte[] combined = new byte[16];
                    System.arraycopy(header, 0, combined, 0, 12);
                    System.arraycopy(countBytes, 0, combined, 12, 4);
                    stage(combined);
                    int bpp = bytesPerPixel;
                    enterStream(bpp + (long) numSubrects * (bpp + 8L), afterRect);
                }
                case ENC_HEXTILE -> {
                    if (pixels > maxPixels) {
                        throw frameLimitExceeded("RFB Hextile rectangle dimensions exceed allowed maxPixels");
                    }
                    stage(header);
                    if (width == 0 || height == 0) {
                        phase = afterRect;
                    } else {
                        hextileRectWidth = width;
                        hextileRectHeight = height;
                        hextileTilesX = (width + 15) / 16;
                        hextileTilesY = (height + 15) / 16;
                        hextileTileX = 0;
                        hextileTileY = 0;
                        hextileAfterRect = afterRect;
                        phase = Phase.HEXTILE_TILE;
                    }
                }
                case ENC_ZLIB -> {
                    if (pixels > maxPixels) {
                        throw frameLimitExceeded("RFB ZLib rectangle dimensions exceed allowed maxPixels");
                    }
                    byte[] lenBytes = readExact(4);
                    int compressedLen = readIntBigEndian(lenBytes, 0);
                    if (compressedLen < 0 || compressedLen > MAX_ZLIB_RECT_BYTES) {
                        throw invalidMessage("RFB ZLib payload length is negative or exceeds maximum allowed size");
                    }
                    byte[] combined = new byte[16];
                    System.arraycopy(header, 0, combined, 0, 12);
                    System.arraycopy(lenBytes, 0, combined, 12, 4);
                    stage(combined);
                    enterStream(compressedLen, afterRect);
                }
                case ENC_CURSOR -> {
                    if (pixels > maxPixels) {
                        throw frameLimitExceeded("RFB Cursor dimensions exceed allowed maxPixels");
                    }
                    stage(header);
                    if (width > 0 && height > 0) {
                        long payload = pixels * bytesPerPixel + ((width + 7L) / 8L) * height;
                        enterStream(payload, afterRect);
                    } else {
                        phase = afterRect;
                    }
                }
                default -> throw unsupportedEncoding("Unsupported RFB rectangle encoding: " + encoding);
            }
        }

        private void readHextileTile() throws IOException {
            int tileW = (hextileTileX == hextileTilesX - 1 && hextileRectWidth % 16 != 0)
                ? (hextileRectWidth % 16)
                : 16;
            int tileH = (hextileTileY == hextileTilesY - 1 && hextileRectHeight % 16 != 0)
                ? (hextileRectHeight % 16)
                : 16;
            hextileTileX++;
            if (hextileTileX >= hextileTilesX) {
                hextileTileX = 0;
                hextileTileY++;
            }
            Phase afterTile = hextileTileY < hextileTilesY ? Phase.HEXTILE_TILE : hextileAfterRect;
            byte[] subByte = readExact(1);
            int subencoding = subByte[0] & 0xFF;
            int bpp = bytesPerPixel;
            if ((subencoding & HEXTILE_RAW) != 0) {
                stage(subByte);
                enterStream((long) tileW * tileH * bpp, afterTile);
                return;
            }
            int fixedLen = ((subencoding & HEXTILE_BACKGROUND) != 0 ? bpp : 0)
                + ((subencoding & HEXTILE_FOREGROUND) != 0 ? bpp : 0);
            if ((subencoding & HEXTILE_ANY_SUBRECTS) == 0) {
                stage(subByte);
                enterStream(fixedLen, afterTile);
                return;
            }
            byte[] prefixAndCount = readExact(fixedLen + 1);
            int numSubrects = prefixAndCount[fixedLen] & 0xFF;
            byte[] combined = new byte[1 + prefixAndCount.length];
            combined[0] = subByte[0];
            System.arraycopy(prefixAndCount, 0, combined, 1, prefixAndCount.length);
            stage(combined);
            long subrectSize = ((subencoding & HEXTILE_SUBRECTS_COLOURED) != 0 ? bpp : 0L) + 2L;
            enterStream((long) numSubrects * subrectSize, afterTile);
        }

        private void stageFailureWithReason(byte[] prefix4, byte[] reasonHeader, long reasonLen) {
            byte[] combined = new byte[8];
            System.arraycopy(prefix4, 0, combined, 0, 4);
            System.arraycopy(reasonHeader, 0, combined, 4, 4);
            stage(combined);
            enterStream(reasonLen, Phase.TERMINAL_EOF);
        }

        private void enterStream(long byteCount, Phase nextPhase) {
            if (byteCount <= 0L) {
                this.remainingStreamBytes = 0L;
                this.nextPhaseAfterStream = nextPhase;
                this.phase = nextPhase;
            } else {
                this.remainingStreamBytes = byteCount;
                this.nextPhaseAfterStream = nextPhase;
                this.phase = Phase.STREAM_BYTES;
            }
        }

        private byte[] readExactOrEof() throws IOException {
            byte[] buf = new byte[BANNER_LENGTH];
            int total = 0;
            while (total < BANNER_LENGTH) {
                int n = raw.read(buf, total, BANNER_LENGTH - total);
                if (n < 0) {
                    if (total == 0) {
                        return null;
                    }
                    throw new EOFException("Unexpected EOF while reading RFB handshake");
                }
                total += n;
            }
            return buf;
        }

        private byte[] readExact(int length) throws IOException {
            byte[] buf = new byte[length];
            int total = 0;
            while (total < length) {
                int n = raw.read(buf, total, length - total);
                if (n < 0) {
                    throw new EOFException("Unexpected EOF while reading RFB protocol");
                }
                total += n;
            }
            return buf;
        }

        private void stage(byte[] data) {
            this.pending = data;
            this.pendingOffset = 0;
            this.pendingLength = data.length;
        }
    }

    private final class GuardedOutputStream extends OutputStream {

        private final OutputStream raw;
        private final byte[] clientBannerBuf = new byte[BANNER_LENGTH];
        private int clientBannerPos;
        private volatile OutPhase outPhase = OutPhase.CLIENT_BANNER;
        private int awaitingMinor;
        private int remainingFixedOutBytes;

        private int currentClientMsgType = -1;
        private final byte[] clientMsgHeaderBuf = new byte[20];
        private int clientMsgHeaderPos;
        private int clientMsgHeaderTarget;
        private long remainingClientBodyBytes;
        private int pendingSetPixelFormatBpp = -1;

        GuardedOutputStream(OutputStream raw) {
            this.raw = raw;
        }

        void awaitSecuritySelection(int minor) {
            this.awaitingMinor = minor;
            this.outPhase = OutPhase.AWAIT_SECURITY_CHOICE;
        }

        void enterVncAuthResponse() {
            this.remainingFixedOutBytes = VNC_CHALLENGE_LENGTH;
            this.outPhase = OutPhase.VNC_AUTH_RESPONSE;
        }

        void enterClientInit() {
            this.outPhase = OutPhase.CLIENT_INIT;
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[]{(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            Objects.checkFromIndexSize(off, len, b.length);
            int idx = off;
            int remaining = len;
            int nextBpp;
            try {
                while (remaining > 0 && outPhase != OutPhase.UNTRACKED) {
                    switch (outPhase) {
                        case CLIENT_BANNER -> {
                            int take = Math.min(BANNER_LENGTH - clientBannerPos, remaining);
                            System.arraycopy(b, idx, clientBannerBuf, clientBannerPos, take);
                            clientBannerPos += take;
                            idx += take;
                            remaining -= take;
                            if (clientBannerPos == BANNER_LENGTH) {
                                clientMinorVersion = parseMinorVersion(clientBannerBuf);
                                outPhase = OutPhase.UNTRACKED;
                            }
                        }
                        case AWAIT_SECURITY_CHOICE -> {
                            int choice = b[idx] & 0xFF;
                            idx++;
                            remaining--;
                            outPhase = OutPhase.UNTRACKED;
                            guardedIn.onClientSecurityChoice(awaitingMinor, choice);
                        }
                        case VNC_AUTH_RESPONSE -> {
                            int take = Math.min(remainingFixedOutBytes, remaining);
                            remainingFixedOutBytes -= take;
                            idx += take;
                            remaining -= take;
                            if (remainingFixedOutBytes == 0) {
                                outPhase = OutPhase.CLIENT_INIT;
                            }
                        }
                        case CLIENT_INIT -> {
                            idx++;
                            remaining--;
                            outPhase = OutPhase.CLIENT_MESSAGE_HEADER;
                            currentClientMsgType = -1;
                            clientMsgHeaderPos = 0;
                            clientMsgHeaderTarget = 0;
                        }
                        case CLIENT_MESSAGE_HEADER -> {
                            if (currentClientMsgType < 0) {
                                currentClientMsgType = b[idx] & 0xFF;
                                clientMsgHeaderBuf[0] = b[idx];
                                clientMsgHeaderPos = 1;
                                idx++;
                                remaining--;
                                clientMsgHeaderTarget = clientMessageHeaderLength(currentClientMsgType);
                                if (clientMsgHeaderTarget < 0) {
                                    outPhase = OutPhase.UNTRACKED;
                                    break;
                                }
                            }
                            int take = Math.min(clientMsgHeaderTarget - clientMsgHeaderPos, remaining);
                            if (take > 0) {
                                System.arraycopy(b, idx, clientMsgHeaderBuf, clientMsgHeaderPos, take);
                                clientMsgHeaderPos += take;
                                idx += take;
                                remaining -= take;
                            }
                            if (clientMsgHeaderPos == clientMsgHeaderTarget) {
                                finishClientMessageHeader();
                            }
                        }
                        case CLIENT_MESSAGE_BODY -> {
                            int take = (int) Math.min(remainingClientBodyBytes, remaining);
                            remainingClientBodyBytes -= take;
                            idx += take;
                            remaining -= take;
                            if (remainingClientBodyBytes == 0L) {
                                resetClientMessage();
                            }
                        }
                        case UNTRACKED -> remaining = 0;
                    }
                }
                nextBpp = pendingSetPixelFormatBpp;
                pendingSetPixelFormatBpp = -1;
                raw.write(b, off, len);
            } finally {
                pendingSetPixelFormatBpp = -1;
            }
            if (nextBpp >= 0) {
                updateBytesPerPixel(nextBpp);
            }
        }

        private int clientMessageHeaderLength(int msgType) {
            return switch (msgType) {
                case CLIENT_MSG_SET_PIXEL_FORMAT -> 20;
                case CLIENT_MSG_SET_ENCODINGS -> 4;
                case CLIENT_MSG_FB_UPDATE_REQUEST -> 10;
                case CLIENT_MSG_POINTER_EVENT -> 6;
                case CLIENT_MSG_KEY_EVENT, CLIENT_MSG_CUT_TEXT, CLIENT_MSG_SET_DESKTOP_SIZE -> 8;
                default -> -1;
            };
        }

        private void finishClientMessageHeader() {
            switch (currentClientMsgType) {
                case CLIENT_MSG_SET_PIXEL_FORMAT -> {
                    pendingSetPixelFormatBpp = clientMsgHeaderBuf[4] & 0xFF;
                    resetClientMessage();
                }
                case CLIENT_MSG_SET_ENCODINGS -> {
                    int count = readUnsignedShortBigEndian(clientMsgHeaderBuf, 2);
                    enterClientBody(4L * count);
                }
                case CLIENT_MSG_CUT_TEXT -> {
                    int len = readIntBigEndian(clientMsgHeaderBuf, 4);
                    long bodyLen = Integer.toUnsignedLong(len);
                    enterClientBody(bodyLen);
                }
                case CLIENT_MSG_SET_DESKTOP_SIZE -> {
                    int numScreens = clientMsgHeaderBuf[6] & 0xFF;
                    enterClientBody(16L * numScreens);
                }
                default -> resetClientMessage();
            }
        }

        private void enterClientBody(long length) {
            if (length <= 0L) {
                resetClientMessage();
            } else {
                remainingClientBodyBytes = length;
                outPhase = OutPhase.CLIENT_MESSAGE_BODY;
            }
        }

        private void resetClientMessage() {
            currentClientMsgType = -1;
            clientMsgHeaderPos = 0;
            clientMsgHeaderTarget = 0;
            outPhase = OutPhase.CLIENT_MESSAGE_HEADER;
        }

        @Override
        public void flush() throws IOException {
            raw.flush();
        }

        private static int parseMinorVersion(byte[] banner) {
            String text = new String(banner, StandardCharsets.US_ASCII);
            return switch (text) {
                case "RFB 003.003\n" -> 3;
                case "RFB 003.007\n" -> 7;
                case "RFB 003.008\n" -> 8;
                default -> -1;
            };
        }
    }
}
