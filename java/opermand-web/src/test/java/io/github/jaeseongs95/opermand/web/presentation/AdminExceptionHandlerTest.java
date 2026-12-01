package io.github.jaeseongs95.opermand.web.presentation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactRefusal;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactReservation;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;

/**
 * S4-ER-01, S4-AD-08, SSH_PORTAL-D-0102: verifies {@link AdminExceptionHandler} translates {@link RequestRefusedException},
 * {@link ArtifactRefusedException}, and uncaught {@code DataAccessException} into RFC 9457 {@code application/problem+json}.
 */
class AdminExceptionHandlerTest {

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        ResultPresenter presenter = new ResultPresenter(new HttpStatusTable());
        AdminExceptionHandler advice = new AdminExceptionHandler(presenter);
        this.mockMvc = MockMvcBuilders.standaloneSetup(new FailingProbeController())
            .setControllerAdvice(advice)
            .build();
    }

    @Test
    @DisplayName("S4-ER-01: RequestRefusedException renders RFC 9457 ProblemDetail with type, code, retryable, executionAttempted")
    void translatesRequestRefusedException() throws Exception {
        mockMvc.perform(get("/probe/refused"))
            .andExpect(status().isConflict())
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
            .andExpect(jsonPath("$.type").value("urn:opermand:error:INVALID_OPERATION_TRANSITION"))
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_TRANSITION"))
            .andExpect(jsonPath("$.retryable").value(false))
            .andExpect(jsonPath("$.executionAttempted").value("unknown"));
    }

    @Test
    @DisplayName("S4-ER-03: ArtifactRefusedException includes typed detail numbers in ProblemDetail")
    void translatesArtifactRefusedExceptionWithDetail() throws Exception {
        mockMvc.perform(get("/probe/quota"))
            .andExpect(status().isInsufficientStorage())
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
            .andExpect(jsonPath("$.code").value("ARTIFACT_QUOTA"))
            .andExpect(jsonPath("$.detail.requestedBytes").value(2048))
            .andExpect(jsonPath("$.detail.budgetBytes").value(4096));
    }

    @Test
    @DisplayName("SSH_PORTAL-D-0102: uncaught DataAccessException translates cleanly to OPERATION_STORE_FAILED ProblemDetail")
    void translatesDataAccessExceptionToOperationStoreFailed() throws Exception {
        String body = mockMvc.perform(get("/probe/db-fail"))
            .andExpect(status().isInternalServerError())
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
            .andExpect(jsonPath("$.type").value("urn:opermand:error:OPERATION_STORE_FAILED"))
            .andExpect(jsonPath("$.code").value("OPERATION_STORE_FAILED"))
            .andExpect(jsonPath("$.retryable").value(false))
            .andExpect(jsonPath("$.executionAttempted").value("unknown"))
            .andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain("secret-sql-details");
    }

    @RestController
    static final class FailingProbeController {

        @GetMapping("/probe/refused")
        String refused() {
            throw new RequestRefusedException(OperationErrorCode.INVALID_OPERATION_TRANSITION);
        }

        @GetMapping("/probe/quota")
        String quota() {
            throw new ArtifactRefusedException(ArtifactRefusal.of(new ArtifactReservation.BudgetExceeded(2048L, 3000L, 4096L)));
        }

        @GetMapping("/probe/db-fail")
        String dbFail() {
            throw new DataRetrievalFailureException("secret-sql-details");
        }
    }
}
