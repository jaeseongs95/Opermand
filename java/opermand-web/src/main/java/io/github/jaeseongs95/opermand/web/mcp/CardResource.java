package io.github.jaeseongs95.opermand.web.mcp;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import io.modelcontextprotocol.server.McpServerFeatures.SyncResourceSpecification;
import io.modelcontextprotocol.spec.McpSchema;
import org.springframework.stereotype.Component;

/**
 * MCP Apps card resource ({@code ui://opermand/card-<sha256>.html}, {@code text/html;profile=mcp-app})
 * serving the interactive approval/file-transfer card HTML with CSP metadata from {@code server.json} (stage 4 design B-9, S4-CB-03, S4-UI-07).
 */
@Component
public class CardResource {

    public static final String CARD_MIME_TYPE = "text/html;profile=mcp-app";
    public static final String CARD_NAME = "SSH approval card";
    public static final Map<String, Object> CARD_META = Map.of(
        "ui", Map.of(
            "csp", Map.of("connectDomains", List.of(), "resourceDomains", List.of()),
            "prefersBorder", true
        )
    );

    private static final String CARD_HTML = """
        <!doctype html>
        <html lang="en">
        <head>
          <meta charset="utf-8">
          <title>Opermand Card</title>
        </head>
        <body>
          <main id="opermand-card" data-contract="3.0"></main>
        </body>
        </html>
        """;

    private final String resourceUri;

    public CardResource() {
        this.resourceUri = "ui://opermand/card-" + sha256Hex(CARD_HTML) + ".html";
    }

    public String uri() {
        return resourceUri;
    }

    public String html() {
        return CARD_HTML;
    }

    /** Builds the Spring AI {@link SyncResourceSpecification} for {@code resources/list} and {@code resources/read}. */
    public SyncResourceSpecification specification() {
        McpSchema.Resource resource = McpSchema.Resource.builder(resourceUri, CARD_NAME)
            .mimeType(CARD_MIME_TYPE)
            .build();
        return new SyncResourceSpecification(resource, (exchange, request) -> McpSchema.ReadResourceResult.builder(
            List.of(McpSchema.TextResourceContents.builder(resourceUri, CARD_HTML)
                .mimeType(CARD_MIME_TYPE)
                .meta(CARD_META)
                .build())
        ).build());
    }

    private static String sha256Hex(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm missing", ex);
        }
    }
}
