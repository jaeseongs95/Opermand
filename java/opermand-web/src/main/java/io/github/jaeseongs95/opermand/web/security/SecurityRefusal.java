package io.github.jaeseongs95.opermand.web.security;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * Renders the six {@link WebLayerErrorCode} security refusals as RFC 9457 {@code application/problem+json} responses
 * before any MVC controller executes (stage 4 design A.3, B-7, S4-CB-24).
 */
@Component
public class SecurityRefusal {

    private static final String ERROR_TYPE_PREFIX = "urn:opermand:error:";

    private final JsonMapper jsonMapper;

    public SecurityRefusal(JsonMapper jsonMapper) {
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper");
    }

    /** Builds the RFC 9457 {@link ProblemDetail} for a web-layer security error code. */
    public ProblemDetail toProblemDetail(WebLayerErrorCode code) {
        Objects.requireNonNull(code, "code");
        ProblemDetail problem = ProblemDetail.forStatus(code.status());
        problem.setType(URI.create(ERROR_TYPE_PREFIX + code.name()));
        problem.setTitle(code.name());
        problem.setProperty("code", code.name());
        problem.setProperty("retryable", code.retryable());
        problem.setProperty("executionAttempted", Boolean.FALSE);
        return problem;
    }

    /** Writes the security refusal directly to the servlet response with {@code no-store} and {@code nosniff} headers. */
    public void write(HttpServletResponse response, WebLayerErrorCode code) throws IOException {
        write(response, code, null);
    }

    /** Writes the security refusal with an optional {@code Retry-After} header in seconds (used for {@code LOGIN_THROTTLED}). */
    public void write(HttpServletResponse response, WebLayerErrorCode code, Long retryAfterSeconds) throws IOException {
        Objects.requireNonNull(response, "response");
        ProblemDetail problem = toProblemDetail(code);
        response.setStatus(code.status().value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        if (retryAfterSeconds != null && retryAfterSeconds > 0) {
            response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(retryAfterSeconds));
        }
        byte[] payload = jsonMapper.writeValueAsBytes(problem);
        response.setContentLength(payload.length);
        response.getOutputStream().write(payload);
    }
}
