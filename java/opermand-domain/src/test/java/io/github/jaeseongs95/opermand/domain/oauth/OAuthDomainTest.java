package io.github.jaeseongs95.opermand.domain.oauth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Set;

import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("SEC")
class OAuthDomainTest {

    @VeridgerCase("SSH_PORTAL-TC-SEC-0258")
    @Test
    void ownerIdFormatEnforcesOAuthPrefixAndCharset() {
        OwnerId parsed = OAuthOwnerIdFormat.parse("oauth:claude-desktop_1");
        assertThat(parsed.value()).isEqualTo("oauth:claude-desktop_1");

        assertThat(OAuthOwnerIdFormat.isValid(null)).isFalse();
        assertThatThrownBy(() -> OAuthOwnerIdFormat.parse(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> OAuthOwnerIdFormat.parse("claude-desktop")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> OAuthOwnerIdFormat.parse("oauth:")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> OAuthOwnerIdFormat.parse("oauth:UPPER")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> OAuthOwnerIdFormat.parse("oauth:bad:colon")).isInstanceOf(IllegalArgumentException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0259")
    @Test
    void scopeParsingAndFormattingIsDeterministic() {
        Set<OAuthScope> scopes = OAuthScope.parseSpaceDelimited("offline_access mcp:tools");
        assertThat(scopes).containsExactlyInAnyOrder(OAuthScope.MCP_TOOLS, OAuthScope.OFFLINE_ACCESS);
        assertThat(OAuthScope.formatSpaceDelimited(scopes)).isEqualTo("mcp:tools offline_access");

        assertThatThrownBy(() -> OAuthScope.parseSpaceDelimited("unknown:scope"))
            .isInstanceOf(IllegalArgumentException.class);
        for (String nonSp : new String[] {
            "mcp:tools\toffline_access", "mcp:tools\noffline_access", "mcp:tools\roffline_access",
            "mcp:tools\u00A0offline_access", "\t", "\n", "\u00A0",
            "   ", " mcp:tools", "mcp:tools ", "mcp:tools  offline_access"
        }) {
            assertThatThrownBy(() -> OAuthScope.parseSpaceDelimited(nonSp))
                .as("scope %s", nonSp)
                .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0260")
    @Test
    void clientAuthMethodParsesWireValues() {
        assertThat(OAuthClientAuthMethod.fromWire("none")).isEqualTo(OAuthClientAuthMethod.NONE);
        assertThat(OAuthClientAuthMethod.fromWire("none").isConfidential()).isFalse();
        assertThat(OAuthClientAuthMethod.fromWire("client_secret_post").isConfidential()).isTrue();
        assertThat(OAuthClientAuthMethod.fromWire("client_secret_basic").isConfidential()).isTrue();
        assertThatThrownBy(() -> OAuthClientAuthMethod.fromWire("private_key_jwt"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> OAuthClientAuthMethod.fromWire("NONE"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> OAuthClientAuthMethod.fromWire("CLIENT_SECRET_POST"))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0261")
    @Test
    void valueIdsValidateFormat() {
        assertThat(new OAuthClientId("oc_abc12345").value()).isEqualTo("oc_abc12345");
        assertThat(OAuthClientId.isValid("oc_abc12345")).isTrue();
        assertThat(OAuthClientId.isValid("oc_" + "a".repeat(45))).isTrue();
        assertThat(OAuthClientId.isValid(null)).isFalse();
        assertThat(OAuthClientId.isValid("")).isFalse();
        assertThat(OAuthClientId.isValid("oc_1234567")).isFalse();
        assertThat(OAuthClientId.isValid("oc_" + "a".repeat(46))).isFalse();
        assertThat(OAuthClientId.isValid("bad id!")).isFalse();
        assertThat(new OAuthKeyId("ok_2026_01").value()).isEqualTo("ok_2026_01");
        assertThat(OAuthFamilyId.random().value()).isNotBlank();
        assertThat(OAuthAuthCodeId.random().value()).isNotBlank();
        assertThatThrownBy(() -> new OAuthClientId(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new OAuthClientId("bad id!")).isInstanceOf(IllegalArgumentException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0262")
    @Test
    void protocolErrorsRevocationReasonsAndKeyStatesExposeWireValues() {
        for (OAuthProtocolError err : OAuthProtocolError.values()) {
            assertThat(err.wire()).isNotBlank();
            assertThat(err.httpStatus()).isGreaterThanOrEqualTo(400);
        }
        assertThat(OAuthRevocationReason.values()).isNotEmpty();
        assertThat(OAuthKeyState.values()).containsExactlyInAnyOrder(
            OAuthKeyState.ACTIVE, OAuthKeyState.VERIFY_ONLY, OAuthKeyState.RETIRED
        );
        assertThat(OAuthRegistrationKind.values()).isNotEmpty();
        assertThatThrownBy(() -> new OAuthFamilyId("bad")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OAuthFamilyId("550E8400-E29B-41D4-A716-446655440000")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OAuthAuthCodeId("bad")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OAuthAuthCodeId("550E8400-E29B-41D4-A716-446655440000")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OAuthKeyId("bad id")).isInstanceOf(IllegalArgumentException.class);
        assertThat(OAuthScope.parseSpaceDelimited(null)).isEmpty();
        assertThat(OAuthScope.parseSpaceDelimited("")).isEmpty();
        assertThatThrownBy(() -> OAuthScope.parseSpaceDelimited("   "))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
