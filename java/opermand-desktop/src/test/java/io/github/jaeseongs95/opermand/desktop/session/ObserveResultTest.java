package io.github.jaeseongs95.opermand.desktop.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseBackend;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopReadiness;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class ObserveResultTest {

    private static final Instant T0 = Instant.parse("2026-11-30T10:00:00Z");

    private static DesktopSessionSnapshot snapshot(String sessionId) {
        return new DesktopSessionSnapshot(
            sessionId,
            1L,
            DesktopSessionState.OPEN,
            "linux-rfb",
            "a".repeat(64),
            T0.plusSeconds(900).toEpochMilli(),
            T0.plusSeconds(120).toEpochMilli(),
            DesktopLeaseBackend.RFB,
            DesktopReadiness.transportReady(T0),
            1L,
            null
        );
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3566")
    @Test
    @DisplayName("Rejects null components and empty PNG payload")
    void rejectsNullAndEmptyArguments() {
        DesktopSessionSnapshot snap = snapshot("sess-1");
        byte[] validPng = new byte[]{(byte) 0x89, 0x50, 0x4e, 0x47};

        assertThatThrownBy(() -> new ObserveResult(null, "sess-1:1", 800, 600, 1L, validPng))
            .isInstanceOf(NullPointerException.class)
            .hasMessageContaining("session");
        assertThatThrownBy(() -> new ObserveResult(snap, null, 800, 600, 1L, validPng))
            .isInstanceOf(NullPointerException.class)
            .hasMessageContaining("frameId");
        assertThatThrownBy(() -> new ObserveResult(snap, "sess-1:1", 800, 600, 1L, null))
            .isInstanceOf(NullPointerException.class)
            .hasMessageContaining("pngBytes");
        assertThatThrownBy(() -> new ObserveResult(snap, "sess-1:1", 800, 600, 1L, new byte[0]))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("pngBytes must not be empty");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3567")
    @Test
    @DisplayName("Defensively copies PNG bytes on construction and accessor")
    void defensivelyCopiesPngBytesOnConstructionAndAccess() {
        byte[] source = new byte[]{(byte) 0x89, 0x50, 0x4e, 0x47};
        ObserveResult result = new ObserveResult(snapshot("sess-1"), "sess-1:1", 800, 600, 1L, source);

        source[0] = 0x00;
        byte[] firstRead = result.pngBytes();
        assertThat(firstRead).containsExactly((byte) 0x89, 0x50, 0x4e, 0x47);

        firstRead[1] = 0x00;
        assertThat(result.pngBytes()).containsExactly((byte) 0x89, 0x50, 0x4e, 0x47);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3568")
    @Test
    @DisplayName("Implements value equality, hashCode, and byte-length summary toString")
    void implementsValueEqualityHashCodeAndSummaryToString() {
        DesktopSessionSnapshot snap1 = snapshot("sess-1");
        DesktopSessionSnapshot snap2 = snapshot("sess-2");
        byte[] pngA = new byte[]{(byte) 0x89, 0x50, 0x4e, 0x47};
        byte[] pngB = new byte[]{(byte) 0x89, 0x50, 0x4e, 0x48};

        ObserveResult base = new ObserveResult(snap1, "sess-1:1", 800, 600, 1L, pngA);
        ObserveResult equalCopy = new ObserveResult(snap1, "sess-1:1", 800, 600, 1L, pngA.clone());

        Object sameRef = base;
        assertThat(base.equals(sameRef)).isTrue();
        assertThat(base)
            .isEqualTo(equalCopy)
            .hasSameHashCodeAs(equalCopy)
            .isNotEqualTo(null)
            .isNotEqualTo("not-an-observe-result")
            .isNotEqualTo(new ObserveResult(snap1, "sess-1:1", 1024, 600, 1L, pngA))
            .isNotEqualTo(new ObserveResult(snap1, "sess-1:1", 800, 768, 1L, pngA))
            .isNotEqualTo(new ObserveResult(snap1, "sess-1:1", 800, 600, 2L, pngA))
            .isNotEqualTo(new ObserveResult(snap2, "sess-1:1", 800, 600, 1L, pngA))
            .isNotEqualTo(new ObserveResult(snap1, "sess-1:2", 800, 600, 1L, pngA))
            .isNotEqualTo(new ObserveResult(snap1, "sess-1:1", 800, 600, 1L, pngB));

        assertThat(base.toString())
            .startsWith("ObserveResult[session=")
            .contains("frameId=sess-1:1")
            .contains("width=800")
            .contains("height=600")
            .contains("geometryRevision=1")
            .endsWith("pngBytes=4B]");
    }
}
