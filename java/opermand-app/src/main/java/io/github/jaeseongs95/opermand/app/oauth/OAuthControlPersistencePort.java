package io.github.jaeseongs95.opermand.app.oauth;

/**
 * Optional hook implemented by the server layer ({@code EnvironmentFileEditor}) so the OAuth operating state and
 * addresses chosen on the admin page survive a restart (ADR-0013 decision 4). When no implementation is present the
 * change applies in memory only.
 */
public interface OAuthControlPersistencePort {

    /**
     * Writes {@code BRIDGE_OAUTH_ENABLED}, {@code BRIDGE_ADMIN_OAUTH_ENABLED}, {@code BRIDGE_OAUTH_PAUSED} and the three
     * address keys to the managed env file. Throws when the file cannot be written; the caller then keeps the old state.
     */
    void persistControl(OAuthServerSettings.Snapshot snapshot);
}
