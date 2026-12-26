package io.github.jaeseongs95.opermand.app.operation;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/** The cancel of a running execution (stage 3 design 3.3; cases B-194, B-241). */
@VeridgerKind("UNIT")
class RunningExecutionsTest {

    private static final OperationId ID = new OperationId("d".repeat(48));
    private static final OperationId OTHER = new OperationId("e".repeat(48));

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4059")
    @Test
    @DisplayName("a cancel reaches the execution that is registered, and only that one")
    void cancelReachesTheRegisteredExecutionOnly() {
        RunningExecutions running = new RunningExecutions();
        CancelSource mine = running.register(ID);
        CancelSource other = running.register(OTHER);
        assertThat(running.register(ID)).isSameAs(mine);
        assertThat(running.count()).isEqualTo(2);
        assertThat(running.cancel(ID)).isTrue();
        assertThat(mine.requested()).isTrue();
        assertThat(other.requested()).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4060")
    @Test
    @DisplayName("a cancel of an execution that is not registered, or was released, asks nobody and answers false; a release is idempotent")
    void cancelOfNothingIsFalse() {
        RunningExecutions running = new RunningExecutions();
        assertThat(running.cancel(ID)).isFalse();
        CancelSource source = running.register(ID);
        running.release(ID);
        running.release(ID);
        assertThat(running.cancel(ID)).isFalse();
        assertThat(source.requested()).isFalse();
        assertThat(running.count()).isZero();
    }
}
