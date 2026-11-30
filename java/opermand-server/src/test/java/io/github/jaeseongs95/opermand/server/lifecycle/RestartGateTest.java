package io.github.jaeseongs95.opermand.server.lifecycle;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class RestartGateTest {

    @Test
    @DisplayName("S4-RS-02: reports idle when all blockers are idle and lists every busy subsystem otherwise")
    void evaluatesAllRegisteredBlockers() {
        RestartGate emptyGate = new RestartGate(List.of());
        assertThat(emptyGate.isIdle()).isTrue();
        assertThat(emptyGate.activeBlockers()).isEmpty();

        RestartGate idleGate = new RestartGate(List.of(blocker("operations", false), blocker("maintenance", false)));
        assertThat(idleGate.isIdle()).isTrue();

        RestartGate busyGate = new RestartGate(List.of(
            blocker("operations", true),
            blocker("pending-approvals", false),
            blocker("transfers", true),
            blocker("maintenance", true),
            blocker("desktop-leases", false)
        ));
        assertThat(busyGate.isIdle()).isFalse();
        assertThat(busyGate.activeBlockers()).containsExactly("operations", "transfers", "maintenance");
    }

    private static RestartBlocker blocker(String name, boolean busy) {
        return new RestartBlocker() {
            @Override
            public String blockerName() {
                return name;
            }

            @Override
            public boolean isBusy() {
                return busy;
            }
        };
    }
}
