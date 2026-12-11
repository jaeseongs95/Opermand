package io.github.jaeseongs95.opermand.web.mcp.tool;

import java.util.Optional;

/**
 * Closed set of transfer directions accepted by MCP Apps file-transfer card tools.
 */
public enum TransferDirection {
    UPLOAD("upload"),
    DOWNLOAD("download");

    private final String wire;

    TransferDirection(String wire) {
        this.wire = wire;
    }

    public String wireValue() {
        return wire;
    }

    public static Optional<TransferDirection> fromWireValue(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        for (TransferDirection direction : values()) {
            if (direction.wire.equals(raw)) {
                return Optional.of(direction);
            }
        }
        return Optional.empty();
    }
}
