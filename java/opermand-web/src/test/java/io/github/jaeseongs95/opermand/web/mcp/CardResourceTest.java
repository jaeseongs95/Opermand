package io.github.jaeseongs95.opermand.web.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UI")
class CardResourceTest {

    @VeridgerCase("SSH_PORTAL-TC-UI-0139")
    @Test
    @DisplayName("CardResource uses injected Digester for resource URI and serves card HTML")
    void cardResourceUsesDigesterAndBuildsSpecification() {
        Sha256Digester digester = new Sha256Digester();
        CardResource defaultCard = new CardResource();
        CardResource injectedCard = new CardResource(digester);

        assertThat(defaultCard.uri()).isEqualTo(injectedCard.uri());
        assertThat(defaultCard.uri()).startsWith("ui://opermand/card-").endsWith(".html");
        String html = defaultCard.html();
        assertThat(html).contains("data-contract=\"3.0\"");
        assertThat(html).contains("ui-decide-request").contains("ui-upload-begin").contains("ui-read-command-output").contains("ui-download-link");
        assertThat(html).contains("SSH 승인 및 요청 상세").contains("SSH Approval & Request");
        assertThat(html).doesNotContain("http://").doesNotContain("https://");
        assertThat(defaultCard.specification().resource().uri()).isEqualTo(defaultCard.uri());
        assertThat(defaultCard.specification().resource().mimeType()).isEqualTo(CardResource.CARD_MIME_TYPE);

        McpSchema.ReadResourceResult result = defaultCard.specification().readHandler()
            .apply(null, new McpSchema.ReadResourceRequest(defaultCard.uri(), java.util.Map.of()));
        assertThat(result.contents()).hasSize(1);
        assertThatThrownBy(() -> new CardResource(null)).isInstanceOf(NullPointerException.class);
    }
}
