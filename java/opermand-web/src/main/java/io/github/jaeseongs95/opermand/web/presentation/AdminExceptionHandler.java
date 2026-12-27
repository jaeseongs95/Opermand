package io.github.jaeseongs95.opermand.web.presentation;

import java.net.URI;
import java.util.Map;
import java.util.Objects;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;
import tools.jackson.databind.exc.JsonNodeException;

import io.github.jaeseongs95.opermand.domain.error.PortalException;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.web.security.McpSecurityConfiguration;

/**
 * Single admin HTTP exception handler extending {@link ResponseEntityExceptionHandler} (A-WEB, stage 4 design B-7).
 * Translates {@link PortalException}, {@link ArtifactRefusedException}, {@link AdminApiException}, and uncaught {@link DataAccessException}
 * through {@link ResultPresenter} into RFC 9457 {@code application/problem+json} responses.
 */
@RestControllerAdvice
public class AdminExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger LOG = LoggerFactory.getLogger(AdminExceptionHandler.class);

    private final ResultPresenter presenter;

    public AdminExceptionHandler(ResultPresenter presenter) {
        this.presenter = Objects.requireNonNull(presenter, "presenter");
    }

    @ExceptionHandler(PortalException.class)
    public ResponseEntity<ProblemDetail> handlePortalException(PortalException ex) {
        return problemResponse(presenter.toProblemDetail(RefusalResult.from(ex)));
    }

    @ExceptionHandler(ArtifactRefusedException.class)
    public ResponseEntity<ProblemDetail> handleArtifactRefusal(ArtifactRefusedException ex) {
        return problemResponse(presenter.toProblemDetail(RefusalResult.from(ex.refusal())));
    }

    @ExceptionHandler(AdminApiException.class)
    public ResponseEntity<ProblemDetail> handleAdminApiException(AdminApiException ex) {
        ProblemDetail problem = ProblemDetail.forStatus(ex.status());
        problem.setType(URI.create(ResultPresenter.ERROR_TYPE_PREFIX + ex.code()));
        problem.setTitle(ex.code());
        if (ex.detail() != null && !ex.detail().isBlank()) {
            problem.setDetail(ex.detail());
        }
        problem.setProperty("code", ex.code());
        problem.setProperty("retryable", ex.retryable());
        problem.setProperty("executionAttempted", ex.executionAttempted().wire());
        return problemResponse(problem);
    }

    @ExceptionHandler(JsonNodeException.class)
    public ResponseEntity<ProblemDetail> handleJsonNodeException(JsonNodeException ex) {
        LOG.debug("Out-of-range or invalid JSON value rejected at admin HTTP boundary", ex);
        return problemResponse(presenter.toProblemDetail(
            RefusalResult.from(new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT, ex))
        ));
    }

    @ExceptionHandler(McpSecurityConfiguration.MalformedFormBodyException.class)
    public ResponseEntity<?> handleMalformedFormBody(
        McpSecurityConfiguration.MalformedFormBodyException ex,
        HttpServletRequest request
    ) {
        LOG.debug("Malformed form or query parameters rejected at HTTP boundary", ex);
        if (McpSecurityConfiguration.isOAuthEndpointPath(request)) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .header(HttpHeaders.PRAGMA, "no-cache")
                .header("X-Content-Type-Options", "nosniff")
                .body(Map.of("error", "invalid_request"));
        }
        return problemResponse(presenter.toProblemDetail(
            RefusalResult.from(new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT, ex))
        ));
    }

    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<ProblemDetail> handleDataAccessException(DataAccessException ex) {
        LOG.warn("Storage failure translated to OPERATION_STORE_FAILED at admin HTTP boundary", ex);
        return problemResponse(presenter.toProblemDetail(RefusalResult.fromDataAccess()));
    }

    private ResponseEntity<ProblemDetail> problemResponse(ProblemDetail problem) {
        return ResponseEntity.status(problem.getStatus())
            .contentType(MediaType.APPLICATION_PROBLEM_JSON)
            .body(problem);
    }
}
