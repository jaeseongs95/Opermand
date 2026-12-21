package io.github.jaeseongs95.opermand.client.cli;

import java.util.Optional;

/**
 * Closed set of host lifecycle hook event names handled by the Opermand PC client CLI.
 */
public enum HookEvent {
    SESSION_START("SessionStart"),
    USER_PROMPT_SUBMIT("UserPromptSubmit"),
    POST_TOOL_USE("PostToolUse"),
    PRE_INVOCATION("PreInvocation"),
    POST_INVOCATION("PostInvocation"),
    STOP("Stop"),
    SESSION_END("SessionEnd");

    private final String wire;

    HookEvent(String wire) {
        this.wire = wire;
    }

    /** Returns the canonical wire event name expected by host hook contracts. */
    public String wire() {
        return wire;
    }

    /** Parses a raw wire event name into a known {@link HookEvent}, returning empty for unrecognized values. */
    public static Optional<HookEvent> fromWire(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        String trimmed = raw.trim();
        for (HookEvent candidate : values()) {
            if (candidate.wire.equals(trimmed)) {
                return Optional.of(candidate);
            }
        }
        return Optional.empty();
    }
}
