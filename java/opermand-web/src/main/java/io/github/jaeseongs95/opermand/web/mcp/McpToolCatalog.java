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
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.web.presentation.SourceOffer;

/**
 * Loads the product MCP server metadata ({@code mcp/server.json}) and 24 tool definitions ({@code mcp/tools/*.json}),
 * substituting {@code {sourceUrl}} in {@code instructions} and the runtime card resource URI in tool {@code _meta}.
 */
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

    private Map<String, Object> replaceCardUri(Map<?, ?> raw) {
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            String key = String.valueOf(entry.getKey());
            Object val = entry.getValue();
            switch (val) {
                case String s when CARD_URI_PLACEHOLDER.equals(s) -> copy.put(key, cardResource.uri());
                case Map<?, ?> nested -> copy.put(key, replaceCardUri(nested));
                case List<?> list -> copy.put(key, list.stream().map(item -> CARD_URI_PLACEHOLDER.equals(item) ? cardResource.uri() : item).toList());
                default -> copy.put(key, val);
            }
        }
        return Map.copyOf(copy);
    }

    private JsonNode readJson(String classpathLocation) {
        try {
            byte[] bytes = new ClassPathResource(classpathLocation).getContentAsByteArray();
            String raw = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(bytes))
                .toString();
            return jsonMapper.readTree(raw);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to read MCP resource " + classpathLocation, ex);
        }
    }
}
