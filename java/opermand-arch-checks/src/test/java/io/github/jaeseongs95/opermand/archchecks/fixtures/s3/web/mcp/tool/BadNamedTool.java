package io.github.jaeseongs95.opermand.archchecks.fixtures.s3.web.mcp.tool;

import io.github.jaeseongs95.opermand.archchecks.fixtures.s3.web.mcp.McpTool;

/** Violates A-MCP-TOOL: does not end with McpTool. */
public final class BadNamedTool implements McpTool {
    @Override
    public String toolName() {
        return "bad-named";
    }
}
