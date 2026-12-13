package io.github.jaeseongs95.opermand.archchecks.fixtures.s3.web.mcp;

import io.github.jaeseongs95.opermand.archchecks.fixtures.s3.web.admin.AdminPortTarget;

/** Violating fixture for A-WEB-PORT-ISOLATION: {@code web.mcp} depends on {@code web.admin}. */
public class McpUsesAdmin {

    public String crossPort() {
        return new AdminPortTarget().route();
    }
}
