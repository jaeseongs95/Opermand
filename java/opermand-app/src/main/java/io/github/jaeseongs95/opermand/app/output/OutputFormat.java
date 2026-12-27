package io.github.jaeseongs95.opermand.app.output;

import java.util.Optional;

/** The two renderings of one output that are stored one after the other in the payload (2.x {@code formats{text|json}}). */
public enum OutputFormat {
    JSON("json"),
    TEXT("text");

    private final String wire;

    OutputFormat(String wire) {
        this.wire = wire;
    }

    /** Returns the canonical lowercase wire value ({@code "json"} or {@code "text"}). */
    public String wire() {
        return wire;
    }

    /** Parses a canonical wire value into an {@link OutputFormat}, or empty when unrecognized. */
    public static Optional<OutputFormat> fromWire(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        for (OutputFormat format : values()) {
            if (format.wire.equals(raw)) {
                return Optional.of(format);
            }
        }
        return Optional.empty();
    }
}
