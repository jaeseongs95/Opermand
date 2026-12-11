package io.github.jaeseongs95.opermand.web.admin;

import java.util.Optional;

import com.fasterxml.jackson.annotation.JsonValue;

/**
 * Closed set of release check statuses returned by {@link ReleaseCheckPort} and serialized on {@code GET /api/version}.
 */
public enum ReleaseCheckStatus {
    UNAVAILABLE("unavailable"),
    UP_TO_DATE("up_to_date"),
    UPDATE_AVAILABLE("update_available");

    private final String wire;

    ReleaseCheckStatus(String wire) {
        this.wire = wire;
    }

    @JsonValue
    public String wireValue() {
        return wire;
    }

    public static Optional<ReleaseCheckStatus> fromWireValue(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        for (ReleaseCheckStatus status : values()) {
            if (status.wire.equals(raw)) {
                return Optional.of(status);
            }
        }
        return Optional.empty();
    }
}
