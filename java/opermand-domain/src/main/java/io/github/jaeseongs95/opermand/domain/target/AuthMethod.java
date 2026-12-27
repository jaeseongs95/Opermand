package io.github.jaeseongs95.opermand.domain.target;

import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import java.util.Locale;
import java.util.Optional;

/** How a connection profile proves itself to the target (vendor profile schema, config/schema.js:2): by the SSH agent, a key, a password, or the system keychain. */
public enum AuthMethod {
    AGENT("agent"),
    KEY("key"),
    PASSWORD("password"),
    KEYCHAIN("keychain");

    private final String wire;

    AuthMethod(String wire) {
        this.wire = wire;
    }

    /** Returns the canonical lowercase wire value ({@code "agent"}, {@code "key"}, {@code "password"}, or {@code "keychain"}). */
    public String wire() {
        return wire;
    }

    /** Parses an exact lowercase wire value into an {@link AuthMethod}, or empty when unrecognized. */
    public static Optional<AuthMethod> fromWire(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        for (AuthMethod method : values()) {
            if (method.wire.equals(raw)) {
                return Optional.of(method);
            }
        }
        return Optional.empty();
    }

    /** Parses a wire value after trimming surrounding whitespace and folding ASCII case, or empty when unrecognized. */
    public static Optional<AuthMethod> fromWireIgnoreCase(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        String trimmed = new Utf8Text(raw).trimmed().value();
        if (trimmed.isEmpty()) {
            return Optional.empty();
        }
        return fromWire(trimmed.toLowerCase(Locale.ROOT));
    }
}
