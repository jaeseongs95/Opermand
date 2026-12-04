package io.github.jaeseongs95.opermand.web.mcp;

import java.util.List;

import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

/**
 * Contract for a single Opermand MCP tool implementation.
 *
 * <p>Each product MCP tool is implemented as a dedicated class implementing this interface so that
 * per-tool source and response-DTO contract SHA-256 fingerprints can detect behavioral or schema
 * changes and require description review for only the affected tool.
 */
public interface McpTool {

    /** Canonical MCP wire name matching {@code mcp/tools/<name>.json}. */
    String toolName();

    /** Executes the MCP tool call. */
    CallToolResult execute(CallToolRequest request);

    /**
     * Domain or presentation DTO types whose recursive field/record/enum structure forms part of
     * this tool's external output contract.
     */
    List<Class<?>> responseContractTypes();

    /**
     * Optional tool-specific collaborator classes (such as a shared card-payload mapper) whose
     * source changes directly affect this tool's external contract.
     */
    default List<Class<?>> additionalContractSources() {
        return List.of();
    }
}
