package io.github.jaeseongs95.opermand.app.output;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class OutputModelValidationTest {

    private static final Digest DIGEST = new Sha256Digester().digestUtf8("data");

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4063")
    @Test
    @DisplayName("StreamFrame enforces value equality, hashCode, defensive byte cloning, and summary toString")
    void streamFrameValueSemantics() {
        byte[] src = new byte[] {1, 2, 3};
        StreamFrame a = new StreamFrame(StreamKind.STDOUT, src);
        src[0] = 9;
        StreamFrame b = new StreamFrame(StreamKind.STDOUT, new byte[] {1, 2, 3});
        StreamFrame diffKind = new StreamFrame(StreamKind.STDERR, new byte[] {1, 2, 3});
        StreamFrame diffData = new StreamFrame(StreamKind.STDOUT, new byte[] {1, 2, 4});

        assertThat(a.data()).containsExactly(1, 2, 3);
        assertThat(a).isEqualTo(b).hasSameHashCodeAs(b);
        assertThat(a).isNotEqualTo(diffKind);
        assertThat(a).isNotEqualTo(diffData);
        Object notAFrame = new Object();
        assertThat(a.equals(notAFrame)).isFalse();
        assertThat(a.toString()).isEqualTo("StreamFrame[kind=STDOUT, bytes=3]");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4064")
    @Test
    @DisplayName("StreamInfo and OutputBudget reject negative counts")
    void streamInfoAndOutputBudgetRejectNegativeValues() {
        assertThatThrownBy(() -> new StreamInfo.OpenStream(-1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StreamInfo.CompleteStream(-1, 0, DIGEST, 0, 0, StreamInfo.Truncation.COMPLETE))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StreamInfo.CompleteStream(0, -1, DIGEST, 0, 0, StreamInfo.Truncation.COMPLETE))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StreamInfo.CompleteStream(0, 0, DIGEST, -1, 0, StreamInfo.Truncation.COMPLETE))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StreamInfo.CompleteStream(0, 0, DIGEST, 0, -1, StreamInfo.Truncation.COMPLETE))
            .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new OutputBudget(-1, 0, 1, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OutputBudget(1, -1, 1, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OutputBudget(1, 0, -1, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OutputBudget(1, 0, 1, -1)).isInstanceOf(IllegalArgumentException.class);
    }
}
