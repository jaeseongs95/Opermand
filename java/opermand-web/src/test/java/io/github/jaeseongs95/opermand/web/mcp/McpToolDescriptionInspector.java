package io.github.jaeseongs95.opermand.web.mcp;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.web.mcp.McpToolFingerprintCalculator.ToolContractDetails;
import io.github.jaeseongs95.opermand.web.mcp.McpToolFingerprintCalculator.ToolFingerprint;

/**
 * Single-tool MCP description review inspector.
 *
 * <p>Inspects exactly one tool at a time so reviewers and agents compare the current
 * {@code mcp/tools/<name>.json} description, input schema parameters, source files, and recursive
 * response DTO contract tree side-by-side before updating {@code descriptionSha256}. Bulk dump of
 * all tools is intentionally unsupported.
 */
public final class McpToolDescriptionInspector {

    private static final Path DEFAULT_MAIN_JAVA = Path.of("src", "main", "java");
    private static final Path DEFAULT_MAIN_RESOURCES = Path.of("src", "main", "resources");

    private final McpToolFingerprintCalculator calculator;
    private final Map<String, McpTool> toolsByName;

    McpToolDescriptionInspector(McpToolFingerprintCalculator calculator, List<McpTool> tools) {
        this.calculator = Objects.requireNonNull(calculator, "calculator");
        Map<String, McpTool> indexed = new LinkedHashMap<>();
        for (McpTool tool : Objects.requireNonNull(tools, "tools")) {
            indexed.put(tool.toolName(), tool);
        }
        this.toolsByName = Map.copyOf(indexed);
    }

    public static void main(String[] args) {
        String toolName = parseSingleToolArg(args);
        McpToolDescriptionInspector inspector = createDefault();
        System.out.print(inspector.renderReport(toolName));
    }

    static McpToolDescriptionInspector createDefault() {
        JsonMapper mapper = JsonMapper.builder().build();
        McpToolFingerprintCalculator calc = new McpToolFingerprintCalculator(mapper, DEFAULT_MAIN_JAVA, DEFAULT_MAIN_RESOURCES);
        List<McpTool> all = new ArrayList<>(24);
        all.addAll(PublicToolDefinitionsTest.registeredPublicTools());
        all.addAll(UiToolDefinitionsTest.registeredUiTools());
        return new McpToolDescriptionInspector(calc, all);
    }

    static String parseSingleToolArg(String[] args) {
        if (args == null || args.length != 1) {
            throw new IllegalArgumentException(
                "Specify exactly one MCP tool name via -Ptool=<name> (bulk inspection is intentionally unsupported)."
            );
        }
        String raw = args[0] == null ? "" : args[0].trim();
        if (raw.startsWith("--tool=")) {
            raw = raw.substring("--tool=".length()).trim();
        }
        if (raw.isEmpty() || raw.contains(",") || raw.contains("*") || "all".equalsIgnoreCase(raw)) {
            throw new IllegalArgumentException(
                "Invalid tool name '" + args[0] + "'. Inspect exactly one registered tool at a time via -Ptool=<name>."
            );
        }
        return raw;
    }

    String renderReport(String toolName) {
        Objects.requireNonNull(toolName, "toolName");
        McpTool tool = toolsByName.get(toolName);
        if (tool == null) {
            throw new IllegalArgumentException(
                "Unknown MCP tool '" + toolName + "'. Available tools: " + new TreeSet<>(toolsByName.keySet())
            );
        }
        ToolContractDetails details = calculator.inspect(tool);
        ToolFingerprint fp = details.fingerprint();
        JsonNode schema = details.schemaNode();
        String recordedSha = schema.path(McpToolFingerprintCalculator.DESCRIPTION_SHA256_FIELD).asString("");
        boolean matches = fp.combinedSha256().equals(recordedSha);

        StringBuilder sb = new StringBuilder();
        sb.append("=== MCP Tool Description Review Inspector ===\n");
        sb.append("Tool        : ").append(details.toolName()).append('\n');
        sb.append("Visibility  : ").append(schema.path("visibility").asString("unknown")).append('\n');
        sb.append("Class       : ").append(details.className()).append('\n');
        sb.append("Tool JSON   : ").append(details.toolJsonPath().toString().replace('\\', '/')).append('\n');
        sb.append("Contract    : ")
            .append("src/test/resources/contract/mcp/tools/").append(details.toolName()).append(".json\n");
        sb.append("Source Files:\n");
        for (Path src : details.sourceFiles()) {
            sb.append("  - ").append(src.toString().replace('\\', '/')).append('\n');
        }

        sb.append("\n[Current Description]\n");
        sb.append(schema.path("description").asString("")).append('\n');

        sb.append("\n[Input Parameters]\n");
        JsonNode inputSchema = schema.path("inputSchema");
        Set<String> required = new LinkedHashSet<>();
        inputSchema.path("required").forEach(n -> required.add(n.asString()));
        JsonNode props = inputSchema.path("properties");
        if (!props.isObject() || props.isEmpty()) {
            sb.append("  (none)\n");
        } else {
            props.properties().forEach(entry -> {
                String paramName = entry.getKey();
                JsonNode def = entry.getValue();
                sb.append("  - ").append(paramName)
                    .append(" (").append(describeParamType(def))
                    .append(required.contains(paramName) ? ", required" : ", optional");
                if (def.has("default")) {
                    sb.append(", default=").append(def.path("default"));
                }
                if (def.has("enum")) {
                    sb.append(", enum=").append(def.path("enum"));
                }
                sb.append(')');
                if (def.hasNonNull("description")) {
                    sb.append(": ").append(def.path("description").asString());
                }
                sb.append('\n');
            });
        }

        sb.append("\n[Response DTO Contract Tree]\n");
        if (details.dtoDescriptors().isEmpty()) {
            sb.append("  (inline map / custom UI payload — inspect source files above)\n");
        } else {
            for (String desc : details.dtoDescriptors()) {
                sb.append("  - ").append(desc).append('\n');
            }
        }

        sb.append("\n[Description Fingerprint]\n");
        sb.append("Status      : ").append(matches ? "MATCH" : "MISMATCH (review description before updating)").append('\n');
        sb.append("Recorded    : ").append(recordedSha.isEmpty() ? "(missing)" : recordedSha).append('\n');
        sb.append("Computed    : ").append(fp.combinedSha256()).append('\n');
        sb.append("  source    : ").append(fp.sourceSha256()).append('\n');
        sb.append("  schema    : ").append(fp.schemaSha256()).append('\n');
        sb.append("  dto       : ").append(fp.dtoContractSha256()).append('\n');
        sb.append("Placement   : keep \"descriptionSha256\" immediately on the line below \"description\" in both JSON files.\n");
        return sb.toString();
    }

    private static String describeParamType(JsonNode def) {
        if (def.has("type")) {
            return def.path("type").asString();
        }
        if (def.has("const")) {
            return "const=" + def.path("const");
        }
        return "any";
    }
}
