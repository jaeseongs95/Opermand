package io.github.jaeseongs95.opermand.app.remote;

import java.util.Locale;
import java.util.Optional;

/** How the host key of a target is checked when no key is pinned ({@code BRIDGE_HOST_KEY_MODE}). A pinned key always wins. */
public enum HostKeyMode {
    /** The first key of a host is recorded and trusted; a different key later is refused. */
    TOFU(HostKeyMode.WIRE_TOFU),
    /** Only a host that is already recorded is accepted. */
    STRICT(HostKeyMode.WIRE_STRICT);

    /** Canonical wire value for {@link #STRICT}, usable in compile-time constant contexts. */
    public static final String WIRE_STRICT = "strict";
    /** Canonical wire value for {@link #TOFU}, usable in compile-time constant contexts. */
    public static final String WIRE_TOFU = "tofu";

    private final String wire;

    HostKeyMode(String wire) {
        this.wire = wire;
    }

    public String wire() {
        return wire;
    }

    /**
     * Parses a configuration value, defaulting {@code null} or blank to {@link #STRICT} and matching case-insensitively.
     */
    public static HostKeyMode parse(String value) {
        if (value == null || value.isBlank()) {
            return STRICT;
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        return fromWireValue(normalized)
            .orElseThrow(() -> new IllegalArgumentException(
                "BRIDGE_HOST_KEY_MODE must be " + WIRE_STRICT + " or " + WIRE_TOFU
            ));
    }

    /**
     * Strictly matches an exact canonical lowercase wire value ({@code "strict"} or {@code "tofu"}).
     */
    public static Optional<HostKeyMode> fromWireValue(String wireValue) {
        if (wireValue == null) {
            return Optional.empty();
        }
        for (HostKeyMode mode : values()) {
            if (mode.wire.equals(wireValue)) {
                return Optional.of(mode);
            }
        }
        return Optional.empty();
    }
}
