package io.github.jaeseongs95.opermand.client.daemon;

import java.util.Optional;

import com.fasterxml.jackson.annotation.JsonValue;

/** Authenticated local IPC commands accepted by {@link ResidentDaemon}. */
public enum DaemonIpcCommand {
    STATUS("status"),
    REGISTER_WATCH("register_watch"),
    LIST_PENDING("list_pending"),
    WAIT_NEXT("wait_next"),
    HAS_ACTIVE_WATCHES("has_active_watches"),
    ACK("ack"),
    CLAIM_WAKE("claim_wake"),
    RELEASE_WAKE("release_wake"),
    REPORT_WAKE("report_wake"),
    SIDECAR_HEARTBEAT("sidecar_heartbeat"),
    SHUTDOWN("shutdown");

    private final String wireValue;

    DaemonIpcCommand(String wireValue) {
        this.wireValue = wireValue;
    }

    @JsonValue
    public String wireValue() {
        return wireValue;
    }

    public static Optional<DaemonIpcCommand> fromWireValue(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        return switch (raw) {
            case "status" -> Optional.of(STATUS);
            case "register_watch" -> Optional.of(REGISTER_WATCH);
            case "list_pending" -> Optional.of(LIST_PENDING);
            case "wait_next" -> Optional.of(WAIT_NEXT);
            case "has_active_watches" -> Optional.of(HAS_ACTIVE_WATCHES);
            case "ack" -> Optional.of(ACK);
            case "claim_wake" -> Optional.of(CLAIM_WAKE);
            case "release_wake" -> Optional.of(RELEASE_WAKE);
            case "report_wake" -> Optional.of(REPORT_WAKE);
            case "sidecar_heartbeat" -> Optional.of(SIDECAR_HEARTBEAT);
            case "shutdown" -> Optional.of(SHUTDOWN);
            default -> Optional.empty();
        };
    }

    public static DaemonIpcCommand requireWireValue(String raw) {
        return fromWireValue(raw)
            .orElseThrow(() -> new IllegalArgumentException("Unknown IPC command: " + raw));
    }
}
