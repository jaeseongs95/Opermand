package io.github.jaeseongs95.opermand.app.secret;

import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.domain.target.SecretReference;

/**
 * Application port for resolving {@code secret://<provider>/<name>} references to {@link SecretValue}.
 */
public interface SecretResolver {

    /**
     * Resolves {@code reference} using the matching provider.
     *
     * @throws SecretResolutionException when no provider handles the scheme or resolution fails
     */
    SecretValue resolve(SecretReference reference);
}
