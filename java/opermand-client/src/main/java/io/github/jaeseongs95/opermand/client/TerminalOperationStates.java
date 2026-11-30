package io.github.jaeseongs95.opermand.client;

import java.util.Locale;
import java.util.Objects;

import io.github.jaeseongs95.opermand.domain.operation.OperationState;

/**
 * Classifies operation lifecycle states for client watchers and completion hooks so that {@code UNKNOWN}
 * and all five settled states are treated identically across Java and JavaScript clients (defect D-0046, S-D0046-02).
 */
public final class TerminalOperationStates {

    /** Returns {@code true} if the typed domain state stops completion watching. */
    public boolean isTerminal(OperationState state) {
        Objects.requireNonNull(state, "state");
        return state.isTerminal();
    }

    /**
     * Parses a wire state name (case-insensitive) into an {@link OperationState} and returns whether it is terminal.
     * Rejects null or unrecognized state names rather than silently continuing to poll.
     */
    public boolean isTerminalWire(String wireState) {
        Objects.requireNonNull(wireState, "wireState");
        String normalized = wireState.trim().toUpperCase(Locale.ROOT);
        for (OperationState candidate : OperationState.values()) {
            if (candidate.name().equals(normalized)) {
                return candidate.isTerminal();
            }
        }
        throw new IllegalArgumentException("Unrecognized operation state: " + wireState);
    }
}
