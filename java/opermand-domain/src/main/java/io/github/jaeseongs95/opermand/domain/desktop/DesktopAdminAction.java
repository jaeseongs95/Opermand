package io.github.jaeseongs95.opermand.domain.desktop;

import java.util.Optional;

/**
 * Closed set of remote desktop management actions on the Admin HTTP API and handler contract.
 */
public enum DesktopAdminAction {

    OPEN("open", true),
    STATUS("status", false),
    OBSERVE("observe", false),
    INPUT("input", true),
    AUTHENTICATE("authenticate", true),
    CLOSE("close", false);

    private final String wireName;
    private final boolean stepUpRequired;

    DesktopAdminAction(String wireName, boolean stepUpRequired) {
        this.wireName = wireName;
        this.stepUpRequired = stepUpRequired;
    }

    /** Returns the canonical wire action segment used in Admin desktop endpoints. */
    public String wireName() {
        return wireName;
    }

    /** Returns whether this action requires interactive step-up authentication. */
    public boolean requiresStepUp() {
        return stepUpRequired;
    }

    /** Parses a wire action segment into a {@link DesktopAdminAction}, or empty when unrecognized. */
    public static Optional<DesktopAdminAction> fromWire(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        for (DesktopAdminAction value : values()) {
            if (value.wireName.equals(raw)) {
                return Optional.of(value);
            }
        }
        return Optional.empty();
    }
}
