package io.github.jaeseongs95.opermand.domain.oauth;

/** Standard OAuth 2.1 / RFC 6749 / RFC 7591 / RFC 8707 / RFC 6750 protocol error codes. */
public enum OAuthProtocolError {

    INVALID_REQUEST("invalid_request", 400),
    INVALID_CLIENT("invalid_client", 401),
    INVALID_GRANT("invalid_grant", 400),
    UNAUTHORIZED_CLIENT("unauthorized_client", 400),
    UNSUPPORTED_GRANT_TYPE("unsupported_grant_type", 400),
    INVALID_SCOPE("invalid_scope", 400),
    INVALID_TARGET("invalid_target", 400),
    ACCESS_DENIED("access_denied", 403),
    INVALID_REDIRECT_URI("invalid_redirect_uri", 400),
    INVALID_CLIENT_METADATA("invalid_client_metadata", 400),
    TEMPORARILY_UNAVAILABLE("temporarily_unavailable", 503),
    INSUFFICIENT_SCOPE("insufficient_scope", 403),
    INVALID_TOKEN("invalid_token", 401);

    private final String wire;
    private final int httpStatus;

    OAuthProtocolError(String wire, int httpStatus) {
        this.wire = wire;
        this.httpStatus = httpStatus;
    }

    public String wire() {
        return wire;
    }

    public int httpStatus() {
        return httpStatus;
    }
}
