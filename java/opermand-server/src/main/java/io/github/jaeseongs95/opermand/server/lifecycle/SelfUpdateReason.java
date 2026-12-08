package io.github.jaeseongs95.opermand.server.lifecycle;

/**
 * Closed wire status and refusal reason codes produced by {@link PortalReleaseUpdater}.
 */
public enum SelfUpdateReason {

    READY,
    RESTARTING,
    WINDOWS_SERVICE_MANUAL_UPDATE,
    NO_SUPERVISOR,
    TARGET_JAR_NOT_RESOLVED,
    SYMLINK_NOT_ALLOWED,
    TARGET_JAR_NOT_WRITABLE,
    UPDATE_IN_PROGRESS,
    RESTART_BUSY,
    NO_UPDATE_AVAILABLE,
    RELEASE_VERSION_CHANGED,
    RELEASE_CHECKSUM_MISMATCH,
    RELEASE_CHECKSUMS_INVALID,
    RELEASE_JAR_INVALID,
    RELEASE_ASSET_TOO_LARGE,
    RELEASE_HOST_REJECTED,
    RELEASE_DOWNLOAD_FAILED;

    public String code() {
        return name();
    }
}
