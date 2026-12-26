package io.github.jaeseongs95.opermand.domain.approval;

import static io.github.jaeseongs95.opermand.domain.operation.OperationFixtures.T0;
import static io.github.jaeseongs95.opermand.domain.operation.OperationFixtures.queued;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.jaeseongs95.opermand.domain.error.DispatchFailure;
import io.github.jaeseongs95.opermand.domain.error.DispatchReason;
import io.github.jaeseongs95.opermand.domain.error.DispatchStage;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class MaintenancePolicyTest {

    private final MaintenancePolicy policy = new MaintenancePolicy();

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3610")
    @Test
    @DisplayName("S2-ST-01 a queued operation that waits when maintenance begins is refused before dispatch for maintenance, and nothing ran")
    void queuedOperationIsClosed() {
        DispatchFailure failure = policy.failureForQueuedOperation();
        assertThat(failure).isEqualTo(DispatchFailure.refused(DispatchReason.MAINTENANCE, DispatchStage.MAINTENANCE));
        Operation closed = queued().refuseBeforeDispatch(failure, T0.plusSeconds(3));
        assertThat(closed.state()).isEqualTo(OperationState.FAILED);
    }
}
