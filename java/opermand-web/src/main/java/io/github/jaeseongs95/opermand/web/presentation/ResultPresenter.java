package io.github.jaeseongs95.opermand.web.presentation;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.stereotype.Component;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactReservation;
import io.github.jaeseongs95.opermand.domain.contract.Envelope;
import io.github.jaeseongs95.opermand.domain.contract.ErrorData;

/**
 * Single translation point turning a {@link RefusalResult} into either an MCP {@link ErrorData} / {@link Envelope}
 * or an RFC 9457 {@link ProblemDetail} for the admin HTTP API (stage 4 design B-7, S4-ER-01..04).
 *
 * <p>{@link ArtifactReservation.Failure} numbers are included only in the admin {@link ProblemDetail} {@code detail} extension
 * and never leak into the 3-field MCP {@link ErrorData} envelope (S4-ER-03).
 */
@Component
public class ResultPresenter {

    public static final String ERROR_TYPE_PREFIX = "urn:opermand:error:";

    private final HttpStatusTable httpStatusTable;

    public ResultPresenter(HttpStatusTable httpStatusTable) {
        this.httpStatusTable = Objects.requireNonNull(httpStatusTable, "httpStatusTable");
    }

    /** Renders the 3-field MCP {@link ErrorData} object without any extra detail fields (S4-ER-03, S4-ER-04). */
    public ErrorData toErrorData(RefusalResult refusal) {
        Objects.requireNonNull(refusal, "refusal");
        return new ErrorData(refusal.code(), refusal.retryable(), refusal.executionAttempted());
    }

    /** Renders a Contract 3.0 failure {@link Envelope} carrying {@link #toErrorData(RefusalResult)}. */
    public <T> Envelope<T> toFailureEnvelope(RefusalResult refusal) {
        return Envelope.failure(toErrorData(refusal));
    }

    /** Renders an RFC 9457 {@link ProblemDetail} with status from {@link HttpStatusTable}. */
    public ProblemDetail toProblemDetail(RefusalResult refusal) {
        Objects.requireNonNull(refusal, "refusal");
        HttpStatus status = httpStatusTable.statusFor(refusal.code());
        String codeName = refusal.code().name();
        ProblemDetail problem = ProblemDetail.forStatus(status);
        problem.setType(URI.create(ERROR_TYPE_PREFIX + codeName));
        problem.setTitle(codeName);
        problem.setProperty("code", codeName);
        problem.setProperty("retryable", refusal.retryable());
        problem.setProperty("executionAttempted", refusal.executionAttempted().wire());
        if (refusal.detail() != null) {
            problem.setProperty("detail", presentArtifactDetail(refusal.detail()));
        }
        return problem;
    }

    private Map<String, Object> presentArtifactDetail(ArtifactReservation.Failure detail) {
        Map<String, Object> map = new LinkedHashMap<>();
        switch (detail) {
            case ArtifactReservation.BudgetExceeded b -> {
                map.put("kind", "budget");
                map.put("requestedBytes", b.requestedBytes());
                map.put("liveBytes", b.liveBytes());
                map.put("budgetBytes", b.budgetBytes());
            }
            case ArtifactReservation.DiskSpaceInsufficient d -> {
                map.put("kind", "disk");
                map.put("requestedBytes", d.requestedBytes());
                map.put("usableBytes", d.usableBytes());
                map.put("marginBytes", d.marginBytes());
            }
            case ArtifactReservation.FileTooLarge s -> {
                map.put("kind", "sizeLimit");
                map.put("requestedBytes", s.requestedBytes());
                map.put("limitBytes", s.limitBytes());
            }
        }
        return map;
    }
}
