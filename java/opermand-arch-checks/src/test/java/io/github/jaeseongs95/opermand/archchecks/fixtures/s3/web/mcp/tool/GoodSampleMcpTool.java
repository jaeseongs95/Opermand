package io.github.jaeseongs95.opermand.archchecks.fixtures.s3.web.mcp.tool;

import io.github.jaeseongs95.opermand.archchecks.fixtures.s3.web.mcp.McpTool;

/** Clean A-MCP-TOOL fixture: final, named *McpTool, inside web.mcp.tool. */
public final class GoodSampleMcpTool implements McpTool {
    @Override
    public String toolName() {
        return "good-sample";
    }
}
