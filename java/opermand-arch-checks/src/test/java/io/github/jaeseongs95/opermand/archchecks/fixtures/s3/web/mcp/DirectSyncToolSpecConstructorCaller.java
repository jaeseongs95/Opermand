package io.github.jaeseongs95.opermand.archchecks.fixtures.s3.web.mcp;

import io.modelcontextprotocol.server.McpServerFeatures;

/** Red fixture for A-MCP-TOOL: direct SyncToolSpecification constructor usage outside registrars. */
public class DirectSyncToolSpecConstructorCaller {

    public McpServerFeatures.SyncToolSpecification directConstructor() {
        return new McpServerFeatures.SyncToolSpecification(null, null);
    }
}
