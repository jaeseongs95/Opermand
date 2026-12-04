package io.github.jaeseongs95.opermand.web.mcp;

import java.util.List;
import java.util.Objects;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import io.github.jaeseongs95.opermand.app.capacity.ConfiguredTargets;
import io.github.jaeseongs95.opermand.app.file.DirectTransferService;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.app.maintenance.MaintenanceStore;
import io.github.jaeseongs95.opermand.app.operation.CurrentTargets;
import io.github.jaeseongs95.opermand.app.operation.OperationIntake;
import io.github.jaeseongs95.opermand.web.mcp.tool.McpToolSupport;
import io.github.jaeseongs95.opermand.web.mcp.tool.ShowApprovalMcpTool;
import io.github.jaeseongs95.opermand.web.mcp.tool.ShowFileTransferMcpTool;
import io.github.jaeseongs95.opermand.web.mcp.tool.ShowUiProbeMcpTool;
import io.github.jaeseongs95.opermand.web.mcp.tool.UiApprovalJobPresenter;
import io.github.jaeseongs95.opermand.web.mcp.tool.UiDecideRequestMcpTool;
import io.github.jaeseongs95.opermand.web.mcp.tool.UiDownloadLinkMcpTool;
import io.github.jaeseongs95.opermand.web.mcp.tool.UiReadCommandOutputMcpTool;
import io.github.jaeseongs95.opermand.web.mcp.tool.UiUploadBeginMcpTool;
import io.github.jaeseongs95.opermand.web.mcp.tool.UiUploadChunkMcpTool;
import io.github.jaeseongs95.opermand.web.mcp.tool.UiUploadFinishMcpTool;
import io.github.jaeseongs95.opermand.web.presentation.OperationViewPresenter;
import io.github.jaeseongs95.opermand.web.security.UiTicketSigner;
import io.github.jaeseongs95.opermand.web.security.WebSecuritySettings;

/**
 * Assembles and registers the 3 {@code show-*} MCP Apps card views and 6 {@code appOnly} {@code ui-*}
 * interactive {@link McpTool} implementations.
 */
@Component
public class UiToolDefinitions {

    private final McpToolCatalog catalog;
    private final List<McpTool> tools;

    @Autowired
    public UiToolDefinitions(
        McpToolCatalog catalog,
        McpEnvelopeFormatter formatter,
        OperationViewPresenter presenter,
        ArtifactChunkCodec chunkCodec,
        OperationIntake intake,
        OperationJournal journal,
        ConfiguredTargets configuredTargets,
        CurrentTargets currentTargets,
        DirectTransferService directTransfers,
        UiTicketSigner ticketSigner,
        ObjectProvider<WebSecuritySettings> securitySettings,
        ObjectProvider<MaintenanceStore> maintenanceStore
    ) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        McpToolSupport support = new McpToolSupport();
        UiApprovalJobPresenter jobPresenter = new UiApprovalJobPresenter(
            presenter,
            Objects.requireNonNull(securitySettings, "securitySettings").getIfAvailable(),
            Objects.requireNonNull(maintenanceStore, "maintenanceStore").getIfAvailable()
        );
        this.tools = List.of(
            new ShowApprovalMcpTool(formatter, support, jobPresenter, journal, ticketSigner),
            new ShowFileTransferMcpTool(formatter, support, jobPresenter, currentTargets, directTransfers, ticketSigner),
            new ShowUiProbeMcpTool(formatter, jobPresenter),
            new UiDecideRequestMcpTool(formatter, support, jobPresenter, intake, journal, ticketSigner),
            new UiUploadBeginMcpTool(formatter, support, jobPresenter, configuredTargets, currentTargets, directTransfers, ticketSigner),
            new UiUploadChunkMcpTool(formatter, chunkCodec, support, jobPresenter, directTransfers, ticketSigner),
            new UiUploadFinishMcpTool(formatter, support, jobPresenter, directTransfers, ticketSigner),
            new UiDownloadLinkMcpTool(formatter, support, jobPresenter, journal, directTransfers, ticketSigner),
            new UiReadCommandOutputMcpTool(formatter, presenter, support, jobPresenter, journal, ticketSigner)
        );
    }

    /** Returns the 9 individual {@code show-*} and {@code ui-*} {@link McpTool} implementations. */
    public List<McpTool> tools() {
        return tools;
    }

    /** Returns all 9 {@code show-*} and {@code ui-*} {@link SyncToolSpecification} instances. */
    public List<SyncToolSpecification> specifications(McpJsonMapper mcpJson) {
        return tools.stream()
            .map(tool -> SyncToolSpecification.builder()
                .tool(catalog.toolSpec(tool.toolName(), mcpJson))
                .callHandler((exchange, request) -> tool.execute(request))
                .build())
            .toList();
    }
}
