package io.github.jaeseongs95.opermand.server.config;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import org.jspecify.annotations.NonNull;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import io.github.jaeseongs95.opermand.app.storage.UnsafeStorageException;
import io.github.jaeseongs95.opermand.store.storage.PrivateFileVault;

/**
 * {@link EnvironmentPostProcessor} that loads a KEY=VALUE environment file before {@link LegacyKeyGuard} runs (stage 4 design A.1).
 * Reads the file path from {@code opermand.secret-env-file} when set; fails fast on unreadable, unsafe, or malformed lines without leaking secret values.
 */
public class SecretEnvFileLoader implements EnvironmentPostProcessor, Ordered {

    public static final String FILE_PROPERTY = "opermand.secret-env-file";
    /** Suffix {@code -systemEnvironment} enables Spring Boot's {@code SystemEnvironmentPropertyMapper} for {@code BRIDGE_*} relaxed binding. */
    public static final String PROPERTY_SOURCE_NAME = "opermandSecretEnvFile-systemEnvironment";
    public static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 100;

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    public void postProcessEnvironment(@NonNull ConfigurableEnvironment environment, @NonNull SpringApplication application) {
        loadFromEnvironment(environment);
    }

    /** Loads {@code opermand.secret-env-file} entries into {@code environment} when the property is configured. */
    public void loadFromEnvironment(ConfigurableEnvironment environment) {
        Objects.requireNonNull(environment, "environment");
        String configured = environment.getProperty(FILE_PROPERTY);
        if (configured == null || configured.isBlank()) {
            return;
        }
        String trimmed = configured.trim();
        try {
            PrivateFileVault.requireLocalPath(trimmed);
        } catch (UnsafeStorageException ex) {
            throw new IllegalStateException("Secret environment file path is unsafe: " + trimmed, ex);
        }
        Path file = Path.of(trimmed);
        loadInto(environment, file);
    }

    /** Parses {@code file} and registers its entries as a property source in {@code environment}. */
    public void loadInto(ConfigurableEnvironment environment, Path file) {
        Objects.requireNonNull(environment, "environment");
        Objects.requireNonNull(file, "file");
        try {
            PrivateFileVault.requireLocalPath(file);
            PrivateFileVault.requireNoLinkOrReparseInChain(file);
        } catch (IOException | UnsafeStorageException ex) {
            throw new IllegalStateException("Secret environment file link chain is unsafe: " + file, ex);
        }
        if (!java.nio.file.Files.exists(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("Secret environment file does not exist or is not a regular file: " + file);
        }
        try {
            PrivateFileVault.defaultVault().requireRegularNonLink(file);
            PrivateFileVault.defaultStorages().requireOwnerOnlyFile(file);
        } catch (IOException | UnsafeStorageException ex) {
            throw new IllegalStateException("Secret environment file must be owner-only and non-symlink: " + file, ex);
        }
        Map<String, Object> entries = parseFile(file);
        environment.getPropertySources().addLast(new SystemEnvironmentPropertySource(PROPERTY_SOURCE_NAME, entries));
    }

    /** Parses a KEY=VALUE environment file into an ordered map; supports blank lines, {@code #} comments, optional {@code export }, and single/double quotes. */
    public Map<String, Object> parseFile(Path file) {
        Objects.requireNonNull(file, "file");
        try {
            PrivateFileVault.defaultVault().requireRegularNonLink(file);
            byte[] bytes = PrivateFileVault.defaultVault().readBoundedRegularFile(file, EnvironmentFileEditor.MAX_ENV_FILE_BYTES);
            String text = EnvironmentFileEditor.decodeUtf8Strict(bytes);
            return new LinkedHashMap<>(new SystemdEnvCodec().parse(text, true));
        } catch (IOException | UnsafeStorageException ex) {
            IOException io = ex instanceof IOException ioEx ? ioEx : new IOException(ex.getMessage(), ex);
            throw new UncheckedIOException("Failed to read secret environment file: " + file, io);
        }
    }
}
