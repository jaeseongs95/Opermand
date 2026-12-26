package io.github.jaeseongs95.opermand.web.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.regex.Pattern;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.web.presentation.SourceOffer;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * verifies the 24 product MCP tool definitions against {@code contract/mcp/tools/*.json}
 * (names, descriptions, {@code inputSchema}, {@code outputSchema}, {@code annotations}, {@code _meta}).
 */
@VeridgerKind("INT")
class McpToolListContractTest {

    private static final List<String> ALL_TOOLS = List.of(
        "targets", "submit", "observe", "cancel", "files",
        "artifact-begin", "artifact-chunk", "artifact-status", "artifact-finish", "artifact-read",
        "desktop-open", "desktop-status", "desktop-observe", "desktop-input", "desktop-close",
        "show-approval", "show-file-transfer", "show-ui-probe",
        "ui-decide-request", "ui-upload-begin", "ui-upload-chunk", "ui-upload-finish", "ui-download-link", "ui-read-command-output"
    );

    private static final List<String> PUBLIC_TOOLS = ALL_TOOLS.subList(0, 15);
    private static final Pattern CARD_URI_PATTERN = Pattern.compile("^ui://opermand/card-[a-f0-9]{64}\\.html$");

    private final JsonMapper json = JsonMapper.builder().build();
    private final McpJsonMapper mcpJson = new JacksonMcpJsonMapper(json);

    @VeridgerCase("SSH_PORTAL-TC-INT-0410")
    @Test
    @DisplayName("all 24 product tool specs match the contract baseline descriptions, schemas, annotations, and _meta")
    void allTwentyFourToolsMatchBaseline() {
        CardResource card = new CardResource();
        McpToolCatalog catalog = new McpToolCatalog(json, card, SourceOffer.resolve("", "3.0.0"));

        assertThat(ALL_TOOLS).hasSize(24);
        assertThat(card.uri()).matches(CARD_URI_PATTERN);

        for (String name : ALL_TOOLS) {
            JsonNode baseline = read("contract/mcp/tools/" + name + ".json");
            McpSchema.Tool built = catalog.toolSpec(name, mcpJson);

            assertThat(built.name()).isEqualTo(baseline.path("name").asString());
            assertThat(built.description()).isEqualTo(baseline.path("description").asString());
            String builtWireJson = json.writeValueAsString(built);
            assertThat(builtWireJson)
                .as("%s MCP wire tool spec must never leak internal descriptionSha256 metadata", name)
                .doesNotContain("descriptionSha256");
            String recordedSha = baseline.path("descriptionSha256").asString("");
            if (!recordedSha.isEmpty()) {
                assertThat(builtWireJson)
                    .as("%s MCP wire tool spec must never leak descriptionSha256 value", name)
                    .doesNotContain(recordedSha);
            }
            JsonNode builtInput = json.valueToTree(built.inputSchema());
            assertThat(builtInput).as("%s inputSchema", name).isEqualTo(baseline.path("inputSchema"));

            if (baseline.has("outputSchema")) {
                JsonNode builtOutput = json.valueToTree(built.outputSchema());
                assertThat(builtOutput).as("%s outputSchema", name).isEqualTo(baseline.path("outputSchema"));
            }
            if (baseline.has("annotations")) {
                JsonNode ann = baseline.path("annotations");
                if (ann.has("readOnlyHint")) {
                    assertThat(built.annotations().readOnlyHint()).as("%s readOnlyHint", name).isEqualTo(ann.path("readOnlyHint").asBoolean());
                }
                if (ann.has("destructiveHint")) {
                    assertThat(built.annotations().destructiveHint()).as("%s destructiveHint", name).isEqualTo(ann.path("destructiveHint").asBoolean());
                }
                if (ann.has("idempotentHint")) {
                    assertThat(built.annotations().idempotentHint()).as("%s idempotentHint", name).isEqualTo(ann.path("idempotentHint").asBoolean());
                }
            }
            if (baseline.has("_meta")) {
                JsonNode builtMeta = json.valueToTree(built.meta());
                JsonNode baseMeta = baseline.path("_meta");
                assertThat(builtMeta.path("ui").path("visibility")).isEqualTo(baseMeta.path("ui").path("visibility"));
                if (baseMeta.path("ui").has("resourceUri")) {
                    assertThat(builtMeta.path("ui").path("resourceUri").asString()).isEqualTo(card.uri());
                }
            }
        }

        for (String name : PUBLIC_TOOLS) {
            JsonNode tool = read("contract/mcp/tools/" + name + ".json");
            assertThat(tool.path("outputSchema").path("properties").path("contractVersion").path("const").asString())
                .as("%s contractVersion", name)
                .isEqualTo("3.0");
        }

        JsonNode filesInput = read("contract/mcp/tools/files.json").path("inputSchema");
        assertThat(filesInput.path("required").toString()).isEqualTo("[\"action\",\"uuid\",\"operationKey\"]");
        JsonNode desktopOpenInput = read("contract/mcp/tools/desktop-open.json").path("inputSchema");
        assertThat(desktopOpenInput.path("required").toString()).isEqualTo("[\"target\",\"expectedTargetRevision\",\"operationKey\"]");
        assertThat(desktopOpenInput.path("properties").has("requestKey")).isFalse();
        JsonNode submitBaseline = read("contract/mcp/tools/submit.json");
        assertThat(submitBaseline.path("description").asString()).contains("sudo inside command");
        assertThat(submitBaseline.path("inputSchema").path("required").toString())
            .isEqualTo("[\"kind\",\"operationKey\",\"expectedTargetRevision\"]");
        assertThat(submitBaseline.path("inputSchema").path("properties").path("elevate").path("description").asString())
            .contains("kind=source or kind=download");
        assertThat(filesInput.path("properties").path("overwrite").path("default").asBoolean()).isTrue();
        assertThat(filesInput.path("properties").path("elevate").path("default").asBoolean()).isFalse();

        for (String name : ALL_TOOLS) {
            String raw = read("contract/mcp/tools/" + name + ".json").toString();
            assertThat(raw).as("%s must not reference legacy portal-files CLI", name).doesNotContain("portal-files");
            assertThat(raw).as("%s must use standard $ anchor instead of lookahead", name).doesNotContain("(?![\\\\s\\\\S])");
        }
    }

    private JsonNode read(String resource) {
        try (InputStream in = McpToolListContractTest.class.getClassLoader().getResourceAsStream(resource)) {
            assertThat(in).as("%s on classpath", resource).isNotNull();
            return json.readTree(in);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }
}
