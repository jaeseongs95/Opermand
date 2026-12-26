package io.github.jaeseongs95.opermand.server.config;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Closed set of runtime-editable environment keys managed by {@link EnvironmentFileEditor}.
 */
public enum EditableEnvKey {

    BRIDGE_DISPLAY_NAME("BRIDGE_DISPLAY_NAME", false, false),
    BRIDGE_TARGET_DISPLAY_NAME("BRIDGE_TARGET_DISPLAY_NAME", false, false),
    BRIDGE_UI_ENABLED("BRIDGE_UI_ENABLED", true, true),
    BRIDGE_UI_TOOL_PREFIX("BRIDGE_UI_TOOL_PREFIX", false, false),
    BRIDGE_HOST_KEY_MODE("BRIDGE_HOST_KEY_MODE", true, true),
    BRIDGE_STEP_UP_WINDOW_SECONDS("BRIDGE_STEP_UP_WINDOW_SECONDS", true, true),
    BRIDGE_ADMIN_SESSION_IDLE_SECONDS("BRIDGE_ADMIN_SESSION_IDLE_SECONDS", true, true),
    BRIDGE_ADMIN_SESSION_MAX_SECONDS("BRIDGE_ADMIN_SESSION_MAX_SECONDS", true, true),
    BRIDGE_TRANSFER_MAX_BYTES("BRIDGE_TRANSFER_MAX_BYTES", false, true),
    BRIDGE_TRANSFER_BUDGET_BYTES("BRIDGE_TRANSFER_BUDGET_BYTES", false, true),
    BRIDGE_REQUEST_CAPACITY("BRIDGE_REQUEST_CAPACITY", true, true),
    BRIDGE_QUEUE_CAPACITY("BRIDGE_QUEUE_CAPACITY", true, true),
    BRIDGE_MAX_CONCURRENCY("BRIDGE_MAX_CONCURRENCY", true, true),
    BRIDGE_UPLOAD_SOURCE_HOSTS("BRIDGE_UPLOAD_SOURCE_HOSTS", false, false),
    BRIDGE_DEFAULT_TARGET("BRIDGE_DEFAULT_TARGET", false, false),
    BRIDGE_SOURCE_URL("BRIDGE_SOURCE_URL", false, false),
    BRIDGE_OAUTH_ACCESS_TOKEN_TTL_SECONDS("BRIDGE_OAUTH_ACCESS_TOKEN_TTL_SECONDS", true, true),
    BRIDGE_OAUTH_REFRESH_TOKEN_TTL_SECONDS("BRIDGE_OAUTH_REFRESH_TOKEN_TTL_SECONDS", true, true),
    BRIDGE_OAUTH_AUTH_CODE_TTL_SECONDS("BRIDGE_OAUTH_AUTH_CODE_TTL_SECONDS", true, true),
    BRIDGE_OAUTH_HANDOFF_TTL_SECONDS("BRIDGE_OAUTH_HANDOFF_TTL_SECONDS", true, true),
    BRIDGE_OAUTH_DCR_ENABLED("BRIDGE_OAUTH_DCR_ENABLED", true, true),
    BRIDGE_OAUTH_DCR_MAX_CLIENTS("BRIDGE_OAUTH_DCR_MAX_CLIENTS", true, true),
    BRIDGE_OAUTH_PRUNE_RETENTION_SECONDS("BRIDGE_OAUTH_PRUNE_RETENTION_SECONDS", true, true),
    BRIDGE_OAUTH_DCR_REDIRECT_HOSTS("BRIDGE_OAUTH_DCR_REDIRECT_HOSTS", false, false);

    private static final Map<String, EditableEnvKey> BY_KEY;
    private static final Set<String> ALL_KEYS;
    private static final Set<String> SCALAR_KEYS;

    static {
        Map<String, EditableEnvKey> byKey = new ConcurrentHashMap<>();
        Set<String> keys = new LinkedHashSet<>();
        Set<String> scalars = new LinkedHashSet<>();
        for (EditableEnvKey entry : values()) {
            byKey.put(entry.key, entry);
            keys.add(entry.key);
            if (entry.scalarValue) {
                scalars.add(entry.key);
            }
        }
        BY_KEY = Collections.unmodifiableMap(byKey);
        ALL_KEYS = Collections.unmodifiableSet(keys);
        SCALAR_KEYS = Collections.unmodifiableSet(scalars);
    }

    private final String key;
    private final boolean removeOnEmpty;
    private final boolean scalarValue;

    EditableEnvKey(String key, boolean removeOnEmpty, boolean scalarValue) {
        this.key = key;
        this.removeOnEmpty = removeOnEmpty;
        this.scalarValue = scalarValue;
    }

    public String key() {
        return key;
    }

    /** True for optional numeric, boolean, or enum keys where submitting {@code ""} removes the override rather than writing {@code KEY=}. */
    public boolean removeOnEmpty() {
        return removeOnEmpty;
    }

    /** True for numeric, boolean, and enum keys whose empty string value would fail Spring binding on restart. */
    public boolean scalarValue() {
        return scalarValue;
    }

    public static EditableEnvKey fromKey(String key) {
        return key == null ? null : BY_KEY.get(key);
    }

    public static Set<String> allKeys() {
        return ALL_KEYS;
    }

    public static Set<String> scalarKeys() {
        return SCALAR_KEYS;
    }
}
