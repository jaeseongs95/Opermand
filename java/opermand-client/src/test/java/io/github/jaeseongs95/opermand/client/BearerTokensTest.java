package io.github.jaeseongs95.opermand.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("SEC")
class BearerTokensTest {

    @VeridgerCase("SSH_PORTAL-TC-SEC-0368")
    @Test
    @DisplayName("Record trims valid tokens, formats Bearer header, and redacts toString")
    void recordTrimsFormatsAndRedacts() {
        BearerTokens token = new BearerTokens("  !~token_09.-  ");
        assertThat(token.value()).isEqualTo("!~token_09.-");
        assertThat(token.authorizationHeader()).isEqualTo("Bearer !~token_09.-");
        assertThat(token.toString())
            .isEqualTo("BearerTokens[REDACTED]")
            .doesNotContain("!~token_09.-");

        assertThat(BearerTokens.formatBearerHeader("  abc-123  ")).isEqualTo("Bearer abc-123");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0369")
    @Test
    @DisplayName("requireValidToken and isValidTokenValue enforce non-blank visible ASCII boundaries without echoing secrets")
    void requireValidTokenAndIsValidTokenValueBoundaries() {
        assertThatThrownBy(() -> BearerTokens.requireValidToken(null))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("must not be blank");
        assertThatThrownBy(() -> BearerTokens.requireValidToken(""))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("must not be blank");
        assertThatThrownBy(() -> BearerTokens.requireValidToken("  \t\r\n  "))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("must not be blank");

        assertThat(BearerTokens.isValidTokenValue(null)).isFalse();
        assertThat(BearerTokens.isValidTokenValue("")).isFalse();
        assertThat(BearerTokens.isValidTokenValue("!~")).isTrue();
        assertThat(BearerTokens.isValidTokenValue("a b")).isFalse();
        assertThat(BearerTokens.isValidTokenValue("a\u001Fb")).isFalse();
        assertThat(BearerTokens.isValidTokenValue("a\u007Fb")).isFalse();
        assertThat(BearerTokens.isValidTokenValue("a\u0080b")).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0370")
    @ParameterizedTest
    @ValueSource(strings = {
        "SECRET_TOK embedded-space",
        "SECRET_TOK\r\nX-Injected: 1",
        "SECRET_TOK\tvalue",
        "SECRET_TOK\u0000null",
        "SECRET_TOK\u007Fdel",
        "SECRET_TOK\u0080nonascii",
        "\u0000SECRET_TOK\u0000",
        "\u0007SECRET_TOK\u001B",
        "\r\nSECRET_TOK\r\n",
        "\tSECRET_TOK\t",
        "\u0000"
    })
    @DisplayName("requireValidToken and formatBearerHeader reject whitespace, leading/trailing control chars, and non-ASCII without echoing token")
    void rejectsInvalidTokenCharactersWithoutEchoing(String rawToken) {
        assertThatThrownBy(() -> BearerTokens.requireValidToken(rawToken))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("invalid characters")
            .hasMessageNotContaining("SECRET_TOK");
        assertThatThrownBy(() -> BearerTokens.formatBearerHeader(rawToken))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageNotContaining("SECRET_TOK");
        assertThatThrownBy(() -> new BearerTokens(rawToken))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageNotContaining("SECRET_TOK");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0371")
    @Test
    @DisplayName("stripTrailingLineEndings removes only a single trailing newline while preserving leading newlines and other control chars")
    void stripTrailingLineEndingsBoundaries() {
        assertThat(BearerTokens.stripTrailingLineEndings(null)).isEmpty();
        assertThat(BearerTokens.stripTrailingLineEndings("")).isEmpty();
        assertThat(BearerTokens.stripTrailingLineEndings("tok")).isEqualTo("tok");
        assertThat(BearerTokens.stripTrailingLineEndings("tok\n")).isEqualTo("tok");
        assertThat(BearerTokens.stripTrailingLineEndings("tok\r\n")).isEqualTo("tok");
        assertThat(BearerTokens.stripTrailingLineEndings("tok\r")).isEqualTo("tok");
        assertThat(BearerTokens.stripTrailingLineEndings("\n")).isEmpty();
        assertThat(BearerTokens.stripTrailingLineEndings("\r\n")).isEmpty();
        assertThat(BearerTokens.stripTrailingLineEndings("\u0000tok\u0000\n")).isEqualTo("\u0000tok\u0000");
        assertThat(BearerTokens.stripTrailingLineEndings("\r\ntok\r\n")).isEqualTo("\r\ntok");
        assertThat(BearerTokens.stripTrailingLineEndings("tok\n\n")).isEqualTo("tok\n");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0372")
    @Test
    @DisplayName("requireValidAuthorizationHeader validates Bearer and non-Bearer schemes while rejecting control chars and malformed tokens")
    void requireValidAuthorizationHeaderContracts() {
        assertThat(BearerTokens.requireValidAuthorizationHeader("Bearer !~valid_tok")).isEqualTo("Bearer !~valid_tok");
        assertThat(BearerTokens.requireValidAuthorizationHeader("bearer lower_scheme")).isEqualTo("bearer lower_scheme");
        assertThat(BearerTokens.requireValidAuthorizationHeader("Basic dXNlcjpwYXNz")).isEqualTo("Basic dXNlcjpwYXNz");

        assertThatThrownBy(() -> BearerTokens.requireValidAuthorizationHeader(null))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("must not be blank");
        assertThatThrownBy(() -> BearerTokens.requireValidAuthorizationHeader("   "))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("must not be blank");

        for (String badControl : new String[]{
            "Bearer SECRET_HDR\r\nX-Evil: 1",
            "Bearer SECRET_HDR\t1",
            "Bearer SECRET_HDR\u0000",
            "Bearer SECRET_HDR\u007F",
            "Bearer SECRET_HDR\u0080",
            "Basic SECRET_HDR\n"
        }) {
            assertThatThrownBy(() -> BearerTokens.requireValidAuthorizationHeader(badControl))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Authorization header contains invalid characters")
                .hasMessageNotContaining("SECRET_HDR");
        }

        assertThatThrownBy(() -> BearerTokens.requireValidAuthorizationHeader("Bearer "))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Authentication token contains invalid characters");
        assertThatThrownBy(() -> BearerTokens.requireValidAuthorizationHeader("BEARER SECRET_PART extra"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Authentication token contains invalid characters")
            .hasMessageNotContaining("SECRET_PART");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0373")
    @Test
    @DisplayName("requireValidHeader enforces header name syntax, Authorization delegation, and value character rules")
    void requireValidHeaderContracts() {
        BearerTokens.requireValidHeader("X-Custom-Header", "allowed value\twith tab ~!");
        BearerTokens.requireValidHeader("X-Empty-Allowed", "");
        BearerTokens.requireValidHeader("authorization", "Bearer valid_tok_123");

        assertThatThrownBy(() -> BearerTokens.requireValidHeader(null, "v"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("must not be null or blank");
        assertThatThrownBy(() -> BearerTokens.requireValidHeader("   ", "v"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("must not be null or blank");
        assertThatThrownBy(() -> BearerTokens.requireValidHeader("X-Key", null))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("must not be null or blank");

        for (String badName : new String[]{"X Bad", "X\tBad", "X\rBad", "X\u007FBad", "X\u0080Bad"}) {
            assertThatThrownBy(() -> BearerTokens.requireValidHeader(badName, "ok"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("HTTP header name contains invalid characters");
        }

        assertThatThrownBy(() -> BearerTokens.requireValidHeader("Authorization", "Bearer SECRET_DEL\r\n"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageNotContaining("SECRET_DEL");

        for (String badValue : new String[]{
            "SECRET_VAL\r\nInjected: 1",
            "SECRET_VAL\nline",
            "SECRET_VAL\u0000nul",
            "SECRET_VAL\u001Fctrl",
            "SECRET_VAL\u007Fdel",
            "SECRET_VAL\u0080nonascii"
        }) {
            assertThatThrownBy(() -> BearerTokens.requireValidHeader("X-Secret", badValue))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("HTTP header 'X-Secret' contains invalid characters")
                .hasMessageNotContaining("SECRET_VAL");
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0374")
    @Test
    @DisplayName("sanitizeExceptionMessage redacts auth/header leakage patterns and replaces control characters")
    void sanitizeExceptionMessageRedactsAndStripsControlChars() {
        assertThat(BearerTokens.sanitizeExceptionMessage(null)).isNull();
        assertThat(BearerTokens.sanitizeExceptionMessage("")).isEmpty();
        assertThat(BearerTokens.sanitizeExceptionMessage("   ")).isEqualTo("   ");

        assertThat(BearerTokens.sanitizeExceptionMessage("Rejected Bearer SECRET_TOKEN_1"))
            .isEqualTo("Authentication or HTTP header validation failed");
        assertThat(BearerTokens.sanitizeExceptionMessage("JDK Invalid Header Value: xyz"))
            .isEqualTo("Authentication or HTTP header validation failed");
        assertThat(BearerTokens.sanitizeExceptionMessage("Authorization: Basic dXNlcjpwYXNz"))
            .isEqualTo("Authentication or HTTP header validation failed");

        assertThat(BearerTokens.sanitizeExceptionMessage("safe message without controls"))
            .isEqualTo("safe message without controls");
        assertThat(BearerTokens.sanitizeExceptionMessage("line1\r\nline2\t\u0000end\u007F!"))
            .isEqualTo("line1  line2  end !")
            .doesNotContain("\r", "\n", "\t", "\u0000", "\u007F");
        assertThat(BearerTokens.sanitizeExceptionMessage("a\u0085b\u2028c\u2029d\u200Be"))
            .isEqualTo("a b c d e")
            .doesNotContain("\u0085", "\u2028", "\u2029", "\u200B");
    }
}
