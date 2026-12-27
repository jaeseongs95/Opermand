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

    /** Parses an RFC 6749 section 3.3 scope list delimited strictly by single ASCII SP ({@code 0x20}) characters. */
    public static Set<OAuthScope> parseSpaceDelimited(String raw) {
        if (raw == null || raw.isEmpty()) {
            return Set.of();
        }
        int len = raw.length();
        if (raw.charAt(0) == ' ' || raw.charAt(len - 1) == ' ') {
            throw new IllegalArgumentException("OAuth scope must not have leading or trailing spaces");
        }
        Set<OAuthScope> scopes = new LinkedHashSet<>();
        int start = 0;
        for (int i = 0; i <= len; i++) {
            if (i == len || raw.charAt(i) == ' ') {
                if (i == start) {
                    throw new IllegalArgumentException("OAuth scope must not contain consecutive spaces");
                }
                scopes.add(fromWire(raw.substring(start, i)));
                start = i + 1;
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
