package io.github.jaeseongs95.opermand.domain.oauth;

import java.util.Objects;

/** Token endpoint authentication method for an OAuth 2.1 client. */
public enum OAuthClientAuthMethod {

    NONE("none"),
    CLIENT_SECRET_POST("client_secret_post"),
    CLIENT_SECRET_BASIC("client_secret_basic");

    private final String wire;

    OAuthClientAuthMethod(String wire) {
        this.wire = wire;
    }

    public String wire() {
        return wire;
    }

    public boolean isConfidential() {
        return this != NONE;
    }

    public static OAuthClientAuthMethod fromWire(String value) {
        Objects.requireNonNull(value, "value");
        for (OAuthClientAuthMethod method : values()) {
            if (method.wire.equals(value) || method.name().equals(value)) {
                return method;
            }
        }
        throw new IllegalArgumentException("Unsupported OAuth client auth method: " + value);
    }
}
