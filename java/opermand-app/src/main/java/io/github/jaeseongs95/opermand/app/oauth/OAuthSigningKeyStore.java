package io.github.jaeseongs95.opermand.app.oauth;

import java.nio.file.Path;
import java.util.Map;

import io.github.jaeseongs95.opermand.domain.oauth.OAuthKeyId;

/** Port for secure cross-platform storage of Ed25519 OAuth signing key files (file I/O isolated outside DB transactions). */
public interface OAuthSigningKeyStore {

    /** Ensures the key directory exists with owner-only permissions (0700 / NTFS owner ACL) and no symlinks/junctions. */
    void ensureSafeDirectory(Path directory);

    /** Loads all valid Ed25519 private key files from {@code directory}, verifying owner-only permissions on each file. */
    Map<String, LoadedSigningKey> loadAllKeys(Path directory);

    /** Generates a brand-new Ed25519 key pair, writes it privately ({@code CREATE_NEW}, 0600 / NTFS ACL), and returns it. */
    LoadedSigningKey generateAndSaveKey(Path directory, OAuthKeyId keyId);

    /** Deletes a retired private key file if it exists (best-effort cleanup). */
    void deleteKeyFileIfExists(Path directory, OAuthKeyId keyId);
}
