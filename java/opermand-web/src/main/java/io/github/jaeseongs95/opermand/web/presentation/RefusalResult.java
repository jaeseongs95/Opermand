package io.github.jaeseongs95.opermand.web.presentation;

import java.util.Objects;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactRefusal;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactReservation;
import io.github.jaeseongs95.opermand.domain.error.DispatchReason;
import io.github.jaeseongs95.opermand.domain.error.DispatchRefusedException;
import io.github.jaeseongs95.opermand.domain.error.ErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionAttempt;
import io.github.jaeseongs95.opermand.domain.error.ExecutionFailedException;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.PortalException;
import io.github.jaeseongs95.opermand.domain.error.RemoteOutcome;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;

/**
 * Canonical refusal value produced once from {@link PortalException}, {@link ArtifactRefusal}, or a storage failure,
 * then rendered by {@link ResultPresenter} into either an MCP {@code ErrorData} envelope or an RFC 9457 {@code ProblemDetail}
 * (stage 4 design B-7, S4-ER-01..04, SSH_PORTAL-D-0102).
 *
 * @param detail optional structured numeric detail from {@link ArtifactRefusal}; rendered only in admin {@code ProblemDetail}, never in MCP envelopes
 */
public record RefusalResult(ErrorCode code, boolean retryable, ExecutionAttempt executionAttempted, ArtifactReservation.Failure detail) {

    public RefusalResult {
        Objects.requireNonNull(code, "code");
        Objects.requireNonNull(executionAttempted, "executionAttempted");
    }

    /** Creates a refusal using the default retryability and execution-attempt semantics of {@code code}. */
    public static RefusalResult of(ErrorCode code) {
        Objects.requireNonNull(code, "code");
        return new RefusalResult(code, code.retryableByDefault(), code.attemptByDefault(), null);
    }

    /** Converts any {@link PortalException} variant into a canonical refusal. */
    public static RefusalResult from(PortalException exception) {
        Objects.requireNonNull(exception, "exception");
        return switch (exception) {
            case RequestRefusedException req -> new RefusalResult(req.code(), req.retryable(), req.attempt(), null);
            case DispatchRefusedException disp -> fromDispatchReason(disp.failure().reason());
            case ExecutionFailedException exec -> new RefusalResult(
                exec.failure().code(),
                false,
                attemptFromRemoteOutcome(exec.failure().remoteOutcome()),
                null
            );
        };
    }

    /** Converts a typed {@link ArtifactRefusal} preserving its numeric detail for admin {@code ProblemDetail}. */
    public static RefusalResult from(ArtifactRefusal refusal) {
        Objects.requireNonNull(refusal, "refusal");
        ErrorCode code = refusal.code();
        return new RefusalResult(code, code.retryableByDefault(), code.attemptByDefault(), refusal.detail());
    }

    /** Translates an uncaught {@code DataAccessException} at the single web boundary (SSH_PORTAL-D-0102). */
    public static RefusalResult fromDataAccess() {
        return new RefusalResult(OperationErrorCode.OPERATION_STORE_FAILED, false, ExecutionAttempt.UNKNOWN, null);
    }

    private static RefusalResult fromDispatchReason(DispatchReason reason) {
        ErrorCode code = switch (reason) {
            case MAINTENANCE -> RequestErrorCode.MAINTENANCE_ACTIVE;
            case TARGET_CHANGED -> RequestErrorCode.TARGET_REVISION_CONFLICT;
            case POLICY_CHANGED -> RequestErrorCode.POLICY_REVISION_CONFLICT;
            case CAPABILITY_UNSUPPORTED -> RequestErrorCode.TARGET_CAPABILITY_UNSUPPORTED;
            case INVALID_COMMAND, INVALID_INPUT -> RequestErrorCode.INVALID_OPERATION_INPUT;
            case QUEUE_FULL, BUSY -> OperationErrorCode.OPERATION_QUEUE_FULL;
            case AUDIT_FAILED, PERSISTENCE_FAILED -> OperationErrorCode.OPERATION_STORE_FAILED;
            case REQUEST_STATE -> OperationErrorCode.INVALID_OPERATION_TRANSITION;
            case AUTHORITY, POLICY_DENIED, PRIVATE_PLAN, PLAN_EXPIRED, CLAIM_FAILED, UNKNOWN -> RequestErrorCode.REQUEST_REFUSED;
        };
        return new RefusalResult(code, code.retryableByDefault(), ExecutionAttempt.NOT_ATTEMPTED, null);
    }

    private static ExecutionAttempt attemptFromRemoteOutcome(RemoteOutcome outcome) {
        return switch (outcome) {
            case NOT_STARTED -> ExecutionAttempt.NOT_ATTEMPTED;
            case COMPLETED -> ExecutionAttempt.ATTEMPTED;
            case UNKNOWN -> ExecutionAttempt.UNKNOWN;
        };
    }
}
