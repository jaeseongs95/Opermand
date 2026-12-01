package io.github.jaeseongs95.opermand.app.secret;

import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.domain.target.SecretReference;

/**
 * Backend provider for a single {@code secret://<provider>/<name>} scheme (e.g. {@code file}, {@code vault}).
 */
public interface SecretProvider {

    /** Provider scheme name matching {@link SecretReference#provider()}. */
    String provider();

    /**
     * Resolves {@code reference} into a {@link SecretValue}.
     *
     * @throws SecretResolutionException when the secret is missing, unreadable, or invalid
     */
    SecretValue resolve(SecretReference reference);
}
