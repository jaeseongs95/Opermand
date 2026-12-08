package io.github.jaeseongs95.opermand.domain.desktop;

import java.util.Optional;

/**
 * Closed set of remote desktop input action kinds on the MCP and Admin wire contract.
 */
public enum DesktopInputAction {

    KEY("key"),
    POINTER("pointer"),
    TEXT("text");

    private final String wireName;

    DesktopInputAction(String wireName) {
        this.wireName = wireName;
    }

    /** Returns the canonical wire value used in JSON payloads. */
    public String wireName() {
        return wireName;
    }

    /** Parses a wire value into a {@link DesktopInputAction}, or empty when unrecognized. */
    public static Optional<DesktopInputAction> fromWire(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        for (DesktopInputAction value : values()) {
            if (value.wireName.equals(raw)) {
                return Optional.of(value);
            }
        }
        return Optional.empty();
    }
}
