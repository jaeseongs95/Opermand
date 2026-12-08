package io.github.jaeseongs95.opermand.archchecks.fixtures.s3.web.mcp;

import io.modelcontextprotocol.server.McpServerFeatures;

/** Red fixture for A-MCP-TOOL: direct constructor or AsyncToolSpecification usage outside registrars. */
public class DirectSyncToolSpecCaller {

    public McpServerFeatures.SyncToolSpecification directConstructor() {
        return new McpServerFeatures.SyncToolSpecification(null, null);
    }

    public McpServerFeatures.AsyncToolSpecification.Builder asyncBuilder() {
        return McpServerFeatures.AsyncToolSpecification.builder();
    }
}
