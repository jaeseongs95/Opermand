package io.github.jaeseongs95.opermand.archchecks.fixtures.s3.web.mcp.tool;

import io.github.jaeseongs95.opermand.archchecks.fixtures.s3.web.mcp.McpTool;

/** Violates A-MCP-TOOL: non-final McpTool implementation. */
public class MutableSampleMcpTool implements McpTool {
    @Override
    public String toolName() {
        return "mutable-sample";
    }
}
