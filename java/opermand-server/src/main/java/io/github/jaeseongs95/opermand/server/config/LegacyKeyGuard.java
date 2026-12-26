package io.github.jaeseongs95.opermand.server.config;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.jspecify.annotations.NonNull;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;

import io.github.jaeseongs95.opermand.store.storage.PrivateFileVault;

/**
 * {@link EnvironmentPostProcessor} that runs immediately after {@link SecretEnvFileLoader} and validates every {@code BRIDGE_*} / {@code bridge.*} key and every
 * key in {@code removedKeys} against {@code settings/settings-keys.json} before Spring Boot binds {@link BridgeProperties}.
 *
 * <p>Never includes property values in error messages. Also applies the default H2 JDBC URL ({@code jdbc:h2:file:<dataDir>/portal}) when {@code BRIDGE_DATA_DIR}
 * is configured and {@code spring.datasource.url} is unset (stage 4 design A.1).
 */
public class LegacyKeyGuard implements EnvironmentPostProcessor, Ordered {

    public static final String UPGRADE_GUIDE_SECTION = "Upgrade Guide — Settings Key Changes";
    public static final String DEFAULT_DATASOURCE_SOURCE = "opermandDefaultDataSource";
    public static final int ORDER = SecretEnvFileLoader.ORDER + 20;

    private final SettingsKeys catalog;

    public LegacyKeyGuard() {
        this(SettingsKeys.loadDefault());
    }

    public LegacyKeyGuard(SettingsKeys catalog) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
    }

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    public void postProcessEnvironment(@NonNull ConfigurableEnvironment environment, @NonNull SpringApplication application) {
        validate(environment);
        applyDefaultDataSource(environment);
    }

    /** Validates all property sources in {@code environment}; throws {@link IllegalStateException} listing every disallowed or removed key without leaking values. */
    public void validate(ConfigurableEnvironment environment) {
        Objects.requireNonNull(environment, "environment");
        Set<String> seenKeys = new LinkedHashSet<>();
        for (PropertySource<?> source : environment.getPropertySources()) {
            if (source instanceof EnumerablePropertySource<?> enumerable) {
                Collections.addAll(seenKeys, enumerable.getPropertyNames());
            }
        }

        List<String> problems = new ArrayList<>();
        String lowerPrefix = catalog.keyPrefix().toLowerCase(java.util.Locale.ROOT).replace('_', '.');
        for (String rawName : seenKeys) {
            String normalized = catalog.toEnvKey(rawName);
            String removedReason = catalog.removalReason(normalized);
            if (removedReason != null) {
                problems.add(rawName + " (removed key: " + removedReason + "; see " + UPGRADE_GUIDE_SECTION + ")");
                continue;
            }
            boolean hasPrefix = normalized.startsWith(catalog.keyPrefix())
                || rawName.toLowerCase(java.util.Locale.ROOT).startsWith(lowerPrefix);
            if (hasPrefix && catalog.isDisallowed(normalized)) {
                problems.add(rawName + " (unknown key outside allowedKeys; see " + UPGRADE_GUIDE_SECTION + ")");
            }
        }
        if (!problems.isEmpty()) {
            throw new IllegalStateException("Unsupported configuration keys detected: " + String.join("; ", problems));
        }
    }

    /** Defaults {@code spring.datasource.url} to {@code jdbc:h2:file:<dataDir>/portal} when {@code BRIDGE_DATA_DIR} is given and no datasource URL is configured. */
    public void applyDefaultDataSource(ConfigurableEnvironment environment) {
        Objects.requireNonNull(environment, "environment");
        String existingUrl = environment.getProperty("spring.datasource.url");
        if (existingUrl != null && !existingUrl.isBlank()) {
            return;
        }
        String dataDir = environment.getProperty("bridge.data.dir");
        if (dataDir == null || dataDir.isBlank()) {
            dataDir = environment.getProperty("BRIDGE_DATA_DIR");
        }
        if (dataDir == null || dataDir.isBlank()) {
            return;
        }
        String trimmedDir = dataDir.trim();
        for (int i = 0; i < trimmedDir.length(); i++) {
            char c = trimmedDir.charAt(i);
            if (c == ';' || c == '\r' || c == '\n' || c == '\0') {
                throw new IllegalArgumentException("BRIDGE_DATA_DIR contains forbidden JDBC URI delimiter or control character");
            }
        }
        PrivateFileVault.requireLocalPath(trimmedDir);
        Path dbBase = Path.of(trimmedDir).toAbsolutePath().normalize().resolve("portal");
        String dbBaseText = dbBase.toString();
        for (int i = 0; i < dbBaseText.length(); i++) {
            char c = dbBaseText.charAt(i);
            if (c == ';' || c == '\r' || c == '\n' || c == '\0') {
                throw new IllegalArgumentException("Resolved JDBC database path contains forbidden delimiter or control character");
            }
        }
        String jdbcUrl = "jdbc:h2:file:" + dbBaseText.replace('\\', '/');
        environment.getPropertySources().addLast(new MapPropertySource(DEFAULT_DATASOURCE_SOURCE, Map.of("spring.datasource.url", jdbcUrl)));
    }
}
