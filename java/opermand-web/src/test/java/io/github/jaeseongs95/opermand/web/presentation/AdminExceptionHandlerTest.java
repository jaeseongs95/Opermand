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
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactRefusal;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactReservation;
import io.github.jaeseongs95.opermand.domain.error.ExecutionAttempt;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.web.security.McpSecurityConfiguration;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * verifies {@link AdminExceptionHandler} translates {@link RequestRefusedException},
 * {@link ArtifactRefusedException}, and uncaught {@code DataAccessException} into RFC 9457 {@code application/problem+json}.
 */
@VeridgerKind("INT")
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

    @VeridgerCase("SSH_PORTAL-TC-INT-0420")
    @Test
    @DisplayName("RequestRefusedException renders RFC 9457 ProblemDetail with type, code, retryable, executionAttempted")
    void translatesRequestRefusedException() throws Exception {
        mockMvc.perform(get("/probe/refused"))
            .andExpect(status().isConflict())
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
            .andExpect(jsonPath("$.type").value("urn:opermand:error:INVALID_OPERATION_TRANSITION"))
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_TRANSITION"))
            .andExpect(jsonPath("$.retryable").value(false))
            .andExpect(jsonPath("$.executionAttempted").value("unknown"));
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0421")
    @Test
    @DisplayName("ArtifactRefusedException includes typed detail numbers in ProblemDetail")
    void translatesArtifactRefusedExceptionWithDetail() throws Exception {
        mockMvc.perform(get("/probe/quota"))
            .andExpect(status().isInsufficientStorage())
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
            .andExpect(jsonPath("$.code").value("ARTIFACT_QUOTA"))
            .andExpect(jsonPath("$.detail.requestedBytes").value(2048))
            .andExpect(jsonPath("$.detail.budgetBytes").value(4096));
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0422")
    @Test
    @DisplayName("uncaught DataAccessException translates cleanly to OPERATION_STORE_FAILED ProblemDetail")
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

    @VeridgerCase("SSH_PORTAL-TC-INT-0423")
    @Test
    @DisplayName("JsonNodeException from out-of-range JSON values translates to 400 INVALID_OPERATION_INPUT ProblemDetail")
    void translatesJsonNodeExceptionToInvalidOperationInput() throws Exception {
        String body = mockMvc.perform(get("/probe/json-overflow"))
            .andExpect(status().isBadRequest())
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
            .andExpect(jsonPath("$.type").value("urn:opermand:error:INVALID_OPERATION_INPUT"))
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"))
            .andExpect(jsonPath("$.retryable").value(false))
            .andExpect(jsonPath("$.executionAttempted").value(false))
            .andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain("99999999999999999999");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0424")
    @Test
    @DisplayName("AdminApiException translates status, code, optional detail, retryable, and executionAttempted")
    void translatesAdminApiExceptionWithAndWithoutDetail() throws Exception {
        mockMvc.perform(get("/probe/admin-api-detail"))
            .andExpect(status().isBadRequest())
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
            .andExpect(jsonPath("$.type").value("urn:opermand:error:INVALID_OPERATION_INPUT"))
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"))
            .andExpect(jsonPath("$.detail").value("Field value out of range"))
            .andExpect(jsonPath("$.retryable").value(false))
            .andExpect(jsonPath("$.executionAttempted").value(false));

        mockMvc.perform(get("/probe/admin-api-no-detail"))
            .andExpect(status().isForbidden())
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
            .andExpect(jsonPath("$.type").value("urn:opermand:error:OWNER_REAUTH_REQUIRED"))
            .andExpect(jsonPath("$.code").value("OWNER_REAUTH_REQUIRED"))
            .andExpect(jsonPath("$.detail").doesNotExist());
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0425")
    @Test
    @DisplayName("MalformedFormBodyException maps to 400 invalid_request on OAuth endpoints and 400 ProblemDetail elsewhere")
    void translatesMalformedFormBodyExceptionTo400() {
        AdminExceptionHandler advice = new AdminExceptionHandler(new ResultPresenter(new HttpStatusTable()));
        McpSecurityConfiguration.MalformedFormBodyException ex =
            assertThrowsMalformedFromStrictQuery();

        MockHttpServletRequest oauthReq = new MockHttpServletRequest("POST", "/oauth/token");
        oauthReq.setServletPath("/oauth/token");
        var oauthRes = advice.handleMalformedFormBody(ex, oauthReq);
        assertThat(oauthRes.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(oauthRes.getHeaders().getFirst(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(oauthRes.getHeaders().getFirst(HttpHeaders.PRAGMA)).isEqualTo("no-cache");
        assertThat(oauthRes.getHeaders().getFirst("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(oauthRes.getBody()).isEqualTo(java.util.Map.of("error", "invalid_request"));

        MockHttpServletRequest adminReq = new MockHttpServletRequest("POST", "/api/something");
        adminReq.setServletPath("/api/something");
        var adminRes = advice.handleMalformedFormBody(ex, adminReq);
        assertThat(adminRes.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(adminRes.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
    }

    private static McpSecurityConfiguration.MalformedFormBodyException assertThrowsMalformedFromStrictQuery() {
        try {
            McpSecurityConfiguration.parseStrictQueryParameters("a=%GG");
            throw new AssertionError("Expected MalformedFormBodyException");
        } catch (McpSecurityConfiguration.MalformedFormBodyException expected) {
            return expected;
        }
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

        @GetMapping("/probe/json-overflow")
        String jsonOverflow() {
            return Integer.toString(JsonMapper.shared().readTree("{\"n\":99999999999999999999}").get("n").intValue());
        }

        @GetMapping("/probe/admin-api-detail")
        String adminApiDetail() {
            throw new AdminApiException(
                HttpStatus.BAD_REQUEST,
                "INVALID_OPERATION_INPUT",
                "Field value out of range",
                false,
                ExecutionAttempt.NOT_ATTEMPTED
            );
        }

        @GetMapping("/probe/admin-api-no-detail")
        String adminApiNoDetail() {
            throw new AdminApiException(HttpStatus.FORBIDDEN, "OWNER_REAUTH_REQUIRED", "   ");
        }
    }
}
