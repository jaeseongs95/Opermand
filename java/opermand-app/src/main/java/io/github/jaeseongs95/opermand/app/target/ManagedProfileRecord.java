package io.github.jaeseongs95.opermand.app.target;

import java.time.Instant;
import java.util.Objects;

import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.target.ConnectionProfile;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.Setting;

/**
 * Persistent SSH connection profile metadata and write-only secret references.
 * Secret identifiers point to owner-only AES-256-GCM encrypted files managed by {@link TargetSecretStore};
 * raw secret values are never held in database columns or inventory DTOs.
 */
public record ManagedProfileRecord(
    ProfileAlias alias,
    TargetId ownerTargetId,
    TargetOrigin origin,
    ConnectionProfile connection,
    boolean cert,
    Setting<String> keychainEntry,
    String keySecretId,
    String passwordSecretId,
    String passphraseSecretId,
    Instant updatedAt
) {

    public ManagedProfileRecord {
        Objects.requireNonNull(alias, "alias");
        Objects.requireNonNull(origin, "origin");
        Objects.requireNonNull(connection, "connection");
        Objects.requireNonNull(keychainEntry, "keychainEntry");
        Objects.requireNonNull(updatedAt, "updatedAt");
    }

    public boolean hasStoredKey() {
        return keySecretId != null && !keySecretId.isEmpty();
    }

    public boolean hasStoredPassword() {
        return passwordSecretId != null && !passwordSecretId.isEmpty();
    }

    public boolean hasStoredPassphrase() {
        return passphraseSecretId != null && !passphraseSecretId.isEmpty();
    }
}
