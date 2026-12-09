package io.github.jaeseongs95.opermand.client.daemon;

import java.util.Optional;

import com.fasterxml.jackson.annotation.JsonValue;

/** Lifecycle state of a tracked server operation watch in {@link DaemonStateStore}. */
public enum WatchState {
    ACTIVE("ACTIVE"),
    EXPIRED("EXPIRED"),
    ABANDONED("ABANDONED"),
    TERMINAL_RECORDED("TERMINAL_RECORDED");

    private final String wireValue;

    WatchState(String wireValue) {
        this.wireValue = wireValue;
    }

    @JsonValue
    public String wireValue() {
        return wireValue;
    }

    public static Optional<WatchState> fromWireValue(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        return switch (raw) {
            case "ACTIVE" -> Optional.of(ACTIVE);
            case "EXPIRED" -> Optional.of(EXPIRED);
            case "ABANDONED" -> Optional.of(ABANDONED);
            case "TERMINAL_RECORDED" -> Optional.of(TERMINAL_RECORDED);
            default -> Optional.empty();
        };
    }

    public static WatchState requireWireValue(String raw) {
        return fromWireValue(raw)
            .orElseThrow(() -> new IllegalArgumentException("Unsupported watch status: " + raw));
    }
}
