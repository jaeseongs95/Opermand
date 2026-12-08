package io.github.jaeseongs95.opermand.desktop.rfb;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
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
 * Inspects and constrains the RFB wire handshake prior to delegating to the Vernacular client,
 * rejecting unauthenticated {@code SecurityType.NONE} negotiation when disallowed and blocking
 * oversized failure reasons, server names, or framebuffers before memory allocation occurs.
 */
final class GuardedRfbSocket extends Socket {

    static final int MAX_RFB_REASON_BYTES = 4096;
    static final int MAX_RFB_SERVER_NAME_BYTES = 4096;

    private static final int BANNER_LENGTH = 12;
    private static final int SECURITY_TYPE_FAILED = 0;
    private static final int SECURITY_TYPE_NONE = 1;
    private static final int SECURITY_TYPE_VNC_AUTH = 2;
    private static final int VNC_CHALLENGE_LENGTH = 16;
    private static final int SERVER_INIT_HEADER_LENGTH = 24;

    private enum Phase {
        SERVER_BANNER,
        SECURITY_NEGOTIATION,
        AWAIT_CLIENT_SECURITY_CHOICE,
        VNC_AUTH_CHALLENGE,
        SECURITY_RESULT,
        SERVER_INIT,
        PASSTHROUGH
    }

    static final class RfbGuardException extends IOException {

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
    private final GuardedInputStream guardedIn;
    private final GuardedOutputStream guardedOut;

    private volatile int clientMinorVersion = -1;

    GuardedRfbSocket(
        Socket delegate,
        DesktopFailureClassifier classifier,
        boolean allowNoneSecurity,
        long maxPixels
    ) throws IOException {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.classifier = Objects.requireNonNull(classifier, "classifier");
        this.allowNoneSecurity = allowNoneSecurity;
        this.maxPixels = maxPixels;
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

    private RfbGuardException authRejected(String detail) {
        return new RfbGuardException(
            classifier.classify(DesktopErrorCode.DESKTOP_AUTH_FAILED, false, ExecutionAttempt.UNKNOWN, ""),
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
            if (pendingOffset < pendingLength) {
                int copy = Math.min(len, pendingLength - pendingOffset);
                System.arraycopy(pending, pendingOffset, b, off, copy);
                pendingOffset += copy;
                return copy;
            }
            if (phase == Phase.PASSTHROUGH) {
                return raw.read(b, off, len);
            }
            if (!fillNextPhaseBuffer()) {
                return -1;
            }
            if (phase == Phase.PASSTHROUGH && pendingOffset >= pendingLength) {
                return raw.read(b, off, len);
            }
            int copy = Math.min(len, pendingLength - pendingOffset);
            System.arraycopy(pending, pendingOffset, b, off, copy);
            pendingOffset += copy;
            return copy;
        }

        private boolean fillNextPhaseBuffer() throws IOException {
            return switch (phase) {
                case SERVER_BANNER -> readServerBanner();
                case SECURITY_NEGOTIATION -> readSecurityNegotiation();
                case AWAIT_CLIENT_SECURITY_CHOICE -> throw invalidMessage("RFB server sent unexpected data before client security choice");
                case VNC_AUTH_CHALLENGE -> readVncAuthChallenge();
                case SECURITY_RESULT -> readSecurityResult();
                case SERVER_INIT -> readServerInit();
                case PASSTHROUGH -> false;
            };
        }

        private boolean readServerBanner() throws IOException {
            byte[] banner = readExactOrEof(BANNER_LENGTH);
            if (banner == null) {
                return false;
            }
            stage(banner);
            phase = Phase.SECURITY_NEGOTIATION;
            return true;
        }

        private boolean readSecurityNegotiation() throws IOException {
            int minor = clientMinorVersion;
            if (minor < 0) {
                phase = Phase.PASSTHROUGH;
                return false;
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
                    byte[] combined = new byte[8];
                    System.arraycopy(typeBytes, 0, combined, 0, 4);
                    System.arraycopy(reasonHeader, 0, combined, 4, 4);
                    stage(combined);
                    phase = Phase.PASSTHROUGH;
                    return true;
                }
                if (secType == SECURITY_TYPE_NONE && !allowNoneSecurity) {
                    throw authRejected("RFB SecurityType NONE is disabled by policy");
                }
                stage(typeBytes);
                if (secType == SECURITY_TYPE_NONE) {
                    phase = Phase.SERVER_INIT;
                } else if (secType == SECURITY_TYPE_VNC_AUTH) {
                    phase = Phase.VNC_AUTH_CHALLENGE;
                } else {
                    phase = Phase.PASSTHROUGH;
                }
                return true;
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
                phase = Phase.PASSTHROUGH;
                return true;
            }
            byte[] types = readExact(count);
            ByteArrayOutputStream filtered = new ByteArrayOutputStream(count);
            for (byte t : types) {
                int unsignedType = t & 0xFF;
                if (unsignedType == SECURITY_TYPE_NONE && !allowNoneSecurity) {
                    continue;
                }
                filtered.write(unsignedType);
            }
            byte[] allowedTypes = filtered.toByteArray();
            if (allowedTypes.length == 0) {
                throw authRejected("RFB server offered only unauthenticated SecurityType NONE");
            }
            byte[] packet = new byte[1 + allowedTypes.length];
            packet[0] = (byte) allowedTypes.length;
            System.arraycopy(allowedTypes, 0, packet, 1, allowedTypes.length);
            stage(packet);
            guardedOut.awaitSecuritySelection(minor);
            phase = Phase.AWAIT_CLIENT_SECURITY_CHOICE;
            return true;
        }

        private void onClientSecurityChoice(int minor, int choice) {
            if (choice == SECURITY_TYPE_NONE) {
                phase = minor >= 8 ? Phase.SECURITY_RESULT : Phase.SERVER_INIT;
            } else if (choice == SECURITY_TYPE_VNC_AUTH) {
                phase = Phase.VNC_AUTH_CHALLENGE;
            } else {
                phase = Phase.PASSTHROUGH;
            }
        }

        private boolean readVncAuthChallenge() throws IOException {
            byte[] challenge = readExact(VNC_CHALLENGE_LENGTH);
            stage(challenge);
            phase = Phase.SECURITY_RESULT;
            return true;
        }

        private boolean readSecurityResult() throws IOException {
            byte[] resultBuf = readExact(4);
            int status = readIntBigEndian(resultBuf, 0);
            if (status == 0) {
                stage(resultBuf);
                phase = Phase.SERVER_INIT;
                return true;
            }
            if (clientMinorVersion >= 8) {
                byte[] reasonHeader = readExact(4);
                long reasonLen = Integer.toUnsignedLong(readIntBigEndian(reasonHeader, 0));
                if (reasonLen > MAX_RFB_REASON_BYTES) {
                    throw invalidMessage("RFB security failure reason exceeds maximum allowed size");
                }
                byte[] combined = new byte[8];
                System.arraycopy(resultBuf, 0, combined, 0, 4);
                System.arraycopy(reasonHeader, 0, combined, 4, 4);
                stage(combined);
                phase = Phase.PASSTHROUGH;
                return true;
            }
            stage(resultBuf);
            phase = Phase.PASSTHROUGH;
            return true;
        }

        private boolean readServerInit() throws IOException {
            byte[] header = readExact(SERVER_INIT_HEADER_LENGTH);
            int width = readUnsignedShortBigEndian(header, 0);
            int height = readUnsignedShortBigEndian(header, 2);
            long pixels = (long) width * (long) height;
            if (width <= 0 || height <= 0 || pixels > maxPixels) {
                throw frameLimitExceeded("RFB framebuffer dimensions exceed allowed maxPixels");
            }
            long nameLength = Integer.toUnsignedLong(readIntBigEndian(header, 20));
            if (nameLength > MAX_RFB_SERVER_NAME_BYTES) {
                throw invalidMessage("RFB desktop name length exceeds maximum allowed size");
            }
            stage(header);
            phase = Phase.PASSTHROUGH;
            return true;
        }

        private byte[] readExactOrEof(int length) throws IOException {
            byte[] buf = new byte[length];
            int total = 0;
            while (total < length) {
                int n = raw.read(buf, total, length - total);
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
                    throw new EOFException("Unexpected EOF while reading RFB handshake");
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
        private boolean awaitingSecurityChoice;
        private int awaitingMinor;

        GuardedOutputStream(OutputStream raw) {
            this.raw = raw;
        }

        void awaitSecuritySelection(int minor) {
            this.awaitingSecurityChoice = true;
            this.awaitingMinor = minor;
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
            while (clientBannerPos < BANNER_LENGTH && remaining > 0) {
                int take = Math.min(BANNER_LENGTH - clientBannerPos, remaining);
                System.arraycopy(b, idx, clientBannerBuf, clientBannerPos, take);
                clientBannerPos += take;
                idx += take;
                remaining -= take;
                if (clientBannerPos == BANNER_LENGTH) {
                    clientMinorVersion = parseMinorVersion(clientBannerBuf);
                }
            }
            if (awaitingSecurityChoice && remaining > 0) {
                int choice = b[idx] & 0xFF;
                if (choice == SECURITY_TYPE_NONE && !allowNoneSecurity) {
                    throw authRejected("RFB client attempted disallowed SecurityType NONE");
                }
                awaitingSecurityChoice = false;
                guardedIn.onClientSecurityChoice(awaitingMinor, choice);
            }
            raw.write(b, off, len);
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
