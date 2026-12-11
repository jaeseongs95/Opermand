package io.github.jaeseongs95.opermand.archchecks.fixtures.s3.web.mcp;

import io.modelcontextprotocol.server.McpStatelessServerFeatures;

/** Red fixture for A-MCP-TOOL: direct stateless SyncToolSpecification constructor usage outside registrars. */
public class DirectStatelessSyncToolSpecConstructorCaller {

    public McpStatelessServerFeatures.SyncToolSpecification directConstructor() {
        return new McpStatelessServerFeatures.SyncToolSpecification(null, null);
    }
}
