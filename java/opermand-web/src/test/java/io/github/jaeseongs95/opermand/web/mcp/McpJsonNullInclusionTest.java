package io.github.jaeseongs95.opermand.web.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.domain.contract.Envelope;
import io.github.jaeseongs95.opermand.domain.contract.ErrorData;
import io.github.jaeseongs95.opermand.domain.error.ExecutionAttempt;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Pure unit check for record null-property inclusion across default Jackson 3 serialization,
 * {@code NON_NULL} inclusion (matching MCP {@code structuredContent}), and {@link Envelope}'s
 * {@code @JsonInclude(ALWAYS)} contract (replaces the old full-context {@code NullInclusionSpikeTest}).
 */
@VeridgerKind("UNIT")
class McpJsonNullInclusionTest {

    record Sample(String present, String absent) {
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4370")
    @Test
    @DisplayName("Default JsonMapper writes null record properties, NON_NULL mapper omits them, and Envelope always retains all four contract fields")
    void nullInclusionMatchesContractForPlainRecordsAndEnvelopes() {
        JsonMapper defaultMapper = JsonMapper.builder().build();
        JsonMapper nonNullMapper = JsonMapper.builder()
            .changeDefaultPropertyInclusion(v -> v.withValueInclusion(JsonInclude.Include.NON_NULL))
            .build();

        Sample sample = new Sample("x", null);
        assertThat(defaultMapper.writeValueAsString(sample)).isEqualTo("{\"present\":\"x\",\"absent\":null}");
        JsonNode nonNullSample = nonNullMapper.readTree(nonNullMapper.writeValueAsString(sample));
        assertThat(nonNullSample.path("present").asString()).isEqualTo("x");
        assertThat(nonNullSample.has("absent")).isFalse();

        JsonNode successNode = nonNullMapper.readTree(nonNullMapper.writeValueAsString(Envelope.success(Map.of("k", "v"))));
        assertThat(successNode.has("error")).isTrue();
        assertThat(successNode.path("error").isNull()).isTrue();
        assertThat(successNode.path("data").path("k").asString()).isEqualTo("v");

        JsonNode failureNode = nonNullMapper.readTree(nonNullMapper.writeValueAsString(
            Envelope.failure(new ErrorData(RequestErrorCode.REQUEST_REFUSED, false, ExecutionAttempt.NOT_ATTEMPTED))));
        assertThat(failureNode.has("data")).isTrue();
        assertThat(failureNode.path("data").isNull()).isTrue();
        assertThat(failureNode.path("error").path("code").asString()).isEqualTo("REQUEST_REFUSED");
    }
}
