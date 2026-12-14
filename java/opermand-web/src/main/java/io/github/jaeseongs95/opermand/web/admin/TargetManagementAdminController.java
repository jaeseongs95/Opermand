package io.github.jaeseongs95.opermand.web.admin;

import java.util.Locale;
import java.util.Objects;
import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.app.target.ProfileMode;
import io.github.jaeseongs95.opermand.app.target.SecretUpdateAction;
import io.github.jaeseongs95.opermand.app.target.TargetManagementException;
import io.github.jaeseongs95.opermand.app.target.TargetManagementPort;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.target.AuthMethod;
import io.github.jaeseongs95.opermand.domain.target.DesktopBackend;
import io.github.jaeseongs95.opermand.domain.target.DesktopGeometry;
import io.github.jaeseongs95.opermand.domain.target.DesktopSettings;
import io.github.jaeseongs95.opermand.domain.target.SecretReference;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.Toggle;
import io.github.jaeseongs95.opermand.web.error.AdminApiErrorCode;
import io.github.jaeseongs95.opermand.web.presentation.AdminApiException;

/**
 * Owner-only Admin Console API for dynamic target server attachment, editing, live hot-reload,
 * SSH connection testing, and safe detachment ({@code /api/targets/manage/**}).
 */
@RestController
@ConditionalOnBean(TargetManagementPort.class)
public class TargetManagementAdminController {

    private static final int MAX_BODY_BYTES = 65_536;

    private static final Set<String> ATTACH_OPTIONAL_KEYS = Set.of(
        "displayName", "enabled", "profileMode",
        "host", "port", "user", "trustedHostKey", "via", "auth", "keyRef", "workdir",
        "cert", "keychainEntry", "tty", "privateKey", "password", "passphrase",
        "readProfile", "writeProfile",
        "allowedRoot", "posixPython", "windowsWorkdir", "windowsPython",
        "queueCapacity", "maxConcurrency", "desktop"
    );

    private static final Set<String> ATTACH_REQUIRED_KEYS = Set.of("expectedVersion", "targetId", "os");

    private static final Set<String> UPDATE_REQUIRED_KEYS = Set.of("expectedVersion", "os");

    private static final Set<String> UPDATE_OPTIONAL_KEYS = Set.of(
        "displayName", "enabled", "profileMode",
        "host", "port", "user", "trustedHostKey", "via", "auth", "keyRef", "workdir",
        "cert", "keychainEntry", "tty",
        "privateKeyAction", "privateKey", "passwordAction", "password", "passphraseAction", "passphrase",
        "readProfile", "writeProfile",
        "allowedRoot", "posixPython", "windowsWorkdir", "windowsPython",
        "queueCapacity", "maxConcurrency"
    );

    private final TargetManagementPort port;
    private final AdminRequestHelper helper;

    public TargetManagementAdminController(TargetManagementPort port, AdminRequestHelper helper) {
        this.port = Objects.requireNonNull(port, "port");
        this.helper = Objects.requireNonNull(helper, "helper");
    }

    @GetMapping("/api/targets/manage")
    public TargetManagementPort.ManagedInventoryView listManagedTargets(HttpServletRequest request) {
        helper.requireNoQueryString(request, AdminApiErrorCode.INVALID_TARGET_CONFIG.wireCode());
        try {
            return port.list();
        } catch (TargetManagementException ex) {
            throw translate(ex);
        }
    }

    @PostMapping("/api/targets/manage")
    public ResponseEntity<TargetManagementPort.ManagedTargetMutationResult> attachTarget(
        HttpServletRequest request,
        Authentication authentication
    ) {
        helper.requireNoQueryString(request, AdminApiErrorCode.INVALID_TARGET_CONFIG.wireCode());
        helper.requireStepUp(request, authentication);
        helper.requireContentTypeAndEncoding(request, "application/json", false, AdminApiErrorCode.JSON_REQUIRED.wireCode());
        JsonNode body = helper.readJsonObject(
            request,
            MAX_BODY_BYTES,
            AdminApiErrorCode.TARGET_BODY_TOO_LARGE.wireCode(),
            AdminApiErrorCode.INVALID_JSON.wireCode()
        );
        helper.requireExactOrAllowedKeys(
            body,
            ATTACH_REQUIRED_KEYS,
            ATTACH_OPTIONAL_KEYS,
            AdminApiErrorCode.INVALID_TARGET_CONFIG.wireCode()
        );

        TargetManagementPort.AttachTargetCommand command = parseAttachCommand(body);
        String actor = helper.ownerIdOf(authentication).value();
        try {
            TargetManagementPort.ManagedTargetMutationResult result = port.attach(command, actor);
            return ResponseEntity.status(HttpStatus.CREATED).body(result);
        } catch (TargetManagementException ex) {
            throw translate(ex);
        }
    }

    @PutMapping("/api/targets/manage/{id:[a-z][a-z0-9_-]{0,31}}")
    public TargetManagementPort.ManagedTargetMutationResult updateTarget(
        @PathVariable("id") String id,
        HttpServletRequest request,
        Authentication authentication
    ) {
        helper.requireNoQueryString(request, AdminApiErrorCode.INVALID_TARGET_CONFIG.wireCode());
        helper.requireStepUp(request, authentication);
        helper.requireContentTypeAndEncoding(request, "application/json", false, AdminApiErrorCode.JSON_REQUIRED.wireCode());
        JsonNode body = helper.readJsonObject(
            request,
            MAX_BODY_BYTES,
            AdminApiErrorCode.TARGET_BODY_TOO_LARGE.wireCode(),
            AdminApiErrorCode.INVALID_JSON.wireCode()
        );
        helper.requireExactOrAllowedKeys(
            body,
            UPDATE_REQUIRED_KEYS,
            UPDATE_OPTIONAL_KEYS,
            AdminApiErrorCode.INVALID_TARGET_CONFIG.wireCode()
        );

        TargetId targetId = parsePathTargetId(id);
        TargetManagementPort.UpdateTargetCommand command = parseUpdateCommand(body);
        String actor = helper.ownerIdOf(authentication).value();
        try {
            return port.update(targetId, command, actor);
        } catch (TargetManagementException ex) {
            throw translate(ex);
        }
    }

    @DeleteMapping("/api/targets/manage/{id:[a-z][a-z0-9_-]{0,31}}")
    public TargetManagementPort.ManagedTargetDeleteResult detachTarget(
        @PathVariable("id") String id,
        @RequestParam(name = "expectedVersion") String expectedVersionRaw,
        HttpServletRequest request,
        Authentication authentication
    ) {
        helper.validateAllowedSingleParams(request, Set.of("expectedVersion"), AdminApiErrorCode.INVALID_TARGET_CONFIG.wireCode());
        helper.requireStepUp(request, authentication);

        TargetId targetId = parsePathTargetId(id);
        long expectedVersion;
        try {
            expectedVersion = Long.parseLong(expectedVersionRaw);
        } catch (NumberFormatException ex) {
            throw invalidConfig("expectedVersion must be a positive integer", ex);
        }
        String actor = helper.ownerIdOf(authentication).value();
        try {
            return port.detach(targetId, expectedVersion, actor);
        } catch (TargetManagementException ex) {
            throw translate(ex);
        }
    }

    @PostMapping("/api/targets/manage/{id:[a-z][a-z0-9_-]{0,31}}/test")
    public TargetManagementPort.TargetConnectionTestView testTargetConnection(
        @PathVariable("id") String id,
        HttpServletRequest request,
        Authentication authentication
    ) {
        helper.requireNoQueryString(request, AdminApiErrorCode.INVALID_TARGET_CONFIG.wireCode());
        helper.requireStepUp(request, authentication);

        TargetId targetId = parsePathTargetId(id);
        String actor = helper.ownerIdOf(authentication).value();
        try {
            return port.testConnection(targetId, actor);
        } catch (TargetManagementException ex) {
            throw translate(ex);
        }
    }

    private static TargetId parsePathTargetId(String id) {
        try {
            return new TargetId(id);
        } catch (IllegalArgumentException ex) {
            throw invalidConfig(ex.getMessage(), ex);
        }
    }

    private static TargetManagementPort.AttachTargetCommand parseAttachCommand(JsonNode body) {
        long expectedVersion = requireLong(body, "expectedVersion");
        String targetId = requireString(body, "targetId");
        String displayName = optionalString(body, "displayName");
        TargetOs os = parseOs(requireString(body, "os"));
        boolean enabled = optionalBoolean(body, "enabled", true);
        ProfileMode profileMode = parseProfileMode(optionalString(body, "profileMode"));
        int port = optionalInt(body, "port", 22);
        AuthMethod auth = parseAuthMethod(optionalString(body, "auth"));
        boolean cert = optionalBoolean(body, "cert", false);
        boolean tty = optionalBoolean(body, "tty", false);

        return new TargetManagementPort.AttachTargetCommand(
            expectedVersion,
            targetId,
            displayName,
            os,
            enabled,
            profileMode,
            optionalString(body, "host"),
            port,
            optionalString(body, "user"),
            optionalString(body, "trustedHostKey"),
            optionalString(body, "via"),
            auth,
            optionalString(body, "keyRef"),
            optionalString(body, "workdir"),
            cert,
            optionalString(body, "keychainEntry"),
            tty,
            optionalSecret(body, "privateKey"),
            optionalSecret(body, "password"),
            optionalSecret(body, "passphrase"),
            optionalString(body, "readProfile"),
            optionalString(body, "writeProfile"),
            optionalString(body, "allowedRoot"),
            optionalString(body, "posixPython"),
            optionalString(body, "windowsWorkdir"),
            optionalString(body, "windowsPython"),
            optionalInteger(body, "queueCapacity"),
            optionalInteger(body, "maxConcurrency"),
            parseDesktop(body.get("desktop"))
        );
    }

    private static TargetManagementPort.UpdateTargetCommand parseUpdateCommand(JsonNode body) {
        long expectedVersion = requireLong(body, "expectedVersion");
        String displayName = optionalString(body, "displayName");
        TargetOs os = parseOs(requireString(body, "os"));
        boolean enabled = optionalBoolean(body, "enabled", true);
        ProfileMode profileMode = parseNullableProfileMode(optionalString(body, "profileMode"));
        int port = optionalInt(body, "port", 22);
        AuthMethod auth = parseAuthMethod(optionalString(body, "auth"));
        boolean cert = optionalBoolean(body, "cert", false);
        boolean tty = optionalBoolean(body, "tty", false);

        return new TargetManagementPort.UpdateTargetCommand(
            expectedVersion,
            displayName,
            os,
            enabled,
            profileMode,
            optionalString(body, "host"),
            port,
            optionalString(body, "user"),
            optionalString(body, "trustedHostKey"),
            optionalString(body, "via"),
            auth,
            optionalString(body, "keyRef"),
            optionalString(body, "workdir"),
            cert,
            optionalString(body, "keychainEntry"),
            tty,
            parseSecretAction(optionalString(body, "privateKeyAction")),
            optionalSecret(body, "privateKey"),
            parseSecretAction(optionalString(body, "passwordAction")),
            optionalSecret(body, "password"),
            parseSecretAction(optionalString(body, "passphraseAction")),
            optionalSecret(body, "passphrase"),
            optionalString(body, "readProfile"),
            optionalString(body, "writeProfile"),
            optionalString(body, "allowedRoot"),
            optionalString(body, "posixPython"),
            optionalString(body, "windowsWorkdir"),
            optionalString(body, "windowsPython"),
            optionalInteger(body, "queueCapacity"),
            optionalInteger(body, "maxConcurrency")
        );
    }

    private static long requireLong(JsonNode body, String field) {
        JsonNode node = body.get(field);
        if (node == null || !node.canConvertToLong() || node.isBoolean() || node.isString()) {
            throw invalidConfig(field + " must be an integer");
        }
        return node.asLong();
    }

    private static String requireString(JsonNode body, String field) {
        JsonNode node = body.get(field);
        if (node == null || !node.isString()) {
            throw invalidConfig(field + " must be a string");
        }
        return node.asString();
    }

    private static DesktopSettings parseDesktop(JsonNode node) {
        if (node == null || node.isNull()) {
            return new DesktopSettings.NoDesktop();
        }
        if (!node.isObject()) {
            throw invalidConfig("desktop must be an object");
        }
        for (String field : node.propertyNames()) {
            if (!Set.of("backend", "enabled", "port", "credentialRef", "width", "height").contains(field)) {
                throw invalidConfig("Unknown field in desktop block: " + field);
            }
        }
        String backendRaw = optionalString(node, "backend");
        boolean enabled = optionalBoolean(node, "enabled", true);
        Integer port = optionalInteger(node, "port");
        String credentialRef = optionalString(node, "credentialRef");
        Integer width = optionalInteger(node, "width");
        Integer height = optionalInteger(node, "height");
        if (backendRaw == null || backendRaw.isBlank()) {
            if (!enabled && port == null && (credentialRef == null || credentialRef.isBlank()) && width == null && height == null) {
                return new DesktopSettings.NoDesktop();
            }
            throw invalidConfig("desktop.backend is required");
        }
        if ((width == null) != (height == null)) {
            throw invalidConfig("desktop.width and desktop.height must be specified together");
        }
        DesktopGeometry geometry;
        DesktopBackend backend;
        try {
            backend = DesktopBackend.fromWire(backendRaw);
            geometry = width != null ? new DesktopGeometry(width, height) : DesktopGeometry.standard();
            return switch (backend) {
                case NONE -> {
                    if (port != null || (credentialRef != null && !credentialRef.isBlank()) || width != null || height != null) {
                        throw invalidConfig("desktop backend 'none' does not accept port, credentialRef, or geometry");
                    }
                    yield new DesktopSettings.NoDesktop();
                }
                case RFB -> {
                    if (credentialRef != null && !credentialRef.isBlank()) {
                        throw invalidConfig("desktop backend 'rfb' does not accept credentialRef");
                    }
                    if (port == null) {
                        throw invalidConfig("desktop backend 'rfb' requires port");
                    }
                    yield new DesktopSettings.AttachedRfb(Toggle.of(enabled), port, geometry);
                }
                case XVNC -> {
                    if (port != null || (credentialRef != null && !credentialRef.isBlank())) {
                        throw invalidConfig("desktop backend 'xvnc' does not accept port or credentialRef");
                    }
                    yield new DesktopSettings.ManagedXvnc(Toggle.of(enabled), geometry);
                }
                case RDP -> {
                    if (port != null) {
                        throw invalidConfig("desktop backend 'rdp' does not accept port");
                    }
                    if (credentialRef == null || credentialRef.isBlank()) {
                        throw invalidConfig("desktop backend 'rdp' requires credentialRef");
                    }
                    yield new DesktopSettings.Rdp(Toggle.of(enabled), SecretReference.parse(credentialRef.trim()), geometry);
                }
            };
        } catch (IllegalArgumentException ex) {
            throw invalidConfig(ex.getMessage(), ex);
        }
    }

    private static String optionalString(JsonNode body, String field) {
        JsonNode node = body.get(field);
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isString()) {
            throw invalidConfig(field + " must be a string");
        }
        return node.asString();
    }

    private static boolean optionalBoolean(JsonNode body, String field, boolean defaultValue) {
        JsonNode node = body.get(field);
        if (node == null || node.isNull()) {
            return defaultValue;
        }
        if (!node.isBoolean()) {
            throw invalidConfig(field + " must be a boolean");
        }
        return node.asBoolean();
    }

    private static int optionalInt(JsonNode body, String field, int defaultValue) {
        Integer value = optionalInteger(body, field);
        return value != null ? value : defaultValue;
    }

    private static Integer optionalInteger(JsonNode body, String field) {
        JsonNode node = body.get(field);
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isIntegralNumber() || !node.canConvertToInt()) {
            throw invalidConfig(field + " must be an integer");
        }
        return node.asInt();
    }

    private static SecretValue optionalSecret(JsonNode body, String field) {
        String raw = optionalString(body, field);
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        return SecretValue.of(raw);
    }

    private static TargetOs parseOs(String raw) {
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "linux" -> TargetOs.LINUX;
            case "windows" -> TargetOs.WINDOWS;
            default -> throw invalidConfig("os must be linux or windows");
        };
    }

    private static ProfileMode parseProfileMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return ProfileMode.DIRECT;
        }
        return parseNullableProfileMode(raw);
    }

    private static ProfileMode parseNullableProfileMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "direct" -> ProfileMode.DIRECT;
            case "existing", "existing_profiles" -> ProfileMode.EXISTING_PROFILES;
            default -> throw invalidConfig("profileMode must be direct or existing");
        };
    }

    private static AuthMethod parseAuthMethod(String raw) {
        if (raw == null || raw.isBlank()) {
            return AuthMethod.KEY;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "agent" -> AuthMethod.AGENT;
            case "key" -> AuthMethod.KEY;
            case "password" -> AuthMethod.PASSWORD;
            case "keychain" -> AuthMethod.KEYCHAIN;
            default -> throw invalidConfig("auth must be agent, key, password, or keychain");
        };
    }

    private static SecretUpdateAction parseSecretAction(String raw) {
        if (raw == null || raw.isBlank()) {
            return SecretUpdateAction.KEEP;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "keep" -> SecretUpdateAction.KEEP;
            case "replace" -> SecretUpdateAction.REPLACE;
            case "clear" -> SecretUpdateAction.CLEAR;
            default -> throw invalidConfig("secret action must be keep, replace, or clear");
        };
    }

    private static AdminApiException invalidConfig(String detail) {
        return new AdminApiException(HttpStatus.BAD_REQUEST, AdminApiErrorCode.INVALID_TARGET_CONFIG.wireCode(), detail);
    }

    private static AdminApiException invalidConfig(String detail, Throwable cause) {
        return new AdminApiException(HttpStatus.BAD_REQUEST, AdminApiErrorCode.INVALID_TARGET_CONFIG.wireCode(), detail, cause);
    }

    private static AdminApiException translate(TargetManagementException ex) {
        return switch (ex.error()) {
            case INVALID_CONFIG -> new AdminApiException(HttpStatus.BAD_REQUEST, AdminApiErrorCode.INVALID_TARGET_CONFIG.wireCode(), ex.getMessage(), ex);
            case NOT_FOUND -> new AdminApiException(HttpStatus.NOT_FOUND, AdminApiErrorCode.TARGET_NOT_FOUND.wireCode(), ex.getMessage(), ex);
            case ALREADY_EXISTS -> new AdminApiException(HttpStatus.CONFLICT, AdminApiErrorCode.TARGET_ALREADY_EXISTS.wireCode(), ex.getMessage(), ex);
            case BUSY -> new AdminApiException(HttpStatus.CONFLICT, AdminApiErrorCode.TARGET_BUSY.wireCode(), ex.getMessage(), ex);
            case REVISION_CONFLICT -> new AdminApiException(HttpStatus.CONFLICT, RequestErrorCode.TARGET_REVISION_CONFLICT.name(), ex.getMessage(), ex);
            case PROFILE_IN_USE -> new AdminApiException(HttpStatus.CONFLICT, AdminApiErrorCode.PROFILE_IN_USE.wireCode(), ex.getMessage(), ex);
            case SECRET_ERROR -> new AdminApiException(HttpStatus.INTERNAL_SERVER_ERROR, AdminApiErrorCode.TARGET_SECRET_ERROR.wireCode(), ex.getMessage(), ex);
        };
    }
}
