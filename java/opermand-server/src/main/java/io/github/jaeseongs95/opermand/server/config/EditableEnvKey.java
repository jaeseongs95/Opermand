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

    BRIDGE_DISPLAY_NAME("BRIDGE_DISPLAY_NAME"),
    BRIDGE_TARGET_DISPLAY_NAME("BRIDGE_TARGET_DISPLAY_NAME"),
    BRIDGE_UI_ENABLED("BRIDGE_UI_ENABLED"),
    BRIDGE_UI_TOOL_PREFIX("BRIDGE_UI_TOOL_PREFIX"),
    BRIDGE_HOST_KEY_MODE("BRIDGE_HOST_KEY_MODE"),
    BRIDGE_STEP_UP_WINDOW_SECONDS("BRIDGE_STEP_UP_WINDOW_SECONDS"),
    BRIDGE_ADMIN_SESSION_IDLE_SECONDS("BRIDGE_ADMIN_SESSION_IDLE_SECONDS"),
    BRIDGE_ADMIN_SESSION_MAX_SECONDS("BRIDGE_ADMIN_SESSION_MAX_SECONDS"),
    BRIDGE_TRANSFER_MAX_BYTES("BRIDGE_TRANSFER_MAX_BYTES"),
    BRIDGE_TRANSFER_BUDGET_BYTES("BRIDGE_TRANSFER_BUDGET_BYTES"),
    BRIDGE_REQUEST_CAPACITY("BRIDGE_REQUEST_CAPACITY"),
    BRIDGE_QUEUE_CAPACITY("BRIDGE_QUEUE_CAPACITY"),
    BRIDGE_MAX_CONCURRENCY("BRIDGE_MAX_CONCURRENCY"),
    BRIDGE_UPLOAD_SOURCE_HOSTS("BRIDGE_UPLOAD_SOURCE_HOSTS"),
    BRIDGE_DEFAULT_TARGET("BRIDGE_DEFAULT_TARGET"),
    BRIDGE_SOURCE_URL("BRIDGE_SOURCE_URL"),
    BRIDGE_OAUTH_ACCESS_TOKEN_TTL_SECONDS("BRIDGE_OAUTH_ACCESS_TOKEN_TTL_SECONDS"),
    BRIDGE_OAUTH_REFRESH_TOKEN_TTL_SECONDS("BRIDGE_OAUTH_REFRESH_TOKEN_TTL_SECONDS"),
    BRIDGE_OAUTH_AUTH_CODE_TTL_SECONDS("BRIDGE_OAUTH_AUTH_CODE_TTL_SECONDS"),
    BRIDGE_OAUTH_HANDOFF_TTL_SECONDS("BRIDGE_OAUTH_HANDOFF_TTL_SECONDS"),
    BRIDGE_OAUTH_DCR_ENABLED("BRIDGE_OAUTH_DCR_ENABLED"),
    BRIDGE_OAUTH_DCR_MAX_CLIENTS("BRIDGE_OAUTH_DCR_MAX_CLIENTS"),
    BRIDGE_OAUTH_PRUNE_RETENTION_SECONDS("BRIDGE_OAUTH_PRUNE_RETENTION_SECONDS"),
    BRIDGE_OAUTH_DCR_REDIRECT_HOSTS("BRIDGE_OAUTH_DCR_REDIRECT_HOSTS");

    private static final Map<String, EditableEnvKey> BY_KEY;
    private static final Set<String> ALL_KEYS;

    static {
        Map<String, EditableEnvKey> byKey = new ConcurrentHashMap<>();
        Set<String> keys = new LinkedHashSet<>();
        for (EditableEnvKey entry : values()) {
            byKey.put(entry.key, entry);
            keys.add(entry.key);
        }
        BY_KEY = Collections.unmodifiableMap(byKey);
        ALL_KEYS = Collections.unmodifiableSet(keys);
    }

    private final String key;

    EditableEnvKey(String key) {
        this.key = key;
    }

    public String key() {
        return key;
    }

    public static EditableEnvKey fromKey(String key) {
        return key == null ? null : BY_KEY.get(key);
    }

    public static Set<String> allKeys() {
        return ALL_KEYS;
    }
}
