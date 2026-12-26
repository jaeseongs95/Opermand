package io.github.jaeseongs95.opermand.domain.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.CapacityErrorCode;
import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.error.DispatchFailure;
import io.github.jaeseongs95.opermand.domain.error.DispatchRefusedException;
import io.github.jaeseongs95.opermand.domain.error.ErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionAttempt;
import io.github.jaeseongs95.opermand.domain.error.ExecutionErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionFailedException;
import io.github.jaeseongs95.opermand.domain.error.ExecutionFailure;
import io.github.jaeseongs95.opermand.domain.error.HistoryErrorCode;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.PortalException;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.error.TransferErrorCode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/** S2-FA-02 (stage 2 design 4.8, 5.5): the three variants of {@link PortalException} and what an error code implies when a throw site says nothing. */
@VeridgerKind("UNIT")
class PortalExceptionTest {

    private static final Set<ErrorCode> RETRYABLE = Set.of(OperationErrorCode.OPERATION_QUEUE_FULL, OperationErrorCode.OPERATION_RECONCILIATION_CAPACITY,
        CapacityErrorCode.REQUEST_QUEUE_FULL, RequestErrorCode.MAINTENANCE_ACTIVE, ArtifactErrorCode.ARTIFACT_MAINTENANCE, CapacityErrorCode.REQUEST_CAPACITY_EXCEEDED, ExecutionErrorCode.ARTIFACT_QUOTA);

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3692")
    @Test
    @DisplayName("S2-FA-02 a code is retryable by default exactly for the full queues, the maintenance windows and the byte budget")
    void retryableByDefaultOnlyForFullQueuesAndMaintenance() {
        for (ErrorCode code : allCodes()) {
            RequestRefusedException refusal = new RequestRefusedException(code);
            assertThat(refusal.retryable()).as(code.name()).isEqualTo(RETRYABLE.contains(code));
            assertThat(code.retryableByDefault()).as(code.name()).isEqualTo(RETRYABLE.contains(code));
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3693")
    @Test
    @DisplayName("S2-FA-02 S3-AR-03 a refusal before admission was not attempted; desktop, transfer, execution and store failures are unknown, except the two byte-reservation refusals")
    void attemptDefaultsFollowTheCategory() {
        for (ErrorCode code : allCodes()) {
            ExecutionAttempt expected = switch (code) {
                case RequestErrorCode request -> request == RequestErrorCode.READ_COMMAND_EXECUTION_UNKNOWN ? ExecutionAttempt.ATTEMPTED
                    : request == RequestErrorCode.OPERATION_ACCEPTANCE_NOT_CONFIRMED ? ExecutionAttempt.UNKNOWN : ExecutionAttempt.NOT_ATTEMPTED;
                case ArtifactErrorCode _, HistoryErrorCode _, CapacityErrorCode _ -> ExecutionAttempt.NOT_ATTEMPTED;
                case OperationErrorCode operation -> Set.of(OperationErrorCode.OPERATION_STORE_FAILED, OperationErrorCode.OPERATION_OUTCOME_PERSISTENCE_FAILED,
                    OperationErrorCode.OPERATION_DISPATCH_PERSISTENCE_FAILED, OperationErrorCode.OPERATION_NOTIFICATION_FAILED, OperationErrorCode.OPERATION_OBSERVER_ABORTED,
                    OperationErrorCode.OPERATION_CONTRACT_IMMUTABLE, OperationErrorCode.OPERATION_VERSION_CONFLICT, OperationErrorCode.INVALID_OPERATION_TRANSITION,
                    OperationErrorCode.INVALID_OPERATION_RECORD, OperationErrorCode.OUTPUT_VERSION_CONFLICT).contains(operation) ? ExecutionAttempt.UNKNOWN : ExecutionAttempt.NOT_ATTEMPTED;
                case DesktopErrorCode _, TransferErrorCode _ -> ExecutionAttempt.UNKNOWN;
                case ExecutionErrorCode execution -> Set.of(ExecutionErrorCode.ARTIFACT_QUOTA, ExecutionErrorCode.ARTIFACT_STORAGE_FULL).contains(execution)
                    ? ExecutionAttempt.NOT_ATTEMPTED : ExecutionAttempt.UNKNOWN;
            };
            assertThat(new RequestRefusedException(code).attempt()).as(code.name()).isEqualTo(expected);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3694")
    @Test
    @DisplayName("S2-FA-02 a throw site that knows better states retryable and attempt itself")
    void aThrowSiteOverridesTheDefaults() {
        RequestRefusedException refusal = new RequestRefusedException(RequestErrorCode.MAINTENANCE_ACTIVE, false, ExecutionAttempt.UNKNOWN);
        assertThat(refusal.retryable()).isFalse();
        assertThat(refusal.attempt()).isEqualTo(ExecutionAttempt.UNKNOWN);
        assertThat(refusal.code()).isEqualTo(RequestErrorCode.MAINTENANCE_ACTIVE);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3695")
    @Test
    @DisplayName("S2-FA-02 the public error object carries the code, retryable and the attempt of the refusal")
    void errorDataCarriesTheRefusal() {
        ErrorData data = ErrorData.of(new RequestRefusedException(CapacityErrorCode.REQUEST_CAPACITY_EXCEEDED));
        assertThat(data.code()).isEqualTo(CapacityErrorCode.REQUEST_CAPACITY_EXCEEDED);
        assertThat(data.retryable()).isTrue();
        assertThat(data.executionAttempted()).isEqualTo(ExecutionAttempt.NOT_ATTEMPTED);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3696")
    @Test
    @DisplayName("S2-FA-02 executionAttempted is false, true or the text unknown on the wire")
    void attemptWireValues() {
        assertThat(ExecutionAttempt.NOT_ATTEMPTED.wire()).isEqualTo(Boolean.FALSE);
        assertThat(ExecutionAttempt.ATTEMPTED.wire()).isEqualTo(Boolean.TRUE);
        assertThat(ExecutionAttempt.UNKNOWN.wire()).isEqualTo("unknown");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3697")
    @Test
    @DisplayName("S2-FA-02 a message is a fixed sentence: text of the cause never becomes part of it")
    void messagesAreFixedAndTheCauseIsKept() {
        RuntimeException cause = new RuntimeException("password=hunter2 from the remote host");
        List<PortalException> exceptions = List.of(new RequestRefusedException(RequestErrorCode.TARGET_UNAVAILABLE, cause),
            new DispatchRefusedException(new DispatchFailure.Unclassified(), cause), new ExecutionFailedException(new ExecutionFailure.Unclassified(), cause));
        for (PortalException exception : exceptions) {
            assertThat(exception.getMessage()).doesNotContain("hunter2");
            assertThat(exception.getCause()).isSameAs(cause);
        }
        assertThat(exceptions.getFirst().getMessage()).isEqualTo("Request refused: TARGET_UNAVAILABLE");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3698")
    @Test
    @DisplayName("S2-FA-02 the three variants are the whole hierarchy, and each carries its diagnostic")
    void threeVariants() {
        DispatchFailure dispatch = new DispatchFailure.Unclassified();
        ExecutionFailure execution = new ExecutionFailure.Unclassified();
        List<PortalException> variants = List.of(new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED), new DispatchRefusedException(dispatch),
            new ExecutionFailedException(execution));
        List<String> seen = new ArrayList<>();
        for (PortalException exception : variants) {
            seen.add(switch (exception) {
                case RequestRefusedException request -> "request:" + request.code().name();
                case DispatchRefusedException refused -> "dispatch:" + (refused.failure() == dispatch);
                case ExecutionFailedException failed -> "execution:" + (failed.failure() == execution);
            });
        }
        assertThat(seen).containsExactly("request:REQUEST_REFUSED", "dispatch:true", "execution:true");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3699")
    @Test
    @DisplayName("S2-FA-02 a refusal needs a code, and a diagnostic exception needs its failure")
    void nullArgumentsAreProgrammingErrors() {
        assertThatThrownBy(() -> {
            throw new RequestRefusedException(null);
        }).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> {
            throw new DispatchRefusedException(null);
        }).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> {
            throw new ExecutionFailedException(null);
        }).isInstanceOf(NullPointerException.class);
    }

    private List<ErrorCode> allCodes() {
        List<ErrorCode> codes = new ArrayList<>();
        Collections.addAll(codes, RequestErrorCode.values());
        Collections.addAll(codes, OperationErrorCode.values());
        Collections.addAll(codes, ArtifactErrorCode.values());
        Collections.addAll(codes, HistoryErrorCode.values());
        Collections.addAll(codes, CapacityErrorCode.values());
        Collections.addAll(codes, DesktopErrorCode.values());
        Collections.addAll(codes, TransferErrorCode.values());
        Collections.addAll(codes, ExecutionErrorCode.values());
        return codes;
    }
}
