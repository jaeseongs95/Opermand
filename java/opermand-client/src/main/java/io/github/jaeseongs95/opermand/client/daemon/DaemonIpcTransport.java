package io.github.jaeseongs95.opermand.client.daemon;

import java.util.Optional;

import com.fasterxml.jackson.annotation.JsonValue;

/** Closed set of local IPC transports used between {@link DaemonIpcServer} and {@link DaemonIpcClient}. */
public enum DaemonIpcTransport {
    UNIX("unix"),
    LOOPBACK("loopback");

    private final String wireValue;

    DaemonIpcTransport(String wireValue) {
        this.wireValue = wireValue;
    }

    @JsonValue
    public String wireValue() {
        return wireValue;
    }

    public static Optional<DaemonIpcTransport> fromWireValue(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        return switch (raw) {
            case "unix" -> Optional.of(UNIX);
            case "loopback" -> Optional.of(LOOPBACK);
            default -> Optional.empty();
        };
    }
}
