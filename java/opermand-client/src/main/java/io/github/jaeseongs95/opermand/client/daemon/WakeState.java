package io.github.jaeseongs95.opermand.client.daemon;

import java.util.Objects;
import java.util.Optional;

import com.fasterxml.jackson.annotation.JsonValue;

import io.github.jaeseongs95.opermand.client.watch.WakeOutcome;

/** Durable wake dispatch lifecycle state stored on daemon completion notices. */
public enum WakeState {
    PENDING("PENDING", false),
    DISPATCHING("DISPATCHING", false),
    REQUESTED("REQUESTED", true),
    DEFERRED("DEFERRED", true),
    UNAVAILABLE("UNAVAILABLE", true),
    FAILED("FAILED", true);

    private final String wireValue;
    private final boolean reportable;

    WakeState(String wireValue, boolean reportable) {
        this.wireValue = wireValue;
        this.reportable = reportable;
    }

    @JsonValue
    public String wireValue() {
        return wireValue;
    }

    public boolean isReportable() {
        return reportable;
    }

    public WakeOutcome toWakeOutcome() {
        return switch (this) {
            case REQUESTED -> WakeOutcome.REQUESTED;
            case DEFERRED -> WakeOutcome.DEFERRED;
            case UNAVAILABLE -> WakeOutcome.UNAVAILABLE;
            case PENDING, DISPATCHING, FAILED -> WakeOutcome.UNKNOWN;
        };
    }

    public static WakeState fromDispatchOutcome(WakeOutcome outcome) {
        Objects.requireNonNull(outcome, "outcome");
        return switch (outcome) {
            case REQUESTED -> REQUESTED;
            case DEFERRED -> DEFERRED;
            case UNAVAILABLE -> UNAVAILABLE;
            case UNKNOWN -> FAILED;
        };
    }

    public static Optional<WakeState> fromWireValue(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        return switch (raw) {
            case "PENDING" -> Optional.of(PENDING);
            case "DISPATCHING" -> Optional.of(DISPATCHING);
            case "REQUESTED" -> Optional.of(REQUESTED);
            case "DEFERRED" -> Optional.of(DEFERRED);
            case "UNAVAILABLE" -> Optional.of(UNAVAILABLE);
            case "FAILED" -> Optional.of(FAILED);
            default -> Optional.empty();
        };
    }

    public static WakeState requireReportableWireValue(String raw) {
        return fromWireValue(raw)
            .filter(WakeState::isReportable)
            .orElseThrow(() -> new IllegalArgumentException("Unsupported wakeState: " + raw));
    }
}
