package io.github.jaeseongs95.opermand.app.target;

import java.util.Objects;

import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;

/**
 * Encrypted write-only secret vault port for SSH credentials entered via the Admin Console.
 * Raw secret values are never stored in database tables or returned through management read APIs.
 */
public interface TargetSecretStore {

    /** Encrypts and stores {@code secret} bound to {@code alias} and {@code kind}, returning a 48-char hex secret id. */
    String store(ProfileAlias alias, TargetSecretKind kind, SecretValue secret);

    /** Resolves and decrypts a stored secret bound to {@code alias} and {@code kind}. */
    SecretResolution resolve(String secretId, ProfileAlias alias, TargetSecretKind kind);

    /** Deletes the stored encrypted blob if present. Safe when the file does not exist. */
    void deleteIfExists(String secretId);

    /** Result of resolving an encrypted secret blob. */
    sealed interface SecretResolution permits SecretResolution.Found, SecretResolution.Missing {

        /** Secret blob decrypted cleanly. */
        record Found(SecretValue value) implements SecretResolution {

            public Found {
                Objects.requireNonNull(value, "value");
            }
        }

        /** Secret file is absent, tampered, or cannot be decrypted. */
        record Missing() implements SecretResolution {
        }
    }
}
