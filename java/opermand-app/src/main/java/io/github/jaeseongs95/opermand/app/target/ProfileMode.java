package io.github.jaeseongs95.opermand.app.target;

/** How a target's read and write SSH profiles are associated. */
public enum ProfileMode {
    /** Admin Console manages dedicated {@code <targetId>_ro} and {@code <targetId>_rw} SSH profiles. */
    DIRECT("direct"),
    /** Target references existing profile aliases defined in configuration or other targets. */
    EXISTING_PROFILES("existing");

    private final String wire;

    ProfileMode(String wire) {
        this.wire = wire;
    }

    /** Returns the canonical wire representation of this profile mode. */
    public String wire() {
        return wire;
    }
}
