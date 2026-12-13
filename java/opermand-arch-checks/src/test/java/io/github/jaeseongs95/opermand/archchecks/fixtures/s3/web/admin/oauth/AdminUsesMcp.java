package io.github.jaeseongs95.opermand.archchecks.fixtures.s3.web.admin.oauth;

import io.github.jaeseongs95.opermand.archchecks.fixtures.s3.web.mcp.McpPortTarget;

/** Violating fixture for A-WEB-PORT-ISOLATION: {@code web.admin..} depends on {@code web.mcp..}. */
public class AdminUsesMcp {

    public String crossPort() {
        return new McpPortTarget().route();
    }
}
