package io.github.jaeseongs95.opermand.web.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;

import io.modelcontextprotocol.server.McpServerFeatures.SyncResourceSpecification;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.web.presentation.SourceOffer;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Verifies {@code mcp/server.json} instructions templating with {@link SourceOffer}
 * and the {@link CardResource} MCP Apps URI, MIME type, and CSP {@code _meta}.
 */
@VeridgerKind("INT")
class McpServerInfoTest {

    private final JsonMapper json = JsonMapper.builder().build();

    @VeridgerCase("SSH_PORTAL-TC-INT-0409")
    @Test
    @DisplayName("server instructions substitute {sourceUrl} cleanly and card resource matches baseline CSP _meta")
    void serverInstructionsAndCardResourceMatchBaseline() {
        SourceOffer offer = SourceOffer.resolve("https://example.org/custom-source", "3.0.0");
        CardResource card = new CardResource();
        McpToolCatalog catalog = new McpToolCatalog(json, card, offer);

        JsonNode baselineServer = readServerJson();
        String expectedInstructions = baselineServer.path("instructions").asString()
            .replace("{sourceUrl}", "https://example.org/custom-source");

        assertThat(catalog.serverName()).isEqualTo("Opermand");
        assertThat(catalog.instructions()).startsWith("Contract 3.0. ").endsWith("https://example.org/custom-source");
        assertThat(catalog.instructions()).isEqualTo(expectedInstructions);

        SyncResourceSpecification spec = card.specification();
        assertThat(spec.resource().uri()).matches("^ui://opermand/card-[a-f0-9]{64}\\.html$");
        assertThat(spec.resource().name()).isEqualTo("SSH approval card");
        assertThat(spec.resource().mimeType()).isEqualTo("text/html;profile=mcp-app");

        McpSchema.ReadResourceResult read = spec.readHandler().apply(null, new McpSchema.ReadResourceRequest(card.uri(), java.util.Map.of()));
        assertThat(read.contents()).hasSize(1);
        McpSchema.TextResourceContents contents = (McpSchema.TextResourceContents) read.contents().getFirst();
        assertThat(contents.mimeType()).isEqualTo("text/html;profile=mcp-app");
        JsonNode actualMeta = json.valueToTree(contents.meta());
        assertThat(actualMeta).isEqualTo(baselineServer.path("resources").get(0).path("contents").path("_meta"));
    }

    private JsonNode readServerJson() {
        String resource = "contract/mcp/server.json";
        try (InputStream in = McpServerInfoTest.class.getClassLoader().getResourceAsStream(resource)) {
            assertThat(in).as("%s on classpath", resource).isNotNull();
            return json.readTree(in);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }
}
