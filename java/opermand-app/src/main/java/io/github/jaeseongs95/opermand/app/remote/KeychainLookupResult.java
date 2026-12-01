package io.github.jaeseongs95.opermand.app.remote;

import java.util.Objects;

/**
 * Outcome of looking up an OS keychain secret for a {@code service}/{@code account} pair.
 */
public sealed interface KeychainLookupResult
    permits KeychainLookupResult.Found, KeychainLookupResult.NotFound, KeychainLookupResult.Unavailable {

    /** Secret was found and wrapped in {@link SecretValue}. */
    record Found(SecretValue secret) implements KeychainLookupResult {

        public Found {
            Objects.requireNonNull(secret, "secret");
        }
    }

    /** Keychain backend is reachable, but no entry exists for the requested service/account. */
    record NotFound() implements KeychainLookupResult {
    }

    /** OS keychain backend is unavailable or cannot be accessed in the current execution environment. */
    record Unavailable(String reason) implements KeychainLookupResult {

        public Unavailable {
            Objects.requireNonNull(reason, "reason");
        }
    }
}
