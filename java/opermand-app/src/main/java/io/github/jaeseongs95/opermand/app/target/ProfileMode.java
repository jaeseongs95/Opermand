package io.github.jaeseongs95.opermand.app.target;

/** How a target's read and write SSH profiles are associated. */
public enum ProfileMode {
    /** Admin Console manages dedicated {@code <targetId>_ro} and {@code <targetId>_rw} SSH profiles. */
    DIRECT,
    /** Target references existing profile aliases defined in configuration or other targets. */
    EXISTING_PROFILES
}
