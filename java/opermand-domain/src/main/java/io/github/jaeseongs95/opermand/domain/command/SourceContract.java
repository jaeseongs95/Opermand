package io.github.jaeseongs95.opermand.domain.command;

import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Optional;

/** The contract under which submitted source code may run on a target: none, or the Python source contract (command-policy.mjs:55 {@code sourceExecutionContract}). */
public enum SourceContract {
    NONE("none"),
    PYTHON_SOURCE_V1("python-source-v1");

    private final String wire;

    SourceContract(String wire) {
        this.wire = wire;
    }

    @JsonValue
    public String wire() {
        return wire;
    }

    /** Parses an exact wire value ({@code "none"} or {@code "python-source-v1"}) into a {@link SourceContract}, or empty when unrecognized. */
    public static Optional<SourceContract> fromWire(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        for (SourceContract contract : values()) {
            if (contract.wire.equals(raw)) {
                return Optional.of(contract);
            }
        }
        return Optional.empty();
    }
}
