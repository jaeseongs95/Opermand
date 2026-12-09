package io.github.jaeseongs95.opermand.app.oauth;

import java.security.PrivateKey;
import java.security.PublicKey;
import java.util.Objects;

import io.github.jaeseongs95.opermand.domain.oauth.OAuthKeyId;

/** Immutable Ed25519 signing key material loaded from private storage. */
public record LoadedSigningKey(
    OAuthKeyId keyId,
    PrivateKey privateKey,
    PublicKey publicKey,
    String rawPublicKeyBase64Url
) {
    public LoadedSigningKey {
        Objects.requireNonNull(keyId, "keyId");
        Objects.requireNonNull(privateKey, "privateKey");
        Objects.requireNonNull(publicKey, "publicKey");
        Objects.requireNonNull(rawPublicKeyBase64Url, "rawPublicKeyBase64Url");
    }
}
