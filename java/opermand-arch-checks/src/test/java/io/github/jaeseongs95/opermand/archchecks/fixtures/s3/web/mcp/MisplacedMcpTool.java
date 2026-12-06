package io.github.jaeseongs95.opermand.archchecks.fixtures.s3.web.mcp;

/** Violates A-MCP-TOOL: implements McpTool outside web.mcp.tool. */
public final class MisplacedMcpTool implements McpTool {
    @Override
    public String toolName() {
        return "misplaced";
    }
}
