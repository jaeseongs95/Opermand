package io.github.jaeseongs95.opermand.app.oauth;

/** OAuth operating state shown and chosen on the admin page (ADR-0013 decision 1). */
public enum OAuthOperatingMode {
    /** MCP OAuth endpoints answer 404, OAuth bearer tokens are refused, the consent page is closed. Data is kept. */
    OFF,
    /** Existing access tokens and refresh_token exchanges work; new authorizations, DCR and code exchanges are refused. */
    PAUSED,
    /** MCP OAuth and the admin consent page are both on. */
    ON,
    /** A stored combination the page does not write (for example MCP on, consent page off); shown as is. */
    MIXED;

    public static OAuthOperatingMode of(boolean mcpOAuthEnabled, boolean adminOAuthEnabled, boolean paused) {
        if (!mcpOAuthEnabled && !adminOAuthEnabled) {
            return OFF;
        }
        if (mcpOAuthEnabled && adminOAuthEnabled) {
            return paused ? PAUSED : ON;
        }
        return MIXED;
    }
}
