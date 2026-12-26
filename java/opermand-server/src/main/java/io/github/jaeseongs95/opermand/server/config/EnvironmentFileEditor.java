package io.github.jaeseongs95.opermand.server.config;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertyResolver;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.PropertySourcesPropertyResolver;
import org.springframework.http.HttpStatus;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.i18n.PortalMessages;
import io.github.jaeseongs95.opermand.app.remote.HostKeyMode;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.app.storage.UnsafeStorageException;
import io.github.jaeseongs95.opermand.server.lifecycle.RestartOutcome;
import io.github.jaeseongs95.opermand.server.lifecycle.RestartReason;
import io.github.jaeseongs95.opermand.server.lifecycle.RestartRefusalReason;
import io.github.jaeseongs95.opermand.server.lifecycle.RestartRequester;
import io.github.jaeseongs95.opermand.server.lifecycle.StartupFailureGuard;
import io.github.jaeseongs95.opermand.store.artifact.ArtifactLimits;
import io.github.jaeseongs95.opermand.store.storage.PrivateFileVault;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRuntimePolicy;
import io.github.jaeseongs95.opermand.app.oauth.OAuthServerSettings;
import io.github.jaeseongs95.opermand.web.admin.EnvironmentEditorPort;
import io.github.jaeseongs95.opermand.app.oauth.OAuthControlPersistencePort;
import io.github.jaeseongs95.opermand.app.oauth.OAuthPolicyPersistencePort;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.web.error.AdminApiErrorCode;
import io.github.jaeseongs95.opermand.web.presentation.AdminApiException;

/**
 * {@link EnvironmentEditorPort} implementation editing {@code SettingsKeys.allowedKeys()} (excluding terminal-only
 * and removed keys) with owner-only backups via {@link PrivateStorages}, SHA-256 optimistic concurrency control,
 * atomic file replacement, {@link StartupFailureGuard} rollback markers, and {@link RestartRequester} integration
 *.
 */
public class EnvironmentFileEditor implements EnvironmentEditorPort, OAuthPolicyPersistencePort, OAuthControlPersistencePort {

    private static final Logger LOG = LoggerFactory.getLogger(EnvironmentFileEditor.class);
    static final Set<String> SECRET_KEYS = Set.of(
        "BRIDGE_MCP_TOKEN",
        "BRIDGE_MCP_AGENT_TOKENS",
        "BRIDGE_ADMIN_TOKEN",
        "BRIDGE_VIEWER_TOKEN",
        "BRIDGE_OPERATOR_TOKEN",
        "BRIDGE_UI_TICKET_KEY",
        "BRIDGE_OIDC_CLIENT_SECRET"
    );

    static final Set<String> EDITABLE_KEYS = EditableEnvKey.allKeys();

    /**
     * Keys only the OAuth page writes: not editable in the generic env editor, but kept in and
     * loaded from the managed override file. {@code BRIDGE_OAUTH_KEY_DIRECTORY} and {@code BRIDGE_OAUTH_FORCE_OFF} stay
     * terminal-only and are never listed here.
     */
    static final Set<String> OAUTH_CONSOLE_KEYS = Set.of(
        "BRIDGE_OAUTH_ENABLED",
        "BRIDGE_ADMIN_OAUTH_ENABLED",
        "BRIDGE_OAUTH_PAUSED",
        "BRIDGE_OAUTH_PUBLIC_URL",
        "BRIDGE_OAUTH_AUTHORIZATION_URL",
        "BRIDGE_ADMIN_OAUTH_MCP_RESOURCE_URL"
    );

    /** Keys the managed override file may hold: the generic editor's keys plus the OAuth page's keys. */
    static final Set<String> OVERRIDE_FILE_KEYS = unionOf(EDITABLE_KEYS, OAUTH_CONSOLE_KEYS);

    /** Numeric and boolean keys in {@link #OVERRIDE_FILE_KEYS} whose empty value must be ignored on startup binding. */
    static final Set<String> SCALAR_OVERRIDE_KEYS = unionOf(
        EditableEnvKey.scalarKeys(),
        Set.of("BRIDGE_OAUTH_ENABLED", "BRIDGE_ADMIN_OAUTH_ENABLED", "BRIDGE_OAUTH_PAUSED")
    );

    static final int MAX_ENV_FILE_BYTES = 262_144;
    static final int MAX_RETAINED_BACKUPS = 5;
    private static final int MAX_VALUE_BYTES = 8192;
    private static final Set<String> SAVE_REQUEST_KEYS = Set.of("expectedRevision", "acknowledged", "changes");
    private static final Set<String> RESTART_REQUEST_KEYS = Set.of("expectedRevision", "acknowledged");
    private static final SystemdEnvCodec ENV_CODEC = new SystemdEnvCodec();

    /** Atomic file replacement seam for deterministic write-failure testing. */
    @FunctionalInterface
    interface FileReplacer {
        void replace(Path sourceTemp, Path target) throws IOException;
    }

    /** File locations and storage policy used by {@link EnvironmentFileEditor}. */
    public record StorageLocations(
        Path envFile,
        Path backupDir,
        SettingsKeys settingsKeys,
        PrivateStorages privateStorages
    ) {
        public StorageLocations {
            envFile = Objects.requireNonNull(envFile, "envFile").toAbsolutePath().normalize();
            backupDir = Objects.requireNonNull(backupDir, "backupDir").toAbsolutePath().normalize();
            Objects.requireNonNull(settingsKeys, "settingsKeys");
            Objects.requireNonNull(privateStorages, "privateStorages");
        }
    }

    /** Lifecycle and localization collaborators used by {@link EnvironmentFileEditor}. */
    public record LifecycleHooks(
        StartupFailureGuard startupFailureGuard,
        RestartRequester restartRequester,
        Clock clock,
        PortalMessages messages
    ) {
        public LifecycleHooks {
            Objects.requireNonNull(startupFailureGuard, "startupFailureGuard");
            Objects.requireNonNull(restartRequester, "restartRequester");
            Objects.requireNonNull(clock, "clock");
            Objects.requireNonNull(messages, "messages");
        }
    }

    /** Optional runtime environment integration and JSON mapper overrides. */
    public record RuntimeOptions(
        Environment springEnvironment,
        boolean managedOverrideMode,
        JsonMapper jsonMapper
    ) {
        public static RuntimeOptions defaults() {
            return new RuntimeOptions(null, false, null);
        }

        public static RuntimeOptions managed(Environment springEnvironment) {
            return new RuntimeOptions(springEnvironment, true, null);
        }
    }

    private final Path envFile;
    private final Path backupDir;
    private final SettingsKeys settingsKeys;
    private final PrivateStorages privateStorages;
    private final StartupFailureGuard startupFailureGuard;
    private final RestartRequester restartRequester;
    private final Clock clock;
    private final PortalMessages messages;
    private final Environment springEnvironment;
    private final boolean managedOverrideMode;
    private final FileReplacer fileReplacer;
    private final JsonMapper jsonMapper;
    private final SecureRandom secureRandom = new SecureRandom();
    private final byte[] revisionHmacKey = randomKey32(secureRandom);
    private final Object envLock = new Object();
    private volatile OAuthServerSettings.RuntimePolicyHolder oauthPolicyHolder;

    public void setOAuthPolicyHolder(OAuthServerSettings.RuntimePolicyHolder holder) {
        this.oauthPolicyHolder = holder;
    }

    public EnvironmentFileEditor(StorageLocations locations, LifecycleHooks lifecycle) {
        this(locations, lifecycle, RuntimeOptions.defaults(), EnvironmentFileEditor::atomicMove);
    }

    public EnvironmentFileEditor(StorageLocations locations, LifecycleHooks lifecycle, RuntimeOptions options) {
        this(locations, lifecycle, options, EnvironmentFileEditor::atomicMove);
    }

    EnvironmentFileEditor(StorageLocations locations, LifecycleHooks lifecycle, FileReplacer fileReplacer) {
        this(locations, lifecycle, RuntimeOptions.defaults(), fileReplacer);
    }

    EnvironmentFileEditor(
        StorageLocations locations,
        LifecycleHooks lifecycle,
        RuntimeOptions options,
        FileReplacer fileReplacer
    ) {
        Objects.requireNonNull(locations, "locations");
        Objects.requireNonNull(lifecycle, "lifecycle");
        RuntimeOptions resolved = options != null ? options : RuntimeOptions.defaults();
        this.envFile = locations.envFile();
        this.backupDir = locations.backupDir();
        this.settingsKeys = locations.settingsKeys();
        this.privateStorages = locations.privateStorages();
        this.startupFailureGuard = lifecycle.startupFailureGuard();
        this.restartRequester = lifecycle.restartRequester();
        this.clock = lifecycle.clock();
        this.messages = lifecycle.messages();
        this.springEnvironment = resolved.springEnvironment();
        this.managedOverrideMode = resolved.managedOverrideMode();
        this.fileReplacer = Objects.requireNonNull(fileReplacer, "fileReplacer");
        this.jsonMapper = strictJsonMapper(resolved.jsonMapper());
    }

    private static JsonMapper strictJsonMapper(JsonMapper base) {
        JsonMapper.Builder builder = (base != null ? base : JsonMapper.shared()).rebuild();
        return builder
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();
    }

    @Override
    public EnvironmentStateView get() {
        synchronized (envLock) {
            byte[] raw = readCurrentBytes();
            String revision = revisionMacHex(raw);
            Map<String, String> values = parseEnv(decodeUtf8Strict(raw));
            PropertyResolver baseEnvironment = runtimeBaseResolver();
            List<EnvironmentEntryView> entries = new ArrayList<>();
            for (String key : settingsKeys.allowedKeys()) {
                boolean secret = SECRET_KEYS.contains(key);
                boolean editable = EDITABLE_KEYS.contains(key);
                EditableEnvKey editableKey = EditableEnvKey.fromKey(key);
                String fileValue = values.get(key);
                if (fileValue != null && fileValue.isEmpty() && editableKey != null && editableKey.removeOnEmpty()) {
                    fileValue = null;
                }
                String runtimeValue = (fileValue == null && baseEnvironment != null)
                    ? baseEnvironment.getProperty(key)
                    : null;
                String effective = fileValue != null ? fileValue : runtimeValue;
                boolean configured = effective != null && !effective.isEmpty();
                String exposedValue = resolveExposedValue(secret, editable, effective);
                entries.add(new EnvironmentEntryView(key, exposedValue, secret, configured, editable));
            }
            return new EnvironmentStateView(true, revision, List.copyOf(entries));
        }
    }

    private static String resolveExposedValue(boolean secret, boolean editable, String effective) {
        if (secret || !editable || effective == null) {
            return "";
        }
        return effective;
    }

    @Override
    public EnvironmentMutationView save(String rawJsonBody) {
        SaveRequest req = parseSaveRequest(rawJsonBody);
        if (!req.acknowledged()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, AdminApiErrorCode.ENV_ACKNOWLEDGEMENT_REQUIRED.wireCode());
        }
        if (req.changes().isEmpty()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
        validateChanges(req.changes());

        synchronized (envLock) {
            byte[] currentBytes = readCurrentBytes();
            String currentRevision = revisionMacHex(currentBytes);
            if (!currentRevision.equals(req.expectedRevision())) {
                throw new AdminApiException(HttpStatus.CONFLICT, AdminApiErrorCode.ENV_REVISION_CONFLICT.wireCode());
            }

            Map<String, String> updated = parseEnv(decodeUtf8Strict(currentBytes));
            if (managedOverrideMode) {
                updated.keySet().retainAll(OVERRIDE_FILE_KEYS);
            }
            for (Map.Entry<String, String> entry : req.changes().entrySet()) {
                EditableEnvKey editableKey = EditableEnvKey.fromKey(entry.getKey());
                if (entry.getValue() == null || (entry.getValue().isEmpty() && editableKey != null && editableKey.removeOnEmpty())) {
                    updated.remove(entry.getKey());
                } else {
                    updated.put(entry.getKey(), entry.getValue());
                }
            }
            validateEffectiveCombination(updated);
            OAuthServerSettings.RuntimePolicyHolder holder = this.oauthPolicyHolder;
            OAuthRuntimePolicy nextOAuthPolicy = buildNextOAuthPolicyIfChanged(holder, req.changes().keySet(), updated);

            byte[] nextBytes = serializeBoundedBytes(updated);
            writeWithBackupAndRollbackGuard(currentBytes, currentRevision, nextBytes);
            if (holder != null && nextOAuthPolicy != null) {
                holder.update(nextOAuthPolicy);
            }
            String newRevision = revisionMacHex(nextBytes);
            return new EnvironmentMutationView(
                true,
                false,
                newRevision,
                messages.get("portal.env.saved", Locale.ENGLISH)
            );
        }
    }

    @Override
    public EnvironmentMutationView restart(String rawJsonBody) {
        RestartRequest req = parseRestartRequest(rawJsonBody);
        if (!req.acknowledged()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, AdminApiErrorCode.ENV_ACKNOWLEDGEMENT_REQUIRED.wireCode());
        }
        String currentRevision;
        synchronized (envLock) {
            byte[] currentBytes = readCurrentBytes();
            currentRevision = revisionMacHex(currentBytes);
            if (!currentRevision.equals(req.expectedRevision())) {
                throw new AdminApiException(HttpStatus.CONFLICT, AdminApiErrorCode.ENV_REVISION_CONFLICT.wireCode());
            }
        }
        RestartOutcome outcome = restartRequester.requestRestart(RestartReason.ENVIRONMENT_CHANGE);
        return switch (outcome) {
            case RestartOutcome.Accepted ignored -> new EnvironmentMutationView(
                false,
                true,
                currentRevision,
                messages.get("portal.restart.accepted", Locale.ENGLISH)
            );
            case RestartOutcome.Refused refused -> new EnvironmentMutationView(
                false,
                false,
                currentRevision,
                formatRefusal(refused)
            );
        };
    }

    private String formatRefusal(RestartOutcome.Refused refused) {
        if (refused.reason() == RestartRefusalReason.BUSY) {
            return messages.get("portal.restart.refused.busy", Locale.ENGLISH, String.join(", ", refused.activeBlockers()));
        }
        return messages.get("portal.restart.refused.noSupervisor", Locale.ENGLISH);
    }

    private void validateChanges(Map<String, String> changes) {
        for (Map.Entry<String, String> entry : changes.entrySet()) {
            String key = entry.getKey();
            if (settingsKeys.removalReason(key) != null) {
                throw new AdminApiException(HttpStatus.BAD_REQUEST, AdminApiErrorCode.ENV_KEY_REMOVED.wireCode());
            }
            if (settingsKeys.isDisallowed(key)) {
                throw new AdminApiException(HttpStatus.BAD_REQUEST, AdminApiErrorCode.ENV_KEY_DISALLOWED.wireCode());
            }
            if (!EDITABLE_KEYS.contains(key)) {
                throw new AdminApiException(HttpStatus.BAD_REQUEST, AdminApiErrorCode.ENV_KEY_READ_ONLY.wireCode());
            }
            String value = entry.getValue();
            if (value != null) {
                validateValue(key, value);
            }
        }
    }

    private static void validateValue(String key, String value) {
        validateRawValueSyntax(value);
        EditableEnvKey editableKey = EditableEnvKey.fromKey(key);
        if (editableKey == null) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, AdminApiErrorCode.ENV_KEY_READ_ONLY.wireCode());
        }
        validateEditableKeyValue(editableKey, value);
    }

    private static void validateRawValueSyntax(String value) {
        if (value.getBytes(StandardCharsets.UTF_8).length > MAX_VALUE_BYTES) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
        if (containsDisallowedControlChar(value) || containsDisallowedPlaceholder(value)) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
    }

    static boolean containsDisallowedControlChar(String value) {
        return Utf8Text.hasInvalidOrHiddenCharacters(value.replace("\t", ""));
    }

    private static void validateEditableKeyValue(EditableEnvKey editableKey, String value) {
        switch (editableKey) {
            case BRIDGE_UI_ENABLED, BRIDGE_OAUTH_DCR_ENABLED -> requireBooleanString(value);
            case BRIDGE_HOST_KEY_MODE -> requireHostKeyMode(value);
            case BRIDGE_REQUEST_CAPACITY, BRIDGE_QUEUE_CAPACITY, BRIDGE_MAX_CONCURRENCY ->
                parseOptionalBoundedLong(value, 1L, Integer.MAX_VALUE);
            case BRIDGE_STEP_UP_WINDOW_SECONDS ->
                parseOptionalBoundedLong(value, 0L, 86_400L);
            case BRIDGE_ADMIN_SESSION_IDLE_SECONDS, BRIDGE_ADMIN_SESSION_MAX_SECONDS ->
                parseOptionalBoundedLong(value, 900L, 2_592_000L);
            case BRIDGE_TRANSFER_MAX_BYTES ->
                parseBoundedLong(value, 1L, ArtifactLimits.MAX_FILE_BYTES);
            case BRIDGE_TRANSFER_BUDGET_BYTES -> parsePositiveLong(value);
            case BRIDGE_SOURCE_URL -> requireOptionalHttpsUrl(value);
            case BRIDGE_OAUTH_ACCESS_TOKEN_TTL_SECONDS ->
                parseOptionalBoundedLong(value, OAuthRuntimePolicy.MIN_ACCESS_TOKEN_TTL_SECONDS, OAuthRuntimePolicy.MAX_ACCESS_TOKEN_TTL_SECONDS);
            case BRIDGE_OAUTH_REFRESH_TOKEN_TTL_SECONDS ->
                parseOptionalBoundedLong(value, OAuthRuntimePolicy.MIN_REFRESH_TOKEN_TTL_SECONDS, OAuthRuntimePolicy.MAX_REFRESH_TOKEN_TTL_SECONDS);
            case BRIDGE_OAUTH_AUTH_CODE_TTL_SECONDS ->
                parseOptionalBoundedLong(value, OAuthRuntimePolicy.MIN_AUTH_CODE_TTL_SECONDS, OAuthRuntimePolicy.MAX_AUTH_CODE_TTL_SECONDS);
            case BRIDGE_OAUTH_HANDOFF_TTL_SECONDS ->
                parseOptionalBoundedLong(value, OAuthRuntimePolicy.MIN_HANDOFF_TTL_SECONDS, OAuthRuntimePolicy.MAX_HANDOFF_TTL_SECONDS);
            case BRIDGE_OAUTH_DCR_MAX_CLIENTS ->
                parseOptionalBoundedLong(value, OAuthRuntimePolicy.MIN_DCR_MAX_CLIENTS, OAuthRuntimePolicy.MAX_DCR_MAX_CLIENTS);
            case BRIDGE_OAUTH_PRUNE_RETENTION_SECONDS ->
                parseOptionalBoundedLong(value, OAuthRuntimePolicy.MIN_PRUNE_RETENTION_SECONDS, OAuthRuntimePolicy.MAX_PRUNE_RETENTION_SECONDS);
            case BRIDGE_OAUTH_DCR_REDIRECT_HOSTS -> validateDcrRedirectHosts(value);
            case BRIDGE_DISPLAY_NAME, BRIDGE_TARGET_DISPLAY_NAME, BRIDGE_UI_TOOL_PREFIX,
                BRIDGE_UPLOAD_SOURCE_HOSTS, BRIDGE_DEFAULT_TARGET -> {
            }
        }
    }

    private static void requireBooleanString(String value) {
        if (value.isEmpty()) {
            return;
        }
        if (!"true".equals(value) && !"false".equals(value)) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
    }

    private static void requireHostKeyMode(String value) {
        if (value.isEmpty()) {
            return;
        }
        if (HostKeyMode.fromWireValue(value.toLowerCase(Locale.ROOT)).isEmpty()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
    }

    private static void requireOptionalHttpsUrl(String value) {
        if (value.isEmpty()) {
            return;
        }
        try {
            BridgeProperties.validateHttpsUrl("BRIDGE_SOURCE_URL", value);
        } catch (IllegalArgumentException ex) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name(), ex);
        }
    }

    private static void parseOptionalBoundedLong(String value, long min, long max) {
        if (!value.isEmpty()) {
            parseBoundedLong(value, min, max);
        }
    }

    private static void validateDcrRedirectHosts(String value) {
        try {
            OAuthRuntimePolicy.parseHostList(value);
        } catch (IllegalArgumentException e) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name(), e);
        }
    }

    static boolean containsDisallowedPlaceholder(String value) {
        return value != null && value.contains("${");
    }

    private void validateEffectiveCombination(Map<String, String> env) {
        PropertyResolver baseEnvironment = managedOverrideMode ? runtimeBaseResolver() : null;
        String maxRaw = effectiveCombinationValue(env, "BRIDGE_TRANSFER_MAX_BYTES", baseEnvironment);
        String budgetRaw = effectiveCombinationValue(env, "BRIDGE_TRANSFER_BUDGET_BYTES", baseEnvironment);
        long max = parseBoundedLong(maxRaw, 1L, ArtifactLimits.MAX_FILE_BYTES);
        long budget = parsePositiveLong(budgetRaw);
        if (max > budget) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
        String idleRaw = effectiveCombinationValue(env, "BRIDGE_ADMIN_SESSION_IDLE_SECONDS", baseEnvironment);
        String sessionMaxRaw = effectiveCombinationValue(env, "BRIDGE_ADMIN_SESSION_MAX_SECONDS", baseEnvironment);
        if (idleRaw != null && !idleRaw.isEmpty() && sessionMaxRaw != null && !sessionMaxRaw.isEmpty()) {
            long idleSeconds = parseBoundedLong(idleRaw, 900L, 2_592_000L);
            long maxSeconds = parseBoundedLong(sessionMaxRaw, 900L, 2_592_000L);
            if (idleSeconds > maxSeconds) {
                throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
            }
        }
        String oauthAccessRaw = effectiveCombinationValue(env, "BRIDGE_OAUTH_ACCESS_TOKEN_TTL_SECONDS", baseEnvironment);
        String oauthRefreshRaw = effectiveCombinationValue(env, "BRIDGE_OAUTH_REFRESH_TOKEN_TTL_SECONDS", baseEnvironment);
        if (oauthAccessRaw != null && !oauthAccessRaw.isEmpty() && oauthRefreshRaw != null && !oauthRefreshRaw.isEmpty()) {
            long accessSeconds = parseBoundedLong(oauthAccessRaw, OAuthRuntimePolicy.MIN_ACCESS_TOKEN_TTL_SECONDS, OAuthRuntimePolicy.MAX_ACCESS_TOKEN_TTL_SECONDS);
            long refreshSeconds = parseBoundedLong(oauthRefreshRaw, OAuthRuntimePolicy.MIN_REFRESH_TOKEN_TTL_SECONDS, OAuthRuntimePolicy.MAX_REFRESH_TOKEN_TTL_SECONDS);
            if (accessSeconds > refreshSeconds) {
                throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
            }
        }
    }

    @Override
    public boolean persistPolicy(OAuthRuntimePolicy policy) {
        Objects.requireNonNull(policy, "policy");
        synchronized (envLock) {
            byte[] currentBytes = readCurrentBytes();
            String currentRevision = revisionMacHex(currentBytes);
            Map<String, String> updated = parseEnv(decodeUtf8Strict(currentBytes));
            if (managedOverrideMode) {
                updated.keySet().retainAll(OVERRIDE_FILE_KEYS);
            }
            updated.put("BRIDGE_OAUTH_ACCESS_TOKEN_TTL_SECONDS", Long.toString(policy.accessTokenTtl().toSeconds()));
            updated.put("BRIDGE_OAUTH_REFRESH_TOKEN_TTL_SECONDS", Long.toString(policy.refreshTokenTtl().toSeconds()));
            updated.put("BRIDGE_OAUTH_AUTH_CODE_TTL_SECONDS", Long.toString(policy.authCodeTtl().toSeconds()));
            updated.put("BRIDGE_OAUTH_HANDOFF_TTL_SECONDS", Long.toString(policy.handoffTtl().toSeconds()));
            updated.put("BRIDGE_OAUTH_DCR_ENABLED", Boolean.toString(policy.dcrEnabled()));
            updated.put("BRIDGE_OAUTH_DCR_MAX_CLIENTS", Integer.toString(policy.dcrMaxClients()));
            updated.put("BRIDGE_OAUTH_PRUNE_RETENTION_SECONDS", Long.toString(policy.pruneRetention().toSeconds()));
            updated.put("BRIDGE_OAUTH_DCR_REDIRECT_HOSTS", policy.dcrRedirectHostsCsv());
            validateEffectiveCombination(updated);
            byte[] nextBytes = serializeBoundedBytes(updated);
            writeWithBackupAndRollbackGuard(currentBytes, currentRevision, nextBytes);
            return true;
        }
    }

    @Override
    public void persistControl(OAuthServerSettings.Snapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        Map<String, String> changes = buildControlChanges(snapshot);
        for (String value : changes.values()) {
            if (containsDisallowedControlChar(value)
                || containsDisallowedPlaceholder(value)
                || value.getBytes(StandardCharsets.UTF_8).length > MAX_VALUE_BYTES) {
                throw new IllegalArgumentException("OAuth setting value cannot be stored in the env file");
            }
        }
        synchronized (envLock) {
            byte[] currentBytes = readCurrentBytes();
            String currentRevision = revisionMacHex(currentBytes);
            Map<String, String> updated = parseEnv(decodeUtf8Strict(currentBytes));
            if (managedOverrideMode) {
                updated.keySet().retainAll(OVERRIDE_FILE_KEYS);
            }
            updated.putAll(changes);
            byte[] nextBytes = formatEnv(updated).getBytes(StandardCharsets.UTF_8);
            if (nextBytes.length > MAX_ENV_FILE_BYTES) {
                throw new IllegalArgumentException("Environment file exceeds maximum size of " + MAX_ENV_FILE_BYTES + " bytes");
            }
            writeWithBackupAndRollbackGuard(currentBytes, currentRevision, nextBytes);
        }
    }

    private void writeWithBackupAndRollbackGuard(byte[] currentBytes, String currentRevision, byte[] nextBytes) {
        Path backupFile = writeOwnerOnlyBackup(currentBytes, currentRevision);
        boolean wroteNewPending = false;
        boolean committed = false;
        Throwable primaryFailure = null;
        try {
            if (!startupFailureGuard.hasPending()) {
                startupFailureGuard.writePending(envFile, backupFile);
                wroteNewPending = true;
            }
            writeEnvAtomically(nextBytes);
            committed = true;
        } catch (RuntimeException ex) {
            primaryFailure = ex;
            throw ex;
        } finally {
            if (!committed) {
                if (wroteNewPending) {
                    startupFailureGuard.clearPendingOnHealthyStartup();
                }
                cleanupFileQuietly(backupFile, primaryFailure, "unused environment backup");
            }
        }
        pruneOldBackups(backupFile);
    }

    private static Set<String> unionOf(Set<String> first, Set<String> second) {
        java.util.Set<String> all = new java.util.HashSet<>(first);
        all.addAll(second);
        return Set.copyOf(all);
    }

    private OAuthRuntimePolicy buildNextOAuthPolicyIfChanged(
        OAuthServerSettings.RuntimePolicyHolder holder,
        Set<String> changedKeys,
        Map<String, String> updated
    ) {
        if (holder == null) {
            return null;
        }
        boolean touched = changedKeys.stream().anyMatch(k -> k.startsWith("BRIDGE_OAUTH_"));
        if (!touched) {
            return null;
        }
        PropertyResolver baseEnvironment = managedOverrideMode ? runtimeBaseResolver() : null;
        OAuthRuntimePolicy cur = holder.current();
        long access = parseLongOr(effectiveCombinationValue(updated, "BRIDGE_OAUTH_ACCESS_TOKEN_TTL_SECONDS", baseEnvironment), cur.accessTokenTtl().toSeconds());
        long refresh = parseLongOr(effectiveCombinationValue(updated, "BRIDGE_OAUTH_REFRESH_TOKEN_TTL_SECONDS", baseEnvironment), cur.refreshTokenTtl().toSeconds());
        long authCode = parseLongOr(effectiveCombinationValue(updated, "BRIDGE_OAUTH_AUTH_CODE_TTL_SECONDS", baseEnvironment), cur.authCodeTtl().toSeconds());
        long handoff = parseLongOr(effectiveCombinationValue(updated, "BRIDGE_OAUTH_HANDOFF_TTL_SECONDS", baseEnvironment), cur.handoffTtl().toSeconds());
        String dcrEnabledRaw = effectiveCombinationValue(updated, "BRIDGE_OAUTH_DCR_ENABLED", baseEnvironment);
        boolean dcrEnabled = (dcrEnabledRaw == null || dcrEnabledRaw.isEmpty()) ? cur.dcrEnabled() : Boolean.parseBoolean(dcrEnabledRaw);
        int dcrMax = (int) parseLongOr(effectiveCombinationValue(updated, "BRIDGE_OAUTH_DCR_MAX_CLIENTS", baseEnvironment), cur.dcrMaxClients());
        long prune = parseLongOr(effectiveCombinationValue(updated, "BRIDGE_OAUTH_PRUNE_RETENTION_SECONDS", baseEnvironment), cur.pruneRetention().toSeconds());
        String hostsRaw = effectiveCombinationValue(updated, "BRIDGE_OAUTH_DCR_REDIRECT_HOSTS", baseEnvironment);
        try {
            java.util.List<String> dcrHosts = hostsRaw == null ? cur.dcrRedirectHosts() : OAuthRuntimePolicy.parseHostList(hostsRaw);
            return new OAuthRuntimePolicy(
                java.time.Duration.ofSeconds(access),
                java.time.Duration.ofSeconds(refresh),
                java.time.Duration.ofSeconds(authCode),
                java.time.Duration.ofSeconds(handoff),
                dcrEnabled,
                dcrMax,
                java.time.Duration.ofSeconds(prune),
                dcrHosts
            );
        } catch (IllegalArgumentException ex) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name(), ex);
        }
    }

    private static long parseLongOr(String raw, long fallback) {
        if (raw == null || raw.isEmpty()) {
            return fallback;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private String effectiveCombinationValue(Map<String, String> env, String key, PropertyResolver baseEnvironment) {
        EditableEnvKey editableKey = EditableEnvKey.fromKey(key);
        boolean emptyFallsBack = editableKey != null && editableKey.removeOnEmpty();
        if (env.containsKey(key)) {
            String value = env.get(key);
            if (!emptyFallsBack || (value != null && !value.isEmpty())) {
                return value;
            }
        }
        if (baseEnvironment != null) {
            String runtime = baseEnvironment.getProperty(key);
            if (runtime != null && (!emptyFallsBack || !runtime.isEmpty())) {
                return runtime;
            }
        }
        return settingsKeys.defaults().get(key);
    }

    private PropertyResolver runtimeBaseResolver() {
        if (!managedOverrideMode || !(springEnvironment instanceof ConfigurableEnvironment configurable)) {
            return springEnvironment;
        }
        MutablePropertySources filtered = new MutablePropertySources();
        for (PropertySource<?> source : configurable.getPropertySources()) {
            if (!RuntimeEnvOverrideLoader.PROPERTY_SOURCE_NAME.equals(source.getName())) {
                filtered.addLast(source);
            }
        }
        PropertySourcesPropertyResolver resolver = new PropertySourcesPropertyResolver(filtered);
        resolver.setIgnoreUnresolvableNestedPlaceholders(true);
        return resolver;
    }

    private static long parseBoundedLong(String raw, long min, long max) {
        try {
            long val = Long.parseLong(raw);
            if (val < min || val > max) {
                throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
            }
            return val;
        } catch (NumberFormatException ex) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name(), ex);
        }
    }

    private static long parsePositiveLong(String raw) {
        try {
            long val = Long.parseLong(raw);
            if (val < 1L) {
                throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
            }
            return val;
        } catch (NumberFormatException ex) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name(), ex);
        }
    }

    private byte[] readCurrentBytes() {
        try {
            PrivateFileVault vault = new PrivateFileVault(privateStorages);
            PrivateFileVault.requireNoLinkOrReparseInChain(envFile);
            if (!Files.exists(envFile, LinkOption.NOFOLLOW_LINKS)) {
                return new byte[0];
            }
            vault.requireRegularNonLink(envFile);
            privateStorages.requireOwnerOnlyFile(envFile);
            return vault.readBoundedRegularFile(envFile, MAX_ENV_FILE_BYTES);
        } catch (UnsafeStorageException ex) {
            throw new UncheckedIOException(new IOException("Environment file permissions or link chain unsafe", ex));
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to read environment file", ex);
        }
    }

    private Path writeOwnerOnlyBackup(byte[] originalBytes, String revision) {
        Path backupFile = null;
        boolean created = false;
        boolean completed = false;
        Throwable primaryFailure = null;
        try {
            PrivateFileVault vault = new PrivateFileVault(privateStorages);
            vault.requireDirectoryNonLink(backupDir);
            privateStorages.createFolder(backupDir);
            String shortRev = revision.length() >= 12 ? revision.substring(0, 12) : revision;
            String baseName = "backup-" + clock.instant().toEpochMilli() + "-" + shortRev;
            backupFile = backupDir.resolve(baseName + ".env");
            int suffix = 0;
            while (Files.exists(backupFile, LinkOption.NOFOLLOW_LINKS)) {
                suffix++;
                backupFile = backupDir.resolve(baseName + "-" + suffix + ".env");
            }
            try (FileChannel channel = privateStorages.open(
                backupFile,
                Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            )) {
                created = true;
                writeAll(channel, originalBytes);
                channel.force(true);
            }
            completed = true;
            return backupFile;
        } catch (IOException | UnsafeStorageException ex) {
            UncheckedIOException wrapped = new UncheckedIOException(
                "Failed to create environment backup",
                new IOException(ex.getMessage(), ex)
            );
            primaryFailure = wrapped;
            throw wrapped;
        } finally {
            if (created && !completed) {
                cleanupFileQuietly(backupFile, primaryFailure, "partial environment backup");
            }
        }
    }

    private static Map<String, String> buildControlChanges(OAuthServerSettings.Snapshot snapshot) {
        Map<String, String> changes = new java.util.LinkedHashMap<>();
        changes.put("BRIDGE_OAUTH_ENABLED", Boolean.toString(snapshot.mcpOAuthEnabled()));
        changes.put("BRIDGE_ADMIN_OAUTH_ENABLED", Boolean.toString(snapshot.adminOAuthEnabled()));
        changes.put("BRIDGE_OAUTH_PAUSED", Boolean.toString(snapshot.paused()));
        changes.put("BRIDGE_OAUTH_PUBLIC_URL", snapshot.publicUrl());
        changes.put("BRIDGE_OAUTH_AUTHORIZATION_URL", snapshot.authorizationUrl());
        changes.put("BRIDGE_ADMIN_OAUTH_MCP_RESOURCE_URL", snapshot.adminMcpResourceUrl());
        return changes;
    }

    private void pruneOldBackups(Path newestBackup) {
        Path pinnedBackup = startupFailureGuard.pendingBackupPath().orElse(null);
        Path normalizedNewest = newestBackup.toAbsolutePath().normalize();
        try {
            PrivateFileVault vault = new PrivateFileVault(privateStorages);
            vault.requireDirectoryNonLink(backupDir);
            List<BackupCandidate> candidates = new ArrayList<>();
            try (Stream<Path> entries = Files.list(backupDir)) {
                for (Path entry : entries.toList()) {
                    String name = entry.getFileName() != null ? entry.getFileName().toString() : "";
                    if (!name.startsWith("backup-") || !name.endsWith(".env")) {
                        continue;
                    }
                    try {
                        BasicFileAttributes attrs = Files.readAttributes(entry, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                        if (!attrs.isRegularFile() || attrs.isSymbolicLink() || attrs.isOther()) {
                            continue;
                        }
                        Path normalized = entry.toAbsolutePath().normalize();
                        candidates.add(new BackupCandidate(
                            normalized,
                            attrs.lastModifiedTime().toMillis(),
                            parseBackupEpochMillis(name),
                            parseBackupSuffix(name),
                            name
                        ));
                    } catch (IOException ex) {
                        LOG.debug("Skipping unreadable env backup candidate '{}'", name, ex);
                    }
                }
            }
            if (candidates.size() <= MAX_RETAINED_BACKUPS) {
                return;
            }
            candidates.sort(
                Comparator.comparingLong(BackupCandidate::epochMillis)
                    .thenComparingInt(BackupCandidate::suffix)
                    .thenComparingLong(BackupCandidate::lastModifiedMillis)
                    .thenComparing(BackupCandidate::fileName)
                    .reversed()
            );
            java.util.Set<Path> keep = new java.util.LinkedHashSet<>();
            if (pinnedBackup != null && Objects.equals(pinnedBackup.getParent(), backupDir)) {
                keep.add(pinnedBackup);
            }
            if (Objects.equals(normalizedNewest.getParent(), backupDir)) {
                keep.add(normalizedNewest);
            }
            for (BackupCandidate candidate : candidates) {
                if (keep.size() >= MAX_RETAINED_BACKUPS) {
                    break;
                }
                keep.add(candidate.path());
            }
            for (BackupCandidate candidate : candidates) {
                if (!keep.contains(candidate.path())) {
                    try {
                        Files.deleteIfExists(candidate.path());
                    } catch (IOException ex) {
                        LOG.debug("Best-effort old env backup cleanup failed for '{}'", candidate.fileName(), ex);
                    }
                }
            }
        } catch (IOException | UnsafeStorageException ex) {
            LOG.debug("Best-effort env backup pruning skipped for '{}'", backupDir, ex);
        }
    }

    private static long parseBackupEpochMillis(String fileName) {
        int end = fileName.indexOf('-', "backup-".length());
        if (end <= "backup-".length()) {
            return 0L;
        }
        try {
            return Long.parseLong(fileName.substring("backup-".length(), end));
        } catch (NumberFormatException ex) {
            return 0L;
        }
    }

    private static int parseBackupSuffix(String fileName) {
        String stem = fileName.substring(0, fileName.length() - ".env".length());
        int firstDash = stem.indexOf('-');
        int secondDash = firstDash >= 0 ? stem.indexOf('-', firstDash + 1) : -1;
        int thirdDash = secondDash >= 0 ? stem.indexOf('-', secondDash + 1) : -1;
        if (thirdDash < 0 || thirdDash + 1 >= stem.length()) {
            return 0;
        }
        try {
            return Integer.parseInt(stem.substring(thirdDash + 1));
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    private record BackupCandidate(Path path, long lastModifiedMillis, long epochMillis, int suffix, String fileName) {
    }

    private void writeEnvAtomically(byte[] content) {
        Path parent = envFile.getParent();
        Path tempFile = parent.resolve(envFile.getFileName() + ".tmp-" + randomHex16());
        boolean moved = false;
        Throwable primaryFailure = null;
        try {
            PrivateFileVault vault = new PrivateFileVault(privateStorages);
            vault.requireDirectoryNonLink(parent);
            privateStorages.createFolder(parent);
            PrivateFileVault.requireNoLinkOrReparseInChain(envFile);
            if (Files.exists(envFile, LinkOption.NOFOLLOW_LINKS)) {
                vault.requireRegularNonLink(envFile);
            }
            try (FileChannel channel = privateStorages.open(
                tempFile,
                Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            )) {
                writeAll(channel, content);
                channel.force(true);
            }
            fileReplacer.replace(tempFile, envFile);
            moved = true;
        } catch (IOException | UnsafeStorageException ex) {
            UncheckedIOException wrapped = new UncheckedIOException(
                "Failed to write environment file atomically",
                new IOException(ex.getMessage(), ex)
            );
            primaryFailure = wrapped;
            throw wrapped;
        } finally {
            if (!moved) {
                cleanupFileQuietly(tempFile, primaryFailure, "temporary environment file");
            }
        }
    }

    private static void cleanupFileQuietly(Path file, Throwable primaryFailure, String description) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException cleanupEx) {
            if (primaryFailure != null) {
                primaryFailure.addSuppressed(cleanupEx);
            }
            LOG.debug("Best-effort {} cleanup failed: {}", description, file.getFileName(), cleanupEx);
        }
    }

    private static void writeAll(FileChannel channel, byte[] bytes) throws IOException {
        ByteBuffer buf = ByteBuffer.wrap(bytes);
        while (buf.hasRemaining()) {
            if (channel.write(buf) <= 0) {
                throw new IOException("Environment file channel write made no progress");
            }
        }
    }

    private static void atomicMove(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    static String decodeUtf8Strict(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString();
        } catch (CharacterCodingException ex) {
            throw new UncheckedIOException("Environment file is not valid UTF-8", ex);
        }
    }

    private static byte[] serializeBoundedBytes(Map<String, String> entries) {
        byte[] nextBytes = formatEnv(entries).getBytes(StandardCharsets.UTF_8);
        if (nextBytes.length > MAX_ENV_FILE_BYTES) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
        return nextBytes;
    }

    static Map<String, String> parseEnv(String text) {
        return ENV_CODEC.parse(text, false);
    }

    static String formatEnv(Map<String, String> entries) {
        return ENV_CODEC.format(entries);
    }

    private SaveRequest parseSaveRequest(String rawJsonBody) {
        JsonNode root = parseRootObject(rawJsonBody);
        requireExactKeys(root, SAVE_REQUEST_KEYS);
        String expectedRevision = requireExpectedRevisionField(root);
        boolean acknowledged = requireAcknowledgedField(root);
        JsonNode changesNode = root.get("changes");
        if (!changesNode.isObject()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
        Map<String, String> changes = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> entry : changesNode.properties()) {
            JsonNode value = entry.getValue();
            if (value.isNull()) {
                changes.put(entry.getKey(), null);
            } else if (value.isString()) {
                changes.put(entry.getKey(), value.asString());
            } else {
                throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
            }
        }
        return new SaveRequest(expectedRevision, acknowledged, changes);
    }

    private RestartRequest parseRestartRequest(String rawJsonBody) {
        JsonNode root = parseRootObject(rawJsonBody);
        requireExactKeys(root, RESTART_REQUEST_KEYS);
        return new RestartRequest(requireExpectedRevisionField(root), requireAcknowledgedField(root));
    }

    private JsonNode parseRootObject(String rawJsonBody) {
        if (rawJsonBody == null || rawJsonBody.isBlank()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, AdminApiErrorCode.INVALID_JSON.wireCode());
        }
        JsonNode root;
        try {
            root = jsonMapper.readTree(rawJsonBody);
        } catch (JacksonException ex) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, AdminApiErrorCode.INVALID_JSON.wireCode(), ex);
        }
        if (root == null || !root.isObject()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, AdminApiErrorCode.INVALID_JSON.wireCode());
        }
        return root;
    }

    private static void requireExactKeys(JsonNode root, Set<String> expectedKeys) {
        if (root.size() != expectedKeys.size()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
        for (String key : expectedKeys) {
            if (!root.has(key)) {
                throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
            }
        }
    }

    private static String requireExpectedRevisionField(JsonNode root) {
        JsonNode node = root.get("expectedRevision");
        if (!node.isString()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
        return node.asString();
    }

    private static boolean requireAcknowledgedField(JsonNode root) {
        JsonNode node = root.get("acknowledged");
        if (!node.isBoolean()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
        return node.booleanValue();
    }

    private String revisionMacHex(byte[] bytes) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(revisionHmacKey, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(bytes));
        } catch (NoSuchAlgorithmException | InvalidKeyException ex) {
            throw new IllegalStateException("HmacSHA256 algorithm unavailable", ex);
        }
    }

    private static byte[] randomKey32(SecureRandom random) {
        byte[] key = new byte[32];
        random.nextBytes(key);
        return key;
    }

    private String randomHex16() {
        byte[] bytes = new byte[16];
        secureRandom.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private record SaveRequest(String expectedRevision, boolean acknowledged, Map<String, String> changes) {
    }

    private record RestartRequest(String expectedRevision, boolean acknowledged) {
    }
}
