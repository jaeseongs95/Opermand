package io.github.jaeseongs95.opermand.app.target;

/** Provenance of a target or SSH connection profile row. */
public enum TargetOrigin {
    BOOTSTRAP("bootstrap"),
    MANAGED("managed");

    private final String wire;

    TargetOrigin(String wire) {
        this.wire = wire;
    }

    /** Returns the canonical wire representation of this origin. */
    public String wire() {
        return wire;
    }
}
