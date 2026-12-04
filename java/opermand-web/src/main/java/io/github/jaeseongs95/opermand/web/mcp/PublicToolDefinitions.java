package io.github.jaeseongs95.opermand.web.mcp;

import java.util.List;
import java.util.Objects;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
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
import io.github.jaeseongs95.opermand.web.mcp.tool.ArtifactBeginMcpTool;
import io.github.jaeseongs95.opermand.web.mcp.tool.ArtifactChunkMcpTool;
import io.github.jaeseongs95.opermand.web.mcp.tool.ArtifactFinishMcpTool;
import io.github.jaeseongs95.opermand.web.mcp.tool.ArtifactReadMcpTool;
import io.github.jaeseongs95.opermand.web.mcp.tool.ArtifactStatusMcpTool;
import io.github.jaeseongs95.opermand.web.mcp.tool.CancelMcpTool;
import io.github.jaeseongs95.opermand.web.mcp.tool.DesktopCloseMcpTool;
import io.github.jaeseongs95.opermand.web.mcp.tool.DesktopInputMcpTool;
import io.github.jaeseongs95.opermand.web.mcp.tool.DesktopLeaseFallback;
import io.github.jaeseongs95.opermand.web.mcp.tool.DesktopObserveMcpTool;
import io.github.jaeseongs95.opermand.web.mcp.tool.DesktopOpenMcpTool;
import io.github.jaeseongs95.opermand.web.mcp.tool.DesktopStatusMcpTool;
import io.github.jaeseongs95.opermand.web.mcp.tool.FilesMcpTool;
import io.github.jaeseongs95.opermand.web.mcp.tool.McpToolSupport;
import io.github.jaeseongs95.opermand.web.mcp.tool.ObserveMcpTool;
import io.github.jaeseongs95.opermand.web.mcp.tool.SubmitMcpTool;
import io.github.jaeseongs95.opermand.web.mcp.tool.TargetsMcpTool;
import io.github.jaeseongs95.opermand.web.presentation.OperationViewPresenter;

/**
 * Assembles and registers the 15 public Contract 3.0 {@link McpTool} implementations
 * ({@code targets}, {@code submit}, {@code observe}, {@code cancel}, {@code files},
 * {@code artifact-*}, {@code desktop-*}).
 */
@Component
public class PublicToolDefinitions {

    private final McpToolCatalog catalog;
    private final List<McpTool> tools;

    public PublicToolDefinitions(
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
        ObjectProvider<DesktopLeaseBackend> desktopBackendProvider
    ) {
        this(
            catalog,
            formatter,
            presenter,
            chunkCodec,
            jsonMapper,
            configuredTargets,
            currentTargets,
            platforms,
            intake,
            operations,
            journal,
            reconciliation,
            sourcePlans,
            stagedFiles,
            directTransfers,
            desktopLeases,
            operationIds,
            digester,
            desktopBackendProvider,
            (DesktopMcpPort) null
        );
    }

    @Autowired
    public PublicToolDefinitions(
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
        this(
            catalog,
            formatter,
            presenter,
            chunkCodec,
            jsonMapper,
            configuredTargets,
            currentTargets,
            platforms,
            intake,
            operations,
            journal,
            reconciliation,
            sourcePlans,
            stagedFiles,
            directTransfers,
            desktopLeases,
            operationIds,
            digester,
            desktopBackendProvider,
            desktopMcpPortProvider != null ? desktopMcpPortProvider.getIfAvailable() : null
        );
    }

    private PublicToolDefinitions(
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
        DesktopMcpPort desktopMcpPort
    ) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        DesktopLeaseBackend configuredDesktopBackend = Objects.requireNonNull(desktopBackendProvider, "desktopBackendProvider").getIfAvailable();
        McpToolSupport support = new McpToolSupport();
        DesktopLeaseFallback desktopFallback = new DesktopLeaseFallback(desktopLeases);
        this.tools = List.of(
            new TargetsMcpTool(formatter, presenter),
            new SubmitMcpTool(
                formatter, presenter, support, jsonMapper, configuredTargets, currentTargets,
                platforms, intake, journal, reconciliation, sourcePlans, operationIds, digester
            ),
            new ObserveMcpTool(formatter, presenter, support, journal, operations),
            new CancelMcpTool(formatter, presenter, support, operations),
            new FilesMcpTool(formatter, presenter, support, currentTargets, journal, stagedFiles, directTransfers),
            new ArtifactBeginMcpTool(formatter, presenter, support, currentTargets, directTransfers),
            new ArtifactChunkMcpTool(formatter, chunkCodec, support, directTransfers),
            new ArtifactStatusMcpTool(formatter, presenter, support, directTransfers),
            new ArtifactFinishMcpTool(formatter, presenter, support, directTransfers),
            new ArtifactReadMcpTool(formatter, support, directTransfers),
            new DesktopOpenMcpTool(formatter, presenter, support, currentTargets, desktopLeases, configuredDesktopBackend, desktopMcpPort),
            new DesktopStatusMcpTool(formatter, presenter, support, desktopFallback, desktopMcpPort),
            new DesktopObserveMcpTool(formatter, support, desktopFallback, desktopMcpPort),
            new DesktopInputMcpTool(formatter, support, desktopFallback, desktopMcpPort),
            new DesktopCloseMcpTool(formatter, presenter, support, desktopLeases, desktopMcpPort)
        );
    }

    /** Returns the 15 individual public {@link McpTool} implementations in canonical registration order. */
    public List<McpTool> tools() {
        return tools;
    }

    /** Returns all 15 public {@link SyncToolSpecification} instances. */
    public List<SyncToolSpecification> specifications(McpJsonMapper mcpJson) {
        return tools.stream()
            .map(tool -> SyncToolSpecification.builder()
                .tool(catalog.toolSpec(tool.toolName(), mcpJson))
                .callHandler((exchange, request) -> tool.execute(request))
                .build())
            .toList();
    }
}
