package io.github.jaeseongs95.opermand.web.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class CardResourceTest {

    @Test
    @DisplayName("D-0097: CardResource uses injected Digester for resource URI and serves card HTML")
    void cardResourceUsesDigesterAndBuildsSpecification() {
        Sha256Digester digester = new Sha256Digester();
        CardResource defaultCard = new CardResource();
        CardResource injectedCard = new CardResource(digester);

        assertThat(defaultCard.uri()).isEqualTo(injectedCard.uri());
        assertThat(defaultCard.uri()).startsWith("ui://opermand/card-").endsWith(".html");
        assertThat(defaultCard.html()).contains("data-contract=\"3.0\"");
        assertThat(defaultCard.specification().resource().uri()).isEqualTo(defaultCard.uri());
        assertThat(defaultCard.specification().resource().mimeType()).isEqualTo(CardResource.CARD_MIME_TYPE);

        McpSchema.ReadResourceResult result = defaultCard.specification().readHandler()
            .apply(null, new McpSchema.ReadResourceRequest(defaultCard.uri(), java.util.Map.of()));
        assertThat(result.contents()).hasSize(1);
        assertThatThrownBy(() -> new CardResource(null)).isInstanceOf(NullPointerException.class);
    }
}
