package io.github.jaeseongs95.opermand.app.target;

import java.util.Locale;
import java.util.Optional;

/** Disposition of a write-only SSH secret when updating a managed target profile. */
public enum SecretUpdateAction {
    KEEP("keep"),
    REPLACE("replace"),
    CLEAR("clear");

    private final String wire;

    SecretUpdateAction(String wire) {
        this.wire = wire;
    }

    /** Returns the canonical lowercase wire value ({@code keep}, {@code replace}, or {@code clear}). */
    public String wire() {
        return wire;
    }

    /** Parses a wire value (trimming whitespace and folding case) into a {@link SecretUpdateAction}, or empty when unrecognized. */
    public static Optional<SecretUpdateAction> fromWire(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (normalized.isEmpty()) {
            return Optional.empty();
        }
        for (SecretUpdateAction action : values()) {
            if (action.wire.equals(normalized)) {
                return Optional.of(action);
            }
        }
        return Optional.empty();
    }
}
