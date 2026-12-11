package io.github.jaeseongs95.opermand.domain.oauth;

/** Lifecycle state of an Ed25519 JWT signing key. */
public enum OAuthKeyState {
    ACTIVE,
    VERIFY_ONLY,
    RETIRED
}
