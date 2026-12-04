package io.github.jaeseongs95.opermand.web.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import io.github.jaeseongs95.opermand.web.mcp.McpToolFingerprintCalculator.ToolFingerprint;

/**
 * Per-tool SHA-256 implementation and contract review gate for all 24 Opermand MCP tools.
 *
 * <p>Prevents release-time bulk version bumps by verifying each {@link McpTool} implementation's
 * source code, wire schema structure, and recursive response DTO contract tree independently.
 * When any single tool's behavior, schema, or downstream response DTO changes, only that tool fails
 * at PR/commit time so its {@code mcp/tools/<name>.json} description is explicitly reviewed.
 */
class McpToolFingerprintGateTest {

    private static final String BASELINE_RESOURCE = "contract/mcp/tool-fingerprints.json";
    private static final Path MODULE_MAIN_JAVA = Path.of("src", "main", "java");
    private static final Path MODULE_MAIN_MCP_TOOLS = Path.of("src", "main", "resources", "mcp", "tools");
    private static final Path TOOL_IMPL_DIR = MODULE_MAIN_JAVA.resolve(
        Path.of("io", "github", "jaeseongs95", "opermand", "web", "mcp", "tool")
    );

    private final JsonMapper json = JsonMapper.builder().build();
    private final McpToolFingerprintCalculator calculator = new McpToolFingerprintCalculator(json, MODULE_MAIN_JAVA);

    @Test
    @DisplayName("all 24 MCP tools have dedicated McpTool classes matching mcp/tools/*.json 1:1")
    void allToolsHaveDedicatedMcpToolImplementationsMatchingCatalog() throws IOException {
        List<McpTool> registered = allRegisteredTools();
        assertThat(registered).hasSize(24);

        Set<String> registeredNames = registered.stream()
            .map(McpTool::toolName)
            .collect(Collectors.toCollection(TreeSet::new));
        assertThat(registeredNames).hasSize(24);

        Set<Class<?>> distinctClasses = registered.stream()
            .map(Object::getClass)
            .collect(Collectors.toSet());
        assertThat(distinctClasses)
            .as("each MCP tool must be implemented in its own distinct McpTool class")
            .hasSize(24);

        Set<String> schemaToolNames;
        try (Stream<Path> files = Files.list(MODULE_MAIN_MCP_TOOLS)) {
            schemaToolNames = files
                .filter(Files::isRegularFile)
                .map(p -> p.getFileName().toString())
                .filter(name -> name.endsWith(".json"))
                .map(name -> name.substring(0, name.length() - ".json".length()))
                .collect(Collectors.toCollection(TreeSet::new));
        }
        assertThat(registeredNames)
            .as("registered McpTool names must match src/main/resources/mcp/tools/*.json 1:1")
            .isEqualTo(schemaToolNames);

        Set<String> toolClassFiles;
        try (Stream<Path> files = Files.list(TOOL_IMPL_DIR)) {
            toolClassFiles = files
                .filter(Files::isRegularFile)
                .map(p -> p.getFileName().toString())
                .filter(name -> name.endsWith("McpTool.java"))
                .map(name -> name.substring(0, name.length() - ".java".length()))
                .collect(Collectors.toCollection(TreeSet::new));
        }
        Set<String> registeredSimpleNames = registered.stream()
            .map(t -> t.getClass().getSimpleName())
            .collect(Collectors.toCollection(TreeSet::new));
        assertThat(registeredSimpleNames)
            .as("registered *McpTool classes must match src/main/java/.../web/mcp/tool/*McpTool.java 1:1")
            .isEqualTo(toolClassFiles);
    }

    @Test
    @DisplayName("every MCP tool matches its reviewed SHA-256 implementation/schema/DTO contract fingerprint")
    void allTwentyFourToolsMatchReviewedSha256Fingerprints() {
        List<McpTool> registered = allRegisteredTools();
        Map<String, ToolFingerprint> computed = new LinkedHashMap<>();
        for (McpTool tool : registered) {
            computed.put(tool.toolName(), calculator.compute(tool));
        }

        // Every tool must produce a distinct combined SHA-256 so global search-and-replace is impossible.
        Set<String> distinctHashes = computed.values().stream()
            .map(ToolFingerprint::combinedSha256)
            .collect(Collectors.toSet());
        assertThat(distinctHashes).hasSize(24);

        JsonNode baseline = readBaseline();
        JsonNode baselineTools = baseline.path("tools");
        assertThat(baselineTools.isObject()).isTrue();

        List<String> mismatches = new ArrayList<>();
        Set<String> baselineNames = new TreeSet<>();
        baselineTools.propertyNames().forEach(baselineNames::add);
        for (String staleName : baselineNames) {
            if (!computed.containsKey(staleName)) {
                mismatches.add("Tool '" + staleName + "' is STALE in " + BASELINE_RESOURCE + " (no longer registered).");
            }
        }

        for (Map.Entry<String, ToolFingerprint> entry : computed.entrySet()) {
            String name = entry.getKey();
            ToolFingerprint actual = entry.getValue();
            if (!baselineTools.has(name)) {
                mismatches.add(
                    "Tool '" + name + "' is MISSING from " + BASELINE_RESOURCE + ":\n"
                        + "  actual entry = " + json.writeValueAsString(actual.toOrderedMap())
                );
                continue;
            }
            JsonNode expected = baselineTools.path(name);
            List<String> changedAxes = new ArrayList<>();
            if (!actual.className().equals(expected.path("className").asString())) {
                changedAxes.add("className");
            }
            if (!actual.sourceSha256().equals(expected.path("sourceSha256").asString())) {
                changedAxes.add("sourceSha256");
            }
            if (!actual.schemaSha256().equals(expected.path("schemaSha256").asString())) {
                changedAxes.add("schemaSha256");
            }
            if (!actual.dtoContractSha256().equals(expected.path("dtoContractSha256").asString())) {
                changedAxes.add("dtoContractSha256");
            }
            if (!actual.combinedSha256().equals(expected.path("combinedSha256").asString())) {
                changedAxes.add("combinedSha256");
            }
            if (!changedAxes.isEmpty()) {
                mismatches.add(
                    "Tool '" + name + "' changed [" + String.join(", ", changedAxes) + "]:\n"
                        + "  expected combinedSha256 = " + expected.path("combinedSha256").asString() + "\n"
                        + "  actual   combinedSha256 = " + actual.combinedSha256() + "\n"
                        + "  actual   entry          = " + json.writeValueAsString(actual.toOrderedMap())
                );
            }
        }

        assertThat(mismatches)
            .withFailMessage(
                "MCP tool implementation/contract SHA-256 mismatch detected!\n"
                    + "Review and update mcp/tools/<name>.json (and contract/mcp/tools/<name>.json) descriptions "
                    + "for ONLY the changed tool(s) below, then update their entry in "
                    + "src/test/resources/%s:\n\n%s",
                BASELINE_RESOURCE,
                String.join("\n\n", mismatches)
            )
            .isEmpty();
    }

    @Test
    @DisplayName("fingerprint detects tool source edits while isolating unchanged axes")
    void sourceChangeMutatesOnlySourceAndCombinedHash() {
        JsonNode schema = sampleSchema("Initial tool description", "Initial field description");
        ToolFingerprint before = calculator.computeFromParts(
            "sample-tool", "example.SampleMcpTool", "class SampleMcpTool { int v = 1; }\n", schema, List.of(SampleOuterV1.class)
        );
        ToolFingerprint after = calculator.computeFromParts(
            "sample-tool", "example.SampleMcpTool", "class SampleMcpTool { int v = 2; }\n", schema, List.of(SampleOuterV1.class)
        );

        assertThat(after.sourceSha256()).isNotEqualTo(before.sourceSha256());
        assertThat(after.combinedSha256()).isNotEqualTo(before.combinedSha256());
        assertThat(after.schemaSha256()).isEqualTo(before.schemaSha256());
        assertThat(after.dtoContractSha256()).isEqualTo(before.dtoContractSha256());
    }

    @Test
    @DisplayName("fingerprint detects downstream nested DTO field or enum additions without touching tool source")
    void nestedDtoFieldOrEnumChangeMutatesDtoAndCombinedHash() {
        JsonNode schema = sampleSchema("Tool desc", "Field desc");
        String sameSource = "class SampleMcpTool { /* thin adapter unchanged */ }\n";

        ToolFingerprint v1 = calculator.computeFromParts(
            "sample-tool", "example.SampleMcpTool", sameSource, schema, List.of(SampleOuterV1.class)
        );
        ToolFingerprint v2AddedNestedField = calculator.computeFromParts(
            "sample-tool", "example.SampleMcpTool", sameSource, schema, List.of(SampleOuterV2.class)
        );
        ToolFingerprint v3AddedNestedEnum = calculator.computeFromParts(
            "sample-tool", "example.SampleMcpTool", sameSource, schema, List.of(SampleOuterV3.class)
        );

        assertThat(v2AddedNestedField.sourceSha256()).isEqualTo(v1.sourceSha256());
        assertThat(v2AddedNestedField.schemaSha256()).isEqualTo(v1.schemaSha256());
        assertThat(v2AddedNestedField.dtoContractSha256()).isNotEqualTo(v1.dtoContractSha256());
        assertThat(v2AddedNestedField.combinedSha256()).isNotEqualTo(v1.combinedSha256());

        assertThat(v3AddedNestedEnum.dtoContractSha256()).isNotEqualTo(v1.dtoContractSha256());
        assertThat(v3AddedNestedEnum.combinedSha256()).isNotEqualTo(v1.combinedSha256());
    }

    @Test
    @DisplayName("fingerprint detects schema structural edits but ignores pure description prose refinements")
    void schemaStructureMutatesHashWhileDescriptionProseDoesNot() {
        String sameSource = "class SampleMcpTool {}\n";
        JsonNode baseSchema = sampleSchema("Original tool description", "Original target description");
        JsonNode refinedProseSchema = sampleSchema("Clarified tool description", "Clarified target description");

        ObjectNode addedParamSchema = (ObjectNode) sampleSchema("Original tool description", "Original target description");
        ((ObjectNode) addedParamSchema.path("inputSchema").path("properties")).set(
            "extraFlag",
            json.readTree("{\"type\":\"boolean\",\"description\":\"New flag\"}")
        );

        ObjectNode paramNamedDescriptionSchema = (ObjectNode) sampleSchema("Original tool description", "Original target description");
        ((ObjectNode) paramNamedDescriptionSchema.path("inputSchema").path("properties")).set(
            "description",
            json.readTree("{\"type\":\"string\",\"description\":\"A real parameter named description\"}")
        );

        ToolFingerprint base = calculator.computeFromParts("sample-tool", "example.SampleMcpTool", sameSource, baseSchema, List.of());
        ToolFingerprint proseOnly = calculator.computeFromParts("sample-tool", "example.SampleMcpTool", sameSource, refinedProseSchema, List.of());
        ToolFingerprint addedParam = calculator.computeFromParts("sample-tool", "example.SampleMcpTool", sameSource, addedParamSchema, List.of());
        ToolFingerprint descParam = calculator.computeFromParts("sample-tool", "example.SampleMcpTool", sameSource, paramNamedDescriptionSchema, List.of());

        assertThat(proseOnly.schemaSha256()).isEqualTo(base.schemaSha256());
        assertThat(proseOnly.combinedSha256()).isEqualTo(base.combinedSha256());

        assertThat(addedParam.schemaSha256()).isNotEqualTo(base.schemaSha256());
        assertThat(addedParam.combinedSha256()).isNotEqualTo(base.combinedSha256());

        assertThat(descParam.schemaSha256()).isNotEqualTo(base.schemaSha256());
        assertThat(descParam.combinedSha256()).isNotEqualTo(base.combinedSha256());
    }

    private List<McpTool> allRegisteredTools() {
        List<McpTool> all = new ArrayList<>(24);
        all.addAll(PublicToolDefinitionsTest.registeredPublicTools());
        all.addAll(UiToolDefinitionsTest.registeredUiTools());
        return List.copyOf(all);
    }

    private JsonNode readBaseline() {
        try (InputStream in = McpToolFingerprintGateTest.class.getClassLoader().getResourceAsStream(BASELINE_RESOURCE)) {
            assertThat(in).as("%s on test classpath", BASELINE_RESOURCE).isNotNull();
            return json.readTree(in);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private JsonNode sampleSchema(String toolDesc, String targetDesc) {
        return json.readTree("""
            {
              "name": "sample-tool",
              "description": "%s",
              "inputSchema": {
                "type": "object",
                "properties": {
                  "target": {
                    "type": "string",
                    "description": "%s"
                  }
                },
                "required": ["target"]
              }
            }
            """.formatted(toolDesc, targetDesc));
    }

    private record SampleOuterV1(String id, SampleNestedV1 nested, SampleStatusV1 status) {
    }

    private record SampleNestedV1(int total) {
    }

    private enum SampleStatusV1 {
        OPEN, CLOSED;

        public String wire() {
            return name().toLowerCase();
        }
    }

    private record SampleOuterV2(String id, SampleNestedV2 nested, SampleStatusV1 status) {
    }

    private record SampleNestedV2(int total, int newlyAddedField) {
    }

    private record SampleOuterV3(String id, SampleNestedV1 nested, SampleStatusV2 status) {
    }

    private enum SampleStatusV2 {
        OPEN, CLOSED, ARCHIVED;

        public String wire() {
            return name().toLowerCase();
        }
    }
}
