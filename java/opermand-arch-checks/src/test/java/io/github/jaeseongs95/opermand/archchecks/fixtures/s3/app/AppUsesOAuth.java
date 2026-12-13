package io.github.jaeseongs95.opermand.archchecks.fixtures.s3.app;

import io.github.jaeseongs95.opermand.archchecks.fixtures.s3.app.oauth.OAuthInternalTarget;

/** Violating fixture for A-OAUTH-APP-ISOLATION: an {@code opermand-app} class outside {@code app.oauth} depends on {@code app.oauth}. */
public class AppUsesOAuth {

    public String leakOAuth() {
        return new OAuthInternalTarget().tokenHint();
    }
}
