package io.github.jaeseongs95.opermand.web.presentation;

import io.github.jaeseongs95.opermand.web.error.AdminApiErrorCode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import io.github.jaeseongs95.opermand.domain.error.ExecutionAttempt;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class AdminApiExceptionTest {

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3856")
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

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3857")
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

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3858")
    @Test
    @DisplayName("null required arguments are rejected")
    void rejectsNullRequiredArguments() {
        assertThatThrownBy(() -> {
            throw new AdminApiException(null, "CODE", new RuntimeException("x"));
        }).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, null, new RuntimeException("x"));
        }).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "CODE", null, false, null, new RuntimeException("x"));
        }).isInstanceOf(NullPointerException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3859")
    @Test
    @DisplayName("AdminApiErrorCode enum constants match exact HTTP API wire strings")
    void adminApiErrorCodeWireContract() {
        assertThat(AdminApiErrorCode.INVALID_JSON.wireCode()).isEqualTo("INVALID_JSON");
        assertThat(AdminApiErrorCode.JSON_REQUIRED.wireCode()).isEqualTo("JSON_REQUIRED");
        assertThat(AdminApiErrorCode.OWNER_REAUTH_REQUIRED.wireCode()).isEqualTo("OWNER_REAUTH_REQUIRED");
        assertThat(AdminApiErrorCode.OPERATION_OBSERVATION_FAILED.wireCode()).isEqualTo("OPERATION_OBSERVATION_FAILED");
        assertThat(AdminApiErrorCode.SESSION_STORE_UNAVAILABLE.wireCode()).isEqualTo("SESSION_STORE_UNAVAILABLE");
        assertThat(AdminApiErrorCode.CAPACITY_BODY_TOO_LARGE.wireCode()).isEqualTo("CAPACITY_BODY_TOO_LARGE");
        assertThat(AdminApiErrorCode.DESKTOP_BODY_TOO_LARGE.wireCode()).isEqualTo("DESKTOP_BODY_TOO_LARGE");
        assertThat(AdminApiErrorCode.SELF_UPDATE_UNAVAILABLE.wireCode()).isEqualTo("SELF_UPDATE_UNAVAILABLE");
        assertThat(AdminApiErrorCode.INVALID_ARTIFACT_ROUTE.wireCode()).isEqualTo("INVALID_ARTIFACT_ROUTE");
        assertThat(AdminApiErrorCode.INVALID_ARTIFACT_FIELDS.wireCode()).isEqualTo("INVALID_ARTIFACT_FIELDS");
        assertThat(AdminApiErrorCode.UNSUPPORTED_ARTIFACT_CONTENT_TYPE.wireCode()).isEqualTo("UNSUPPORTED_ARTIFACT_CONTENT_TYPE");
        assertThat(AdminApiErrorCode.ARTIFACT_AUTHORIZATION_CHANGED.wireCode()).isEqualTo("ARTIFACT_AUTHORIZATION_CHANGED");
        assertThat(AdminApiErrorCode.ARTIFACT_REQUEST_TOO_LARGE.wireCode()).isEqualTo("ARTIFACT_REQUEST_TOO_LARGE");
        assertThat(AdminApiErrorCode.INVALID_TARGET_CONFIG.wireCode()).isEqualTo("INVALID_TARGET_CONFIG");
        assertThat(AdminApiErrorCode.TARGET_BODY_TOO_LARGE.wireCode()).isEqualTo("TARGET_BODY_TOO_LARGE");
        assertThat(AdminApiErrorCode.TARGET_NOT_FOUND.wireCode()).isEqualTo("TARGET_NOT_FOUND");
        assertThat(AdminApiErrorCode.TARGET_ALREADY_EXISTS.wireCode()).isEqualTo("TARGET_ALREADY_EXISTS");
        assertThat(AdminApiErrorCode.TARGET_BUSY.wireCode()).isEqualTo("TARGET_BUSY");
        assertThat(AdminApiErrorCode.PROFILE_IN_USE.wireCode()).isEqualTo("PROFILE_IN_USE");
        assertThat(AdminApiErrorCode.TARGET_SECRET_ERROR.wireCode()).isEqualTo("TARGET_SECRET_ERROR");
        assertThat(AdminApiErrorCode.ENV_ACKNOWLEDGEMENT_REQUIRED.wireCode()).isEqualTo("ENV_ACKNOWLEDGEMENT_REQUIRED");
        assertThat(AdminApiErrorCode.ENV_REVISION_CONFLICT.wireCode()).isEqualTo("ENV_REVISION_CONFLICT");
        assertThat(AdminApiErrorCode.ENV_KEY_REMOVED.wireCode()).isEqualTo("ENV_KEY_REMOVED");
        assertThat(AdminApiErrorCode.ENV_KEY_DISALLOWED.wireCode()).isEqualTo("ENV_KEY_DISALLOWED");
        assertThat(AdminApiErrorCode.ENV_KEY_READ_ONLY.wireCode()).isEqualTo("ENV_KEY_READ_ONLY");
        assertThat(AdminApiErrorCode.OAUTH_DISABLED.wireCode()).isEqualTo("OAUTH_DISABLED");
        assertThat(AdminApiErrorCode.OAUTH_CLIENT_NOT_FOUND.wireCode()).isEqualTo("OAUTH_CLIENT_NOT_FOUND");
        assertThat(AdminApiErrorCode.OAUTH_CONNECTION_NOT_FOUND.wireCode()).isEqualTo("OAUTH_CONNECTION_NOT_FOUND");
        assertThat(AdminApiErrorCode.OAUTH_CONSENT_CHANGED.wireCode()).isEqualTo("OAUTH_CONSENT_CHANGED");
        assertThat(AdminApiErrorCode.OAUTH_FORCED_OFF.wireCode()).isEqualTo("OAUTH_FORCED_OFF");
        assertThat(AdminApiErrorCode.OAUTH_URLS_LOCKED.wireCode()).isEqualTo("OAUTH_URLS_LOCKED");
        assertThat(AdminApiErrorCode.OAUTH_INVALID_URL.wireCode()).isEqualTo("OAUTH_INVALID_URL");
        assertThat(AdminApiErrorCode.OAUTH_KEY_RING_UNAVAILABLE.wireCode()).isEqualTo("OAUTH_KEY_RING_UNAVAILABLE");
        assertThat(AdminApiErrorCode.OAUTH_SETTINGS_NOT_SAVED.wireCode()).isEqualTo("OAUTH_SETTINGS_NOT_SAVED");
        for (AdminApiErrorCode code : AdminApiErrorCode.values()) {
            assertThat(code.wireCode()).isEqualTo(code.name());
        }
    }
}
