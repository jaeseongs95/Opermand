package io.github.jaeseongs95.opermand.app.artifact;

/** Lifecycle state of a persisted {@code staged_remove} record (stage 4 design B-14). */
public enum StagedRemoveState {
    RESERVED,
    SETTLED
}
