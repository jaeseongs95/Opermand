package io.github.jaeseongs95.opermand.domain.oauth;

import java.util.Objects;
import java.util.UUID;

/** Application-generated UUID primary key for an OAuth 2.1 token family. */
public record OAuthFamilyId(String value) {

    public OAuthFamilyId {
        Objects.requireNonNull(value, "value");
        if (value.length() != 36) {
            throw new IllegalArgumentException("OAuth family id must be a canonical 36-character UUID");
        }
        UUID parsed = UUID.fromString(value);
        if (!parsed.toString().equals(value)) {
            throw new IllegalArgumentException("OAuth family id must be lowercase canonical UUID");
        }
    }

    public static OAuthFamilyId random() {
        return new OAuthFamilyId(UUID.randomUUID().toString());
    }
}
