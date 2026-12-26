package io.github.jaeseongs95.opermand.server.config;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.jspecify.annotations.NonNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import io.github.jaeseongs95.opermand.app.storage.AclPrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PosixPrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.app.storage.UnsafeStorageException;
import io.github.jaeseongs95.opermand.store.storage.PrivateFileVault;

/**
 * {@link EnvironmentPostProcessor} that loads editable runtime overrides from
 * {@code <BRIDGE_DATA_DIR>/opermand-overrides.env} when explicit {@code opermand.env.file} is not configured
 * and {@code opermand.env.enabled} is not {@code false}.
 *
 * <p>Strictly filters loaded entries to {@link EnvironmentFileEditor#EDITABLE_KEYS} so secrets and terminal-only
 * settings can never be overridden from the data directory. Registers its property source immediately before
 * {@code systemEnvironment} so admin UI overrides take precedence over systemd/container environment variables
 * while explicit CLI/test property sources still win.
 */
public class RuntimeEnvOverrideLoader implements EnvironmentPostProcessor, Ordered {

    public static final String OVERRIDE_FILE_NAME = "opermand-overrides.env";
    /** Suffix {@code -systemEnvironment} enables Spring Boot's {@code SystemEnvironmentPropertyMapper} for {@code BRIDGE_*} relaxed binding. */
    public static final String PROPERTY_SOURCE_NAME = "opermandRuntimeOverrides-systemEnvironment";
    public static final int ORDER = SecretEnvFileLoader.ORDER + 10;

    private static final Logger LOG = LoggerFactory.getLogger(RuntimeEnvOverrideLoader.class);

    private final PrivateStorages privateStorages;

    public RuntimeEnvOverrideLoader() {
        this(new PrivateStorages(List.of(new PosixPrivateStorage(), new AclPrivateStorage())));
    }

    RuntimeEnvOverrideLoader(PrivateStorages privateStorages) {
        this.privateStorages = Objects.requireNonNull(privateStorages, "privateStorages");
    }

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    public void postProcessEnvironment(@NonNull ConfigurableEnvironment environment, @NonNull SpringApplication application) {
        Objects.requireNonNull(environment, "environment");
        if (isDisabled(environment) || hasExplicitEnvFile(environment)) {
            return;
        }
        Path dataDir = resolveDataDir(environment);
        if (dataDir == null) {
            return;
        }
        Path overrideFile = dataDir.resolve(OVERRIDE_FILE_NAME).toAbsolutePath().normalize();
        loadInto(environment, overrideFile);
    }

    /** Loads editable overrides from {@code overrideFile} into {@code environment} if the file exists. */
    public void loadInto(ConfigurableEnvironment environment, Path overrideFile) {
        Objects.requireNonNull(environment, "environment");
        Objects.requireNonNull(overrideFile, "overrideFile");
        try {
            PrivateFileVault.requireLocalPath(overrideFile);
            PrivateFileVault.requireNoLinkOrReparseInChain(overrideFile);
        } catch (IOException | UnsafeStorageException ex) {
            throw new IllegalStateException("Runtime override file link chain is unsafe: " + overrideFile, ex);
        }
        if (!Files.exists(overrideFile, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try {
            new PrivateFileVault(privateStorages).requireRegularNonLink(overrideFile);
        } catch (IOException | UnsafeStorageException ex) {
            throw new IllegalStateException("Runtime override file must be a regular non-symlink file: " + overrideFile, ex);
        }
        byte[] raw = readBoundedOwnerOnly(overrideFile);
        Map<String, String> parsed = EnvironmentFileEditor.parseEnv(EnvironmentFileEditor.decodeUtf8Strict(raw));
        Map<String, Object> filtered = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : parsed.entrySet()) {
            if (!EnvironmentFileEditor.OVERRIDE_FILE_KEYS.contains(entry.getKey())) {
                LOG.warn("Ignoring non-editable key '{}' in runtime override file '{}'", entry.getKey(), overrideFile.getFileName());
            } else if (EnvironmentFileEditor.containsDisallowedControlChar(entry.getValue())
                || EnvironmentFileEditor.containsDisallowedPlaceholder(entry.getValue())) {
                LOG.warn("Ignoring runtime override key '{}' containing disallowed characters or placeholder syntax", entry.getKey());
            } else if (EnvironmentFileEditor.SCALAR_OVERRIDE_KEYS.contains(entry.getKey()) && entry.getValue().trim().isEmpty()) {
                LOG.warn("Ignoring empty value for scalar key '{}' in runtime override file '{}'", entry.getKey(), overrideFile.getFileName());
            } else {
                filtered.put(entry.getKey(), entry.getValue());
            }
        }
        if (filtered.isEmpty()) {
            return;
        }
        SystemEnvironmentPropertySource source = new SystemEnvironmentPropertySource(PROPERTY_SOURCE_NAME, filtered);
        MutablePropertySources sources = environment.getPropertySources();
        sources.remove(PROPERTY_SOURCE_NAME);
        if (sources.contains(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME)) {
            sources.addBefore(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, source);
        } else {
            sources.addLast(source);
        }
    }

    private byte[] readBoundedOwnerOnly(Path file) {
        try {
            privateStorages.requireOwnerOnlyFile(file);
            try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                if (channel.size() > EnvironmentFileEditor.MAX_ENV_FILE_BYTES) {
                    throw new IOException("Runtime override file exceeds maximum size of " + EnvironmentFileEditor.MAX_ENV_FILE_BYTES + " bytes");
                }
                ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(channel.size(), EnvironmentFileEditor.MAX_ENV_FILE_BYTES));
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
                    if (total > EnvironmentFileEditor.MAX_ENV_FILE_BYTES) {
                        throw new IOException("Runtime override file exceeds maximum size of " + EnvironmentFileEditor.MAX_ENV_FILE_BYTES + " bytes");
                    }
                    out.write(buf, 0, read);
                }
                return out.toByteArray();
            }
        } catch (UnsafeStorageException ex) {
            throw new IllegalStateException("Runtime override file permissions must be owner-only: " + file, ex);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to read runtime override file: " + file, ex);
        }
    }

    static boolean isDisabled(org.springframework.core.env.Environment environment) {
        String enabled = environment.getProperty("opermand.env.enabled");
        if (enabled == null || enabled.isBlank()) {
            enabled = environment.getProperty("OPERMAND_ENV_ENABLED");
        }
        return enabled != null && "false".equalsIgnoreCase(enabled.trim());
    }

    static boolean hasExplicitEnvFile(org.springframework.core.env.Environment environment) {
        String configured = environment.getProperty("opermand.env.file");
        if (configured == null || configured.isBlank()) {
            configured = environment.getProperty("OPERMAND_ENV_FILE");
        }
        return configured != null && !configured.isBlank();
    }

    static Path resolveDataDir(org.springframework.core.env.Environment environment) {
        String raw = environment.getProperty("bridge.data.dir");
        if (raw == null || raw.isBlank()) {
            raw = environment.getProperty("BRIDGE_DATA_DIR");
        }
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        PrivateFileVault.requireLocalPath(trimmed);
        return Path.of(trimmed).toAbsolutePath().normalize();
    }
}
