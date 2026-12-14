package io.github.jaeseongs95.opermand.client.watch;

import java.util.Optional;

import com.fasterxml.jackson.annotation.JsonValue;

/** Closed set of per-item statuses returned by {@code POST /api/operations/watch}. */
public enum BatchWatchItemStatus {
    CHANGED("CHANGED"),
    UNCHANGED("UNCHANGED"),
    UNKNOWN("UNKNOWN");

    private final String wireValue;

    BatchWatchItemStatus(String wireValue) {
        this.wireValue = wireValue;
    }

    @JsonValue
    public String wireValue() {
        return wireValue;
    }

    public static Optional<BatchWatchItemStatus> fromWireValue(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        return switch (raw) {
            case "CHANGED" -> Optional.of(CHANGED);
            case "UNCHANGED" -> Optional.of(UNCHANGED);
            case "UNKNOWN" -> Optional.of(UNKNOWN);
            default -> Optional.empty();
        };
    }

    public static BatchWatchItemStatus fromWireValueOrUnknown(String raw) {
        return fromWireValue(raw).orElse(UNKNOWN);
    }
}
