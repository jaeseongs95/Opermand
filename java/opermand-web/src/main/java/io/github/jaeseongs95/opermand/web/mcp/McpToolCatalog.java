package io.github.jaeseongs95.opermand.web.mcp;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.spec.McpSchema;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.web.presentation.SourceOffer;

/**
 * Loads the product MCP server metadata ({@code mcp/server.json}) and 24 tool definitions ({@code mcp/tools/*.json}),
 * substituting {@code {sourceUrl}} in {@code instructions} and the runtime card resource URI in tool {@code _meta} (stage 4 design A.4, B-9, S4-CB-01..03).
 */
@Component
public class McpToolCatalog {

    public static final String CARD_URI_PLACEHOLDER = "ui://opermand/card-{sha256 hex of the card HTML}.html";

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private final JsonMapper jsonMapper;
    private final CardResource cardResource;
    private final SourceOffer sourceOffer;
    private final JsonNode serverJson;

    public McpToolCatalog(JsonMapper jsonMapper, CardResource cardResource, SourceOffer sourceOffer) {
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper");
        this.cardResource = Objects.requireNonNull(cardResource, "cardResource");
        this.sourceOffer = Objects.requireNonNull(sourceOffer, "sourceOffer");
        this.serverJson = readJson("mcp/server.json");
    }

    /** Server display name declared in {@code mcp/server.json}. */
    public String serverName() {
        return serverJson.path("serverInfo").path("name").asString();
    }

    /** Renders Contract 3.0 {@code instructions} with {@code {sourceUrl}} substituted by {@link SourceOffer#url()}. */
    public String instructions() {
        return serverJson.path("instructions").asString().replace("{sourceUrl}", sourceOffer.url());
    }

    /** Builds the {@link McpSchema.Tool} metadata straight from {@code mcp/tools/<name>.json}. */
    public McpSchema.Tool toolSpec(String name, McpJsonMapper mcpJson) {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(mcpJson, "mcpJson");
        JsonNode node = readJson("mcp/tools/" + name + ".json");
        McpSchema.Tool.Builder builder = McpSchema.Tool.builder(
            node.path("name").asString(),
            mcpJson,
            jsonMapper.writeValueAsString(node.path("inputSchema"))
        );
        if (node.hasNonNull("description")) {
            builder.description(node.path("description").asString());
        }
        if (node.has("outputSchema") && node.path("outputSchema").isObject()) {
            builder.outputSchema(mcpJson, jsonMapper.writeValueAsString(node.path("outputSchema")));
        }
        if (node.has("annotations") && node.path("annotations").isObject()) {
            JsonNode ann = node.path("annotations");
            builder.annotations(new McpSchema.ToolAnnotations(
                null,
                ann.has("readOnlyHint") ? ann.path("readOnlyHint").asBoolean() : null,
                ann.has("destructiveHint") ? ann.path("destructiveHint").asBoolean() : null,
                ann.has("idempotentHint") ? ann.path("idempotentHint").asBoolean() : null,
                null,
                null
            ));
        }
        if (node.has("_meta") && node.path("_meta").isObject()) {
            Map<String, Object> meta = jsonMapper.convertValue(node.path("_meta"), MAP_TYPE);
            builder.meta(replaceCardUri(meta));
        }
        return builder.build();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> replaceCardUri(Map<String, Object> raw) {
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : raw.entrySet()) {
            Object val = entry.getValue();
            if (val instanceof String s && CARD_URI_PLACEHOLDER.equals(s)) {
                copy.put(entry.getKey(), cardResource.uri());
            } else if (val instanceof Map<?, ?> nested) {
                copy.put(entry.getKey(), replaceCardUri((Map<String, Object>) nested));
            } else if (val instanceof List<?> list) {
                copy.put(entry.getKey(), list.stream().map(item -> CARD_URI_PLACEHOLDER.equals(item) ? cardResource.uri() : item).toList());
            } else {
                copy.put(entry.getKey(), val);
            }
        }
        return Map.copyOf(copy);
    }

    private JsonNode readJson(String classpathLocation) {
        try {
            String raw = new ClassPathResource(classpathLocation).getContentAsString(StandardCharsets.UTF_8);
            return jsonMapper.readTree(raw);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to read MCP resource " + classpathLocation, ex);
        }
    }
}
