package io.github.jaeseongs95.opermand.app.target;

/** Machine-readable failure codes for dynamic target management operations. */
public enum TargetManagementError {
    ALREADY_EXISTS,
    NOT_FOUND,
    BUSY,
    REVISION_CONFLICT,
    INVALID_CONFIG,
    PROFILE_IN_USE,
    SECRET_ERROR
}
