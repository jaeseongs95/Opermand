package io.github.jaeseongs95.opermand.web.admin;

import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.web.error.AdminApiErrorCode;

/**
 * Optional {@code GET /api/environment}, {@code POST /api/environment}, and {@code POST /api/environment/restart}
 * endpoints ({@code auth30: owner}). Registered ONLY when an {@link EnvironmentEditorPort} bean exists.
 */
@RestController
@ConditionalOnBean(EnvironmentEditorPort.class)
public class EnvironmentAdminController {

    private static final int MAX_ENV_BODY_BYTES = 32_768;

    private final EnvironmentEditorPort editor;
    private final AdminRequestHelper helper;

    public EnvironmentAdminController(EnvironmentEditorPort editor, AdminRequestHelper helper) {
        this.editor = Objects.requireNonNull(editor, "editor");
        this.helper = Objects.requireNonNull(helper, "helper");
    }

    @GetMapping("/api/environment")
    public EnvironmentEditorPort.EnvironmentStateView getEnvironment(HttpServletRequest request) {
        helper.requireNoQueryString(request, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        return editor.get();
    }

    @PostMapping("/api/environment")
    public EnvironmentEditorPort.EnvironmentMutationView saveEnvironment(HttpServletRequest request, Authentication authentication) {
        helper.requireNoQueryString(request, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        helper.requireStepUp(request, authentication);
        String json = readValidatedJsonBody(request);
        helper.reverifyPrincipal(request, authentication, AdminApiErrorCode.OWNER_REAUTH_REQUIRED.wireCode());
        if (modifiesOAuthKey(json)) {
            helper.requireBrowserOwnerSession(authentication);
        }
        return editor.save(json);
    }

    @PostMapping("/api/environment/restart")
    public EnvironmentEditorPort.EnvironmentMutationView restartEnvironment(HttpServletRequest request, Authentication authentication) {
        helper.requireNoQueryString(request, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        helper.requireStepUp(request, authentication);
        String json = readValidatedJsonBody(request);
        helper.reverifyPrincipal(request, authentication, AdminApiErrorCode.OWNER_REAUTH_REQUIRED.wireCode());
        return editor.restart(json);
    }

    private String readValidatedJsonBody(HttpServletRequest request) {
        helper.requireContentTypeAndEncoding(request, "application/json", false, AdminApiErrorCode.JSON_REQUIRED.wireCode());
        byte[] raw = helper.readBoundedBytes(request, MAX_ENV_BODY_BYTES, OperationErrorCode.OPERATION_TOO_LARGE.name());
        return AdminRequestHelper.decodeStrictUtf8(raw, AdminApiErrorCode.INVALID_JSON.wireCode());
    }

    private boolean modifiesOAuthKey(String rawJson) {
        JsonNode root = helper.parseJsonObject(rawJson, AdminApiErrorCode.INVALID_JSON.wireCode());
        JsonNode changes = root.get("changes");
        if (changes == null || !changes.isObject()) {
            return false;
        }
        for (Map.Entry<String, JsonNode> entry : changes.properties()) {
            String normalizedKey = entry.getKey().trim().toUpperCase(Locale.ROOT);
            if (normalizedKey.startsWith("BRIDGE_OAUTH_") || normalizedKey.startsWith("BRIDGE_ADMIN_OAUTH_")) {
                return true;
            }
        }
        return false;
    }
}
