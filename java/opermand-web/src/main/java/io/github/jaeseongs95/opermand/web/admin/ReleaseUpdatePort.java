package io.github.jaeseongs95.opermand.web.admin;

/**
 * Extension port for one-click self-update ({@code POST /api/version/update}) and capability reporting on {@code GET /api/version}.
 */
public interface ReleaseUpdatePort {

    SelfUpdateCapability capability();

    SelfUpdateResult triggerUpdate(String expectedTag);

    record SelfUpdateCapability(boolean supported, String reason) {
    }

    record SelfUpdateResult(
        String status,
        String fromVersion,
        String toVersion,
        String message,
        boolean restartScheduled
    ) {
    }
}
