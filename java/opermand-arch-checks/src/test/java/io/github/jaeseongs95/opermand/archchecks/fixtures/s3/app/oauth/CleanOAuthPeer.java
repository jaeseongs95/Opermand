package io.github.jaeseongs95.opermand.archchecks.fixtures.s3.app.oauth;

/** Clean fixture for A-OAUTH-APP-ISOLATION: classes inside {@code app.oauth} may collaborate with each other. */
public class CleanOAuthPeer {

    public String describe() {
        return new OAuthInternalTarget().tokenHint();
    }
}
