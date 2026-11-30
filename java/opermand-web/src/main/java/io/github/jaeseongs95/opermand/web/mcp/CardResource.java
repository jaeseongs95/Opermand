package io.github.jaeseongs95.opermand.web.mcp;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.modelcontextprotocol.server.McpServerFeatures.SyncResourceSpecification;
import io.modelcontextprotocol.spec.McpSchema;
import org.springframework.beans.factory.annotation.Autowired;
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
        this(new Sha256Digester());
    }

    @Autowired
    public CardResource(Digester digester) {
        Objects.requireNonNull(digester, "digester");
        this.resourceUri = "ui://opermand/card-" + digester.digestUtf8(CARD_HTML).hex() + ".html";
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
}
