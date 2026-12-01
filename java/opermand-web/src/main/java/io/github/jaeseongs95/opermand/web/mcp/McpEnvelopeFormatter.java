package io.github.jaeseongs95.opermand.web.mcp;

import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactRefusal;
import io.github.jaeseongs95.opermand.domain.contract.Envelope;
import io.github.jaeseongs95.opermand.domain.error.ExecutionAttempt;
import io.github.jaeseongs95.opermand.domain.error.PortalException;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.web.presentation.ArtifactRefusedException;
import io.github.jaeseongs95.opermand.web.presentation.RefusalResult;
import io.github.jaeseongs95.opermand.web.presentation.ResultPresenter;

/**
 * Formats every MCP tool outcome into the Contract 3.0 wire structure ({@code structuredContent} + identical JSON {@code content[0]},
 * plus optional PNG {@code content[1]} for {@code desktop-observe}) and maps refusals through {@link ResultPresenter} (stage 4 design B-7, S4-MC-08, S4-ER-03..04).
 */
@Component
public class McpEnvelopeFormatter {

    private static final Logger LOG = LoggerFactory.getLogger(McpEnvelopeFormatter.class);

    private final JsonMapper jsonMapper;
    private final ResultPresenter presenter;

    public McpEnvelopeFormatter(JsonMapper jsonMapper, ResultPresenter presenter) {
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper");
        this.presenter = Objects.requireNonNull(presenter, "presenter");
    }

    /** Converts a domain {@link Envelope} into a {@link CallToolResult} where {@code content[0].text} equals {@code structuredContent}. */
    public <T> CallToolResult format(Envelope<T> envelope) {
        Objects.requireNonNull(envelope, "envelope");
        String text = jsonMapper.writeValueAsString(envelope);
        return CallToolResult.builder()
            .isError(!envelope.ok())
            .structuredContent(envelope)
            .addTextContent(text)
            .build();
    }

    /** Formats a successful {@code desktop-observe} envelope together with the PNG image at {@code content[1]}. */
    public <T> CallToolResult formatWithPngImage(Envelope<T> envelope, byte[] pngBytes) {
        Objects.requireNonNull(envelope, "envelope");
        Objects.requireNonNull(pngBytes, "pngBytes");
        String text = jsonMapper.writeValueAsString(envelope);
        String base64 = Base64.getEncoder().encodeToString(pngBytes);
        return CallToolResult.builder()
            .isError(false)
            .structuredContent(envelope)
            .addTextContent(text)
            .addContent(McpSchema.ImageContent.builder(base64, "image/png").build())
            .build();
    }

    /** Wraps an arbitrary public tool handler and maps refusals into 3-field Contract 3.0 failure envelopes. */
    public <T> CallToolResult executePublic(EnvelopeSupplier<T> supplier) {
        try {
            return format(Envelope.success(supplier.get()));
        } catch (Throwable ex) {
            return formatFailure(ex);
        }
    }

    /** Formats a {@link Throwable} as an MCP failure envelope ({@code ok=false}, 3-field {@code error}). */
    public CallToolResult formatFailure(Throwable ex) {
        RefusalResult refusal = toRefusal(ex);
        return format(presenter.toFailureEnvelope(refusal));
    }

    /** Formats a failure envelope for an {@link ArtifactRefusal} without leaking quota numbers to MCP. */
    public CallToolResult formatArtifactRefusal(ArtifactRefusal refusal) {
        return format(presenter.toFailureEnvelope(RefusalResult.from(refusal)));
    }

    /** Wraps a {@code show-*} or {@code ui-*} handler whose output is non-Contract-3.0 JSON. */
    public CallToolResult executeUi(UiSupplier supplier) {
        try {
            UiResult result = supplier.get();
            String json = jsonMapper.writeValueAsString(result.payload());
            CallToolResult.Builder builder = CallToolResult.builder()
                .isError(false)
                .structuredContent(result.payload())
                .addTextContent(json);
            if (result.meta() != null && !result.meta().isEmpty()) {
                builder.meta(result.meta());
            }
            return builder.build();
        } catch (Throwable ex) {
            RefusalResult refusal = toRefusal(ex);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ok", false);
            body.put("code", refusal.code().name());
            body.put("retryable", refusal.retryable());
            body.put("executionAttempted", refusal.executionAttempted().wire());
            return CallToolResult.builder()
                .isError(true)
                .addTextContent(jsonMapper.writeValueAsString(body))
                .build();
        }
    }

    private RefusalResult toRefusal(Throwable ex) {
        if (ex instanceof ArtifactRefusedException are) {
            return RefusalResult.from(are.refusal());
        }
        if (ex instanceof PortalException pe) {
            return RefusalResult.from(pe);
        }
        if (ex instanceof IllegalArgumentException) {
            return new RefusalResult(RequestErrorCode.INVALID_OPERATION_INPUT, false, ExecutionAttempt.NOT_ATTEMPTED, null);
        }
        if (ex instanceof DataAccessException) {
            LOG.warn("Storage failure translated to OPERATION_STORE_FAILED at MCP boundary", ex);
            return RefusalResult.fromDataAccess();
        }
        LOG.warn("Unexpected error during MCP tool invocation", ex);
        return new RefusalResult(RequestErrorCode.REQUEST_REFUSED, false, ExecutionAttempt.UNKNOWN, null);
    }

    @FunctionalInterface
    public interface EnvelopeSupplier<T> {
        T get();
    }

    @FunctionalInterface
    public interface UiSupplier {
        UiResult get();
    }

    public record UiResult(Map<String, Object> payload, Map<String, Object> meta) {
    }
}
