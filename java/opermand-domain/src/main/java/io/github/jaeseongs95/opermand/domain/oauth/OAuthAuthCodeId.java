package io.github.jaeseongs95.opermand.domain.oauth;

import java.util.Objects;
import java.util.UUID;

/** Application-generated UUID primary key for an OAuth 2.1 authorization code / handoff row. */
public record OAuthAuthCodeId(String value) {

    public OAuthAuthCodeId {
        Objects.requireNonNull(value, "value");
        if (value.length() != 36) {
            throw new IllegalArgumentException("OAuth auth code id must be a canonical 36-character UUID");
        }
        UUID parsed = UUID.fromString(value);
        if (!parsed.toString().equals(value)) {
            throw new IllegalArgumentException("OAuth auth code id must be lowercase canonical UUID");
        }
    }

    public static OAuthAuthCodeId random() {
        return new OAuthAuthCodeId(UUID.randomUUID().toString());
    }
}
