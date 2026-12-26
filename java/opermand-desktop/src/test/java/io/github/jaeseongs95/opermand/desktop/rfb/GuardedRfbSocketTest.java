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

import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureClassifier;
import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("SEC")
class GuardedRfbSocketTest {

    private static final byte[] BANNER_33 = "RFB 003.003\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] BANNER_37 = "RFB 003.007\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] BANNER_38 = "RFB 003.008\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] BANNER_UNKNOWN = "RFB 003.005\n".getBytes(StandardCharsets.US_ASCII);

    private final DesktopFailureClassifier classifier = new DesktopFailureClassifier();

    @VeridgerCase("SSH_PORTAL-TC-SEC-0200")
    @Test
    @DisplayName("Delegates socket options, addresses, half-close operations, and close state to underlying TCP socket")
    void delegatesSocketPropertiesAndHalfCloseOperations() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             Socket rawClient = new Socket(InetAddress.getLoopbackAddress(), server.getLocalPort());
             Socket accepted = server.accept()) {
            GuardedRfbSocket guarded = new GuardedRfbSocket(rawClient, classifier, true, 1024);
            try (guarded) {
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
            }
            assertThat(guarded.isClosed()).isTrue();
            assertThat(rawClient.isClosed()).isTrue();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0201")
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

            assertThat(in.read()).isEqualTo('R');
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

            // Unknown client minor version (-1) is rejected rather than bypassing handshake guards.
            assertReadGuardFailure(
                () -> in.read(buf, 0, 4),
                DesktopErrorCode.DESKTOP_UNSUPPORTED_RFB_VERSION
            );
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0202")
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
                assertReadGuardFailure(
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

        // 4. RFB 3.3 SECURITY_TYPE_VNC_AUTH with failed SecurityResult (minor < 8 has no reason header; enters terminal EOF)
        byte[] rfb33VncAuthFail = wire(out -> {
            out.write(BANNER_33);
            out.writeInt(2); // VNC_AUTH
            out.write(new byte[16]); // challenge
            out.writeInt(1); // failed SecurityResult
            out.writeByte(0x7A); // trailing bytes must not pass through after terminal auth failure
        });
        try (GuardedRfbSocket guarded = openMemory(rfb33VncAuthFail, false, 16)) {
            assertThat(readFully(guarded.getInputStream(), 12)).containsExactly(BANNER_33);
            guarded.getOutputStream().write(BANNER_33);
            assertThat(readFully(guarded.getInputStream(), 4)).containsExactly(0, 0, 0, 2);
            assertThat(readFully(guarded.getInputStream(), 16)).hasSize(16);
            assertThat(readFully(guarded.getInputStream(), 4)).containsExactly(0, 0, 0, 1);
            assertThat(guarded.getInputStream().read()).isEqualTo(-1);
        }

        // 5. RFB 3.3 unsupported security type (e.g. 16 or RA2) is rejected rather than bypassing ServerInit
        for (int unsupportedType : new int[]{16, 5, 30, 113, 129}) {
            byte[] rfb33Other = wire(out -> {
                out.write(BANNER_33);
                out.writeInt(unsupportedType);
            });
            try (GuardedRfbSocket guarded = openMemory(rfb33Other, false, 16)) {
                assertThat(readFully(guarded.getInputStream(), 12)).containsExactly(BANNER_33);
                guarded.getOutputStream().write(BANNER_33);
                assertReadGuardFailure(
                    () -> guarded.getInputStream().read(new byte[4], 0, 4),
                    DesktopErrorCode.DESKTOP_UNSUPPORTED_SECURITY
                );
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0203")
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

        // 2. RFB 3.7/3.8 offering only non-VncAuth/non-NONE security types (RA2_256, MS_LOGON_2, DH, Tight) is rejected
        for (int unsupportedType : new int[]{16, 5, 30, 113, 129}) {
            byte[] rfb37Other = wire(out -> {
                out.write(BANNER_37);
                out.writeByte(1);
                out.writeByte(unsupportedType);
            });
            try (GuardedRfbSocket guarded = openMemory(rfb37Other, false, 4)) {
                assertThat(readFully(guarded.getInputStream(), 12)).containsExactly(BANNER_37);
                guarded.getOutputStream().write(BANNER_37);
                assertReadGuardFailure(
                    () -> guarded.getInputStream().read(new byte[2], 0, 2),
                    DesktopErrorCode.DESKTOP_UNSUPPORTED_SECURITY
                );
            }
        }

        // 2b. Client attempting to choose an unsupported security type (e.g. RA2_256=129) is blocked before ServerInit bypass
        byte[] rfb38VncOffer = wire(out -> {
            out.write(BANNER_38);
            out.writeByte(2);
            out.writeByte(129); // RA2_256 (filtered out)
            out.writeByte(2);   // VNC_AUTH
        });
        try (GuardedRfbSocket guarded = openMemory(rfb38VncOffer, false, 16)) {
            assertThat(readFully(guarded.getInputStream(), 12)).containsExactly(BANNER_38);
            guarded.getOutputStream().write(BANNER_38);
            assertThat(readFully(guarded.getInputStream(), 2)).containsExactly(1, 2);
            assertGuardFailure(
                () -> guarded.getOutputStream().write(129),
                DesktopErrorCode.DESKTOP_UNSUPPORTED_SECURITY
            );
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
            assertReadGuardFailure(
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
            assertReadGuardFailure(
                () -> guarded.getInputStream().read(new byte[8], 0, 8),
                DesktopErrorCode.DESKTOP_INVALID_FRAME
            );
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0204")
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
                assertReadGuardFailure(
                    () -> guarded.getInputStream().read(new byte[24], 0, 24),
                    DesktopErrorCode.DESKTOP_FRAME_LIMIT
                );
            }
        }

        // 2. Exact maxPixels (4*6=24) and exact MAX_RFB_SERVER_NAME_BYTES (4096) succeed and continue framed message parsing
        byte[] maxName = new byte[GuardedRfbSocket.MAX_RFB_SERVER_NAME_BYTES];
        maxName[0] = 'N';
        maxName[maxName.length - 1] = 'E';
        byte[] exactCap = wire(out -> {
            out.write(BANNER_33);
            out.writeInt(1);
            writeServerInit(out, 4, 6, GuardedRfbSocket.MAX_RFB_SERVER_NAME_BYTES);
            out.write(maxName);
            out.writeByte(2); // Bell server message after ServerInit desktop name
        });
        try (GuardedRfbSocket guarded = openMemory(exactCap, true, 24)) {
            assertThat(readFully(guarded.getInputStream(), 12)).containsExactly(BANNER_33);
            guarded.getOutputStream().write(BANNER_33);
            assertThat(readFully(guarded.getInputStream(), 4)).containsExactly(0, 0, 0, 1);
            assertThat(readFully(guarded.getInputStream(), 24)).hasSize(24);
            byte[] readName = readFully(guarded.getInputStream(), maxName.length);
            assertThat(readName[0]).isEqualTo((byte) 'N');
            assertThat(readName[readName.length - 1]).isEqualTo((byte) 'E');
            assertThat(guarded.getInputStream().read()).isEqualTo(2);
            assertThat(guarded.getInputStream().read()).isEqualTo(-1);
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

    @VeridgerCase("SSH_PORTAL-TC-SEC-0205")
    @Test
    @DisplayName("Blocks post-ServerInit DesktopSize, ExtendedDesktopSize, ServerCutText, ZLib, RRE, and CopyRect OOM/overflow attacks before allocation")
    void blocksPostServerInitOversizedResizeClipboardAndRectAttacks() throws Exception {
        // 1. DESKTOP_SIZE (-223) with 65535x65535 (int32 overflow + ~4 GiB OOM) and zero dims rejected before forwarding
        for (int[] badDims : new int[][]{{65535, 65535}, {0, 10}, {10, 0}, {5, 5}}) {
            byte[] attackWire = wireAfterInit(2, 2, out -> {
                out.writeByte(0); // FramebufferUpdate
                out.writeByte(0);
                out.writeShort(1);
                out.writeShort(0);
                out.writeShort(0);
                out.writeShort(badDims[0]);
                out.writeShort(badDims[1]);
                out.writeInt(-223); // DESKTOP_SIZE
            });
            try (GuardedRfbSocket guarded = openPostInit(attackWire, 16)) {
                assertGuardFailure(
                    () -> readFully(guarded.getInputStream(), 16),
                    DesktopErrorCode.DESKTOP_FRAME_LIMIT
                );
            }
        }

        // 2. EXTENDED_DESKTOP_SIZE (-308) with 65535x65535 or > maxPixels rejected before allocation
        for (int[] badDims : new int[][]{{65535, 65535}, {0, 4}, {4, 0}, {5, 5}}) {
            byte[] attackWire = wireAfterInit(2, 2, out -> {
                out.writeByte(0);
                out.writeByte(0);
                out.writeShort(1);
                out.writeShort(0);
                out.writeShort(0);
                out.writeShort(badDims[0]);
                out.writeShort(badDims[1]);
                out.writeInt(-308); // EXTENDED_DESKTOP_SIZE
                out.writeByte(0);
            });
            try (GuardedRfbSocket guarded = openPostInit(attackWire, 16)) {
                assertGuardFailure(
                    () -> readFully(guarded.getInputStream(), 16),
                    DesktopErrorCode.DESKTOP_FRAME_LIMIT
                );
            }
        }

        // 3. ServerCutText with 1 GiB length, MAX+1, negative, or MIN_VALUE rejected before allocation
        for (int badLen : new int[]{1_000_000_000, GuardedRfbSocket.MAX_SERVER_CUT_TEXT_BYTES + 1, -1, -1_000_000_000, Integer.MIN_VALUE}) {
            byte[] attackWire = wireAfterInit(2, 2, out -> {
                out.writeByte(3); // ServerCutText
                out.write(new byte[3]);
                out.writeInt(badLen);
            });
            try (GuardedRfbSocket guarded = openPostInit(attackWire, 16)) {
                assertGuardFailure(
                    () -> readFully(guarded.getInputStream(), 8),
                    DesktopErrorCode.DESKTOP_INVALID_FRAME
                );
            }
        }

        // 4. ZLIB (-6) with negative or oversized compressed payload length rejected before allocation
        for (int badZlibLen : new int[]{-1, GuardedRfbSocket.MAX_ZLIB_RECT_BYTES + 1}) {
            byte[] attackWire = wireAfterInit(2, 2, out -> {
                out.writeByte(0);
                out.writeByte(0);
                out.writeShort(1);
                out.writeShort(0);
                out.writeShort(0);
                out.writeShort(2);
                out.writeShort(2);
                out.writeInt(6); // ZLIB
                out.writeInt(badZlibLen);
            });
            try (GuardedRfbSocket guarded = openPostInit(attackWire, 16)) {
                assertGuardFailure(
                    () -> readFully(guarded.getInputStream(), 20),
                    DesktopErrorCode.DESKTOP_INVALID_FRAME
                );
            }
        }

        // 5. RRE with negative or oversized subrect count rejected
        for (int badSubrects : new int[]{-1, GuardedRfbSocket.MAX_RRE_SUBRECTS + 1}) {
            byte[] attackWire = wireAfterInit(2, 2, out -> {
                out.writeByte(0);
                out.writeByte(0);
                out.writeShort(1);
                out.writeShort(0);
                out.writeShort(0);
                out.writeShort(2);
                out.writeShort(2);
                out.writeInt(2); // RRE
                out.writeInt(badSubrects);
            });
            try (GuardedRfbSocket guarded = openPostInit(attackWire, 16)) {
                assertGuardFailure(
                    () -> readFully(guarded.getInputStream(), 20),
                    DesktopErrorCode.DESKTOP_INVALID_FRAME
                );
            }
        }

        // 6. Oversized RAW, COPYRECT, RRE, HEXTILE, ZLIB, and CURSOR rectangles rejected with DESKTOP_FRAME_LIMIT
        for (int encoding : new int[]{0, 1, 2, 5, 6, -239}) {
            byte[] attackWire = wireAfterInit(2, 2, out -> {
                out.writeByte(0);
                out.writeByte(0);
                out.writeShort(1);
                out.writeShort(0);
                out.writeShort(0);
                out.writeShort(5);
                out.writeShort(5);
                out.writeInt(encoding);
            });
            try (GuardedRfbSocket guarded = openPostInit(attackWire, 16)) {
                assertGuardFailure(
                    () -> readFully(guarded.getInputStream(), 16),
                    DesktopErrorCode.DESKTOP_FRAME_LIMIT
                );
            }
        }

        // 7. Unknown server message type and unsupported encoding rejected with exact error codes
        byte[] unknownMsg = wireAfterInit(2, 2, out -> out.writeByte(99));
        try (GuardedRfbSocket guarded = openPostInit(unknownMsg, 16)) {
            assertReadGuardFailure(() -> guarded.getInputStream().read(), DesktopErrorCode.DESKTOP_UNSUPPORTED_MESSAGE);
        }

        byte[] unknownEnc = wireAfterInit(2, 2, out -> {
            out.writeByte(0);
            out.writeByte(0);
            out.writeShort(1);
            out.writeShort(0);
            out.writeShort(0);
            out.writeShort(2);
            out.writeShort(2);
            out.writeInt(999);
        });
        try (GuardedRfbSocket guarded = openPostInit(unknownEnc, 16)) {
            assertGuardFailure(() -> readFully(guarded.getInputStream(), 16), DesktopErrorCode.DESKTOP_UNSUPPORTED_ENCODING);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0206")
    @Test
    @DisplayName("Streams all valid post-ServerInit RFB messages and encodings cleanly while tracking SetPixelFormat bpp changes")
    void streamsAllValidPostServerInitMessagesAndEncodingsWithoutCorruption() throws Exception {
        byte[] bodyWire = wire(out -> {
            // 1. Bell (type 2)
            out.writeByte(2);

            // 2. SetColourMapEntries (type 1, 2 entries = 12 bytes)
            out.writeByte(1);
            out.writeByte(0);
            out.writeShort(0);
            out.writeShort(2);
            out.write(new byte[12]);

            // 3. ServerCutText (type 3, 5 bytes "hello")
            out.writeByte(3);
            out.write(new byte[3]);
            out.writeInt(5);
            out.write("hello".getBytes(StandardCharsets.ISO_8859_1));

            // 4. Empty FramebufferUpdate (0 rectangles)
            out.writeByte(0);
            out.writeByte(0);
            out.writeShort(0);

            // 5. Multi-rectangle FramebufferUpdate (bpp=2 after SetPixelFormat 16bpp):
            //    RAW(2x2), COPYRECT(2x2), RRE(2x2, 1 subrect), HEXTILE(17x17 -> 4 tiles covering RAW, BG, BG+FG+subrect, colored subrect),
            //    HEXTILE(0x0), ZLIB(2x2, 3 bytes), DESKTOP_SIZE(4x4), EXTENDED_DESKTOP_SIZE(4x4, 1 screen), CURSOR(2x2), CURSOR(0x0)
            out.writeByte(0);
            out.writeByte(0);
            out.writeShort(10);

            // Rect 1: RAW 2x2 at 16bpp (2 bytes/pixel) -> 8 payload bytes
            writeOriginRectHeader(out, 2, 2, 0);
            out.write(new byte[]{1, 2, 3, 4, 5, 6, 7, 8});

            // Rect 2: COPYRECT 2x2 -> 4 payload bytes
            writeOriginRectHeader(out, 2, 2, 1);
            out.writeShort(1);
            out.writeShort(2);

            // Rect 3: RRE 2x2, 1 subrect -> 4 (count) + 2 (bg) + 1*(2+8) = 16 bytes
            writeOriginRectHeader(out, 2, 2, 2);
            out.writeInt(1);
            out.write(new byte[2 + 10]);

            // Rect 4: HEXTILE 17x17 (tiles: 16x16, 1x16, 16x1, 1x1) at 2 bpp
            writeOriginRectHeader(out, 17, 17, 5);
            // Tile (0,0) 16x16: RAW (1) -> 16*16*2 = 512 bytes
            out.writeByte(1);
            out.write(new byte[512]);
            // Tile (1,0) 1x16: BG only (2) -> 2 bytes
            out.writeByte(2);
            out.write(new byte[2]);
            // Tile (0,1) 16x1: BG+FG+AnySubrects (2|4|8=14) -> 2 (bg) + 2 (fg) + 1 (count=1) + 2 (subrect xy/wh)
            out.writeByte(14);
            out.write(new byte[4]);
            out.writeByte(1);
            out.write(new byte[2]);
            // Tile (1,1) 1x1: AnySubrects+Colored (8|16=24) -> 1 (count=2) + 2*(2+2) = 9 bytes
            out.writeByte(24);
            out.writeByte(2);
            out.write(new byte[8]);

            // Rect 5: HEXTILE 0x0 -> 0 tile bytes
            writeOriginRectHeader(out, 0, 0, 5);

            // Rect 6: ZLIB 2x2 -> 4 (len=3) + 3 bytes
            writeOriginRectHeader(out, 2, 2, 6);
            out.writeInt(3);
            out.write(new byte[]{0x78, (byte) 0x9C, 0x03});

            // Rect 7: DESKTOP_SIZE 4x4
            writeOriginRectHeader(out, 4, 4, -223);

            // Rect 8: EXTENDED_DESKTOP_SIZE 4x4, 1 screen -> 1 + 3 + 16 = 20 bytes
            writeOriginRectHeader(out, 4, 4, -308);
            out.writeByte(1);
            out.write(new byte[3 + 16]);

            // Rect 9: CURSOR 2x2 at 2 bpp -> 4*2 + ((2+7)/8)*2 = 10 bytes
            writeOriginRectHeader(out, 2, 2, -239);
            out.write(new byte[10]);

            // Rect 10: CURSOR 0x0 -> 0 bytes
            writeOriginRectHeader(out, 0, 0, -239);
        });

        byte[] fullWire = wire(out -> {
            out.write(BANNER_38);
            out.writeByte(1);
            out.writeByte(2); // VNC_AUTH
            out.write(new byte[16]); // challenge
            out.writeInt(0); // SecurityResult OK
            writeServerInit32bpp(out, 4, 4);
            out.write(bodyWire);
        });

        try (GuardedRfbSocket guarded = openMemory(fullWire, false, 1024)) {
            InputStream in = guarded.getInputStream();
            OutputStream out = guarded.getOutputStream();

            assertThat(readFully(in, 12)).containsExactly(BANNER_38);
            out.write(BANNER_38);
            assertThat(readFully(in, 2)).containsExactly(1, 2);
            out.write(2); // choose VNC_AUTH
            assertThat(readFully(in, 16)).hasSize(16); // challenge
            out.write(new byte[16]); // DES response
            assertThat(readFully(in, 4)).containsExactly(0, 0, 0, 0); // SecurityResult OK
            out.write(1); // ClientInit shared=1
            assertThat(readFully(in, 24)).hasSize(24); // ServerInit (nameLength=0)

            // Client writes SetPixelFormat (16bpp), SetEncodings, FramebufferUpdateRequest, KeyEvent, PointerEvent, ClientCutText, SetDesktopSize
            byte[] clientMsgs = wire(cout -> {
                // SetPixelFormat (type 0, 20 bytes) -> 16 bpp
                cout.writeByte(0);
                cout.write(new byte[3]);
                cout.writeByte(16); // bpp=16 (2 bytes per pixel)
                cout.write(new byte[15]);
                // SetEncodings (type 2, 1 encoding)
                cout.writeByte(2);
                cout.writeByte(0);
                cout.writeShort(1);
                cout.writeInt(0);
                // FramebufferUpdateRequest (type 3, 10 bytes)
                cout.writeByte(3);
                cout.write(new byte[9]);
                // KeyEvent (type 4, 8 bytes)
                cout.writeByte(4);
                cout.write(new byte[7]);
                // PointerEvent (type 5, 6 bytes)
                cout.writeByte(5);
                cout.write(new byte[5]);
                // ClientCutText (type 6, 8 + 2 bytes)
                cout.writeByte(6);
                cout.write(new byte[3]);
                cout.writeInt(2);
                cout.write(new byte[]{'o', 'k'});
                // SetDesktopSize (type 251, 8 + 16 bytes)
                cout.writeByte(251);
                cout.write(new byte[5]);
                cout.writeByte(1);
                cout.writeByte(0);
                cout.write(new byte[16]);
            });
            out.write(clientMsgs);

            byte[] streamed = readFully(in, bodyWire.length);
            assertThat(streamed).containsExactly(bodyWire);
            assertThat(in.read()).isEqualTo(-1);
        }

        // Unexpected EOF mid-payload throws EOFException
        byte[] truncatedCutText = wireAfterInit(2, 2, out -> {
            out.writeByte(3);
            out.write(new byte[3]);
            out.writeInt(10);
            out.write(new byte[]{1, 2, 3}); // truncated before 10 bytes
        });
        try (GuardedRfbSocket guarded = openPostInit(truncatedCutText, 16)) {
            assertThatThrownBy(() -> readFully(guarded.getInputStream(), 18))
                .isInstanceOf(EOFException.class);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0207")
    @Test
    @DisplayName("Tracks unsigned ClientCutText lengths >= 2^31 without sign-flipping and defers SetPixelFormat bpp until raw write succeeds")
    void clientCutTextUnsignedLengthAndDeferredSetPixelFormat() throws Exception {
        for (int unsignedLen : new int[]{0xFFFFFFF0, 0x80000001}) {
            byte[] serverWire = wireAfterInit(4, 4, out -> {
                // RAW 2x2 at initial 32bpp (4 bytes/pixel) -> 16 bytes
                out.writeByte(0);
                out.writeByte(0);
                out.writeShort(1);
                writeOriginRectHeader(out, 2, 2, 0);
                byte[] pixels = new byte[16];
                java.util.Arrays.fill(pixels, (byte) 0x7F);
                out.write(pixels);
            });
            try (GuardedRfbSocket guarded = openPostInit(serverWire, 64)) {
                OutputStream out = guarded.getOutputStream();
                // ClientCutText with unsigned length >= 2^31 followed by 20 bytes resembling SetPixelFormat(bpp=8).
                // With sign-flip bug (0xFFFFFFF0 -> 16), those 20 bytes would exit body early and corrupt bpp to 8 (1 bpp)!
                byte[] payload = wire(cout -> {
                    cout.writeByte(6);
                    cout.write(new byte[3]);
                    cout.writeInt(unsignedLen);
                    cout.write(new byte[16]);
                    cout.writeByte(0); // fake SetPixelFormat type
                    cout.write(new byte[3]);
                    cout.writeByte(8); // fake bpp=8
                    cout.write(new byte[15]);
                });
                out.write(payload);
                // If bpp stayed 4 (32bpp), reading the 12-byte header + 16-byte RAW payload succeeds with EOF right after.
                byte[] frame = readFully(guarded.getInputStream(), 4 + 12 + 16);
                assertThat(frame).hasSize(32);
                assertThat(guarded.getInputStream().read()).isEqualTo(-1);
            }
        }

        // SetPixelFormat whose underlying write fails must NOT mutate bytesPerPixel from 4 (32bpp) to 1 (8bpp).
        byte[] serverWire = wireAfterInit(4, 4, out -> {
            out.writeByte(0);
            out.writeByte(0);
            out.writeShort(1);
            writeOriginRectHeader(out, 2, 2, 0);
            byte[] pixels = new byte[16];
            java.util.Arrays.fill(pixels, 4, 16, (byte) 0x7F);
            out.write(pixels);
        });
        AtomicBoolean failWrite = new AtomicBoolean(true);
        Socket failingWriteSocket = new Socket() {
            private final InputStream in = new ByteArrayInputStream(serverWire);
            private final OutputStream out = new OutputStream() {
                @Override public void write(int b) throws IOException {
                    if (failWrite.get()) {
                        throw new IOException("simulated write failure");
                    }
                }
                @Override public void write(byte @NonNull [] b, int off, int len) throws IOException {
                    if (failWrite.get()) {
                        throw new IOException("simulated write failure");
                    }
                }
            };
            @Override public InputStream getInputStream() { return in; }
            @Override public OutputStream getOutputStream() { return out; }
            @Override public void close() { }
        };
        try (GuardedRfbSocket guarded = new GuardedRfbSocket(failingWriteSocket, classifier, true, 64)) {
            readFully(guarded.getInputStream(), 12);
            failWrite.set(false);
            guarded.getOutputStream().write(BANNER_33);
            readFully(guarded.getInputStream(), 4);
            guarded.getOutputStream().write(1);
            readFully(guarded.getInputStream(), 24);
            byte[] setPixelFormat8bpp = new byte[20];
            setPixelFormat8bpp[0] = 0;
            setPixelFormat8bpp[4] = 8;
            failWrite.set(true);
            assertThatThrownBy(() -> guarded.getOutputStream().write(setPixelFormat8bpp))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("simulated write failure");
            // Subsequent unrelated write that succeeds must NOT commit stale pendingSetPixelFormatBpp=8.
            failWrite.set(false);
            guarded.getOutputStream().write(new byte[]{2, 0, 0, 0});
            // Subsequent RAW 2x2 must still expect 16 bytes (32bpp), not 4 bytes (8bpp) + 0x7F msgType.
            byte[] frame = readFully(guarded.getInputStream(), 4 + 12 + 16);
            assertThat(frame).hasSize(32);
            assertThat(guarded.getInputStream().read()).isEqualTo(-1);
        }
    }

    private GuardedRfbSocket openPostInit(byte[] serverWire, long maxPixels) throws IOException {
        GuardedRfbSocket guarded = openMemory(serverWire, true, maxPixels);
        readFully(guarded.getInputStream(), 12);
        guarded.getOutputStream().write(BANNER_33);
        readFully(guarded.getInputStream(), 4);
        guarded.getOutputStream().write(1); // ClientInit
        readFully(guarded.getInputStream(), 24);
        return guarded;
    }

    private static byte[] wireAfterInit(int width, int height, WireWriter postInitWriter) throws IOException {
        return wire(out -> {
            out.write(BANNER_33);
            out.writeInt(1); // NONE
            writeServerInit32bpp(out, width, height);
            postInitWriter.write(out);
        });
    }

    private static void writeOriginRectHeader(DataOutputStream out, int w, int h, int encoding) throws IOException {
        out.writeShort(0);
        out.writeShort(0);
        out.writeShort(w);
        out.writeShort(h);
        out.writeInt(encoding);
    }

    private static void writeServerInit32bpp(DataOutputStream out, int width, int height) throws IOException {
        out.writeShort(width);
        out.writeShort(height);
        out.writeByte(32);
        out.write(new byte[15]);
        out.writeInt(0);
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
    private interface IntIoSupplier {
        int get() throws IOException;
    }

    private static void assertReadGuardFailure(IntIoSupplier readCall, DesktopErrorCode expectedCode) {
        assertGuardFailure(
            () -> {
                int n = readCall.get();
                throw new AssertionError("Expected RFB guard failure but read returned " + n);
            },
            expectedCode
        );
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
                public void write(byte @NonNull [] b, int off, int len) {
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
