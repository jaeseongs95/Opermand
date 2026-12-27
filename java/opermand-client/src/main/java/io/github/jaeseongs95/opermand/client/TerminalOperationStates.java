package io.github.jaeseongs95.opermand.client;

import java.util.Locale;
import java.util.Objects;

import io.github.jaeseongs95.opermand.domain.operation.OperationState;

/**
 * Classifies operation lifecycle states for client watchers and completion hooks so that {@code UNKNOWN}
 * and all five settled states are treated identically across Java and JavaScript clients.
 */
public final class TerminalOperationStates {

    /** Returns {@code true} if the typed domain state stops completion watching. */
    public boolean isTerminal(OperationState state) {
        Objects.requireNonNull(state, "state");
        return state.isTerminal();
    }

    /** Parses a wire state name (case-insensitive) into an {@link OperationState}, rejecting unknown values. */
    public OperationState parseWire(String wireState) {
        return parseState(wireState);
    }

    /**
     * Parses a wire state name (case-insensitive) into an {@link OperationState} and returns whether it is terminal.
     * Rejects null or unrecognized state names rather than silently continuing to poll.
     */
    public boolean isTerminalWire(String wireState) {
        return parseState(wireState).isTerminal();
    }

    /** Parses a wire state name (case-insensitive) into an {@link OperationState}. */
    public static OperationState parseState(String wireState) {
        Objects.requireNonNull(wireState, "wireState");
        if (wireState.isBlank()) {
            throw new IllegalArgumentException("Unrecognized operation state: " + wireState);
        }
        ClientHttpSupport.rejectControlOrOuterWhitespace(wireState, "operation state");
        String normalized = wireState.toUpperCase(Locale.ROOT);
        for (OperationState candidate : OperationState.values()) {
            if (candidate.name().equals(normalized)) {
                return candidate;
            }
        }
        throw new IllegalArgumentException("Unrecognized operation state: " + wireState);
    }

    /** Parses a wire state name and requires it to be a terminal {@link OperationState}. */
    public static OperationState requireTerminalState(String wireState) {
        if (wireState == null || wireState.isBlank()) {
            throw new IllegalArgumentException("Terminal outcome is required");
        }
        OperationState parsed;
        try {
            parsed = parseState(wireState);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Unsupported terminal outcome: " + wireState, ex);
        }
        if (!parsed.isTerminal()) {
            throw new IllegalArgumentException("Unsupported terminal outcome: " + wireState);
        }
        return parsed;
    }
}
