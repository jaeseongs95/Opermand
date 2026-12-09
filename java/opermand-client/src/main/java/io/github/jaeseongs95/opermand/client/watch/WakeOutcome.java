package io.github.jaeseongs95.opermand.client.watch;

import java.util.Optional;

import com.fasterxml.jackson.annotation.JsonValue;

/** Lowercase wire outcome emitted by {@link CompletionWaker} and recorded in {@code last-wake.json}. */
public enum WakeOutcome {
    REQUESTED("requested"),
    DEFERRED("deferred"),
    UNAVAILABLE("unavailable"),
    UNKNOWN("unknown");

    private final String wireValue;

    WakeOutcome(String wireValue) {
        this.wireValue = wireValue;
    }

    @JsonValue
    public String wireValue() {
        return wireValue;
    }

    public static Optional<WakeOutcome> fromWireValue(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        return switch (raw) {
            case "requested" -> Optional.of(REQUESTED);
            case "deferred" -> Optional.of(DEFERRED);
            case "unavailable" -> Optional.of(UNAVAILABLE);
            case "unknown" -> Optional.of(UNKNOWN);
            default -> Optional.empty();
        };
    }
}
