package io.github.jaeseongs95.opermand.domain.oauth;

import java.util.Objects;
import java.util.regex.Pattern;

/** Ed25519 JWT signing key identifier ({@code kid}, up to 32 characters). */
public record OAuthKeyId(String value) {

    private static final Pattern SHAPE = Pattern.compile("[A-Za-z0-9_-]{4,32}");

    public OAuthKeyId {
        Objects.requireNonNull(value, "value");
        if (!SHAPE.matcher(value).matches()) {
            throw new IllegalArgumentException("OAuth key id must match [A-Za-z0-9_-]{4,32}");
        }
    }
}
