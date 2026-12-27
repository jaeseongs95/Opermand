package io.github.jaeseongs95.opermand.server.web.mcp;

import io.github.jaeseongs95.opermand.web.mcp.CardResource;
import io.github.jaeseongs95.opermand.web.mcp.McpEnvelopeFormatter;
import io.github.jaeseongs95.opermand.web.mcp.McpToolCatalog;
import io.github.jaeseongs95.opermand.web.mcp.PublicToolDefinitions;
import io.github.jaeseongs95.opermand.web.mcp.UiToolDefinitions;

import io.github.jaeseongs95.opermand.web.codec.ArtifactChunkCodec;

import java.util.ArrayList;
import java.util.List;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpServerFeatures.SyncResourceSpecification;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import org.jspecify.annotations.NonNull;
import org.springframework.ai.mcp.server.common.autoconfigure.properties.McpServerProperties;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.capacity.ConfiguredTargets;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseBackend;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseService;
import io.github.jaeseongs95.opermand.app.execution.SourcePlanRegistry;
import io.github.jaeseongs95.opermand.app.file.DirectTransferService;
import io.github.jaeseongs95.opermand.app.file.StagedFileService;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.app.operation.CurrentTargets;
import io.github.jaeseongs95.opermand.app.operation.OperationIntake;
import io.github.jaeseongs95.opermand.app.operation.OperationsService;
import io.github.jaeseongs95.opermand.app.operation.OwnerReconciliation;
import io.github.jaeseongs95.opermand.app.target.TargetPlatformRegistry;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.OperationIdGenerator;
import io.github.jaeseongs95.opermand.web.desktop.DesktopMcpPort;
import io.github.jaeseongs95.opermand.web.presentation.HttpStatusTable;
import io.github.jaeseongs95.opermand.web.presentation.OperationViewPresenter;
import io.github.jaeseongs95.opermand.web.presentation.ResultPresenter;
import io.github.jaeseongs95.opermand.web.security.UiTicketSigner;

/**
 * MCP child web configuration exposing all 24 Contract 3.0 tools (15 public, 3 {@code show-*}, 6 {@code ui-*})
 * and the {@code ui://opermand/card-*.html} MCP Apps resource.
 */
@Configuration(proxyBeanMethods = false)
@Import({
    HttpStatusTable.class,
    ResultPresenter.class,
    OperationViewPresenter.class,
    UiTicketSigner.class,
    McpToolCatalog.class,
    McpEnvelopeFormatter.class,
    ArtifactChunkCodec.class,
    UiToolDefinitions.class
})
public class McpServerAssembly {

    @Bean
    public CardResource cardResource(Digester digester) {
        return new CardResource(digester);
    }

    @Bean
    public PublicToolDefinitions publicToolDefinitions(
        McpToolCatalog catalog,
        McpEnvelopeFormatter formatter,
        OperationViewPresenter presenter,
        ArtifactChunkCodec chunkCodec,
        JsonMapper jsonMapper,
        ConfiguredTargets configuredTargets,
        CurrentTargets currentTargets,
        TargetPlatformRegistry platforms,
        OperationIntake intake,
        OperationsService operations,
        OperationJournal journal,
        OwnerReconciliation reconciliation,
        SourcePlanRegistry sourcePlans,
        StagedFileService stagedFiles,
        DirectTransferService directTransfers,
        DesktopLeaseService desktopLeases,
        OperationIdGenerator operationIds,
        Digester digester,
        ObjectProvider<DesktopLeaseBackend> desktopBackendProvider,
        ObjectProvider<DesktopMcpPort> desktopMcpPortProvider
    ) {
        return new PublicToolDefinitions(
            catalog, formatter, presenter, chunkCodec, jsonMapper, configuredTargets, currentTargets,
            platforms, intake, operations, journal, reconciliation, sourcePlans, stagedFiles,
            directTransfers, desktopLeases, operationIds, digester, desktopBackendProvider, desktopMcpPortProvider
        );
    }

    @Bean
    public static BeanPostProcessor mcpServerPropertiesCustomizer(ObjectProvider<McpToolCatalog> catalogProvider) {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(@NonNull Object bean, @NonNull String beanName) {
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
    public static BeanPostProcessor mcpServerJsonMapperCustomizer() {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(@NonNull Object bean, @NonNull String beanName) {
                if (bean instanceof JsonMapper mapper && "mcpServerJsonMapper".equals(beanName)) {
                    return mapper.rebuild()
                        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                        .build();
                }
                return bean;
            }
        };
    }

    @Bean
    public List<SyncToolSpecification> mcpTools(
        @Qualifier("mcpServerJsonMapper") JsonMapper jsonMapper,
        PublicToolDefinitions publicTools,
        UiToolDefinitions uiTools
    ) {
        JsonMapper strictMapper = jsonMapper.rebuild()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();
        McpJsonMapper mcpJson = new JacksonMcpJsonMapper(strictMapper);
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
