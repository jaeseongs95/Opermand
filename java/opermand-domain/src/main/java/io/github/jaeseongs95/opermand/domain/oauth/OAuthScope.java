package io.github.jaeseongs95.opermand.domain.oauth;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.StringJoiner;

/** OAuth 2.1 scopes supported by Opermand's built-in authorization server. */
public enum OAuthScope {

    MCP_TOOLS("mcp:tools"),
    OFFLINE_ACCESS("offline_access");

    private final String wire;

    OAuthScope(String wire) {
        this.wire = wire;
    }

    public String wire() {
        return wire;
    }

    public static OAuthScope fromWire(String value) {
        Objects.requireNonNull(value, "value");
        for (OAuthScope scope : values()) {
            if (scope.wire.equals(value)) {
                return scope;
            }
        }
        throw new IllegalArgumentException("Unsupported OAuth scope: " + value);
    }

    public static Set<OAuthScope> parseSpaceDelimited(String raw) {
        if (raw == null || raw.isBlank()) {
            return Set.of();
        }
        Set<OAuthScope> scopes = new LinkedHashSet<>();
        for (String token : raw.trim().split("\\s+")) {
            if (!token.isEmpty()) {
                scopes.add(fromWire(token));
            }
        }
        return Collections.unmodifiableSet(scopes);
    }

    public static String formatSpaceDelimited(Set<OAuthScope> scopes) {
        Objects.requireNonNull(scopes, "scopes");
        StringJoiner joiner = new StringJoiner(" ");
        for (OAuthScope scope : values()) {
            if (scopes.contains(scope)) {
                joiner.add(scope.wire);
            }
        }
        return joiner.toString();
    }
}
