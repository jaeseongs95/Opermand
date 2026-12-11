package io.github.jaeseongs95.opermand.domain.oauth;

/** Reason why an OAuth 2.1 token family was revoked. */
public enum OAuthRevocationReason {
    OWNER_REVOKED,
    CLIENT_REVOKED,
    TOKEN_REVOKED,
    REUSE_DETECTED,
    CODE_REPLAY
}
