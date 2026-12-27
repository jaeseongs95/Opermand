package io.github.jaeseongs95.opermand.web.mcp;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.modelcontextprotocol.server.McpServerFeatures.SyncResourceSpecification;
import io.modelcontextprotocol.spec.McpSchema;

/**
 * MCP Apps card resource ({@code ui://opermand/card-<sha256>.html}, {@code text/html;profile=mcp-app})
 * serving the interactive approval/file-transfer card HTML with CSP metadata from {@code server.json}.
 */
public class CardResource {

    public static final String CARD_MIME_TYPE = "text/html;profile=mcp-app";
    public static final String CARD_NAME = "SSH approval card";
    public static final Map<String, Object> CARD_META = Map.of(
        "ui", Map.of(
            "csp", Map.of("connectDomains", List.of(), "resourceDomains", List.of()),
            "prefersBorder", true
        )
    );

    private static final String CARD_HTML = loadCardHtml();

    private final String resourceUri;

    public CardResource() {
        this(new Sha256Digester());
    }

    public CardResource(Digester digester) {
        Objects.requireNonNull(digester, "digester");
        this.resourceUri = "ui://opermand/card-" + digester.digestUtf8(CARD_HTML).hex() + ".html";
    }

    private static String loadCardHtml() {
        try (InputStream stream = CardResource.class.getResourceAsStream("/mcp/card.html")) {
            if (stream == null) {
                throw new IllegalStateException("Missing classpath resource /mcp/card.html");
            }
            return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(stream.readAllBytes()))
                .toString();
        } catch (CharacterCodingException ex) {
            throw new IllegalStateException("Invalid UTF-8 in classpath resource /mcp/card.html", ex);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to load /mcp/card.html", ex);
        }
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
        return new SyncResourceSpecification(resource, (_, _) -> McpSchema.ReadResourceResult.builder(
            List.of(McpSchema.TextResourceContents.builder(resourceUri, CARD_HTML)
                .mimeType(CARD_MIME_TYPE)
                .meta(CARD_META)
                .build())
        ).build());
    }
}
