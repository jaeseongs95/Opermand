package io.github.jaeseongs95.opermand.desktop.runtime;

/**
 * Action outcome matching the 8-field contract of {@code DesktopAdminPort.DesktopActionView}.
 */
public record DesktopActionOutcome(
    String action,
    String sessionId,
    Long epoch,
    String state,
    String targetId,
    String targetRevision,
    Long expiresAt,
    String detail
) {
}
