package io.github.jaeseongs95.opermand.client.daemon;

import java.util.Optional;

import com.fasterxml.jackson.annotation.JsonValue;

/** Closed set of WAL mutation record operations persisted by {@link DaemonStateStore}. */
public enum DaemonWalOp {
    UPSERT_WATCH("UPSERT_WATCH"),
    UPSERT_NOTICE("UPSERT_NOTICE");

    private final String wireValue;

    DaemonWalOp(String wireValue) {
        this.wireValue = wireValue;
    }

    @JsonValue
    public String wireValue() {
        return wireValue;
    }

    public static Optional<DaemonWalOp> fromWireValue(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        return switch (raw) {
            case "UPSERT_WATCH" -> Optional.of(UPSERT_WATCH);
            case "UPSERT_NOTICE" -> Optional.of(UPSERT_NOTICE);
            default -> Optional.empty();
        };
    }
}
