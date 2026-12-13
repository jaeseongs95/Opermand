package io.github.jaeseongs95.opermand.archchecks.fixtures.s3.web.admin;

import io.github.jaeseongs95.opermand.archchecks.fixtures.s3.app.oauth.OAuthInternalTarget;

/** Clean fixture for A-WEB-PORT-ISOLATION and A-OAUTH-APP-ISOLATION: {@code web.admin} uses its own package and {@code app.oauth}, never {@code web.mcp}. */
public class CleanAdminEndpoint {

    public String handle() {
        return new AdminPortTarget().route() + ":" + new OAuthInternalTarget().tokenHint();
    }
}
