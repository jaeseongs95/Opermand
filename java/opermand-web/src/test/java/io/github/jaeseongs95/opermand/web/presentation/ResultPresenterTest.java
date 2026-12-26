package io.github.jaeseongs95.opermand.web.presentation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ProblemDetail;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactRefusal;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactReservation;
import io.github.jaeseongs95.opermand.domain.contract.Envelope;
import io.github.jaeseongs95.opermand.domain.contract.ErrorData;
import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.DispatchFailure;
import io.github.jaeseongs95.opermand.domain.error.DispatchReason;
import io.github.jaeseongs95.opermand.domain.error.DispatchRefusedException;
import io.github.jaeseongs95.opermand.domain.error.DispatchStage;
import io.github.jaeseongs95.opermand.domain.error.ExecutionAttempt;
import io.github.jaeseongs95.opermand.domain.error.ExecutionErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionFailedException;
import io.github.jaeseongs95.opermand.domain.error.ExecutionFailure;
import io.github.jaeseongs95.opermand.domain.error.ExecutionStage;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RemoteOutcome;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * B-9: verifies {@link ResultPresenter} translates {@link io.github.jaeseongs95.opermand.domain.error.PortalException}, {@link ArtifactRefusal},
 * and {@code DataAccessException} identically across MCP envelopes and admin {@link ProblemDetail} while exposing
 * artifact refusal numbers only in admin {@link ProblemDetail}.
 */
@VeridgerKind("UNIT")
class ResultPresenterTest {

    private final ResultPresenter presenter = new ResultPresenter(new HttpStatusTable());

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3861")
    @Test
    @DisplayName("ArtifactRefusal numbers appear in admin ProblemDetail but never in 3-field MCP ErrorData")
    void artifactRefusalNumbersAppearOnlyInProblemDetail() {
        ArtifactRefusal budget = ArtifactRefusal.of(new ArtifactReservation.BudgetExceeded(1024L, 4000L, 4096L));
        RefusalResult refusal = RefusalResult.from(budget);

        ErrorData mcpError = presenter.toErrorData(refusal);
        assertThat(mcpError.code()).isEqualTo(ExecutionErrorCode.ARTIFACT_QUOTA);
        assertThat(mcpError.retryable()).isTrue();
        assertThat(mcpError.executionAttempted()).isEqualTo(ExecutionAttempt.NOT_ATTEMPTED);

        ProblemDetail problem = presenter.toProblemDetail(refusal);
        assertThat(problem.getStatus()).isEqualTo(507);
        assertThat(problem.getType()).isNotNull().hasToString("urn:opermand:error:ARTIFACT_QUOTA");
        Map<String, Object> properties = problem.getProperties();
        assertThat(properties).isNotNull()
            .containsEntry("code", "ARTIFACT_QUOTA")
            .containsEntry("retryable", true)
            .containsEntry("executionAttempted", false);
        Object rawDetail = properties.get("detail");
        assertThat(rawDetail).isInstanceOf(Map.class);
        Map<?, ?> detail = (Map<?, ?>) rawDetail;
        assertThat(detail.get("kind")).isEqualTo("budget");
        assertThat(detail.get("requestedBytes")).isEqualTo(1024L);
        assertThat(detail.get("liveBytes")).isEqualTo(4000L);
        assertThat(detail.get("budgetBytes")).isEqualTo(4096L);

        ProblemDetail disk = presenter.toProblemDetail(RefusalResult.from(ArtifactRefusal.of(new ArtifactReservation.DiskSpaceInsufficient(500L, 100L, 256L))));
        assertThat(disk.getStatus()).isEqualTo(507);
        assertThat(disk.getProperties()).containsKey("detail");

        ProblemDetail size = presenter.toProblemDetail(RefusalResult.from(ArtifactRefusal.of(new ArtifactReservation.FileTooLarge(999L, 500L))));
        assertThat(size.getStatus()).isEqualTo(413);
        assertThat(size.getProperties()).containsEntry("code", ArtifactErrorCode.FILE_TOO_LARGE.name());
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3862")
    @Test
    @DisplayName("same PortalException variants yield identical code, retryable, and executionAttempted in MCP and HTTP")
    void sameExceptionProducesConsistentMcpAndHttpMetadata() {
        RequestRefusedException req = new RequestRefusedException(OperationErrorCode.OPERATION_RECONCILIATION_CAPACITY);
        RefusalResult reqResult = RefusalResult.from(req);
        Envelope<Void> env = presenter.toFailureEnvelope(reqResult);
        ProblemDetail prob = presenter.toProblemDetail(reqResult);

        assertThat(env.ok()).isFalse();
        ErrorData err = ((Envelope.Failure<Void>) env).error();
        assertThat(prob.getProperties()).containsEntry("code", err.code().name())
            .containsEntry("retryable", err.retryable())
            .containsEntry("executionAttempted", err.executionAttempted().wire());

        DispatchRefusedException disp = new DispatchRefusedException(DispatchFailure.refused(DispatchReason.MAINTENANCE, DispatchStage.MAINTENANCE));
        RefusalResult dispResult = RefusalResult.from(disp);
        assertThat(dispResult.code()).isEqualTo(RequestErrorCode.MAINTENANCE_ACTIVE);
        assertThat(dispResult.executionAttempted()).isEqualTo(ExecutionAttempt.NOT_ATTEMPTED);

        ExecutionFailedException exec = new ExecutionFailedException(
            new ExecutionFailure.Classified(ExecutionStage.SSH_CONNECT, ExecutionErrorCode.SSH_CONNECT_FAILED, RemoteOutcome.NOT_STARTED)
        );
        RefusalResult execResult = RefusalResult.from(exec);
        assertThat(execResult.code()).isEqualTo(ExecutionErrorCode.SSH_CONNECT_FAILED);
        assertThat(execResult.executionAttempted()).isEqualTo(ExecutionAttempt.NOT_ATTEMPTED);

        RefusalResult dbFail = RefusalResult.fromDataAccess();
        assertThat(dbFail.code()).isEqualTo(OperationErrorCode.OPERATION_STORE_FAILED);
        assertThat(presenter.toProblemDetail(dbFail).getStatus()).isEqualTo(500);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3863")
    @Test
    @DisplayName("B-9: SourceOffer resolves configured https URL or falls back to the public release tag URL")
    void sourceOfferResolvesDefaultAndRejectsNonHttps() {
        assertThat(SourceOffer.resolve("", "3.0.0").url()).isEqualTo("https://github.com/jaeseongs95/Opermand/tree/v3.0.0");
        assertThat(SourceOffer.resolve("", null).url()).isEqualTo("https://github.com/jaeseongs95/Opermand/tree/v4.5.4");
        assertThat(SourceOffer.resolve("", "   ").url()).isEqualTo("https://github.com/jaeseongs95/Opermand/tree/v4.5.4");
        assertThat(SourceOffer.resolve("https://fork.example/opermand", "3.0.0").url()).isEqualTo("https://fork.example/opermand");
        assertThatThrownBy(() -> SourceOffer.resolve("http://insecure.example/opermand", "3.0.0"))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3864")
    @Test
    @DisplayName("RefusalResult maps every DispatchReason and RemoteOutcome variant deterministically")
    void refusalResultMapsAllDispatchReasonsAndRemoteOutcomes() {
        for (DispatchReason reason : DispatchReason.values()) {
            DispatchFailure failure = reason == DispatchReason.UNKNOWN
                ? new DispatchFailure.Unclassified()
                : java.util.Arrays.stream(DispatchStage.values())
                    .filter(s -> s != DispatchStage.UNKNOWN && s.accepts(reason))
                    .findFirst()
                    .map(s -> DispatchFailure.refused(reason, s))
                    .orElseThrow();
            RefusalResult mapped = RefusalResult.from(new DispatchRefusedException(failure));
            assertThat(mapped.executionAttempted()).isEqualTo(ExecutionAttempt.NOT_ATTEMPTED);
            assertThat(mapped.code()).isNotNull();
        }
        assertThat(RefusalResult.from(new ExecutionFailedException(
            new ExecutionFailure.Classified(ExecutionStage.OPERATION, ExecutionErrorCode.OPERATION_FAILED, RemoteOutcome.COMPLETED)))
            .executionAttempted()).isEqualTo(ExecutionAttempt.ATTEMPTED);
        assertThat(RefusalResult.from(new ExecutionFailedException(
            new ExecutionFailure.Classified(ExecutionStage.OPERATION, ExecutionErrorCode.OPERATION_FAILED, RemoteOutcome.UNKNOWN)))
            .executionAttempted()).isEqualTo(ExecutionAttempt.UNKNOWN);
        assertThat(RefusalResult.of(RequestErrorCode.MAINTENANCE_ACTIVE).code()).isEqualTo(RequestErrorCode.MAINTENANCE_ACTIVE);
    }
}
