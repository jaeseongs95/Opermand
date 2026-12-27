package io.github.jaeseongs95.opermand.domain.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("SEC")
class AdminAuthModeTest {

    @VeridgerCase("SSH_PORTAL-TC-SEC-0222")
    @Test
    @DisplayName("parse defaults null/blank to TOKEN, normalizes case and whitespace, and rejects unknown values")
    void parseHandlesDefaultsCaseAndRejection() {
        assertThat(AdminAuthMode.TOKEN.wire()).isEqualTo(AdminAuthMode.WIRE_TOKEN);
        assertThat(AdminAuthMode.OIDC.wire()).isEqualTo(AdminAuthMode.WIRE_OIDC);

        assertThat(AdminAuthMode.parse(null)).isEqualTo(AdminAuthMode.TOKEN);
        assertThat(AdminAuthMode.parse("   ")).isEqualTo(AdminAuthMode.TOKEN);
        assertThat(AdminAuthMode.parse("\u00A0")).isEqualTo(AdminAuthMode.TOKEN);
        assertThat(AdminAuthMode.parse("\uFEFF")).isEqualTo(AdminAuthMode.TOKEN);
        assertThat(AdminAuthMode.parse("\u3000")).isEqualTo(AdminAuthMode.TOKEN);
        assertThat(AdminAuthMode.parse("token")).isEqualTo(AdminAuthMode.TOKEN);
        assertThat(AdminAuthMode.parse("  TOKEN ")).isEqualTo(AdminAuthMode.TOKEN);
        assertThat(AdminAuthMode.parse("\u00A0token\u00A0")).isEqualTo(AdminAuthMode.TOKEN);
        assertThat(AdminAuthMode.parse("oidc")).isEqualTo(AdminAuthMode.OIDC);
        assertThat(AdminAuthMode.parse("  OiDc ")).isEqualTo(AdminAuthMode.OIDC);
        assertThat(AdminAuthMode.parse("\u3000oidc\u00A0")).isEqualTo(AdminAuthMode.OIDC);

        assertThatThrownBy(() -> AdminAuthMode.parse("kerberos"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Unsupported admin auth mode");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0223")
    @Test
    @DisplayName("fromWireValue strictly matches canonical lowercase wire values only")
    void fromWireValueStrictMatching() {
        assertThat(AdminAuthMode.fromWireValue("token")).contains(AdminAuthMode.TOKEN);
        assertThat(AdminAuthMode.fromWireValue("oidc")).contains(AdminAuthMode.OIDC);
        assertThat(AdminAuthMode.fromWireValue(null)).isEmpty();
        assertThat(AdminAuthMode.fromWireValue("")).isEmpty();
        assertThat(AdminAuthMode.fromWireValue("OIDC")).isEmpty();
        assertThat(AdminAuthMode.fromWireValue(" token ")).isEmpty();
        assertThat(AdminAuthMode.fromWireValue("access")).isEmpty();
    }
}
