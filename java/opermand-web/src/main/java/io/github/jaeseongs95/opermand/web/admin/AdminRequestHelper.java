package io.github.jaeseongs95.opermand.web.admin;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.regex.Pattern;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.capacity.ConfiguredTargets;
import io.github.jaeseongs95.opermand.app.device.DeviceTokenService;
import io.github.jaeseongs95.opermand.app.device.DeviceTokenVerification;
import io.github.jaeseongs95.opermand.app.session.AdminSessionFamily;
import io.github.jaeseongs95.opermand.app.target.TargetSource;
import io.github.jaeseongs95.opermand.domain.classify.CommandClass;
import io.github.jaeseongs95.opermand.domain.classify.CommandClassifier;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.CommandInput;
import io.github.jaeseongs95.opermand.domain.operation.DownloadInput;
import io.github.jaeseongs95.opermand.domain.operation.Elevation;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OverwriteMode;
import io.github.jaeseongs95.opermand.domain.operation.SourceInput;
import io.github.jaeseongs95.opermand.domain.operation.UploadInput;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.domain.target.TargetLookup;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.web.error.AdminApiErrorCode;
import io.github.jaeseongs95.opermand.web.presentation.AdminApiException;
import io.github.jaeseongs95.opermand.web.security.AdminPersistentSessionService;
import io.github.jaeseongs95.opermand.web.security.AdminPrincipal;
import io.github.jaeseongs95.opermand.web.security.AdminRequestPolicy;
import io.github.jaeseongs95.opermand.web.security.BearerTokenAuthenticationProvider;
import io.github.jaeseongs95.opermand.web.security.BrowserSessionAdapter;
import io.github.jaeseongs95.opermand.web.security.WebLayerErrorCode;
import io.github.jaeseongs95.opermand.web.security.WebSecuritySettings;

/**
 * Shared HTTP request parsing, bounded body reading, query validation, target resolution, and post-body / post-wait
 * principal re-authorization helper for {@code web.admin} controllers.
 */
public class AdminRequestHelper {

    public static final Pattern OPERATION_KEY_PATTERN = Pattern.compile("^[A-Za-z0-9_.:-]{16,128}$");
    public static final Pattern TARGET_ID_PATTERN = Pattern.compile("^[a-z][a-z0-9_-]{0,31}$");
    public static final Pattern HEX64_PATTERN = Pattern.compile("^[a-f0-9]{64}$");
    public static final Pattern WAIT_MS_PATTERN = Pattern.compile("^(0|[1-9][0-9]{0,4})$");

    private final JsonMapper jsonMapper;
    private final DeviceTokenService deviceTokens;
    private final BrowserSessionAdapter sessionAdapter;
    private final WebSecuritySettings securitySettings;
    private final ConfiguredTargets configuredTargets;
    private final TargetSource targetSource;
    private final AdminPersistentSessionService persistentSessionService;

    public AdminRequestHelper(
        JsonMapper jsonMapper,
        DeviceTokenService deviceTokens,
        BrowserSessionAdapter sessionAdapter,
        WebSecuritySettings securitySettings,
        ConfiguredTargets configuredTargets,
        TargetSource targetSource
    ) {
        this(jsonMapper, deviceTokens, sessionAdapter, securitySettings, configuredTargets, targetSource, (AdminPersistentSessionService) null);
    }

    public AdminRequestHelper(
        JsonMapper jsonMapper,
        DeviceTokenService deviceTokens,
        BrowserSessionAdapter sessionAdapter,
        WebSecuritySettings securitySettings,
        ConfiguredTargets configuredTargets,
        TargetSource targetSource,
        ObjectProvider<AdminPersistentSessionService> persistentSessionServiceProvider
    ) {
        this(
            jsonMapper,
            deviceTokens,
            sessionAdapter,
            securitySettings,
            configuredTargets,
            targetSource,
            persistentSessionServiceProvider != null ? persistentSessionServiceProvider.getIfAvailable() : null
        );
    }

    public AdminRequestHelper(
        JsonMapper jsonMapper,
        DeviceTokenService deviceTokens,
        BrowserSessionAdapter sessionAdapter,
        WebSecuritySettings securitySettings,
        ConfiguredTargets configuredTargets,
        TargetSource targetSource,
        AdminPersistentSessionService persistentSessionService
    ) {
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper");
        this.deviceTokens = Objects.requireNonNull(deviceTokens, "deviceTokens");
        this.sessionAdapter = Objects.requireNonNull(sessionAdapter, "sessionAdapter");
        this.securitySettings = Objects.requireNonNull(securitySettings, "securitySettings");
        this.configuredTargets = Objects.requireNonNull(configuredTargets, "configuredTargets");
        this.targetSource = Objects.requireNonNull(targetSource, "targetSource");
        this.persistentSessionService = persistentSessionService;
    }

    /** Extracts the authenticated {@link AdminPrincipal} (including OIDC {@link OidcUser} owner sessions) or throws 401 {@code UNAUTHENTICATED}. */
    public AdminPrincipal requirePrincipal(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            throw new AdminApiException(HttpStatus.UNAUTHORIZED, WebLayerErrorCode.UNAUTHENTICATED.name());
        }
        Object raw = authentication.getPrincipal();
        if (raw instanceof AdminPrincipal principal) {
            return principal;
        }
        if (raw instanceof OidcUser oidcUser && hasOwnerRole(authentication)) {
            String subject = oidcUser.getSubject();
            if (subject != null && !subject.isBlank()) {
                return new AdminPrincipal.OwnerSession(subject.trim());
            }
        }
        throw new AdminApiException(HttpStatus.UNAUTHORIZED, WebLayerErrorCode.UNAUTHENTICATED.name());
    }

    private static boolean hasOwnerRole(Authentication authentication) {
        return authentication.getAuthorities().stream()
            .anyMatch(authority -> BearerTokenAuthenticationProvider.ROLE_OWNER.equals(authority.getAuthority()));
    }

    /** Extracts an interactive browser {@link AdminPrincipal.OwnerSession}, rejecting static tokens and non-owner principals with 403 {@code FORBIDDEN}. */
    public AdminPrincipal.OwnerSession requireBrowserOwnerSession(Authentication authentication) {
        AdminPrincipal principal = requirePrincipal(authentication);
        if (principal instanceof AdminPrincipal.OwnerSession ownerSession) {
            return ownerSession;
        }
        throw new AdminApiException(HttpStatus.FORBIDDEN, WebLayerErrorCode.FORBIDDEN.name());
    }

    /** Returns the canonical {@link OwnerId} for audit/staging attribution. */
    public OwnerId ownerIdOf(Authentication authentication) {
        return new OwnerId(requirePrincipal(authentication).ownerIdentity());
    }

    /** Returns the device's {@link OwnerId} when authenticated as a scoped {@link AdminPrincipal.Device}, or {@code null} for owner principals. */
    public OwnerId deviceOwnerOrNull(Authentication authentication) {
        AdminPrincipal principal = requirePrincipal(authentication);
        return principal instanceof AdminPrincipal.Device ? new OwnerId(principal.ownerIdentity()) : null;
    }

    /**
     * Re-verifies the caller's credentials after reading a request body or completing a long wait, rejecting revoked
     * device tokens or invalidated sessions with {@code refusalCode} ({@code ARTIFACT_AUTHORIZATION_CHANGED} / {@code OWNER_REAUTH_REQUIRED}).
     */
    public AdminPrincipal reverifyPrincipal(HttpServletRequest request, Authentication authentication, String refusalCode) {
        AdminPrincipal principal = requirePrincipal(authentication);
        boolean stillValid = switch (principal) {
            case AdminPrincipal.OwnerToken ignored -> {
                String token = AdminRequestPolicy.extractBearerToken(request);
                yield token != null && securitySettings.matchesAdminToken(token);
            }
            case AdminPrincipal.OperatorToken ignored -> {
                String token = AdminRequestPolicy.extractBearerToken(request);
                yield token != null && securitySettings.matchesOperatorToken(token);
            }
            case AdminPrincipal.ViewerToken ignored -> {
                String token = AdminRequestPolicy.extractBearerToken(request);
                yield token != null && securitySettings.matchesViewerToken(token);
            }
            case AdminPrincipal.Device device -> {
                String token = AdminRequestPolicy.extractBearerToken(request);
                yield token != null
                    && deviceTokens.verify(token) instanceof DeviceTokenVerification.Valid valid
                    && valid.id().equals(device.tokenId());
            }
            case AdminPrincipal.OwnerSession ignored -> {
                AdminSessionFamily rec = AdminPersistentSessionService.currentRecord(request).orElse(null);
                if (rec != null) {
                    yield persistentSessionService == null || persistentSessionService.isFamilyStillActive(rec);
                }
                HttpSession session = request.getSession(false);
                yield session != null && sessionAdapter.isAuthenticatedSession(session) && !sessionAdapter.isExpired(session);
            }
        };
        if (!stillValid) {
            throw new AdminApiException(HttpStatus.UNAUTHORIZED, refusalCode);
        }
        return principal;
    }

    /** Enforces fresh step-up authentication for interactive browser sessions approving high-risk operations. */
    public void requireStepUpIfHighRisk(
        HttpServletRequest request,
        Authentication authentication,
        Operation operation,
        CommandClassifier classifier
    ) {
        if (operation == null || authentication == null || !isHighRisk(operation, classifier)) {
            return;
        }
        requireStepUp(request, authentication);
    }

    /** Enforces fresh step-up authentication for interactive owner browser sessions (persistent cookie or HttpSession). */
    public void requireStepUp(HttpServletRequest request, Authentication authentication) {
        AdminPrincipal principal = requirePrincipal(authentication);
        if (principal instanceof AdminPrincipal.OwnerSession) {
            AdminSessionFamily family = AdminPersistentSessionService.currentRecord(request).orElse(null);
            if (family != null) {
                if (!sessionAdapter.isStepUpFresh(family.authTime(), securitySettings.stepUpWindow())) {
                    throw new AdminApiException(HttpStatus.FORBIDDEN, AdminApiErrorCode.OWNER_REAUTH_REQUIRED.wireCode());
                }
                return;
            }
            HttpSession session = request.getSession(false);
            if (!sessionAdapter.isStepUpFresh(session, securitySettings.stepUpWindow())) {
                throw new AdminApiException(HttpStatus.FORBIDDEN, AdminApiErrorCode.OWNER_REAUTH_REQUIRED.wireCode());
            }
        }
    }

    private static boolean isHighRisk(Operation operation, CommandClassifier classifier) {
        return switch (operation.input()) {
            case SourceInput ignored -> true;
            case UploadInput upload -> upload.overwrite() == OverwriteMode.REPLACE || upload.elevation() == Elevation.SUDO;
            case DownloadInput download -> download.elevation() == Elevation.SUDO;
            case CommandInput command -> {
                CommandClass effective = classifier.classify(command.command())
                    .forMultiline(command.command())
                    .commandClass();
                yield effective.isAtLeast(CommandClass.DESTRUCTIVE);
            }
        };
    }

    /** Rejects any query string on routes that forbid query parameters. */
    public void requireNoQueryString(HttpServletRequest request, String errorCode) {
        String rawQuery = request.getQueryString();
        if (rawQuery != null && !rawQuery.isEmpty()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, errorCode);
        }
    }

    /** Ensures every query parameter is in {@code allowed} and appears at most once. */
    public void validateAllowedSingleParams(HttpServletRequest request, Set<String> allowed, String errorCode) {
        for (Map.Entry<String, String[]> entry : request.getParameterMap().entrySet()) {
            if (!allowed.contains(entry.getKey()) || entry.getValue() == null || entry.getValue().length != 1) {
                throw new AdminApiException(HttpStatus.BAD_REQUEST, errorCode);
            }
        }
    }

    /** Checks {@code Content-Type} strictly equals {@code expectedMediaType} (no parameters when {@code exact} is true) and {@code Content-Encoding} is absent or {@code identity}. */
    public void requireContentTypeAndEncoding(HttpServletRequest request, String expectedMediaType, boolean exact, String errorCode) {
        Enumeration<String> encodings = request.getHeaders(HttpHeaders.CONTENT_ENCODING);
        if (encodings == null) {
            String contentEncoding = request.getHeader(HttpHeaders.CONTENT_ENCODING);
            if (!isAllowedContentEncoding(contentEncoding)) {
                throw new AdminApiException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, errorCode);
            }
        } else {
            int count = 0;
            while (encodings.hasMoreElements()) {
                String contentEncoding = encodings.nextElement();
                count++;
                if (count > 1 || contentEncoding == null || !isAllowedContentEncoding(contentEncoding)) {
                    throw new AdminApiException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, errorCode);
                }
            }
        }
        String contentType = request.getContentType();
        if (contentType == null) {
            throw new AdminApiException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, errorCode);
        }
        String normalized = contentType.trim().toLowerCase(Locale.ROOT);
        if (exact) {
            if (!normalized.equals(expectedMediaType)) {
                throw new AdminApiException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, errorCode);
            }
        } else {
            int semi = normalized.indexOf(';');
            String base = semi >= 0 ? normalized.substring(0, semi).trim() : normalized;
            if (!base.equals(expectedMediaType)) {
                throw new AdminApiException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, errorCode);
            }
        }
    }

    /** Reads up to {@code maxBytes} raw bytes from the servlet input stream, rejecting larger bodies with 413 {@code tooLargeCode}. */
    public byte[] readBoundedBytes(HttpServletRequest request, int maxBytes, String tooLargeCode) {
        long contentLength = request.getContentLengthLong();
        if (contentLength > maxBytes) {
            throw new AdminApiException(HttpStatus.CONTENT_TOO_LARGE, tooLargeCode);
        }
        try (InputStream in = request.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 8192));
            byte[] buf = new byte[8192];
            int total = 0;
            int read;
            while ((read = in.read(buf)) >= 0) {
                total += read;
                if (total > maxBytes) {
                    throw new AdminApiException(HttpStatus.CONTENT_TOO_LARGE, tooLargeCode);
                }
                out.write(buf, 0, read);
            }
            return out.toByteArray();
        } catch (IOException ex) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, AdminApiErrorCode.INVALID_JSON.wireCode(), ex);
        }
    }

    /** Reads and parses a bounded UTF-8 JSON object from the servlet input stream. */
    public JsonNode readJsonObject(HttpServletRequest request, int maxBytes, String tooLargeCode, String invalidJsonCode) {
        byte[] raw = readBoundedBytes(request, maxBytes, tooLargeCode);
        return parseJsonObject(decodeStrictUtf8(raw, invalidJsonCode), invalidJsonCode);
    }

    /** Parses a JSON object string using the shared portal {@link JsonMapper}. */
    public JsonNode parseJsonObject(String text, String invalidJsonCode) {
        JsonNode node;
        try {
            node = jsonMapper.readTree(text);
        } catch (JacksonException ex) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, invalidJsonCode, ex);
        }
        if (node == null || !node.isObject()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, invalidJsonCode);
        }
        return node;
    }

    /** Verifies a JSON object has no unexpected keys. */
    public void requireExactOrAllowedKeys(JsonNode obj, Set<String> required, Set<String> optional, String invalidFieldsCode) {
        for (String key : required) {
            if (!obj.has(key)) {
                throw new AdminApiException(HttpStatus.BAD_REQUEST, invalidFieldsCode);
            }
        }
        for (String key : obj.propertyNames()) {
            if (!required.contains(key) && !optional.contains(key)) {
                throw new AdminApiException(HttpStatus.BAD_REQUEST, invalidFieldsCode);
            }
        }
    }

    /** Extracts an exact 32-bit integral value from {@code node}, or empty when null, non-integral, or out of range. */
    public static OptionalInt exactInt(JsonNode node) {
        if (node == null || !node.isIntegralNumber() || !node.canConvertToInt()) {
            return OptionalInt.empty();
        }
        return OptionalInt.of(node.intValue());
    }

    /** Extracts an exact 64-bit integral value from {@code node}, or empty when null, non-integral, or out of range. */
    public static OptionalLong exactLong(JsonNode node) {
        if (node == null || !node.isIntegralNumber() || !node.canConvertToLong()) {
            return OptionalLong.empty();
        }
        return OptionalLong.of(node.longValue());
    }

    /** Resolves an optional target id (falling back to the default target when omitted) and verifies optional revision. */
    public ResolvedTarget resolveTarget(String rawTargetId, String expectedRevision) {
        if (expectedRevision != null && rawTargetId == null) {
            throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
        }
        String effectiveId = rawTargetId != null ? rawTargetId : resolveDefaultTargetId();
        if (effectiveId == null || !TARGET_ID_PATTERN.matcher(effectiveId).matches()) {
            throw new RequestRefusedException(RequestErrorCode.TARGET_UNAVAILABLE);
        }
        TargetLookup lookup = targetSource.lookup(new TargetId(effectiveId));
        if (!(lookup instanceof TargetLookup.Found found)) {
            throw new RequestRefusedException(RequestErrorCode.TARGET_UNAVAILABLE);
        }
        ResolvedTarget resolved = found.target();
        if (expectedRevision != null) {
            if (!HEX64_PATTERN.matcher(expectedRevision).matches()) {
                throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
            }
            if (!resolved.revision().equals(TargetRevision.of(expectedRevision))) {
                throw new RequestRefusedException(RequestErrorCode.TARGET_REVISION_CONFLICT);
            }
        }
        return resolved;
    }

    /** Resolves a registered target id for read-only filters ({@code /api/pending}, {@code /api/requests}). */
    public TargetId requireRegisteredTargetId(String rawTargetId) {
        if (rawTargetId == null || !TARGET_ID_PATTERN.matcher(rawTargetId).matches()) {
            throw new RequestRefusedException(RequestErrorCode.TARGET_UNAVAILABLE);
        }
        TargetId targetId = new TargetId(rawTargetId);
        if (targetSource.lookup(targetId) instanceof TargetLookup.NotRegistered) {
            throw new RequestRefusedException(RequestErrorCode.TARGET_UNAVAILABLE);
        }
        return targetId;
    }

    /** Parses optional {@code waitMs} query param (0..60000), throwing {@code INVALID_OPERATION_OBSERVER} on bad values. */
    public long parseWaitMs(String rawWaitMs, String errorCode) {
        if (rawWaitMs == null) {
            return 0L;
        }
        if (!WAIT_MS_PATTERN.matcher(rawWaitMs).matches()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, errorCode);
        }
        long waitMs = Long.parseLong(rawWaitMs);
        if (waitMs > 60_000L) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, errorCode);
        }
        return waitMs;
    }

    private String resolveDefaultTargetId() {
        List<Target> entries = configuredTargets.entries();
        if (entries.isEmpty()) {
            return null;
        }
        if (entries.size() == 1) {
            return entries.getFirst().id().value();
        }
        return entries.stream()
            .filter(t -> "default".equals(t.id().value()))
            .findFirst()
            .map(t -> t.id().value())
            .orElse(null);
    }

    private static boolean isAllowedContentEncoding(String contentEncoding) {
        if (contentEncoding == null) {
            return true;
        }
        if (Utf8Text.hasInvalidOrHiddenCharacters(contentEncoding)) {
            return false;
        }
        return contentEncoding.isBlank() || "identity".equalsIgnoreCase(contentEncoding.trim());
    }

    private static String decodeStrictUtf8(byte[] bytes, String invalidJsonCode) {
        try {
            CharBuffer decoded = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes));
            return decoded.toString();
        } catch (CharacterCodingException ex) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, invalidJsonCode, ex);
        }
    }
}
