package io.github.jaeseongs95.opermand.client;

import java.util.Optional;

import com.fasterxml.jackson.annotation.JsonValue;

/** Supported AI coding host environments integrated with {@code opermand-client}. */
public enum HostKind {
    CLAUDE_CODE("claude-code"),
    CODEX("codex"),
    ANTIGRAVITY("antigravity");

    private final String wireValue;

    HostKind(String wireValue) {
        this.wireValue = wireValue;
    }

    @JsonValue
    public String wireValue() {
        return wireValue;
    }

    public static Optional<HostKind> fromWireValue(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        return switch (raw) {
            case "claude-code" -> Optional.of(CLAUDE_CODE);
            case "codex" -> Optional.of(CODEX);
            case "antigravity" -> Optional.of(ANTIGRAVITY);
            default -> Optional.empty();
        };
    }

    public static HostKind requireWireValue(String raw, String errorPrefix) {
        return fromWireValue(raw)
            .orElseThrow(() -> new IllegalArgumentException(errorPrefix + ": " + raw));
    }
}
