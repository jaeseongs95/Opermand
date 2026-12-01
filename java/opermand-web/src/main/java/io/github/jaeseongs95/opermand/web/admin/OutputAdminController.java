package io.github.jaeseongs95.opermand.web.admin;

import java.util.Objects;
import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import io.github.jaeseongs95.opermand.app.output.OutputFormat;
import io.github.jaeseongs95.opermand.domain.contract.OutputPage;
import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.web.presentation.OperationViewPresenter;

/**
 * {@code GET /api/outputs/{id}} ({@code auth30: owner}, strictly read-only).
 */
@RestController
public class OutputAdminController {

    private static final int DEFAULT_LIMIT = 4096;

    private final OperationViewPresenter presenter;
    private final AdminRequestHelper helper;

    public OutputAdminController(OperationViewPresenter presenter, AdminRequestHelper helper) {
        this.presenter = Objects.requireNonNull(presenter, "presenter");
        this.helper = Objects.requireNonNull(helper, "helper");
    }

    @GetMapping("/api/outputs/{id:[a-f0-9]{48}}")
    public AdminOutputPageResponse readOutput(@PathVariable("id") String id, HttpServletRequest request) {
        helper.validateAllowedSingleParams(request, Set.of("offset", "limit", "format"), ArtifactErrorCode.ARTIFACT_INVALID_RANGE.name());
        long offset = parseLongParam(request.getParameter("offset"), 0L);
        int limit = parseIntParam(request.getParameter("limit"), DEFAULT_LIMIT);
        String format = request.getParameter("format");
        if (format != null && !"text".equals(format) && !"json".equals(format)) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_INVALID_RANGE);
        }
        OutputFormat outputFormat = "json".equals(format) ? OutputFormat.JSON : OutputFormat.TEXT;
        OutputPage page = presenter.readAdminOutputPage(new OperationId(id), offset, limit, outputFormat);
        return new AdminOutputPageResponse(
            id,
            page.totalBytes(),
            page.cursor(),
            page.nextCursor(),
            page.bytes(),
            page.eof(),
            page.text(),
            page.sha256(),
            page.expiresAt()
        );
    }

    private long parseLongParam(String raw, long defaultValue) {
        if (raw == null) {
            return defaultValue;
        }
        try {
            long value = Long.parseLong(raw);
            if (value < 0) {
                throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_INVALID_RANGE);
            }
            return value;
        } catch (NumberFormatException ex) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_INVALID_RANGE, ex);
        }
    }

    private int parseIntParam(String raw, int defaultValue) {
        if (raw == null) {
            return defaultValue;
        }
        try {
            int value = Integer.parseInt(raw);
            if (value < 1) {
                throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_INVALID_RANGE);
            }
            return value;
        } catch (NumberFormatException ex) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_INVALID_RANGE, ex);
        }
    }

    public record AdminOutputPageResponse(
        String outputId,
        long totalBytes,
        long offset,
        long nextOffset,
        long bytes,
        boolean eof,
        String text,
        String sha256,
        long expiresAt
    ) {
    }
}
