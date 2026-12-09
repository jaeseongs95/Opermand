package io.github.jaeseongs95.opermand.archchecks.fixtures.s3.web.mcp;

import io.modelcontextprotocol.server.McpStatelessServerFeatures;

/** Red fixture for A-MCP-TOOL: direct stateless AsyncToolSpecification builder usage outside registrars. */
public class DirectStatelessAsyncToolSpecCaller {

    public McpStatelessServerFeatures.AsyncToolSpecification.Builder asyncBuilder() {
        return McpStatelessServerFeatures.AsyncToolSpecification.builder();
    }
}
