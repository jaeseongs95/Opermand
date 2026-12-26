package io.github.jaeseongs95.opermand.web.codec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.artifact.ChunkDigest;
import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.web.mcp.CardResource;
import io.github.jaeseongs95.opermand.web.mcp.McpToolCatalog;
import io.github.jaeseongs95.opermand.web.presentation.SourceOffer;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/** Unit tests for {@link ArtifactChunkCodec} and {@link McpToolCatalog}. */
@VeridgerKind("UNIT")
class ArtifactChunkCodecTest {

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3844")
    @Test
    @DisplayName("ArtifactChunkCodec encodes canonically and rejects empty, malformed, oversized, and non-canonical chunks")
    void validatesCanonicalChunkEncodingAndDecoding() {
        ArtifactChunkCodec codec = new ArtifactChunkCodec();
        byte[] sample = "hello-artifact-chunk".getBytes(StandardCharsets.UTF_8);
        String encoded = codec.encode(sample);
        assertThat(codec.decodeCanonicalChunk(encoded)).isEqualTo(sample);

        assertThatThrownBy(() -> codec.decodeCanonicalChunk(""))
            .isInstanceOf(RequestRefusedException.class)
            .satisfies(ex -> assertThat(((RequestRefusedException) ex).code()).isEqualTo(ArtifactErrorCode.ARTIFACT_INVALID_CHUNK));

        assertThatThrownBy(() -> codec.decodeCanonicalChunk("not!valid!base64!"))
            .isInstanceOf(RequestRefusedException.class)
            .satisfies(ex -> assertThat(((RequestRefusedException) ex).code()).isEqualTo(ArtifactErrorCode.ARTIFACT_INVALID_CHUNK));

        byte[] oversized = new byte[ChunkDigest.MAX_CHUNK_BYTES + 1];
        String oversizedB64 = Base64.getEncoder().encodeToString(oversized);
        assertThatThrownBy(() -> codec.decodeCanonicalChunk(oversizedB64))
            .isInstanceOf(RequestRefusedException.class)
            .satisfies(ex -> assertThat(((RequestRefusedException) ex).code()).isEqualTo(ArtifactErrorCode.ARTIFACT_INVALID_CHUNK));

        // Non-canonical trailing padding bits ("AB==" decodes to 1 byte 0x00, canonical is "AA==")
        assertThatThrownBy(() -> codec.decodeCanonicalChunk("AB=="))
            .isInstanceOf(RequestRefusedException.class)
            .satisfies(ex -> assertThat(((RequestRefusedException) ex).code()).isEqualTo(ArtifactErrorCode.ARTIFACT_INVALID_CHUNK));

        // Pre-check rejects Base64 strings exceeding MAX_BASE64_LENGTH or with non-multiple-of-4 length
        String hugeB64 = "A".repeat(ArtifactChunkCodec.MAX_BASE64_LENGTH + 4);
        assertThatThrownBy(() -> codec.decodeCanonicalChunk(hugeB64))
            .isInstanceOf(RequestRefusedException.class)
            .satisfies(ex -> assertThat(((RequestRefusedException) ex).code()).isEqualTo(ArtifactErrorCode.ARTIFACT_INVALID_CHUNK));

        assertThatThrownBy(() -> codec.decodeCanonicalChunk("AAA"))
            .isInstanceOf(RequestRefusedException.class)
            .satisfies(ex -> assertThat(((RequestRefusedException) ex).code()).isEqualTo(ArtifactErrorCode.ARTIFACT_INVALID_CHUNK));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3845")
    @Test
    @DisplayName("McpToolCatalog loads all tool specs, substitutes runtime card URI, and fails cleanly on missing resources")
    void loadsCatalogToolsAndFailsOnMissingTool() {
        JsonMapper mapper = JsonMapper.builder().build();
        McpJsonMapper mcpJson = new JacksonMcpJsonMapper(mapper);
        CardResource card = new CardResource();
        McpToolCatalog catalog = new McpToolCatalog(mapper, card, new SourceOffer("https://github.com/jaeseongs95/Opermand"));

        assertThat(catalog.serverName()).isNotBlank();
        assertThat(catalog.instructions()).contains("https://github.com/jaeseongs95/Opermand");

        List<String> tools = List.of(
            "targets", "submit", "observe", "cancel", "files",
            "artifact-begin", "artifact-chunk", "artifact-status", "artifact-finish", "artifact-read",
            "desktop-open", "desktop-status", "desktop-observe", "desktop-input", "desktop-close",
            "show-approval", "show-file-transfer", "show-ui-probe",
            "ui-decide-request", "ui-upload-begin", "ui-upload-chunk", "ui-upload-finish",
            "ui-download-link", "ui-read-command-output"
        );
        for (String name : tools) {
            McpSchema.Tool spec = catalog.toolSpec(name, mcpJson);
            assertThat(spec.name()).isEqualTo(name);
            if (spec.meta() != null) {
                assertThat(spec.meta().toString()).doesNotContain(McpToolCatalog.CARD_URI_PLACEHOLDER);
            }
        }

        assertThatThrownBy(() -> catalog.toolSpec("does-not-exist", mcpJson))
            .isInstanceOf(UncheckedIOException.class);
    }
}
