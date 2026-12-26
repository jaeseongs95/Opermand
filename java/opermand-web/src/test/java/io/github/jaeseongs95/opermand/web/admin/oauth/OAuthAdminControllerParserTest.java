package io.github.jaeseongs95.opermand.web.admin.oauth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import io.github.jaeseongs95.opermand.domain.oauth.OAuthClientId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthFamilyId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthKeyId;
import io.github.jaeseongs95.opermand.web.presentation.AdminApiException;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class OAuthAdminControllerParserTest {

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3841")
    @Test
    @DisplayName("parseClientId accepts valid id and rejects null or invalid format with BAD_REQUEST")
    void parseClientIdHandlesValidNullAndInvalid() {
        OAuthClientId valid = OAuthAdminController.parseClientId("oc_client_1");
        assertThat(valid.value()).isEqualTo("oc_client_1");

        assertThatThrownBy(() -> OAuthAdminController.parseClientId(null))
            .isInstanceOf(AdminApiException.class)
            .satisfies(ex -> {
                AdminApiException apiEx = (AdminApiException) ex;
                assertThat(apiEx.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                assertThat(apiEx.code()).isEqualTo("INVALID_OPERATION_INPUT");
                assertThat(apiEx.getCause()).isNull();
            });

        assertThatThrownBy(() -> OAuthAdminController.parseClientId("invalid id!"))
            .isInstanceOf(AdminApiException.class)
            .satisfies(ex -> {
                AdminApiException apiEx = (AdminApiException) ex;
                assertThat(apiEx.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                assertThat(apiEx.code()).isEqualTo("INVALID_OPERATION_INPUT");
                assertThat(apiEx.getCause()).isInstanceOf(IllegalArgumentException.class);
            });
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3842")
    @Test
    @DisplayName("parseFamilyId accepts valid id and rejects null or invalid format with BAD_REQUEST")
    void parseFamilyIdHandlesValidNullAndInvalid() {
        String rawFamily = OAuthFamilyId.random().value();
        OAuthFamilyId valid = OAuthAdminController.parseFamilyId(rawFamily);
        assertThat(valid.value()).isEqualTo(rawFamily);

        assertThatThrownBy(() -> OAuthAdminController.parseFamilyId(null))
            .isInstanceOf(AdminApiException.class)
            .satisfies(ex -> {
                AdminApiException apiEx = (AdminApiException) ex;
                assertThat(apiEx.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                assertThat(apiEx.code()).isEqualTo("INVALID_OPERATION_INPUT");
                assertThat(apiEx.getCause()).isNull();
            });

        assertThatThrownBy(() -> OAuthAdminController.parseFamilyId("invalid family!"))
            .isInstanceOf(AdminApiException.class)
            .satisfies(ex -> {
                AdminApiException apiEx = (AdminApiException) ex;
                assertThat(apiEx.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                assertThat(apiEx.code()).isEqualTo("INVALID_OPERATION_INPUT");
                assertThat(apiEx.getCause()).isInstanceOf(IllegalArgumentException.class);
            });
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3843")
    @Test
    @DisplayName("parseKeyId accepts valid id and rejects null or invalid format with BAD_REQUEST")
    void parseKeyIdHandlesValidNullAndInvalid() {
        OAuthKeyId valid = OAuthAdminController.parseKeyId("ok_key_1");
        assertThat(valid.value()).isEqualTo("ok_key_1");

        assertThatThrownBy(() -> OAuthAdminController.parseKeyId(null))
            .isInstanceOf(AdminApiException.class)
            .satisfies(ex -> {
                AdminApiException apiEx = (AdminApiException) ex;
                assertThat(apiEx.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                assertThat(apiEx.code()).isEqualTo("INVALID_OPERATION_INPUT");
                assertThat(apiEx.getCause()).isNull();
            });

        assertThatThrownBy(() -> OAuthAdminController.parseKeyId("invalid key!"))
            .isInstanceOf(AdminApiException.class)
            .satisfies(ex -> {
                AdminApiException apiEx = (AdminApiException) ex;
                assertThat(apiEx.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                assertThat(apiEx.code()).isEqualTo("INVALID_OPERATION_INPUT");
                assertThat(apiEx.getCause()).isInstanceOf(IllegalArgumentException.class);
            });
    }
}
