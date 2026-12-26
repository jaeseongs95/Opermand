package io.github.jaeseongs95.opermand.client.autostart;

import java.util.Locale;
import java.util.Objects;

/** Target desktop client operating system selected explicitly via configuration (no os.name probing, rule A-OS). */
public enum ClientPlatform {
    WINDOWS("windows"),
    LINUX("linux");

    private final String wire;

    ClientPlatform(String wire) {
        this.wire = wire;
    }

    public String wireValue() {
        return wire;
    }

    public static ClientPlatform fromWireValue(String raw) {
        Objects.requireNonNull(raw, "raw");
        String normalized = raw.toLowerCase(Locale.ROOT);
        for (ClientPlatform value : values()) {
            if (value.wire.equals(normalized)) {
                return value;
            }
        }
        throw new IllegalArgumentException("Unsupported --platform (expected windows or linux): " + raw);
    }
}
