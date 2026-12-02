package io.github.jaeseongs95.opermand.web.admin;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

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
    public EnvironmentEditorPort.EnvironmentStateView getEnvironment() {
        return editor.get();
    }

    @PostMapping("/api/environment")
    public EnvironmentEditorPort.EnvironmentMutationView saveEnvironment(HttpServletRequest request, Authentication authentication) {
        helper.requireStepUp(request, authentication);
        String json = readValidatedJsonBody(request);
        return editor.save(json);
    }

    @PostMapping("/api/environment/restart")
    public EnvironmentEditorPort.EnvironmentMutationView restartEnvironment(HttpServletRequest request, Authentication authentication) {
        helper.requireStepUp(request, authentication);
        String json = readValidatedJsonBody(request);
        return editor.restart(json);
    }

    private String readValidatedJsonBody(HttpServletRequest request) {
        helper.requireContentTypeAndEncoding(request, "application/json", true, "JSON_REQUIRED");
        byte[] raw = helper.readBoundedBytes(request, MAX_ENV_BODY_BYTES, "OPERATION_TOO_LARGE");
        return new String(raw, StandardCharsets.UTF_8);
    }
}
