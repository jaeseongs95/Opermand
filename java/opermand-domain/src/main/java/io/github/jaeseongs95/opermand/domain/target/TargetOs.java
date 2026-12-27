package io.github.jaeseongs95.opermand.domain.target;

import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;
import java.util.Optional;

/** The operating system family of a target, chosen by the administrator (2.x target-platform.mjs:6). The wire values are {@code linux} and {@code windows}. */
public enum TargetOs {
    LINUX, WINDOWS;

    @JsonValue
    public String wire() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** Parses a case-insensitive wire value ({@code linux} or {@code windows}) into a {@link TargetOs}. */
    public static Optional<TargetOs> fromWire(String raw) {
        if (raw == null || raw.isEmpty()) {
            return Optional.empty();
        }
        String normalized = raw.toLowerCase(Locale.ROOT);
        for (TargetOs os : values()) {
            if (os.wire().equals(normalized)) {
                return Optional.of(os);
            }
        }
        return Optional.empty();
    }
}
