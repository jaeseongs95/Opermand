package io.github.jaeseongs95.opermand.domain.oauth;

import java.util.Objects;
import java.util.regex.Pattern;

import io.github.jaeseongs95.opermand.domain.id.OwnerId;

/** Validation and namespace isolation for OAuth-authenticated MCP caller {@link OwnerId} values ({@code oauth:<id>}). */
public final class OAuthOwnerIdFormat {

    public static final String PREFIX = "oauth:";
    private static final Pattern SHAPE = Pattern.compile("^oauth:[a-z0-9][a-z0-9._-]{1,62}$");

    public OAuthOwnerIdFormat() {
    }

    public io.github.jaeseongs95.opermand.domain.id.OwnerId parseOwnerId(String raw) {
        return parse(raw);
    }

    public static boolean isValid(String candidate) {
        return candidate != null && SHAPE.matcher(candidate).matches();
    }

    public static OwnerId parse(String candidate) {
        Objects.requireNonNull(candidate, "candidate");
        if (!isValid(candidate)) {
            throw new IllegalArgumentException("OAuth owner id must match ^oauth:[a-z0-9][a-z0-9._-]{1,62}$");
        }
        return new OwnerId(candidate);
    }
}
