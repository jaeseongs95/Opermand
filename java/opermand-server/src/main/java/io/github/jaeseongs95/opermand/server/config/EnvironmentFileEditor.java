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
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertyResolver;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.PropertySourcesPropertyResolver;
import org.springframework.http.HttpStatus;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.json.JsonFactory;

import io.github.jaeseongs95.opermand.app.i18n.PortalMessages;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.app.storage.UnsafeStorageException;
import io.github.jaeseongs95.opermand.server.lifecycle.RestartOutcome;
import io.github.jaeseongs95.opermand.server.lifecycle.RestartReason;
import io.github.jaeseongs95.opermand.server.lifecycle.RestartRefusalReason;
import io.github.jaeseongs95.opermand.server.lifecycle.RestartRequester;
import io.github.jaeseongs95.opermand.server.lifecycle.StartupFailureGuard;
import io.github.jaeseongs95.opermand.web.admin.EnvironmentEditorPort;
import io.github.jaeseongs95.opermand.web.presentation.AdminApiException;

/**
 * {@link EnvironmentEditorPort} implementation editing {@code SettingsKeys.allowedKeys()} (excluding terminal-only
 * and removed keys) with owner-only backups via {@link PrivateStorages}, SHA-256 optimistic concurrency control,
 * atomic file replacement, {@link StartupFailureGuard} rollback markers, and {@link RestartRequester} integration
 *.
 */
public class EnvironmentFileEditor implements EnvironmentEditorPort {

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

    static final Set<String> EDITABLE_KEYS = Set.of(
        "BRIDGE_DISPLAY_NAME",
        "BRIDGE_TARGET_DISPLAY_NAME",
        "BRIDGE_UI_ENABLED",
        "BRIDGE_UI_TOOL_PREFIX",
        "BRIDGE_HOST_KEY_MODE",
        "BRIDGE_STEP_UP_WINDOW_SECONDS",
        "BRIDGE_ADMIN_SESSION_IDLE_SECONDS",
        "BRIDGE_ADMIN_SESSION_MAX_SECONDS",
        "BRIDGE_TRANSFER_MAX_BYTES",
        "BRIDGE_TRANSFER_BUDGET_BYTES",
        "BRIDGE_REQUEST_CAPACITY",
        "BRIDGE_QUEUE_CAPACITY",
        "BRIDGE_MAX_CONCURRENCY",
        "BRIDGE_UPLOAD_SOURCE_HOSTS",
        "BRIDGE_DEFAULT_TARGET",
        "BRIDGE_SOURCE_URL"
    );

    static final int MAX_ENV_FILE_BYTES = 262_144;
    private static final int MAX_VALUE_BYTES = 8192;
    private static final JsonFactory JSON = new JsonFactory();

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
    private final SecureRandom secureRandom = new SecureRandom();
    private final byte[] revisionHmacKey = randomKey32(secureRandom);
    private final Object envLock = new Object();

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
            EnvironmentFileEditor::atomicMove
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
            EnvironmentFileEditor::atomicMove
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
            fileReplacer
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
        FileReplacer fileReplacer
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
                updated.keySet().retainAll(EDITABLE_KEYS);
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
            if (!startupFailureGuard.hasPending()) {
                startupFailureGuard.writePending(envFile, backupFile);
            }
            writeEnvAtomically(nextBytes);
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
        switch (key) {
            case "BRIDGE_UI_ENABLED" -> {
                if (!"true".equals(value) && !"false".equals(value)) {
                    throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
                }
            }
            case "BRIDGE_HOST_KEY_MODE" -> {
                String lower = value.toLowerCase(Locale.ROOT);
                if (!"strict".equals(lower) && !"tofu".equals(lower)) {
                    throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
                }
            }
            case "BRIDGE_REQUEST_CAPACITY", "BRIDGE_QUEUE_CAPACITY", "BRIDGE_MAX_CONCURRENCY" -> {
                if (!value.isEmpty()) {
                    parsePositiveLong(value);
                }
            }
            case "BRIDGE_STEP_UP_WINDOW_SECONDS" -> {
                if (!value.isEmpty()) {
                    try {
                        long seconds = Long.parseLong(value);
                        if (seconds < 0 || seconds > 86_400L) {
                            throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
                        }
                    } catch (NumberFormatException ex) {
                        throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
                    }
                }
            }
            case "BRIDGE_ADMIN_SESSION_IDLE_SECONDS", "BRIDGE_ADMIN_SESSION_MAX_SECONDS" -> {
                if (!value.isEmpty()) {
                    parseBoundedLong(value, 900L, 2_592_000L);
                }
            }
            case "BRIDGE_TRANSFER_MAX_BYTES", "BRIDGE_TRANSFER_BUDGET_BYTES" -> parsePositiveLong(value);
            case "BRIDGE_SOURCE_URL" -> {
                if (!value.isEmpty() && !value.startsWith("https://")) {
                    throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
                }
            }
            default -> {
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
        long max = parsePositiveLong(maxRaw);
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
        if (!Files.exists(envFile, LinkOption.NOFOLLOW_LINKS)) {
            return new byte[0];
        }
        if (Files.isSymbolicLink(envFile) || !Files.isRegularFile(envFile, LinkOption.NOFOLLOW_LINKS)) {
            throw new UncheckedIOException(new IOException("Environment file must be a regular non-symlink file"));
        }
        try {
            privateStorages.requireOwnerOnlyFile(envFile);
            try (FileChannel channel = FileChannel.open(envFile, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                if (channel.size() > MAX_ENV_FILE_BYTES) {
                    throw new IOException("Environment file exceeds maximum size of " + MAX_ENV_FILE_BYTES + " bytes");
                }
                ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(channel.size(), MAX_ENV_FILE_BYTES));
                byte[] buf = new byte[4096];
                ByteBuffer bb = ByteBuffer.wrap(buf);
                int total = 0;
                while (true) {
                    bb.clear();
                    int read = channel.read(bb);
                    if (read < 0) {
                        break;
                    }
                    total += read;
                    if (total > MAX_ENV_FILE_BYTES) {
                        throw new IOException("Environment file exceeds maximum size of " + MAX_ENV_FILE_BYTES + " bytes");
                    }
                    out.write(buf, 0, read);
                }
                return out.toByteArray();
            }
        } catch (UnsafeStorageException ex) {
            throw new UncheckedIOException(new IOException("Environment file permissions must be owner-only", ex));
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to read environment file", ex);
        }
    }

    private Path writeOwnerOnlyBackup(byte[] originalBytes, String revision) {
        try {
            privateStorages.createFolder(backupDir);
            String shortRev = revision.length() >= 12 ? revision.substring(0, 12) : revision;
            String baseName = "backup-" + clock.instant().toEpochMilli() + "-" + shortRev;
            Path backupFile = backupDir.resolve(baseName + ".env");
            int suffix = 0;
            while (Files.exists(backupFile)) {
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
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to create environment backup", ex);
        }
    }

    private void writeEnvAtomically(byte[] content) {
        Path parent = envFile.getParent();
        Path tempFile = parent.resolve(envFile.getFileName() + ".tmp-" + randomHex16());
        boolean moved = false;
        try {
            privateStorages.createFolder(parent);
            if (Files.isSymbolicLink(envFile)) {
                throw new IOException("Environment file must not be a symbolic link");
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
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to write environment file atomically", ex);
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
        Map<String, String> map = new LinkedHashMap<>();
        String[] lines = text.split("\\r?\\n");
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            if (trimmed.startsWith("export ")) {
                trimmed = trimmed.substring("export ".length()).trim();
            }
            int eq = trimmed.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = trimmed.substring(0, eq).trim();
            String value = unquote(trimmed.substring(eq + 1).trim());
            map.put(key, value);
        }
        return map;
    }

    private static String unquote(String raw) {
        if (raw.length() >= 2) {
            char first = raw.charAt(0);
            char last = raw.charAt(raw.length() - 1);
            if (first == '\'' && last == '\'') {
                return raw.substring(1, raw.length() - 1).replace("'\\''", "'");
            }
            if (first == '"' && last == '"') {
                return raw.substring(1, raw.length() - 1);
            }
        }
        return raw;
    }

    static String formatEnv(Map<String, String> entries) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> entry : entries.entrySet()) {
            sb.append(entry.getKey()).append('=').append(formatEnvValue(entry.getValue())).append('\n');
        }
        return sb.toString();
    }

    private static String formatEnvValue(String value) {
        if (value.isEmpty()) {
            return "";
        }
        boolean needsQuotes = false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isWhitespace(c) || c == '#' || c == '"' || c == '\'' || c == '\\') {
                needsQuotes = true;
                break;
            }
        }
        if (!needsQuotes) {
            return value;
        }
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private SaveRequest parseSaveRequest(String rawJsonBody) {
        if (rawJsonBody == null || rawJsonBody.isBlank()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_JSON");
        }
        String expectedRevision = null;
        Boolean acknowledged = null;
        Map<String, String> changes = null;
        try (JsonParser parser = JSON.createParser(ObjectReadContext.empty(), rawJsonBody)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_JSON");
            }
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                String field = parser.currentName();
                JsonToken token = parser.nextToken();
                switch (field) {
                    case "expectedRevision" -> {
                        if (token != JsonToken.VALUE_STRING) {
                            throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
                        }
                        expectedRevision = parser.getString();
                    }
                    case "acknowledged" -> {
                        if (token != JsonToken.VALUE_TRUE && token != JsonToken.VALUE_FALSE) {
                            throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
                        }
                        acknowledged = token == JsonToken.VALUE_TRUE;
                    }
                    case "changes" -> changes = parseChangesObject(parser, token);
                    default -> throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
                }
            }
        } catch (JacksonException ex) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_JSON");
        }
        if (expectedRevision == null || acknowledged == null || changes == null) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
        }
        return new SaveRequest(expectedRevision, acknowledged, changes);
    }

    private static Map<String, String> parseChangesObject(JsonParser parser, JsonToken start) {
        if (start != JsonToken.START_OBJECT) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
        }
        Map<String, String> map = new LinkedHashMap<>();
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            String key = parser.currentName();
            JsonToken valToken = parser.nextToken();
            if (valToken == JsonToken.VALUE_NULL) {
                map.put(key, null);
            } else if (valToken == JsonToken.VALUE_STRING) {
                map.put(key, parser.getString());
            } else {
                throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
            }
        }
        return map;
    }

    private RestartRequest parseRestartRequest(String rawJsonBody) {
        if (rawJsonBody == null || rawJsonBody.isBlank()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_JSON");
        }
        String expectedRevision = null;
        Boolean acknowledged = null;
        try (JsonParser parser = JSON.createParser(ObjectReadContext.empty(), rawJsonBody)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_JSON");
            }
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                String field = parser.currentName();
                JsonToken token = parser.nextToken();
                switch (field) {
                    case "expectedRevision" -> {
                        if (token != JsonToken.VALUE_STRING) {
                            throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
                        }
                        expectedRevision = parser.getString();
                    }
                    case "acknowledged" -> {
                        if (token != JsonToken.VALUE_TRUE && token != JsonToken.VALUE_FALSE) {
                            throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
                        }
                        acknowledged = token == JsonToken.VALUE_TRUE;
                    }
                    default -> throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
                }
            }
        } catch (JacksonException ex) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_JSON");
        }
        if (expectedRevision == null || acknowledged == null) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, "INVALID_OPERATION_INPUT");
        }
        return new RestartRequest(expectedRevision, acknowledged);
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
