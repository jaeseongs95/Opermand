package io.github.jaeseongs95.opermand.archchecks.fixtures.s3.web.mcp;

import io.modelcontextprotocol.server.McpServerFeatures;

/** Red fixture for A-MCP-TOOL: direct AsyncToolSpecification builder usage outside registrars. */
public class DirectAsyncToolSpecCaller {

    public McpServerFeatures.AsyncToolSpecification.Builder asyncBuilder() {
        return McpServerFeatures.AsyncToolSpecification.builder();
    }
}
