package io.github.jaeseongs95.opermand.web.mcp.tool;

import java.util.Optional;

/**
 * Closed set of {@code kind} values accepted by the {@code submit} MCP tool.
 */
public enum SubmitKind {
    COMMAND("command"),
    SOURCE("source"),
    DOWNLOAD("download");

    private final String wire;

    SubmitKind(String wire) {
        this.wire = wire;
    }

    public String wireValue() {
        return wire;
    }

    public static Optional<SubmitKind> fromWireValue(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        for (SubmitKind kind : values()) {
            if (kind.wire.equals(raw)) {
                return Optional.of(kind);
            }
        }
        return Optional.empty();
    }
}
