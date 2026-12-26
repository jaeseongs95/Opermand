package io.github.jaeseongs95.opermand.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class TerminalOperationStatesTest {

    private final TerminalOperationStates states = new TerminalOperationStates();

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3902")
    @Test
    @DisplayName("UNKNOWN and the five settled states are terminal; non-terminal states stay watchable")
    void matchesDomainOperationStateTerminality() {
        for (OperationState state : OperationState.values()) {
            assertThat(states.isTerminal(state)).isEqualTo(state.isTerminal());
            assertThat(states.isTerminalWire(state.name().toLowerCase(java.util.Locale.ROOT))).isEqualTo(state.isTerminal());
        }
        assertThat(states.isTerminalWire("unknown")).isTrue();
        assertThat(states.isTerminalWire("completed")).isTrue();
        assertThat(states.isTerminalWire("running")).isFalse();
        assertThat(states.isTerminalWire("queued")).isFalse();

        assertThatThrownBy(() -> states.isTerminal(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> states.isTerminalWire("not-a-state")).isInstanceOf(IllegalArgumentException.class);
        assertThat(states.parseWire("completed")).isEqualTo(OperationState.COMPLETED);
        assertThat(TerminalOperationStates.requireTerminalState("failed")).isEqualTo(OperationState.FAILED);
        assertThatThrownBy(() -> TerminalOperationStates.requireTerminalState("running"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TerminalOperationStates.requireTerminalState(" "))
            .isInstanceOf(IllegalArgumentException.class);

        for (io.github.jaeseongs95.opermand.client.cli.HookEvent event : io.github.jaeseongs95.opermand.client.cli.HookEvent.values()) {
            assertThat(io.github.jaeseongs95.opermand.client.cli.HookEvent.fromWire(event.wire())).contains(event);
        }
        assertThat(io.github.jaeseongs95.opermand.client.cli.HookEvent.fromWire("UnknownEvent")).isEmpty();
        assertThat(io.github.jaeseongs95.opermand.client.cli.HookEvent.fromWire(null)).isEmpty();

        for (io.github.jaeseongs95.opermand.client.watch.WatchStopReason reason : io.github.jaeseongs95.opermand.client.watch.WatchStopReason.values()) {
            assertThat(io.github.jaeseongs95.opermand.client.watch.WatchStopReason.fromWire(reason.wire())).contains(reason);
        }
        assertThat(io.github.jaeseongs95.opermand.client.watch.WatchStopReason.fromWire("UNAUTHENTICATED")).isEmpty();
        assertThat(io.github.jaeseongs95.opermand.client.watch.WatchStopReason.fromWire(null)).isEmpty();
    }
}
