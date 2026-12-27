package io.github.jaeseongs95.opermand.domain.auth;

import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import java.util.Locale;
import java.util.Optional;

/**
 * Supported administrator browser authentication modes: fixed admin token or single-owner OIDC.
 */
public enum AdminAuthMode {
    TOKEN(AdminAuthMode.WIRE_TOKEN),
    OIDC(AdminAuthMode.WIRE_OIDC);

    /** Canonical wire value for {@link #TOKEN}, usable in compile-time constant contexts. */
    public static final String WIRE_TOKEN = "token";
    /** Canonical wire value for {@link #OIDC}, usable in compile-time constant contexts. */
    public static final String WIRE_OIDC = "oidc";

    private final String wire;

    AdminAuthMode(String wire) {
        this.wire = wire;
    }

    public String wire() {
        return wire;
    }

    /**
     * Parses a configuration value, defaulting {@code null} or blank to {@link #TOKEN} and matching case-insensitively.
     */
    public static AdminAuthMode parse(String value) {
        if (value == null) {
            return TOKEN;
        }
        Utf8Text text = new Utf8Text(value);
        if (text.isBlank()) {
            return TOKEN;
        }
        String normalized = text.trimmed().value().toLowerCase(Locale.ROOT);
        return fromWireValue(normalized)
            .orElseThrow(() -> new IllegalArgumentException("Unsupported admin auth mode: " + value));
    }

    /**
     * Strictly matches an exact canonical wire value ({@code "token"} or {@code "oidc"}).
     */
    public static Optional<AdminAuthMode> fromWireValue(String wireValue) {
        if (wireValue == null) {
            return Optional.empty();
        }
        for (AdminAuthMode mode : values()) {
            if (mode.wire.equals(wireValue)) {
                return Optional.of(mode);
            }
        }
        return Optional.empty();
    }
}
