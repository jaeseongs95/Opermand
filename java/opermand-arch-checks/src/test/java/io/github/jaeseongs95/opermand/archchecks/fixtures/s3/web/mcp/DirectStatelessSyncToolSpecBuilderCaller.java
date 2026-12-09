package io.github.jaeseongs95.opermand.archchecks.fixtures.s3.web.mcp;

import io.modelcontextprotocol.server.McpStatelessServerFeatures;

/** Red fixture for A-MCP-TOOL: direct stateless SyncToolSpecification.Builder instantiation outside registrars. */
public class DirectStatelessSyncToolSpecBuilderCaller {

    public McpStatelessServerFeatures.SyncToolSpecification.Builder directBuilder() {
        return new McpStatelessServerFeatures.SyncToolSpecification.Builder();
    }
}
