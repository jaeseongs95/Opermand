package io.github.jaeseongs95.opermand.desktop.runtime;

import io.github.jaeseongs95.opermand.desktop.session.DesktopSessionState;

/**
 * Action outcome matching the 8-field contract of {@code DesktopAdminPort.DesktopActionView}.
 */
public record DesktopActionOutcome(
    String action,
    String sessionId,
    Long epoch,
    DesktopSessionState state,
    String targetId,
    String targetRevision,
    Long expiresAt,
    String detail
) {
}
