package io.github.jaeseongs95.opermand.web.security;

import java.util.Locale;

/**
 * Supported admin authentication modes in Opermand 3.0.0 (stage 4 design §0.3, A.3): fixed admin token or single-owner OIDC.
 * The 2.x {@code access} mode and passkeys are removed in 3.0.0.
 */
public enum AdminAuthMode {
    TOKEN("token"),
    OIDC("oidc");

    private final String wire;

    AdminAuthMode(String wire) {
        this.wire = wire;
    }

    public String wire() {
        return wire;
    }

    public static AdminAuthMode parse(String value) {
        if (value == null || value.isBlank()) {
            return TOKEN;
        }
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "token" -> TOKEN;
            case "oidc" -> OIDC;
            default -> throw new IllegalArgumentException("Unsupported admin auth mode: " + value);
        };
    }
}
