package io.github.jaeseongs95.opermand.domain.oauth;

import java.util.Objects;
import java.util.regex.Pattern;

/** OAuth 2.1 client identifier ({@code oc_...}, up to 48 characters). */
public record OAuthClientId(String value) {

    private static final Pattern SHAPE = Pattern.compile("oc_[A-Za-z0-9_-]{8,45}");

    public OAuthClientId {
        Objects.requireNonNull(value, "value");
        if (!isValid(value)) {
            throw new IllegalArgumentException("OAuth client id must match oc_[A-Za-z0-9_-]{8,45}");
        }
    }

    /** Returns {@code true} when {@code raw} matches the canonical OAuth client identifier format. */
    public static boolean isValid(String raw) {
        return raw != null && SHAPE.matcher(raw).matches();
    }
}
