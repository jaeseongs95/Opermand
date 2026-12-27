package io.github.jaeseongs95.opermand.domain.operation;

import java.util.Optional;

/** Closed set of interactive owner decision actions on the Admin and MCP wire contracts. */
public enum DecisionAction {
    APPROVE("approve"),
    DENY("deny");

    private final String wire;

    DecisionAction(String wire) {
        this.wire = wire;
    }

    /** Returns the canonical lowercase wire value ({@code "approve"} or {@code "deny"}). */
    public String wire() {
        return wire;
    }

    /** Parses a canonical wire value into a {@link DecisionAction}, or empty when unrecognized. */
    public static Optional<DecisionAction> fromWire(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        for (DecisionAction action : values()) {
            if (action.wire.equals(raw)) {
                return Optional.of(action);
            }
        }
        return Optional.empty();
    }
}
