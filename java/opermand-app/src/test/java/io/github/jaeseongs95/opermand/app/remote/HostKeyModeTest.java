package io.github.jaeseongs95.opermand.app.remote;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("SEC")
class HostKeyModeTest {

    @VeridgerCase("SSH_PORTAL-TC-SEC-0472")
    @Test
    @DisplayName("parse defaults null/blank to STRICT, normalizes case/whitespace, and rejects unsupported values")
    void parseHandlesDefaultsCaseAndRejection() {
        assertThat(HostKeyMode.STRICT.wire()).isEqualTo(HostKeyMode.WIRE_STRICT);
        assertThat(HostKeyMode.TOFU.wire()).isEqualTo(HostKeyMode.WIRE_TOFU);

        assertThat(HostKeyMode.parse(null)).isEqualTo(HostKeyMode.STRICT);
        assertThat(HostKeyMode.parse("   ")).isEqualTo(HostKeyMode.STRICT);
        assertThat(HostKeyMode.parse("strict")).isEqualTo(HostKeyMode.STRICT);
        assertThat(HostKeyMode.parse("  STRICT ")).isEqualTo(HostKeyMode.STRICT);
        assertThat(HostKeyMode.parse("tofu")).isEqualTo(HostKeyMode.TOFU);
        assertThat(HostKeyMode.parse("  ToFu ")).isEqualTo(HostKeyMode.TOFU);

        assertThatThrownBy(() -> HostKeyMode.parse("accept-any"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("BRIDGE_HOST_KEY_MODE must be strict or tofu");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0473")
    @Test
    @DisplayName("fromWireValue strictly matches canonical lowercase wire values only")
    void fromWireValueStrictMatching() {
        assertThat(HostKeyMode.fromWireValue("strict")).contains(HostKeyMode.STRICT);
        assertThat(HostKeyMode.fromWireValue("tofu")).contains(HostKeyMode.TOFU);
        assertThat(HostKeyMode.fromWireValue(null)).isEmpty();
        assertThat(HostKeyMode.fromWireValue("")).isEmpty();
        assertThat(HostKeyMode.fromWireValue("TOFU")).isEmpty();
        assertThat(HostKeyMode.fromWireValue(" strict ")).isEmpty();
        assertThat(HostKeyMode.fromWireValue("insecure")).isEmpty();
    }
}
