package io.github.jaeseongs95.opermand.web.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import io.github.jaeseongs95.opermand.web.mcp.McpToolFingerprintCalculator.ToolFingerprint;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Per-tool SHA-256 implementation and contract review gate for all 24 Opermand MCP tools.
 *
 * <p>Each {@link McpTool} implementation's source code, declared collaborator sources, wire schema
 * structure, and recursive response DTO contract tree are hashed together and pinned in
 * {@code "descriptionSha256"} immediately below {@code "description"} inside each tool's
 * {@code mcp/tools/<name>.json} (and mirrored in {@code contract/mcp/tools/<name>.json}).
 *
 * <p>On mismatch, the failure message intentionally omits the newly computed SHA-256 hash so
 * reviewers and agents cannot blindly copy-paste a replacement hash without inspecting the tool's
 * description and contract via {@code :opermand-web:inspectMcpToolDescription -Ptool=<name>}.
 */
@VeridgerKind("UNIT")
class McpToolFingerprintGateTest {

    private static final Path MODULE_MAIN_JAVA = Path.of("src", "main", "java");
    private static final Path MODULE_MAIN_RESOURCES = Path.of("src", "main", "resources");
    private static final Path MODULE_MAIN_MCP_TOOLS = MODULE_MAIN_RESOURCES.resolve(Path.of("mcp", "tools"));
    private static final Path MODULE_CONTRACT_MCP_TOOLS = Path.of("src", "test", "resources", "contract", "mcp", "tools");
    private static final Path TOOL_IMPL_DIR = MODULE_MAIN_JAVA.resolve(
        Path.of("io", "github", "jaeseongs95", "opermand", "web", "mcp", "tool")
    );
    private static final Pattern SHA256_HEX = Pattern.compile("^[a-f0-9]{64}$");
    private static final Pattern DESCRIPTION_LINE = Pattern.compile("^\\s*\"description\"\\s*:\\s*\".*\",\\s*$");
    private static final Pattern DESCRIPTION_SHA_LINE = Pattern.compile("^\\s*\"descriptionSha256\"\\s*:\\s*\"[a-f0-9]{64}\",\\s*$");

    private final JsonMapper json = JsonMapper.builder().build();
    private final McpToolFingerprintCalculator calculator = new McpToolFingerprintCalculator(
        json, MODULE_MAIN_JAVA, MODULE_MAIN_RESOURCES
    );

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3848")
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

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3849")
    @Test
    @DisplayName("every MCP tool pins descriptionSha256 immediately below description and matches its implementation/schema/DTO fingerprint")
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

        List<MismatchRecord> mismatches = new ArrayList<>();
        for (Map.Entry<String, ToolFingerprint> entry : computed.entrySet()) {
            String name = entry.getKey();
            ToolFingerprint actual = entry.getValue();
            Path mainFile = MODULE_MAIN_MCP_TOOLS.resolve(name + ".json");
            Path contractFile = MODULE_CONTRACT_MCP_TOOLS.resolve(name + ".json");

            String mainRaw = readUtf8(mainFile);
            String contractRaw = readUtf8(contractFile);
            assertThat(hasDescriptionShaImmediatelyBelowDescription(mainRaw))
                .as("%s must place \"descriptionSha256\" immediately on the line below \"description\"", mainFile)
                .isTrue();
            assertThat(hasDescriptionShaImmediatelyBelowDescription(contractRaw))
                .as("%s must place \"descriptionSha256\" immediately on the line below \"description\"", contractFile)
                .isTrue();

            String mainRecorded = json.readTree(mainRaw).path(McpToolFingerprintCalculator.DESCRIPTION_SHA256_FIELD).asString("");
            String contractRecorded = json.readTree(contractRaw).path(McpToolFingerprintCalculator.DESCRIPTION_SHA256_FIELD).asString("");

            if (!SHA256_HEX.matcher(mainRecorded).matches()
                || !mainRecorded.equals(contractRecorded)
                || !actual.combinedSha256().equals(mainRecorded)) {
                String reason = !SHA256_HEX.matcher(mainRecorded).matches()
                    ? "missing or malformed descriptionSha256"
                    : (!mainRecorded.equals(contractRecorded)
                        ? "main and contract descriptionSha256 differ"
                        : "implementation/schema/DTO contract changed");
                mismatches.add(new MismatchRecord(name, actual.className(), reason));
            }
        }

        if (!mismatches.isEmpty()) {
            throw new AssertionError(formatMismatchFailureMessage(mismatches));
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3850")
    @Test
    @DisplayName("mismatch failure message intentionally omits newly computed SHA-256 hashes to prevent blind copy-paste")
    void mismatchFailureMessageNeverLeaksComputedHashes() {
        JsonNode schema = sampleSchema("Tool desc", "Field desc");
        ToolFingerprint actual = calculator.computeFromParts(
            "submit", "io.github.jaeseongs95.opermand.web.mcp.tool.SubmitMcpTool", "class SubmitMcpTool {}\n", schema, List.of(SampleOuterV1.class)
        );
        String message = formatMismatchFailureMessage(List.of(
            new MismatchRecord("submit", actual.className(), "implementation/schema/DTO contract changed")
        ));

        assertThat(message)
            .contains("submit")
            .contains("SubmitMcpTool")
            .contains("mcp/tools/submit.json")
            .contains("contract/mcp/tools/submit.json")
            .contains("inspectMcpToolDescription -Ptool=submit");
        assertThat(message)
            .doesNotContain(actual.combinedSha256())
            .doesNotContain(actual.sourceSha256())
            .doesNotContain(actual.schemaSha256())
            .doesNotContain(actual.dtoContractSha256());
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3851")
    @Test
    @DisplayName("descriptionSha256 placement check rejects detached or misplaced fingerprint lines")
    void descriptionSha256MustImmediatelyFollowDescriptionLine() {
        String valid = """
            {
              "name": "sample",
              "description": "Sample tool description.",
              "descriptionSha256": "%s",
              "inputSchema": {}
            }
            """.formatted("a".repeat(64));
        String misplacedAtBottom = """
            {
              "name": "sample",
              "description": "Sample tool description.",
              "inputSchema": {},
              "descriptionSha256": "%s"
            }
            """.formatted("a".repeat(64));
        String missing = """
            {
              "name": "sample",
              "description": "Sample tool description.",
              "inputSchema": {}
            }
            """;

        assertThat(hasDescriptionShaImmediatelyBelowDescription(valid)).isTrue();
        assertThat(hasDescriptionShaImmediatelyBelowDescription(misplacedAtBottom)).isFalse();
        assertThat(hasDescriptionShaImmediatelyBelowDescription(missing)).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3852")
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

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3853")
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

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3854")
    @Test
    @DisplayName("fingerprint detects schema structural edits while ignoring description prose and recorded descriptionSha256")
    void schemaStructureMutatesHashWhileDescriptionProseAndRecordedHashDoNot() {
        String sameSource = "class SampleMcpTool {}\n";
        JsonNode baseSchema = sampleSchema("Original tool description", "Original target description");
        JsonNode refinedProseSchema = sampleSchema("Clarified tool description", "Clarified target description");

        ObjectNode updatedRecordedHash = (ObjectNode) sampleSchema("Original tool description", "Original target description");
        updatedRecordedHash.put("descriptionSha256", "f".repeat(64));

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
        ToolFingerprint recordedHashOnly = calculator.computeFromParts("sample-tool", "example.SampleMcpTool", sameSource, updatedRecordedHash, List.of());
        ToolFingerprint addedParam = calculator.computeFromParts("sample-tool", "example.SampleMcpTool", sameSource, addedParamSchema, List.of());
        ToolFingerprint descParam = calculator.computeFromParts("sample-tool", "example.SampleMcpTool", sameSource, paramNamedDescriptionSchema, List.of());

        assertThat(proseOnly.schemaSha256()).isEqualTo(base.schemaSha256());
        assertThat(proseOnly.combinedSha256()).isEqualTo(base.combinedSha256());

        assertThat(recordedHashOnly.schemaSha256()).isEqualTo(base.schemaSha256());
        assertThat(recordedHashOnly.combinedSha256()).isEqualTo(base.combinedSha256());

        assertThat(addedParam.schemaSha256()).isNotEqualTo(base.schemaSha256());
        assertThat(addedParam.combinedSha256()).isNotEqualTo(base.combinedSha256());

        assertThat(descParam.schemaSha256()).isNotEqualTo(base.schemaSha256());
        assertThat(descParam.combinedSha256()).isNotEqualTo(base.combinedSha256());
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3855")
    @Test
    @DisplayName("single-tool description inspector renders full review report and rejects bulk or unknown tool arguments")
    void inspectorRendersSingleToolContractAndRejectsBulkArgs() {
        McpToolDescriptionInspector inspector = new McpToolDescriptionInspector(calculator, allRegisteredTools());
        String report = inspector.renderReport("submit");

        assertThat(report)
            .contains("Tool        : submit")
            .contains("SubmitMcpTool")
            .contains("[Current Description]")
            .contains("[Input Parameters]")
            .contains("operationKey")
            .contains("[Response DTO Contract Tree]")
            .contains("OperationData")
            .contains("Status      : MATCH");

        assertThatThrownBy(() -> McpToolDescriptionInspector.parseSingleToolArg(new String[0]))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> McpToolDescriptionInspector.parseSingleToolArg(new String[] {"submit", "observe"}))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> McpToolDescriptionInspector.parseSingleToolArg(new String[] {"--tool=all"}))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> McpToolDescriptionInspector.parseSingleToolArg(new String[] {"--tool=submit,observe"}))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> inspector.renderReport("nonexistent-tool"))
            .isInstanceOf(IllegalArgumentException.class);
    }

    static boolean hasDescriptionShaImmediatelyBelowDescription(String rawJson) {
        String[] lines = rawJson.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        for (int i = 0; i + 1 < lines.length; i++) {
            if (DESCRIPTION_LINE.matcher(lines[i]).matches()) {
                return DESCRIPTION_SHA_LINE.matcher(lines[i + 1]).matches();
            }
        }
        return false;
    }

    static String formatMismatchFailureMessage(List<MismatchRecord> mismatches) {
        StringBuilder sb = new StringBuilder();
        sb.append("MCP tool description review required (SHA-256 mismatch detected).\n");
        sb.append("Computed hashes are intentionally omitted from test failure output.\n");
        sb.append("For each changed tool below, inspect its current description and contract one tool at a time,\n");
        sb.append("update description/schema prose if needed, and then update \"descriptionSha256\" immediately\n");
        sb.append("below \"description\" in both main and contract JSON files:\n\n");
        for (MismatchRecord mismatch : mismatches) {
            sb.append("- Tool    : ").append(mismatch.toolName()).append('\n');
            sb.append("  Class   : ").append(mismatch.className()).append('\n');
            sb.append("  Reason  : ").append(mismatch.reason()).append('\n');
            sb.append("  Review  : opermand-web/src/main/resources/mcp/tools/").append(mismatch.toolName()).append(".json\n");
            sb.append("            opermand-web/src/test/resources/contract/mcp/tools/").append(mismatch.toolName()).append(".json\n");
            sb.append("  Inspect : ./gradlew :opermand-web:inspectMcpToolDescription -Ptool=").append(mismatch.toolName()).append('\n');
        }
        return sb.toString();
    }

    record MismatchRecord(String toolName, String className, String reason) {
    }

    private List<McpTool> allRegisteredTools() {
        List<McpTool> all = new ArrayList<>(24);
        all.addAll(PublicToolDefinitionsTest.registeredPublicTools());
        all.addAll(UiToolDefinitionsTest.registeredUiTools());
        return List.copyOf(all);
    }

    private String readUtf8(Path path) {
        try {
            assertThat(Files.isRegularFile(path)).as("expected MCP tool JSON file %s", path).isTrue();
            return Files.readString(path, StandardCharsets.UTF_8);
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
