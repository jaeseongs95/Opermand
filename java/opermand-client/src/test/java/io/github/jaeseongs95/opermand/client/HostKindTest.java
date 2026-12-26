package io.github.jaeseongs95.opermand.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.client.watch.CompletionWaker;
import io.github.jaeseongs95.opermand.client.watch.WakeOutcome;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class HostKindTest {

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3900")
    @Test
    @DisplayName("HostKind round-trips all supported wire values and rejects unknown or null values")
    void hostKindRoundTripsAndValidatesWireValues() {
        assertThat(HostKind.values()).containsExactly(HostKind.CLAUDE_CODE, HostKind.CODEX, HostKind.ANTIGRAVITY);
        for (HostKind host : HostKind.values()) {
            assertThat(HostKind.fromWireValue(host.wireValue())).contains(host);
            assertThat(HostKind.requireWireValue(host.wireValue(), "Unsupported host")).isEqualTo(host);
        }
        assertThat(HostKind.CLAUDE_CODE.wireValue()).isEqualTo("claude-code");
        assertThat(HostKind.CODEX.wireValue()).isEqualTo("codex");
        assertThat(HostKind.ANTIGRAVITY.wireValue()).isEqualTo("antigravity");

        assertThat(HostKind.fromWireValue(null)).isEmpty();
        assertThat(HostKind.fromWireValue("")).isEmpty();
        assertThat(HostKind.fromWireValue("CLAUDE-CODE")).isEmpty();
        assertThat(HostKind.fromWireValue("generic")).isEmpty();

        assertThatThrownBy(() -> HostKind.requireWireValue("generic", "Unsupported host"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Unsupported host: generic");
        assertThatThrownBy(() -> HostKind.requireWireValue(null, "Unsupported hook host"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Unsupported hook host: null");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3901")
    @Test
    @DisplayName("WakeOutcome round-trips all wire values and WakeResult rejects null state")
    void wakeOutcomeRoundTripsAndWakeResultRejectsNullState() {
        assertThat(WakeOutcome.values()).containsExactly(
            WakeOutcome.REQUESTED,
            WakeOutcome.DEFERRED,
            WakeOutcome.UNAVAILABLE,
            WakeOutcome.UNKNOWN
        );
        for (WakeOutcome outcome : WakeOutcome.values()) {
            assertThat(WakeOutcome.fromWireValue(outcome.wireValue())).contains(outcome);
        }
        assertThat(WakeOutcome.REQUESTED.wireValue()).isEqualTo("requested");
        assertThat(WakeOutcome.DEFERRED.wireValue()).isEqualTo("deferred");
        assertThat(WakeOutcome.UNAVAILABLE.wireValue()).isEqualTo("unavailable");
        assertThat(WakeOutcome.UNKNOWN.wireValue()).isEqualTo("unknown");

        assertThat(WakeOutcome.fromWireValue(null)).isEmpty();
        assertThat(WakeOutcome.fromWireValue("")).isEmpty();
        assertThat(WakeOutcome.fromWireValue("REQUESTED")).isEmpty();
        assertThat(WakeOutcome.fromWireValue("other")).isEmpty();

        assertThatThrownBy(() -> new CompletionWaker.WakeResult(null, "REASON"))
            .isInstanceOf(NullPointerException.class);
    }
}
