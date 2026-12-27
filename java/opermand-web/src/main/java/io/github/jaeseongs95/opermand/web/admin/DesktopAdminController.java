package io.github.jaeseongs95.opermand.web.admin;

import java.util.Objects;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import io.github.jaeseongs95.opermand.domain.desktop.DesktopAdminAction;
import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.web.error.AdminApiErrorCode;
import io.github.jaeseongs95.opermand.web.presentation.AdminApiException;
import io.github.jaeseongs95.opermand.web.security.AdminPrincipal;

/**
 * Optional {@code POST /api/desktop/(open|status|observe|input|authenticate|close)} endpoints ({@code auth30: owner}).
 * Registered ONLY when a {@link DesktopAdminPort} bean exists.
 */
@RestController
@ConditionalOnBean(DesktopAdminPort.class)
public class DesktopAdminController {

    private static final int MAX_DESKTOP_BODY_BYTES = 65_536;

    private final DesktopAdminPort desktopPort;
    private final Digester digester;
    private final AdminRequestHelper helper;

    public DesktopAdminController(DesktopAdminPort desktopPort, Digester digester, AdminRequestHelper helper) {
        this.desktopPort = Objects.requireNonNull(desktopPort, "desktopPort");
        this.digester = Objects.requireNonNull(digester, "digester");
        this.helper = Objects.requireNonNull(helper, "helper");
    }

    @PostMapping("/api/desktop/{action:open|status|observe|input|authenticate|close}")
    public DesktopAdminPort.DesktopActionView handleDesktop(
        @PathVariable("action") String action,
        HttpServletRequest request,
        Authentication authentication
    ) {
        DesktopAdminAction resolvedAction = DesktopAdminAction.fromWire(action)
            .orElseThrow(() -> new AdminApiException(HttpStatus.BAD_REQUEST, DesktopErrorCode.DESKTOP_INVALID_INPUT.name()));
        helper.requireNoQueryString(request, DesktopErrorCode.DESKTOP_INVALID_INPUT.name());
        if (resolvedAction.requiresStepUp()) {
            helper.requireStepUp(request, authentication);
        }
        helper.requireContentTypeAndEncoding(request, "application/json", false, AdminApiErrorCode.JSON_REQUIRED.wireCode());
        JsonNode body = helper.readJsonObject(
            request,
            MAX_DESKTOP_BODY_BYTES,
            AdminApiErrorCode.DESKTOP_BODY_TOO_LARGE.wireCode(),
            DesktopErrorCode.DESKTOP_INVALID_INPUT.name()
        );
        if (body.has("ownerId")) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, DesktopErrorCode.DESKTOP_INVALID_INPUT.name());
        }
        AdminPrincipal principal = helper.reverifyPrincipal(request, authentication, AdminApiErrorCode.OWNER_REAUTH_REQUIRED.wireCode());
        String subject = switch (principal) {
            case AdminPrincipal.OwnerToken ignored -> "owner-token";
            case AdminPrincipal.OperatorToken ignored -> "operator-token";
            case AdminPrincipal.ViewerToken ignored -> "viewer-token";
            case AdminPrincipal.OwnerSession session -> "owner-session:" + session.subject();
            case AdminPrincipal.Device device -> "device:" + device.tokenId().value();
        };
        String derivedOwnerId = "admin:" + digester.digestUtf8(subject).hex();
        return desktopPort.handle(resolvedAction.wireName(), body, derivedOwnerId);
    }
}
