package io.github.jaeseongs95.opermand.app.remote;

/**
 * Port for reading SSH credentials from the host operating system's native keychain / credential manager.
 */
public interface KeychainCredentialProvider {

    KeychainCredentialProvider UNAVAILABLE = (service, account) ->
        new KeychainLookupResult.Unavailable("No OS keychain credential provider is configured");

    /** Looks up a secret stored under {@code service} and {@code account}. Never throws for missing entries or unavailable daemons. */
    KeychainLookupResult lookup(String service, String account);
}
