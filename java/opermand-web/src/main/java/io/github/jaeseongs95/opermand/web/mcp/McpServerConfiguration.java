package io.github.jaeseongs95.opermand.web.mcp;

import java.util.ArrayList;
import java.util.List;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpServerFeatures.SyncResourceSpecification;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import org.springframework.ai.mcp.server.common.autoconfigure.properties.McpServerProperties;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.web.presentation.HttpStatusTable;
import io.github.jaeseongs95.opermand.web.presentation.OperationViewPresenter;
import io.github.jaeseongs95.opermand.web.presentation.ResultPresenter;
import io.github.jaeseongs95.opermand.web.security.UiTicketSigner;

/**
 * MCP child web configuration exposing all 24 Contract 3.0 tools (15 public, 3 {@code show-*}, 6 {@code ui-*})
 * and the {@code ui://opermand/card-*.html} MCP Apps resource (stage 4 design A.4, S4-CB-01..03, S4-MC-01).
 */
@Configuration(proxyBeanMethods = false)
@Import({
    HttpStatusTable.class,
    ResultPresenter.class,
    OperationViewPresenter.class,
    UiTicketSigner.class,
    CardResource.class,
    McpToolCatalog.class,
    McpEnvelopeFormatter.class,
    ArtifactChunkCodec.class,
    PublicToolDefinitions.class,
    UiToolDefinitions.class
})
public class McpServerConfiguration {

    @Bean
    public static BeanPostProcessor mcpServerPropertiesCustomizer(ObjectProvider<McpToolCatalog> catalogProvider) {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                if (bean instanceof McpServerProperties props) {
                    McpToolCatalog catalog = catalogProvider.getObject();
                    props.setName(catalog.serverName());
                    props.setInstructions(catalog.instructions());
                }
                return bean;
            }
        };
    }

    @Bean
    public List<SyncToolSpecification> mcpTools(
        JsonMapper jsonMapper,
        PublicToolDefinitions publicTools,
        UiToolDefinitions uiTools
    ) {
        McpJsonMapper mcpJson = new JacksonMcpJsonMapper(jsonMapper);
        List<SyncToolSpecification> all = new ArrayList<>(24);
        all.addAll(publicTools.specifications(mcpJson));
        all.addAll(uiTools.specifications(mcpJson));
        return List.copyOf(all);
    }

    @Bean
    public List<SyncResourceSpecification> mcpResources(CardResource cardResource) {
        return List.of(cardResource.specification());
    }
}
