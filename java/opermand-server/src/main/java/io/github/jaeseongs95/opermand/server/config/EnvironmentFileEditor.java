package io.github.jaeseongs95.opermand.server.config;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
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
     * Keys only the OAuth page writes (ADR-0013 decision 4): not editable in the generic env editor, but kept in and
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

    static final int MAX_ENV_FILE_BYTES = 262_144;
    private static final int MAX_VALUE_BYTES = 8192;
    private static final Set<String> SAVE_REQUEST_KEYS = Set.of("expectedRevision", "acknowledged", "changes");
    private static final Set<String> RESTART_REQUEST_KEYS = Set.of("expectedRevision", "acknowledged");
    private static final SystemdEnvCodec ENV_CODEC = new SystemdEnvCodec();

    /** Atomic file replacement seam for deterministic write-failure testing. */
    @FunctionalInterface
    interface FileReplacer {
        void replace(Path sourceTemp, Path target) throws IOException;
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

    @Autowired(required = false)
    public void setOAuthPolicyHolder(OAuthServerSettings.RuntimePolicyHolder holder) {
        this.oauthPolicyHolder = holder;
    }

    public EnvironmentFileEditor(
        Path envFile,
        Path backupDir,
        SettingsKeys settingsKeys,
        PrivateStorages privateStorages,
        StartupFailureGuard startupFailureGuard,
        RestartRequester restartRequester,
        Clock clock,
        PortalMessages messages
    ) {
        this(
            envFile,
            backupDir,
            settingsKeys,
            privateStorages,
            startupFailureGuard,
            restartRequester,
            clock,
            messages,
            null,
            false,
            EnvironmentFileEditor::atomicMove,
            null
        );
    }

    public EnvironmentFileEditor(
        Path envFile,
        Path backupDir,
        SettingsKeys settingsKeys,
        PrivateStorages privateStorages,
        StartupFailureGuard startupFailureGuard,
        RestartRequester restartRequester,
        Clock clock,
        PortalMessages messages,
        Environment springEnvironment,
        boolean managedOverrideMode
    ) {
        this(
            envFile,
            backupDir,
            settingsKeys,
            privateStorages,
            startupFailureGuard,
            restartRequester,
            clock,
            messages,
            springEnvironment,
            managedOverrideMode,
            EnvironmentFileEditor::atomicMove,
            null
        );
    }

    public EnvironmentFileEditor(
        Path envFile,
        Path backupDir,
        SettingsKeys settingsKeys,
        PrivateStorages privateStorages,
        StartupFailureGuard startupFailureGuard,
        RestartRequester restartRequester,
        Clock clock,
        PortalMessages messages,
        Environment springEnvironment,
        boolean managedOverrideMode,
        JsonMapper jsonMapper
    ) {
        this(
            envFile,
            backupDir,
            settingsKeys,
            privateStorages,
            startupFailureGuard,
            restartRequester,
            clock,
            messages,
            springEnvironment,
            managedOverrideMode,
            EnvironmentFileEditor::atomicMove,
            jsonMapper
        );
    }

    EnvironmentFileEditor(
        Path envFile,
        Path backupDir,
        SettingsKeys settingsKeys,
        PrivateStorages privateStorages,
        StartupFailureGuard startupFailureGuard,
        RestartRequester restartRequester,
        Clock clock,
        PortalMessages messages,
        FileReplacer fileReplacer
    ) {
        this(
            envFile,
            backupDir,
            settingsKeys,
            privateStorages,
            startupFailureGuard,
            restartRequester,
            clock,
            messages,
            null,
            false,
            fileReplacer,
            null
        );
    }

    EnvironmentFileEditor(
        Path envFile,
        Path backupDir,
        SettingsKeys settingsKeys,
        PrivateStorages privateStorages,
        StartupFailureGuard startupFailureGuard,
        RestartRequester restartRequester,
        Clock clock,
        PortalMessages messages,
        Environment springEnvironment,
        boolean managedOverrideMode,
        FileReplacer fileReplacer,
        JsonMapper jsonMapper
    ) {
        this.envFile = Objects.requireNonNull(envFile, "envFile").toAbsolutePath().normalize();
        this.backupDir = Objects.requireNonNull(backupDir, "backupDir").toAbsolutePath().normalize();
        this.settingsKeys = Objects.requireNonNull(settingsKeys, "settingsKeys");
        this.privateStorages = Objects.requireNonNull(privateStorages, "privateStorages");
        this.startupFailureGuard = Objects.requireNonNull(startupFailureGuard, "startupFailureGuard");
        this.restartRequester = Objects.requireNonNull(restartRequester, "restartRequester");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.messages = Objects.requireNonNull(messages, "messages");
        this.springEnvironment = springEnvironment;
        this.managedOverrideMode = managedOverrideMode;
        this.fileReplacer = Objects.requireNonNull(fileReplacer, "fileReplacer");
        this.jsonMapper = strictJsonMapper(jsonMapper);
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
            Map<String, String> values = parseEnv(new String(raw, StandardCharsets.UTF_8));
            PropertyResolver baseEnvironment = runtimeBaseResolver();
            List<EnvironmentEntryView> entries = new ArrayList<>();
            for (String key : settingsKeys.allowedKeys()) {
                boolean secret = SECRET_KEYS.contains(key);
                boolean editable = EDITABLE_KEYS.contains(key);
                String fileValue = values.get(key);
                String runtimeValue = (fileValue == null && baseEnvironment != null)
                    ? baseEnvironment.getProperty(key)
                    : null;
                String effective = fileValue != null ? fileValue : runtimeValue;
                boolean configured = effective != null && !effective.isEmpty();
                String exposedValue = (secret || !editable) ? "" : (effective != null ? effective : "");
                entries.add(new EnvironmentEntryView(key, exposedValue, secret, configured, editable));
            }
            return new EnvironmentStateView(true, revision, List.copyOf(entries));
        }
    }

    @Override
    public EnvironmentMutationView save(String rawJsonBody) {
        SaveRequest req = parseSaveRequest(rawJsonBody);
        if (!req.acknowledged()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "ENV_ACKNOWLEDGEMENT_REQUIRED");
        }
        if (req.changes().isEmpty()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
        }
        validateChanges(req.changes());

        synchronized (envLock) {
            byte[] currentBytes = readCurrentBytes();
            String currentRevision = revisionMacHex(currentBytes);
            if (!currentRevision.equals(req.expectedRevision())) {
                throw new AdminApiException(HttpStatus.CONFLICT, "ENV_REVISION_CONFLICT");
            }

            Map<String, String> updated = parseEnv(new String(currentBytes, StandardCharsets.UTF_8));
            if (managedOverrideMode) {
                updated.keySet().retainAll(OVERRIDE_FILE_KEYS);
            }
            for (Map.Entry<String, String> entry : req.changes().entrySet()) {
                if (entry.getValue() == null) {
                    updated.remove(entry.getKey());
                } else {
                    updated.put(entry.getKey(), entry.getValue());
                }
            }
            validateEffectiveCombination(updated);

            byte[] nextBytes = formatEnv(updated).getBytes(StandardCharsets.UTF_8);
            Path backupFile = writeOwnerOnlyBackup(currentBytes, currentRevision);
            boolean wroteNewPending = false;
            if (!startupFailureGuard.hasPending()) {
                startupFailureGuard.writePending(envFile, backupFile);
                wroteNewPending = true;
            }
            try {
                writeEnvAtomically(nextBytes);
            } catch (RuntimeException ex) {
                if (wroteNewPending) {
                    startupFailureGuard.clearPendingOnHealthyStartup();
                }
                throw ex;
            }
            syncOAuthPolicyIfChanged(req.changes().keySet(), updated);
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
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "ENV_ACKNOWLEDGEMENT_REQUIRED");
        }
        String currentRevision;
        synchronized (envLock) {
            byte[] currentBytes = readCurrentBytes();
            currentRevision = revisionMacHex(currentBytes);
            if (!currentRevision.equals(req.expectedRevision())) {
                throw new AdminApiException(HttpStatus.CONFLICT, "ENV_REVISION_CONFLICT");
            }
        }
        RestartOutcome outcome = restartRequester.requestRestart(RestartReason.ENVIRONMENT_CHANGE);
        return switch (outcome) {
            case RestartOutcome.Accepted accepted -> new EnvironmentMutationView(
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
                throw new AdminApiException(HttpStatus.BAD_REQUEST, "ENV_KEY_REMOVED");
            }
            if (!settingsKeys.isAllowed(key)) {
                throw new AdminApiException(HttpStatus.BAD_REQUEST, "ENV_KEY_DISALLOWED");
            }
            if (!EDITABLE_KEYS.contains(key)) {
                throw new AdminApiException(HttpStatus.BAD_REQUEST, "ENV_KEY_READ_ONLY");
            }
            String value = entry.getValue();
            if (value != null) {
                validateValue(key, value);
            }
        }
    }

    private static void validateValue(String key, String value) {
        if (value.getBytes(StandardCharsets.UTF_8).length > MAX_VALUE_BYTES) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\r' || c == '\n' || c == '\0' || (Character.isISOControl(c) && c != '\t')) {
                throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
            }
        }
        if (containsDisallowedPlaceholder(value)) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
        }
        EditableEnvKey editableKey = EditableEnvKey.fromKey(key);
        if (editableKey == null) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "ENV_KEY_READ_ONLY");
        }
        switch (editableKey) {
            case BRIDGE_UI_ENABLED -> {
                if (!"true".equals(value) && !"false".equals(value)) {
                    throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
                }
            }
            case BRIDGE_HOST_KEY_MODE -> {
                String lower = value.toLowerCase(Locale.ROOT);
                if (!"strict".equals(lower) && !"tofu".equals(lower)) {
                    throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
                }
            }
            case BRIDGE_REQUEST_CAPACITY, BRIDGE_QUEUE_CAPACITY, BRIDGE_MAX_CONCURRENCY -> {
                if (!value.isEmpty()) {
                    parseBoundedLong(value, 1L, Integer.MAX_VALUE);
                }
            }
            case BRIDGE_STEP_UP_WINDOW_SECONDS -> {
                if (!value.isEmpty()) {
                    parseBoundedLong(value, 0L, 86_400L);
                }
            }
            case BRIDGE_ADMIN_SESSION_IDLE_SECONDS, BRIDGE_ADMIN_SESSION_MAX_SECONDS -> {
                if (!value.isEmpty()) {
                    parseBoundedLong(value, 900L, 2_592_000L);
                }
            }
            case BRIDGE_TRANSFER_MAX_BYTES -> parseBoundedLong(value, 1L, ArtifactLimits.MAX_FILE_BYTES);
            case BRIDGE_TRANSFER_BUDGET_BYTES -> parsePositiveLong(value);
            case BRIDGE_SOURCE_URL -> {
                if (!value.isEmpty() && !value.startsWith("https://")) {
                    throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
                }
            }
            case BRIDGE_OAUTH_ACCESS_TOKEN_TTL_SECONDS -> {
                if (!value.isEmpty()) {
                    parseBoundedLong(value, OAuthRuntimePolicy.MIN_ACCESS_TOKEN_TTL_SECONDS, OAuthRuntimePolicy.MAX_ACCESS_TOKEN_TTL_SECONDS);
                }
            }
            case BRIDGE_OAUTH_REFRESH_TOKEN_TTL_SECONDS -> {
                if (!value.isEmpty()) {
                    parseBoundedLong(value, OAuthRuntimePolicy.MIN_REFRESH_TOKEN_TTL_SECONDS, OAuthRuntimePolicy.MAX_REFRESH_TOKEN_TTL_SECONDS);
                }
            }
            case BRIDGE_OAUTH_AUTH_CODE_TTL_SECONDS -> {
                if (!value.isEmpty()) {
                    parseBoundedLong(value, OAuthRuntimePolicy.MIN_AUTH_CODE_TTL_SECONDS, OAuthRuntimePolicy.MAX_AUTH_CODE_TTL_SECONDS);
                }
            }
            case BRIDGE_OAUTH_HANDOFF_TTL_SECONDS -> {
                if (!value.isEmpty()) {
                    parseBoundedLong(value, OAuthRuntimePolicy.MIN_HANDOFF_TTL_SECONDS, OAuthRuntimePolicy.MAX_HANDOFF_TTL_SECONDS);
                }
            }
            case BRIDGE_OAUTH_DCR_ENABLED -> {
                if (!"true".equals(value) && !"false".equals(value)) {
                    throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
                }
            }
            case BRIDGE_OAUTH_DCR_MAX_CLIENTS -> {
                if (!value.isEmpty()) {
                    parseBoundedLong(value, OAuthRuntimePolicy.MIN_DCR_MAX_CLIENTS, OAuthRuntimePolicy.MAX_DCR_MAX_CLIENTS);
                }
            }
            case BRIDGE_OAUTH_PRUNE_RETENTION_SECONDS -> {
                if (!value.isEmpty()) {
                    parseBoundedLong(value, OAuthRuntimePolicy.MIN_PRUNE_RETENTION_SECONDS, OAuthRuntimePolicy.MAX_PRUNE_RETENTION_SECONDS);
                }
            }
            case BRIDGE_OAUTH_DCR_REDIRECT_HOSTS -> {
                try {
                    OAuthRuntimePolicy.parseHostList(value);
                } catch (IllegalArgumentException e) {
                    throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
                }
            }
            case BRIDGE_DISPLAY_NAME, BRIDGE_TARGET_DISPLAY_NAME, BRIDGE_UI_TOOL_PREFIX,
                BRIDGE_UPLOAD_SOURCE_HOSTS, BRIDGE_DEFAULT_TARGET -> {
            }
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
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
        }
        String idleRaw = effectiveCombinationValue(env, "BRIDGE_ADMIN_SESSION_IDLE_SECONDS", baseEnvironment);
        String sessionMaxRaw = effectiveCombinationValue(env, "BRIDGE_ADMIN_SESSION_MAX_SECONDS", baseEnvironment);
        if (!idleRaw.isEmpty() && !sessionMaxRaw.isEmpty()) {
            long idleSeconds = parseBoundedLong(idleRaw, 900L, 2_592_000L);
            long maxSeconds = parseBoundedLong(sessionMaxRaw, 900L, 2_592_000L);
            if (idleSeconds > maxSeconds) {
                throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
            }
        }
        String oauthAccessRaw = effectiveCombinationValue(env, "BRIDGE_OAUTH_ACCESS_TOKEN_TTL_SECONDS", baseEnvironment);
        String oauthRefreshRaw = effectiveCombinationValue(env, "BRIDGE_OAUTH_REFRESH_TOKEN_TTL_SECONDS", baseEnvironment);
        if (oauthAccessRaw != null && !oauthAccessRaw.isEmpty() && oauthRefreshRaw != null && !oauthRefreshRaw.isEmpty()) {
            long accessSeconds = parseBoundedLong(oauthAccessRaw, OAuthRuntimePolicy.MIN_ACCESS_TOKEN_TTL_SECONDS, OAuthRuntimePolicy.MAX_ACCESS_TOKEN_TTL_SECONDS);
            long refreshSeconds = parseBoundedLong(oauthRefreshRaw, OAuthRuntimePolicy.MIN_REFRESH_TOKEN_TTL_SECONDS, OAuthRuntimePolicy.MAX_REFRESH_TOKEN_TTL_SECONDS);
            if (accessSeconds > refreshSeconds) {
                throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
            }
        }
    }

    @Override
    public boolean persistPolicy(OAuthRuntimePolicy policy) {
        Objects.requireNonNull(policy, "policy");
        synchronized (envLock) {
            byte[] currentBytes = readCurrentBytes();
            String currentRevision = revisionMacHex(currentBytes);
            Map<String, String> updated = parseEnv(new String(currentBytes, StandardCharsets.UTF_8));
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
            byte[] nextBytes = formatEnv(updated).getBytes(StandardCharsets.UTF_8);
            Path backupFile = writeOwnerOnlyBackup(currentBytes, currentRevision);
            boolean wroteNewPending = false;
            if (!startupFailureGuard.hasPending()) {
                startupFailureGuard.writePending(envFile, backupFile);
                wroteNewPending = true;
            }
            try {
                writeEnvAtomically(nextBytes);
            } catch (RuntimeException ex) {
                if (wroteNewPending) {
                    startupFailureGuard.clearPendingOnHealthyStartup();
                }
                throw ex;
            }
            return true;
        }
    }

    @Override
    public void persistControl(OAuthServerSettings.Snapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        Map<String, String> changes = new java.util.LinkedHashMap<>();
        changes.put("BRIDGE_OAUTH_ENABLED", Boolean.toString(snapshot.mcpOAuthEnabled()));
        changes.put("BRIDGE_ADMIN_OAUTH_ENABLED", Boolean.toString(snapshot.adminOAuthEnabled()));
        changes.put("BRIDGE_OAUTH_PAUSED", Boolean.toString(snapshot.paused()));
        changes.put("BRIDGE_OAUTH_PUBLIC_URL", snapshot.publicUrl());
        changes.put("BRIDGE_OAUTH_AUTHORIZATION_URL", snapshot.authorizationUrl());
        changes.put("BRIDGE_ADMIN_OAUTH_MCP_RESOURCE_URL", snapshot.adminMcpResourceUrl());
        for (String value : changes.values()) {
            if (containsDisallowedPlaceholder(value) || value.getBytes(StandardCharsets.UTF_8).length > MAX_VALUE_BYTES) {
                throw new IllegalArgumentException("OAuth setting value cannot be stored in the env file");
            }
        }
        synchronized (envLock) {
            byte[] currentBytes = readCurrentBytes();
            String currentRevision = revisionMacHex(currentBytes);
            Map<String, String> updated = parseEnv(new String(currentBytes, StandardCharsets.UTF_8));
            if (managedOverrideMode) {
                updated.keySet().retainAll(OVERRIDE_FILE_KEYS);
            }
            updated.putAll(changes);
            byte[] nextBytes = formatEnv(updated).getBytes(StandardCharsets.UTF_8);
            Path backupFile = writeOwnerOnlyBackup(currentBytes, currentRevision);
            boolean wroteNewPending = false;
            if (!startupFailureGuard.hasPending()) {
                startupFailureGuard.writePending(envFile, backupFile);
                wroteNewPending = true;
            }
            try {
                writeEnvAtomically(nextBytes);
            } catch (RuntimeException ex) {
                if (wroteNewPending) {
                    startupFailureGuard.clearPendingOnHealthyStartup();
                }
                throw ex;
            }
        }
    }

    private static Set<String> unionOf(Set<String> first, Set<String> second) {
        java.util.Set<String> all = new java.util.HashSet<>(first);
        all.addAll(second);
        return Set.copyOf(all);
    }

    private void syncOAuthPolicyIfChanged(Set<String> changedKeys, Map<String, String> updated) {
        OAuthServerSettings.RuntimePolicyHolder holder = this.oauthPolicyHolder;
        if (holder == null) {
            return;
        }
        boolean touched = changedKeys.stream().anyMatch(k -> k.startsWith("BRIDGE_OAUTH_"));
        if (!touched) {
            return;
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
        java.util.List<String> dcrHosts = hostsRaw == null ? cur.dcrRedirectHosts() : OAuthRuntimePolicy.parseHostList(hostsRaw);
        holder.update(new OAuthRuntimePolicy(
            java.time.Duration.ofSeconds(access),
            java.time.Duration.ofSeconds(refresh),
            java.time.Duration.ofSeconds(authCode),
            java.time.Duration.ofSeconds(handoff),
            dcrEnabled,
            dcrMax,
            java.time.Duration.ofSeconds(prune),
            dcrHosts
        ));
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
        if (env.containsKey(key)) {
            return env.get(key);
        }
        if (baseEnvironment != null) {
            String runtime = baseEnvironment.getProperty(key);
            if (runtime != null) {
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
                throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
            }
            return val;
        } catch (NumberFormatException ex) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
        }
    }

    private static long parsePositiveLong(String raw) {
        try {
            long val = Long.parseLong(raw);
            if (val < 1L) {
                throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
            }
            return val;
        } catch (NumberFormatException ex) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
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
        try {
            PrivateFileVault vault = new PrivateFileVault(privateStorages);
            vault.requireDirectoryNonLink(backupDir);
            privateStorages.createFolder(backupDir);
            String shortRev = revision.length() >= 12 ? revision.substring(0, 12) : revision;
            String baseName = "backup-" + clock.instant().toEpochMilli() + "-" + shortRev;
            Path backupFile = backupDir.resolve(baseName + ".env");
            int suffix = 0;
            while (Files.exists(backupFile, LinkOption.NOFOLLOW_LINKS)) {
                suffix++;
                backupFile = backupDir.resolve(baseName + "-" + suffix + ".env");
            }
            try (FileChannel channel = privateStorages.open(
                backupFile,
                Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            )) {
                writeAll(channel, originalBytes);
                channel.force(true);
            }
            return backupFile;
        } catch (IOException | UnsafeStorageException ex) {
            throw new UncheckedIOException("Failed to create environment backup", new IOException(ex.getMessage(), ex));
        }
    }

    private void writeEnvAtomically(byte[] content) {
        Path parent = envFile.getParent();
        Path tempFile = parent.resolve(envFile.getFileName() + ".tmp-" + randomHex16());
        boolean moved = false;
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
            throw new UncheckedIOException("Failed to write environment file atomically", new IOException(ex.getMessage(), ex));
        } finally {
            if (!moved) {
                try {
                    Files.deleteIfExists(tempFile);
                } catch (IOException ex) {
                    LOG.debug("Best-effort temp file cleanup failed: {}", tempFile.getFileName(), ex);
                }
            }
        }
    }

    private static void writeAll(FileChannel channel, byte[] bytes) throws IOException {
        ByteBuffer buf = ByteBuffer.wrap(bytes);
        while (buf.hasRemaining()) {
            channel.write(buf);
        }
    }

    private static void atomicMove(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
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
        String expectedRevision = requireStringField(root, "expectedRevision");
        boolean acknowledged = requireBooleanField(root, "acknowledged");
        JsonNode changesNode = root.get("changes");
        if (!changesNode.isObject()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
        }
        Map<String, String> changes = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> entry : changesNode.properties()) {
            JsonNode value = entry.getValue();
            if (value.isNull()) {
                changes.put(entry.getKey(), null);
            } else if (value.isString()) {
                changes.put(entry.getKey(), value.asString());
            } else {
                throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
            }
        }
        return new SaveRequest(expectedRevision, acknowledged, changes);
    }

    private RestartRequest parseRestartRequest(String rawJsonBody) {
        JsonNode root = parseRootObject(rawJsonBody);
        requireExactKeys(root, RESTART_REQUEST_KEYS);
        return new RestartRequest(requireStringField(root, "expectedRevision"), requireBooleanField(root, "acknowledged"));
    }

    private JsonNode parseRootObject(String rawJsonBody) {
        if (rawJsonBody == null || rawJsonBody.isBlank()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_JSON");
        }
        JsonNode root;
        try {
            root = jsonMapper.readTree(rawJsonBody);
        } catch (JacksonException ex) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_JSON");
        }
        if (root == null || !root.isObject()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_JSON");
        }
        return root;
    }

    private static void requireExactKeys(JsonNode root, Set<String> expectedKeys) {
        if (root.size() != expectedKeys.size()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
        }
        for (String key : expectedKeys) {
            if (!root.has(key)) {
                throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
            }
        }
    }

    private static String requireStringField(JsonNode root, String field) {
        JsonNode node = root.get(field);
        if (!node.isString()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
        }
        return node.asString();
    }

    private static boolean requireBooleanField(JsonNode root, String field) {
        JsonNode node = root.get(field);
        if (!node.isBoolean()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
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
