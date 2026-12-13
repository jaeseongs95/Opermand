package io.github.jaeseongs95.opermand.desktop.session;

import com.fasterxml.jackson.annotation.JsonValue;

/**
 * Lifecycle state of a desktop session exposed on snapshots and action outcomes.
 */
public enum DesktopSessionState {
    OPEN("open"),
    CLOSED("closed");

    private final String wire;

    DesktopSessionState(String wire) {
        this.wire = wire;
    }

    @JsonValue
    public String wire() {
        return wire;
    }
}
