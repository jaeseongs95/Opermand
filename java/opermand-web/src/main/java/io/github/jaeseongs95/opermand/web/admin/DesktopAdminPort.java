package io.github.jaeseongs95.opermand.web.admin;

import tools.jackson.databind.JsonNode;

/**
 * Optional extension port for {@code POST /api/desktop/(open|status|observe|input|authenticate|close)}.
 * When absent, {@link DesktopAdminController} is not registered and {@code /api/desktop/*} answers 404 ({@code S4-AD-05}).
 */
public interface DesktopAdminPort {

    DesktopActionView handle(String action, JsonNode payload, String derivedOwnerId);

    record DesktopActionView(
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
}
