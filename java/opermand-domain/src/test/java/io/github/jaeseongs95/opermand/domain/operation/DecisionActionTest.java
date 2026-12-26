package io.github.jaeseongs95.opermand.domain.operation;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class DecisionActionTest {

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3761")
    @Test
    @DisplayName("DecisionAction exposes canonical wire names and parses only exact lowercase values")
    void wireAndFromWireMatchContract() {
        assertThat(DecisionAction.APPROVE.wire()).isEqualTo("approve");
        assertThat(DecisionAction.DENY.wire()).isEqualTo("deny");

        assertThat(DecisionAction.fromWire("approve")).contains(DecisionAction.APPROVE);
        assertThat(DecisionAction.fromWire("deny")).contains(DecisionAction.DENY);
        assertThat(DecisionAction.fromWire(null)).isEmpty();
        assertThat(DecisionAction.fromWire("")).isEmpty();
        assertThat(DecisionAction.fromWire("APPROVE")).isEmpty();
        assertThat(DecisionAction.fromWire("other")).isEmpty();
    }
}
