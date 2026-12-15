package io.github.jaeseongs95.opermand.client.watch;

import java.util.Optional;

/**
 * Closed set of local stop reasons emitted by {@link OperationWatcher}.
 */
public enum WatchStopReason {
    TERMINAL("TERMINAL"),
    TIMEOUT("TIMEOUT"),
    INTERRUPTED("INTERRUPTED");

    private final String wire;

    WatchStopReason(String wire) {
        this.wire = wire;
    }

    /** Returns the canonical wire token for this stop reason. */
    public String wire() {
        return wire;
    }

    /** Parses a wire stop reason string into a {@link WatchStopReason}, returning empty for server error codes. */
    public static Optional<WatchStopReason> fromWire(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        String trimmed = raw.trim();
        for (WatchStopReason candidate : values()) {
            if (candidate.wire.equals(trimmed)) {
                return Optional.of(candidate);
            }
        }
        return Optional.empty();
    }
}
