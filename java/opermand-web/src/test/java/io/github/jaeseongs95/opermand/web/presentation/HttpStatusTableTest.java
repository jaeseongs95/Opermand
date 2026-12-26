package io.github.jaeseongs95.opermand.web.presentation;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.CapacityErrorCode;
import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionErrorCode;
import io.github.jaeseongs95.opermand.domain.error.HistoryErrorCode;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.TransferErrorCode;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * verifies {@link HttpStatusTable} maps every single {@link ErrorCode} constant across all 8 enums
 * (all 216 contract error codes) to an HTTP 4xx/5xx status with zero gaps.
 */
@VeridgerKind("UNIT")
class HttpStatusTableTest {

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3860")
    @Test
    @DisplayName("every ErrorCode constant across all 8 categories maps to an HTTP error status")
    void everyErrorCodeConstantHasAnHttpStatus() {
        HttpStatusTable table = new HttpStatusTable();
        List<ErrorCode> all = new ArrayList<>();
        all.addAll(List.of(RequestErrorCode.values()));
        all.addAll(List.of(OperationErrorCode.values()));
        all.addAll(List.of(ArtifactErrorCode.values()));
        all.addAll(List.of(HistoryErrorCode.values()));
        all.addAll(List.of(CapacityErrorCode.values()));
        all.addAll(List.of(DesktopErrorCode.values()));
        all.addAll(List.of(TransferErrorCode.values()));
        all.addAll(List.of(ExecutionErrorCode.values()));

        assertThat(all).hasSize(216);
        for (ErrorCode code : all) {
            HttpStatus status = table.statusFor(code);
            assertThat(status).as("status for %s", code.name()).isNotNull();
            assertThat(status.value()).as("HTTP status range for %s", code.name()).isBetween(400, 599);
        }
    }
}
