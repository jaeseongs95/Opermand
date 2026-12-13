package io.github.jaeseongs95.opermand.archchecks.fixtures.s3.web.mcp;

/** Clean fixture for A-WEB-PORT-ISOLATION: {@code web.mcp} uses its own package, never {@code web.admin}. */
public class CleanMcpEndpoint {

    public String handle() {
        return new McpPortTarget().route();
    }
}
