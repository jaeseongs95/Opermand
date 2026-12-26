package io.github.jaeseongs95.opermand.domain.desktop;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class DesktopActionEnumsTest {

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3700")
    @Test
    @DisplayName("DesktopInputAction round-trips every wire name and rejects null or unknown values")
    void desktopInputActionRoundTrip() {
        for (DesktopInputAction action : DesktopInputAction.values()) {
            assertThat(DesktopInputAction.fromWire(action.wireName())).contains(action);
        }
        assertThat(DesktopInputAction.fromWire(null)).isEmpty();
        assertThat(DesktopInputAction.fromWire("clipboard")).isEmpty();
        assertThat(DesktopInputAction.fromWire("KEY")).isEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3701")
    @Test
    @DisplayName("DesktopAdminAction round-trips every wire name and enforces step-up classification")
    void desktopAdminActionRoundTripAndStepUp() {
        for (DesktopAdminAction action : DesktopAdminAction.values()) {
            assertThat(DesktopAdminAction.fromWire(action.wireName())).contains(action);
        }
        assertThat(DesktopAdminAction.OPEN.requiresStepUp()).isTrue();
        assertThat(DesktopAdminAction.INPUT.requiresStepUp()).isTrue();
        assertThat(DesktopAdminAction.AUTHENTICATE.requiresStepUp()).isTrue();
        assertThat(DesktopAdminAction.STATUS.requiresStepUp()).isFalse();
        assertThat(DesktopAdminAction.OBSERVE.requiresStepUp()).isFalse();
        assertThat(DesktopAdminAction.CLOSE.requiresStepUp()).isFalse();
        assertThat(DesktopAdminAction.fromWire(null)).isEmpty();
        assertThat(DesktopAdminAction.fromWire("restart")).isEmpty();
    }
}
