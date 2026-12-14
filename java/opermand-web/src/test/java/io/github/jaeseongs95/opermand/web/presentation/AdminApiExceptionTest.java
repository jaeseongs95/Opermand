package io.github.jaeseongs95.opermand.web.presentation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import io.github.jaeseongs95.opermand.domain.error.ExecutionAttempt;

class AdminApiExceptionTest {

    @Test
    @DisplayName("constructors without cause default cause to null")
    void constructorsWithoutCauseDefaultToNull() {
        AdminApiException minimal = new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_INPUT");
        assertThat(minimal.status()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(minimal.code()).isEqualTo("INVALID_INPUT");
        assertThat(minimal.detail()).isNull();
        assertThat(minimal.retryable()).isFalse();
        assertThat(minimal.executionAttempted()).isEqualTo(ExecutionAttempt.NOT_ATTEMPTED);
        assertThat(minimal.getCause()).isNull();

        AdminApiException withDetail = new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_INPUT", "bad field");
        assertThat(withDetail.detail()).isEqualTo("bad field");
        assertThat(withDetail.getCause()).isNull();

        AdminApiException withRetry = new AdminApiException(HttpStatus.CONFLICT, "BUSY", true, ExecutionAttempt.UNKNOWN);
        assertThat(withRetry.detail()).isNull();
        assertThat(withRetry.retryable()).isTrue();
        assertThat(withRetry.executionAttempted()).isEqualTo(ExecutionAttempt.UNKNOWN);
        assertThat(withRetry.getCause()).isNull();

        AdminApiException fiveArg = new AdminApiException(HttpStatus.CONFLICT, "BUSY", "lock held", true, ExecutionAttempt.ATTEMPTED);
        assertThat(fiveArg.detail()).isEqualTo("lock held");
        assertThat(fiveArg.retryable()).isTrue();
        assertThat(fiveArg.executionAttempted()).isEqualTo(ExecutionAttempt.ATTEMPTED);
        assertThat(fiveArg.getCause()).isNull();
    }

    @Test
    @DisplayName("cause-accepting constructors preserve the underlying cause and fields")
    void causeConstructorsPreserveUnderlyingCause() {
        IllegalArgumentException root = new IllegalArgumentException("malformed input");

        AdminApiException threeArg = new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_INPUT", root);
        assertThat(threeArg.status()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(threeArg.code()).isEqualTo("INVALID_INPUT");
        assertThat(threeArg.getMessage()).isEqualTo("INVALID_INPUT");
        assertThat(threeArg.detail()).isNull();
        assertThat(threeArg.retryable()).isFalse();
        assertThat(threeArg.executionAttempted()).isEqualTo(ExecutionAttempt.NOT_ATTEMPTED);
        assertThat(threeArg.getCause()).isSameAs(root);

        AdminApiException fourArg = new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_TARGET_CONFIG", "bad id", root);
        assertThat(fourArg.status()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(fourArg.code()).isEqualTo("INVALID_TARGET_CONFIG");
        assertThat(fourArg.detail()).isEqualTo("bad id");
        assertThat(fourArg.retryable()).isFalse();
        assertThat(fourArg.executionAttempted()).isEqualTo(ExecutionAttempt.NOT_ATTEMPTED);
        assertThat(fourArg.getCause()).isSameAs(root);

        AdminApiException sixArg = new AdminApiException(
            HttpStatus.SERVICE_UNAVAILABLE,
            "UPSTREAM_ERROR",
            "upstream unavailable",
            true,
            ExecutionAttempt.UNKNOWN,
            root
        );
        assertThat(sixArg.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(sixArg.code()).isEqualTo("UPSTREAM_ERROR");
        assertThat(sixArg.detail()).isEqualTo("upstream unavailable");
        assertThat(sixArg.retryable()).isTrue();
        assertThat(sixArg.executionAttempted()).isEqualTo(ExecutionAttempt.UNKNOWN);
        assertThat(sixArg.getCause()).isSameAs(root);
    }

    @Test
    @DisplayName("null required arguments are rejected")
    void rejectsNullRequiredArguments() {
        assertThatThrownBy(() -> new AdminApiException(null, "CODE", new RuntimeException("x")))
            .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new AdminApiException(HttpStatus.BAD_REQUEST, null, new RuntimeException("x")))
            .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new AdminApiException(HttpStatus.BAD_REQUEST, "CODE", null, false, null, new RuntimeException("x")))
            .isInstanceOf(NullPointerException.class);
    }
}
