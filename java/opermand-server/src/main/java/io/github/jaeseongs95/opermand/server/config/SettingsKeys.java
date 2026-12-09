package io.github.jaeseongs95.opermand.server.config;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;

/**
 * Product catalog of allowed, removed, and default configuration keys loaded from {@code classpath:settings/settings-keys.json}
 *. Uses Jackson streaming {@link JsonFactory} rather than instantiating a {@code JsonMapper} (rule A-JSON).
 */
public final class SettingsKeys {

    public static final String RESOURCE_PATH = "settings/settings-keys.json";

    private static final JsonFactory JSON = JsonFactory.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .build();

    private final String keyPrefix;
    private final List<String> adminAuthModes;
    private final Set<String> allowedKeys;
    private final Map<String, String> removedKeys;
    private final Map<String, String> defaults;

    public SettingsKeys(String keyPrefix, List<String> adminAuthModes, Set<String> allowedKeys, Map<String, String> removedKeys, Map<String, String> defaults) {
        this.keyPrefix = Objects.requireNonNull(keyPrefix, "keyPrefix");
        this.adminAuthModes = List.copyOf(Objects.requireNonNull(adminAuthModes, "adminAuthModes"));
        this.allowedKeys = Collections.unmodifiableSet(new LinkedHashSet<>(Objects.requireNonNull(allowedKeys, "allowedKeys")));
        this.removedKeys = Collections.unmodifiableMap(new LinkedHashMap<>(Objects.requireNonNull(removedKeys, "removedKeys")));
        this.defaults = Collections.unmodifiableMap(new LinkedHashMap<>(Objects.requireNonNull(defaults, "defaults")));
    }

    /** Loads the canonical product settings key catalog from the classpath resource. */
    public static SettingsKeys loadDefault() {
        ClassLoader loader = SettingsKeys.class.getClassLoader();
        try (InputStream stream = loader.getResourceAsStream(RESOURCE_PATH)) {
            if (stream == null) {
                throw new IllegalStateException("Missing required settings catalog resource: " + RESOURCE_PATH);
            }
            return parse(stream);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to read settings catalog: " + RESOURCE_PATH, ex);
        }
    }

    static SettingsKeys parse(InputStream stream) throws IOException {
        String prefix = "BRIDGE_";
        List<String> modes = List.of();
        Set<String> allowed = new LinkedHashSet<>();
        Map<String, String> removed = new LinkedHashMap<>();
        Map<String, String> defs = new LinkedHashMap<>();

        try (JsonParser parser = JSON.createParser(ObjectReadContext.empty(), stream)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                throw new IllegalStateException("Settings catalog must be a JSON object");
            }
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                String field = parser.currentName();
                JsonToken value = parser.nextToken();
                switch (field) {
                    case "keyPrefix" -> prefix = parser.getString();
                    case "adminAuthModes" -> modes = readStringArray(parser, value);
                    case "allowedKeys" -> allowed.addAll(readStringArray(parser, value));
                    case "defaults" -> defs.putAll(readStringMap(parser, value));
                    case "removedKeys" -> removed.putAll(readRemovedKeys(parser, value));
                    default -> parser.skipChildren();
                }
            }
            if (parser.nextToken() != null) {
                throw new IllegalStateException("Unexpected trailing tokens in settings catalog JSON");
            }
        } catch (JacksonException ex) {
            throw new IllegalStateException("Invalid settings catalog JSON: " + ex.getOriginalMessage(), ex);
        }
        return new SettingsKeys(prefix, modes, allowed, removed, defs);
    }

    private static List<String> readStringArray(JsonParser parser, JsonToken start) {
        if (start != JsonToken.START_ARRAY) {
            throw new IllegalStateException("Expected JSON array");
        }
        java.util.ArrayList<String> items = new java.util.ArrayList<>();
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            items.add(parser.getString());
        }
        return List.copyOf(items);
    }

    private static Map<String, String> readStringMap(JsonParser parser, JsonToken start) {
        if (start != JsonToken.START_OBJECT) {
            throw new IllegalStateException("Expected JSON object");
        }
        Map<String, String> map = new LinkedHashMap<>();
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            String key = parser.currentName();
            parser.nextToken();
            map.put(key, parser.getString());
        }
        return map;
    }

    private static Map<String, String> readRemovedKeys(JsonParser parser, JsonToken start) {
        if (start != JsonToken.START_ARRAY) {
            throw new IllegalStateException("Expected JSON array for removedKeys");
        }
        Map<String, String> map = new LinkedHashMap<>();
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            if (parser.currentToken() != JsonToken.START_OBJECT) {
                throw new IllegalStateException("Expected object inside removedKeys");
            }
            String key = null;
            String reason = null;
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                String name = parser.currentName();
                parser.nextToken();
                if ("key".equals(name)) {
                    key = parser.getString();
                } else if ("reason".equals(name)) {
                    reason = parser.getString();
                } else {
                    parser.skipChildren();
                }
            }
            if (key != null && reason != null) {
                map.put(key, reason);
            }
        }
        return map;
    }

    public String keyPrefix() {
        return keyPrefix;
    }

    public List<String> adminAuthModes() {
        return adminAuthModes;
    }

    public Set<String> allowedKeys() {
        return allowedKeys;
    }

    public Map<String, String> removedKeys() {
        return removedKeys;
    }

    public Map<String, String> defaults() {
        return defaults;
    }

    /** Returns {@code true} if the given environment-style key is explicitly allowed. */
    public boolean isAllowed(String envKey) {
        return allowedKeys.contains(envKey);
    }

    /** Returns the removal reason if {@code envKey} is in {@code removedKeys}, or {@code null} otherwise. */
    public String removalReason(String envKey) {
        return removedKeys.get(envKey);
    }

    /** Converts a {@code bridge.*} dot-separated key to its canonical {@code BRIDGE_*} uppercase env-key form. */
    public String toEnvKey(String propertyKey) {
        Objects.requireNonNull(propertyKey, "propertyKey");
        StringBuilder out = new StringBuilder(propertyKey.length());
        for (int i = 0; i < propertyKey.length(); i++) {
            char c = propertyKey.charAt(i);
            if (c == '.' || c == '-') {
                out.append('_');
            } else {
                out.append(Character.toUpperCase(c));
            }
        }
        return out.toString();
    }
}
