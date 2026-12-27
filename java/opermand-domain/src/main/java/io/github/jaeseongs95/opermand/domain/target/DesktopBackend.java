package io.github.jaeseongs95.opermand.domain.target;

import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import java.util.Locale;
import java.util.Objects;

/**
 * Wire and persistence identifier of a target's configured remote desktop backend.
 */
public enum DesktopBackend {

    NONE("NONE"),
    RFB("RFB"),
    XVNC("XVNC"),
    RDP("RDP");

    private final String wire;

    DesktopBackend(String wire) {
        this.wire = wire;
    }

    public String wire() {
        return wire;
    }

    public static DesktopBackend of(DesktopSettings settings) {
        Objects.requireNonNull(settings, "settings");
        return switch (settings) {
            case DesktopSettings.NoDesktop ignored -> NONE;
            case DesktopSettings.AttachedRfb ignored -> RFB;
            case DesktopSettings.ManagedXvnc ignored -> XVNC;
            case DesktopSettings.Rdp ignored -> RDP;
        };
    }

    public static DesktopBackend fromWire(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Desktop backend must not be blank");
        }
        return switch (new Utf8Text(raw).trimmed().value().toUpperCase(Locale.ROOT)) {
            case "NONE" -> NONE;
            case "RFB" -> RFB;
            case "XVNC" -> XVNC;
            case "RDP" -> RDP;
            default -> throw new IllegalArgumentException("Unsupported desktop backend: " + raw);
        };
    }
}
