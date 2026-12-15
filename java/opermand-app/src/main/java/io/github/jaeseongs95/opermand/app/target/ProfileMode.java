package io.github.jaeseongs95.opermand.app.target;

import java.util.Locale;
import java.util.Optional;

/** How a target's read and write SSH profiles are associated. */
public enum ProfileMode {
    /** Admin Console manages dedicated {@code <targetId>_ro} and {@code <targetId>_rw} SSH profiles. */
    DIRECT("direct"),
    /** Target references existing profile aliases defined in configuration or other targets. */
    EXISTING_PROFILES("existing");

    private static final String EXISTING_PROFILES_ALIAS = "existing_profiles";

    private final String wire;

    ProfileMode(String wire) {
        this.wire = wire;
    }

    /** Returns the canonical wire representation of this profile mode. */
    public String wire() {
        return wire;
    }

    /**
     * Parses a wire value ({@code direct}, {@code existing}, or legacy alias {@code existing_profiles},
     * trimming whitespace and folding case) into a {@link ProfileMode}, or empty when unrecognized.
     */
    public static Optional<ProfileMode> fromWire(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (normalized.isEmpty()) {
            return Optional.empty();
        }
        if (EXISTING_PROFILES_ALIAS.equals(normalized)) {
            return Optional.of(EXISTING_PROFILES);
        }
        for (ProfileMode mode : values()) {
            if (mode.wire.equals(normalized)) {
                return Optional.of(mode);
            }
        }
        return Optional.empty();
    }
}
