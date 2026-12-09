package io.github.jaeseongs95.opermand.archchecks.fixtures.s3.web.mcp;

import io.modelcontextprotocol.server.McpStatelessServerFeatures;

/** Red fixture for A-MCP-TOOL: direct stateless AsyncToolSpecification.Builder instantiation outside registrars. */
public class DirectStatelessAsyncToolSpecBuilderCaller {

    public McpStatelessServerFeatures.AsyncToolSpecification.Builder directBuilder() {
        return new McpStatelessServerFeatures.AsyncToolSpecification.Builder();
    }
}
