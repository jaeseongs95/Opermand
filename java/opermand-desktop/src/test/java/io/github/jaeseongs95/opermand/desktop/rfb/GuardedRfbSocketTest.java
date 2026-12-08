package io.github.jaeseongs95.opermand.desktop.rfb;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureClassifier;
import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;

class GuardedRfbSocketTest {

    private static final byte[] BANNER_33 = "RFB 003.003\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] BANNER_37 = "RFB 003.007\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] BANNER_38 = "RFB 003.008\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] BANNER_UNKNOWN = "RFB 003.005\n".getBytes(StandardCharsets.US_ASCII);

    private final DesktopFailureClassifier classifier = new DesktopFailureClassifier();

    @Test
    @DisplayName("Delegates socket options, addresses, half-close operations, and close state to underlying TCP socket")
    void delegatesSocketPropertiesAndHalfCloseOperations() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             Socket rawClient = new Socket(InetAddress.getLoopbackAddress(), server.getLocalPort());
             Socket accepted = server.accept()) {
            GuardedRfbSocket guarded = new GuardedRfbSocket(rawClient, classifier, true, 1024);
            try {
                assertThat(accepted.isConnected()).isTrue();
                assertThat(guarded.isConnected()).isTrue();
                assertThat(guarded.isClosed()).isFalse();
                assertThat(guarded.getInetAddress()).isEqualTo(rawClient.getInetAddress());
                assertThat(guarded.getPort()).isEqualTo(server.getLocalPort());
                assertThat(guarded.getLocalPort()).isEqualTo(rawClient.getLocalPort());
                assertThat(guarded.getRemoteSocketAddress()).isEqualTo(rawClient.getRemoteSocketAddress());
                assertThat(guarded.getLocalSocketAddress()).isEqualTo(rawClient.getLocalSocketAddress());

                guarded.setSoTimeout(1250);
                assertThat(guarded.getSoTimeout()).isEqualTo(1250);

                guarded.setTcpNoDelay(true);
                assertThat(guarded.getTcpNoDelay()).isTrue();
                guarded.setTcpNoDelay(false);
                assertThat(guarded.getTcpNoDelay()).isFalse();

                guarded.shutdownOutput();
                assertThat(rawClient.isOutputShutdown()).isTrue();
                guarded.shutdownInput();
                assertThat(rawClient.isInputShutdown()).isTrue();
            } finally {
                guarded.close();
            }
            assertThat(guarded.isClosed()).isTrue();
            assertThat(rawClient.isClosed()).isTrue();
        }
    }

    @Test
    @DisplayName("Handles single-byte reads, zero-length reads, partial pending-buffer reads, EOF, and split banner writes")
    void handlesSingleByteZeroLengthPartialPendingAndEofBannerReads() throws Exception {
        // 1. Immediate EOF on server banner returns -1 from single-byte read()
        try (GuardedRfbSocket eofSocket = openMemory(new byte[0], true, 1024)) {
            assertThat(eofSocket.getInputStream().read()).isEqualTo(-1);
        }

        // 2. Truncated banner (< 12 bytes before EOF) throws EOFException
        try (GuardedRfbSocket truncated = openMemory("RFB 0".getBytes(StandardCharsets.US_ASCII), true, 1024)) {
            byte[] buf = new byte[12];
            assertThatThrownBy(() -> truncated.getInputStream().read(buf, 0, buf.length))
                .isInstanceOf(EOFException.class);
        }

        // 3. Zero-length read, bounds check, single-byte + partial pending reads, flush, and split banner write
        ByteArrayOutputStream serverWire = new ByteArrayOutputStream();
        serverWire.write(BANNER_38);
        serverWire.write(new byte[]{(byte) 0xFF, 0x42});
        InMemorySocket mem = new InMemorySocket(serverWire.toByteArray());
        try (GuardedRfbSocket guarded = new GuardedRfbSocket(mem, classifier, true, 1024)) {
            InputStream in = guarded.getInputStream();
            OutputStream out = guarded.getOutputStream();

            byte[] buf = new byte[12];
            assertThat(in.read(buf, 0, 0)).isZero();
            assertThatThrownBy(() -> in.read(buf, -1, 1)).isInstanceOf(IndexOutOfBoundsException.class);

            assertThat(in.read()).isEqualTo((int) 'R');
            int secondChunk = in.read(buf, 0, 5);
            assertThat(secondChunk).isEqualTo(5);
            assertThat(new String(buf, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("FB 00");

            byte[] tail = readFully(in, 6);
            assertThat(new String(tail, StandardCharsets.US_ASCII)).isEqualTo("3.008\n");

            // Split unknown banner across multiple writes including zero-length write and flush()
            out.write(BANNER_UNKNOWN, 0, 5);
            out.write(new byte[0], 0, 0);
            out.write(BANNER_UNKNOWN, 5, BANNER_UNKNOWN.length - 5);
            out.flush();
            assertThat(mem.flushed.get()).isTrue();
            assertThat(mem.writtenBytes()).containsExactly(BANNER_UNKNOWN);

            // Unknown client minor version (-1) transitions to passthrough and signals EOF on negotiation read,
            // while subsequent reads pass raw bytes (including unsigned 0xFF) straight through.
            assertThat(in.read(buf, 0, 4)).isEqualTo(-1);
            assertThat(in.read()).isEqualTo(0xFF);
            assertThat(in.read()).isEqualTo(0x42);
            assertThat(in.read()).isEqualTo(-1);
        }
    }

    @Test
    @DisplayName("Enforces RFB 3.3 security types, reason-length boundaries, VNC auth, and passthrough fallback")
    void handlesRfb33SecurityNegotiationAndBoundaries() throws Exception {
        // 1. RFB 3.3 SECURITY_TYPE_FAILED with exact MAX_RFB_REASON_BYTES passes through cleanly
        byte[] maxReason = new byte[GuardedRfbSocket.MAX_RFB_REASON_BYTES];
        maxReason[0] = 'X';
        maxReason[maxReason.length - 1] = 'Z';
        byte[] okFailWire = wire(out -> {
            out.write(BANNER_33);
            out.writeInt(0);
            out.writeInt(maxReason.length);
            out.write(maxReason);
        });
        try (GuardedRfbSocket guarded = openMemory(okFailWire, false, 1024)) {
            assertThat(readFully(guarded.getInputStream(), 12)).containsExactly(BANNER_33);
            guarded.getOutputStream().write(BANNER_33);
            byte[] header = readFully(guarded.getInputStream(), 8);
            assertThat(header).containsExactly(0, 0, 0, 0, 0, 0, 0x10, 0x00);
            byte[] body = readFully(guarded.getInputStream(), maxReason.length);
            assertThat(body[0]).isEqualTo((byte) 'X');
            assertThat(body[body.length - 1]).isEqualTo((byte) 'Z');
        }

        // 2. RFB 3.3 SECURITY_TYPE_FAILED exceeding MAX_RFB_REASON_BYTES (4097 and unsigned high-bit) rejected
        for (int oversized : new int[]{GuardedRfbSocket.MAX_RFB_REASON_BYTES + 1, 0x80000000}) {
            byte[] oversizedWire = wire(out -> {
                out.write(BANNER_33);
                out.writeInt(0);
                out.writeInt(oversized);
            });
            try (GuardedRfbSocket guarded = openMemory(oversizedWire, false, 1024)) {
                assertThat(readFully(guarded.getInputStream(), 12)).containsExactly(BANNER_33);
                guarded.getOutputStream().write(BANNER_33);
                assertGuardFailure(
                    () -> guarded.getInputStream().read(new byte[8], 0, 8),
                    DesktopErrorCode.DESKTOP_INVALID_FRAME
                );
            }
        }

        // 3. RFB 3.3 SECURITY_TYPE_NONE allowed when allowNoneSecurity=true -> validates ServerInit directly
        byte[] rfb33NoneWire = wire(out -> {
            out.write(BANNER_33);
            out.writeInt(1); // NONE
            writeServerInit(out, 4, 4, 3);
            out.write("abc".getBytes(StandardCharsets.US_ASCII));
        });
        try (GuardedRfbSocket guarded = openMemory(rfb33NoneWire, true, 16)) {
            assertThat(readFully(guarded.getInputStream(), 12)).containsExactly(BANNER_33);
            guarded.getOutputStream().write(BANNER_33);
            assertThat(readFully(guarded.getInputStream(), 4)).containsExactly(0, 0, 0, 1);
            assertThat(readFully(guarded.getInputStream(), 24)).hasSize(24);
            assertThat(readFully(guarded.getInputStream(), 3))
                .containsExactly((byte) 'a', (byte) 'b', (byte) 'c');
        }

        // 4. RFB 3.3 SECURITY_TYPE_VNC_AUTH with failed SecurityResult (minor < 8 has no reason header)
        byte[] rfb33VncAuthFail = wire(out -> {
            out.write(BANNER_33);
            out.writeInt(2); // VNC_AUTH
            out.write(new byte[16]); // challenge
            out.writeInt(1); // failed SecurityResult
            out.writeByte(0x7A); // trailing passthrough marker
        });
        try (GuardedRfbSocket guarded = openMemory(rfb33VncAuthFail, false, 16)) {
            assertThat(readFully(guarded.getInputStream(), 12)).containsExactly(BANNER_33);
            guarded.getOutputStream().write(BANNER_33);
            assertThat(readFully(guarded.getInputStream(), 4)).containsExactly(0, 0, 0, 2);
            assertThat(readFully(guarded.getInputStream(), 16)).hasSize(16);
            assertThat(readFully(guarded.getInputStream(), 4)).containsExactly(0, 0, 0, 1);
            assertThat(guarded.getInputStream().read()).isEqualTo(0x7A);
        }

        // 5. RFB 3.3 unknown security type transitions to passthrough
        byte[] rfb33Other = wire(out -> {
            out.write(BANNER_33);
            out.writeInt(16);
            out.writeByte(0x55);
        });
        try (GuardedRfbSocket guarded = openMemory(rfb33Other, false, 16)) {
            assertThat(readFully(guarded.getInputStream(), 12)).containsExactly(BANNER_33);
            guarded.getOutputStream().write(BANNER_33);
            assertThat(readFully(guarded.getInputStream(), 4)).containsExactly(0, 0, 0, 16);
            assertThat(guarded.getInputStream().read()).isEqualTo(0x55);
        }
    }

    @Test
    @DisplayName("Enforces RFB 3.7 and 3.8 security list filtering, choice sequencing, client NONE block, and SecurityResult bounds")
    void handlesRfb37And38SecurityNegotiationFilteringAndSecurityChoiceGuards() throws Exception {
        // 1. RFB 3.7 with NONE allowed skips SecurityResult and validates ServerInit directly
        byte[] rfb37None = wire(out -> {
            out.write(BANNER_37);
            out.writeByte(1);
            out.writeByte(1); // NONE
            writeServerInit(out, 2, 2, 2);
            out.write("ok".getBytes(StandardCharsets.US_ASCII));
        });
        try (GuardedRfbSocket guarded = openMemory(rfb37None, true, 4)) {
            assertThat(readFully(guarded.getInputStream(), 12)).containsExactly(BANNER_37);
            guarded.getOutputStream().write(BANNER_37);
            assertThat(readFully(guarded.getInputStream(), 2)).containsExactly(1, 1);
            guarded.getOutputStream().write(1);
            assertThat(readFully(guarded.getInputStream(), 24)).hasSize(24);
            assertThat(readFully(guarded.getInputStream(), 2)).containsExactly((byte) 'o', (byte) 'k');
        }

        // 2. RFB 3.7 choosing non-standard security type (16) transitions directly to passthrough
        byte[] rfb37Other = wire(out -> {
            out.write(BANNER_37);
            out.writeByte(1);
            out.writeByte(16);
            out.writeByte(0x66);
        });
        try (GuardedRfbSocket guarded = openMemory(rfb37Other, false, 4)) {
            assertThat(readFully(guarded.getInputStream(), 12)).containsExactly(BANNER_37);
            guarded.getOutputStream().write(BANNER_37);
            assertThat(readFully(guarded.getInputStream(), 2)).containsExactly(1, 16);
            guarded.getOutputStream().write(16);
            assertThat(guarded.getInputStream().read()).isEqualTo(0x66);
        }

        // 3. RFB 3.8 count==0 with valid reason length passes through 5-byte header + reason text
        byte[] rfb38ReasonOk = wire(out -> {
            out.write(BANNER_38);
            out.writeByte(0);
            out.writeInt(6);
            out.write("denied".getBytes(StandardCharsets.US_ASCII));
        });
        try (GuardedRfbSocket guarded = openMemory(rfb38ReasonOk, false, 16)) {
            assertThat(readFully(guarded.getInputStream(), 12)).containsExactly(BANNER_38);
            guarded.getOutputStream().write(BANNER_38);
            assertThat(readFully(guarded.getInputStream(), 5)).containsExactly(0, 0, 0, 0, 6);
            assertThat(new String(readFully(guarded.getInputStream(), 6), StandardCharsets.US_ASCII))
                .isEqualTo("denied");
        }

        // 4. RFB 3.8 filters NONE out of [NONE, VNC_AUTH], blocks read before choice, and blocks client attempting NONE
        byte[] rfb38Mixed = wire(out -> {
            out.write(BANNER_38);
            out.writeByte(2);
            out.writeByte(1); // NONE (filtered out)
            out.writeByte(2); // VNC_AUTH
            out.write(new byte[16]);
        });
        InMemorySocket mem = new InMemorySocket(rfb38Mixed);
        try (GuardedRfbSocket guarded = new GuardedRfbSocket(mem, classifier, false, 16)) {
            assertThat(readFully(guarded.getInputStream(), 12)).containsExactly(BANNER_38);
            guarded.getOutputStream().write(BANNER_38);
            // Only VNC_AUTH remains in filtered packet
            assertThat(readFully(guarded.getInputStream(), 2)).containsExactly(1, 2);

            // Reading before sending client security choice fails immediately
            assertGuardFailure(
                () -> guarded.getInputStream().read(new byte[4], 0, 4),
                DesktopErrorCode.DESKTOP_INVALID_FRAME
            );

            // Zero-length write leaves security-choice gate armed; writing disallowed NONE (1) is blocked before raw write
            guarded.getOutputStream().write(new byte[0], 0, 0);
            assertGuardFailure(
                () -> guarded.getOutputStream().write(1),
                DesktopErrorCode.DESKTOP_AUTH_FAILED
            );
            assertThat(mem.writtenBytes()).containsExactly(BANNER_38);
        }

        // 5. RFB 3.8 SecurityResult failure with oversized reasonLength (> 4096) rejected before allocation
        byte[] rfb38SecFailHuge = wire(out -> {
            out.write(BANNER_38);
            out.writeByte(1);
            out.writeByte(1); // NONE
            out.writeInt(1); // failed SecurityResult
            out.writeInt(GuardedRfbSocket.MAX_RFB_REASON_BYTES + 1);
        });
        try (GuardedRfbSocket guarded = openMemory(rfb38SecFailHuge, true, 16)) {
            assertThat(readFully(guarded.getInputStream(), 12)).containsExactly(BANNER_38);
            guarded.getOutputStream().write(BANNER_38);
            assertThat(readFully(guarded.getInputStream(), 2)).containsExactly(1, 1);
            guarded.getOutputStream().write(1);
            assertGuardFailure(
                () -> guarded.getInputStream().read(new byte[8], 0, 8),
                DesktopErrorCode.DESKTOP_INVALID_FRAME
            );
        }
    }

    @Test
    @DisplayName("Enforces ServerInit zero/oversized dimensions, exact pixel and name caps, and truncated readExact EOF")
    void enforcesServerInitPixelAndNameBoundariesAndExactEof() throws Exception {
        // 1. Zero width, zero height, and pixels > maxPixels all fail with DESKTOP_FRAME_LIMIT
        int[][] badDims = new int[][]{{0, 10}, {10, 0}, {5, 5}};
        for (int[] dims : badDims) {
            byte[] badInit = wire(out -> {
                out.write(BANNER_33);
                out.writeInt(1); // NONE
                writeServerInit(out, dims[0], dims[1], 4);
            });
            try (GuardedRfbSocket guarded = openMemory(badInit, true, 24)) {
                assertThat(readFully(guarded.getInputStream(), 12)).containsExactly(BANNER_33);
                guarded.getOutputStream().write(BANNER_33);
                assertThat(readFully(guarded.getInputStream(), 4)).containsExactly(0, 0, 0, 1);
                assertGuardFailure(
                    () -> guarded.getInputStream().read(new byte[24], 0, 24),
                    DesktopErrorCode.DESKTOP_FRAME_LIMIT
                );
            }
        }

        // 2. Exact maxPixels (4*6=24) and exact MAX_RFB_SERVER_NAME_BYTES (4096) succeed
        byte[] exactCap = wire(out -> {
            out.write(BANNER_33);
            out.writeInt(1);
            writeServerInit(out, 4, 6, GuardedRfbSocket.MAX_RFB_SERVER_NAME_BYTES);
            out.writeByte(0x2A);
        });
        try (GuardedRfbSocket guarded = openMemory(exactCap, true, 24)) {
            assertThat(readFully(guarded.getInputStream(), 12)).containsExactly(BANNER_33);
            guarded.getOutputStream().write(BANNER_33);
            assertThat(readFully(guarded.getInputStream(), 4)).containsExactly(0, 0, 0, 1);
            assertThat(readFully(guarded.getInputStream(), 24)).hasSize(24);
            assertThat(guarded.getInputStream().read()).isEqualTo(0x2A);
        }

        // 3. Truncated readExact (only 2 of 4 bytes of RFB 3.3 security type) throws EOFException
        byte[] truncatedSecType = wire(out -> {
            out.write(BANNER_33);
            out.writeShort(0); // incomplete 4-byte int
        });
        try (GuardedRfbSocket guarded = openMemory(truncatedSecType, true, 24)) {
            assertThat(readFully(guarded.getInputStream(), 12)).containsExactly(BANNER_33);
            guarded.getOutputStream().write(BANNER_33);
            assertThatThrownBy(() -> guarded.getInputStream().read(new byte[4], 0, 4))
                .isInstanceOf(EOFException.class);
        }
    }

    private GuardedRfbSocket openMemory(byte[] serverBytes, boolean allowNone, long maxPixels) throws IOException {
        return new GuardedRfbSocket(new InMemorySocket(serverBytes), classifier, allowNone, maxPixels);
    }

    private static void writeServerInit(DataOutputStream out, int width, int height, int nameLength) throws IOException {
        out.writeShort(width);
        out.writeShort(height);
        out.write(new byte[16]); // pixel format
        out.writeInt(nameLength);
    }

    private static byte[] readFully(InputStream in, int length) throws IOException {
        byte[] result = new byte[length];
        int total = 0;
        while (total < length) {
            int n = in.read(result, total, length - total);
            if (n < 0) {
                throw new EOFException("Expected " + length + " bytes but hit EOF at " + total);
            }
            total += n;
        }
        return result;
    }

    private static void assertGuardFailure(
        org.assertj.core.api.ThrowableAssert.ThrowingCallable call,
        DesktopErrorCode expectedCode
    ) {
        assertThatThrownBy(call)
            .isInstanceOf(GuardedRfbSocket.RfbGuardException.class)
            .satisfies(ex -> assertThat(((GuardedRfbSocket.RfbGuardException) ex).failure().errorCode())
                .isEqualTo(expectedCode));
    }

    @FunctionalInterface
    private interface WireWriter {
        void write(DataOutputStream out) throws IOException;
    }

    private static byte[] wire(WireWriter writer) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (DataOutputStream dos = new DataOutputStream(baos)) {
            writer.write(dos);
            dos.flush();
        }
        return baos.toByteArray();
    }

    private static final class InMemorySocket extends Socket {
        private final InputStream in;
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private final AtomicBoolean flushed = new AtomicBoolean();
        private volatile boolean closed;

        InMemorySocket(byte[] incoming) {
            this.in = new ByteArrayInputStream(incoming);
        }

        byte[] writtenBytes() {
            return out.toByteArray();
        }

        @Override
        public InputStream getInputStream() {
            return in;
        }

        @Override
        public OutputStream getOutputStream() {
            return new OutputStream() {
                @Override
                public void write(int b) {
                    out.write(b);
                }

                @Override
                public void write(byte[] b, int off, int len) {
                    out.write(b, off, len);
                }

                @Override
                public void flush() {
                    flushed.set(true);
                }
            };
        }

        @Override
        public synchronized void close() {
            closed = true;
        }

        @Override
        public boolean isClosed() {
            return closed;
        }
    }
}
