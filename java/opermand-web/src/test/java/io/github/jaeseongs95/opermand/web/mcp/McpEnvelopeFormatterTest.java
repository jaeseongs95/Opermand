package io.github.jaeseongs95.opermand.web.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactRefusal;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactReservation;
import io.github.jaeseongs95.opermand.domain.contract.Envelope;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.web.presentation.ArtifactRefusedException;
import io.github.jaeseongs95.opermand.web.presentation.HttpStatusTable;
import io.github.jaeseongs95.opermand.web.presentation.ResultPresenter;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Unit tests covering all formatting and refusal translation branches of {@link McpEnvelopeFormatter}.
 */
@VeridgerKind("UNIT")
class McpEnvelopeFormatterTest {

    private final JsonMapper mapper = JsonMapper.builder().build();
    private final McpEnvelopeFormatter formatter = new McpEnvelopeFormatter(mapper, new ResultPresenter(new HttpStatusTable()));

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3846")
    @Test
    @DisplayName("Formats Contract 3.0 success, PNG image attachment, and all refusal exception types without leaking quota details")
    void formatsSuccessImageAndRefusals() {
        CallToolResult ok = formatter.executePublic(() -> Map.of("hello", "world"));
        assertThat(ok.isError()).isFalse();
        assertThat(ok.content()).hasSize(1);

        CallToolResult withImg = formatter.formatWithPngImage(Envelope.success(Map.of("frame", 1)), new byte[]{1, 2, 3, 4});
        assertThat(withImg.isError()).isFalse();
        assertThat(withImg.content()).hasSize(2);
        assertThat(withImg.content().get(1)).isInstanceOf(McpSchema.ImageContent.class);

        CallToolResult quotaErr = formatter.executePublic(() -> {
            throw new ArtifactRefusedException(ArtifactRefusal.of(new ArtifactReservation.BudgetExceeded(100L, 900L, 1000L)));
        });
        assertThat(quotaErr.isError()).isTrue();
        JsonNode quotaJson = mapper.readTree(((McpSchema.TextContent) quotaErr.content().getFirst()).text());
        assertThat(quotaJson.path("error").path("code").asString()).isEqualTo("ARTIFACT_QUOTA");
        assertThat(quotaJson.path("error").has("detail")).isFalse();

        CallToolResult artDirect = formatter.formatArtifactRefusal(ArtifactRefusal.of(new ArtifactReservation.FileTooLarge(500L, 100L)));
        assertThat(artDirect.isError()).isTrue();

        CallToolResult portalErr = formatter.formatFailure(new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND));
        assertThat(mapper.readTree(((McpSchema.TextContent) portalErr.content().getFirst()).text()).path("error").path("code").asString())
            .isEqualTo("OPERATION_NOT_FOUND");

        CallToolResult argErr = formatter.formatFailure(new IllegalArgumentException("bad"));
        assertThat(mapper.readTree(((McpSchema.TextContent) argErr.content().getFirst()).text()).path("error").path("code").asString())
            .isEqualTo("INVALID_OPERATION_INPUT");

        CallToolResult dbErr = formatter.formatFailure(new DataAccessResourceFailureException("db down"));
        assertThat(mapper.readTree(((McpSchema.TextContent) dbErr.content().getFirst()).text()).path("error").path("code").asString())
            .isEqualTo(OperationErrorCode.OPERATION_STORE_FAILED.name());

        CallToolResult unexpected = formatter.formatFailure(new IllegalStateException("boom"));
        assertThat(mapper.readTree(((McpSchema.TextContent) unexpected.content().getFirst()).text()).path("error").path("code").asString())
            .isEqualTo("REQUEST_REFUSED");

        CallToolResult uiOk = formatter.executeUi(() -> new McpEnvelopeFormatter.UiResult(Map.of("ok", true), Map.of("k", "v")));
        assertThat(uiOk.isError()).isFalse();
        assertThat(uiOk.meta()).containsEntry("k", "v");

        CallToolResult uiErr = formatter.executeUi(() -> {
            throw new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED);
        });
        assertThat(uiErr.isError()).isTrue();
        assertThat(mapper.readTree(((McpSchema.TextContent) uiErr.content().getFirst()).text()).path("code").asString())
            .isEqualTo("REQUEST_REFUSED");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3847")
    @Test
    @DisplayName("Formats runtime exceptions as MCP error envelopes while propagating fatal JVM Error subclasses uncaught")
    void formatsExceptionsAndPropagatesFatalErrors() {
        CallToolResult publicRuntimeErr = formatter.executePublic(() -> {
            throw new IllegalStateException("unexpected runtime failure");
        });
        assertThat(publicRuntimeErr.isError()).isTrue();
        assertThat(mapper.readTree(((McpSchema.TextContent) publicRuntimeErr.content().getFirst()).text())
            .path("error").path("code").asString()).isEqualTo("REQUEST_REFUSED");

        CallToolResult uiRuntimeErr = formatter.executeUi(() -> {
            throw new IllegalStateException("unexpected ui failure");
        });
        assertThat(uiRuntimeErr.isError()).isTrue();
        assertThat(mapper.readTree(((McpSchema.TextContent) uiRuntimeErr.content().getFirst()).text())
            .path("code").asString()).isEqualTo("REQUEST_REFUSED");

        assertThatThrownBy(() -> formatter.executePublic(() -> {
            throw new AssertionError("fatal assertion");
        })).isInstanceOf(AssertionError.class).hasMessage("fatal assertion");

        assertThatThrownBy(() -> formatter.executePublic(() -> {
            throw new OutOfMemoryError("heap exhausted");
        })).isInstanceOf(OutOfMemoryError.class).hasMessage("heap exhausted");

        assertThatThrownBy(() -> formatter.executeUi(() -> {
            throw new AssertionError("fatal ui assertion");
        })).isInstanceOf(AssertionError.class).hasMessage("fatal ui assertion");

        assertThatThrownBy(() -> formatter.executeUi(() -> {
            throw new LinkageError("binary incompatibility");
        })).isInstanceOf(LinkageError.class).hasMessage("binary incompatibility");
    }
}
