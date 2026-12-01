package io.github.jaeseongs95.opermand.server.config;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/**
 * {@link EnvironmentPostProcessor} that loads a KEY=VALUE environment file before {@link LegacyKeyGuard} runs (stage 4 design A.1).
 * Reads the file path from {@code opermand.secret-env-file} when set; fails fast on unreadable or malformed lines without leaking secret values.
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
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Objects.requireNonNull(environment, "environment");
        String configured = environment.getProperty(FILE_PROPERTY);
        if (configured == null || configured.isBlank()) {
            return;
        }
        Path file = Path.of(configured.trim());
        loadInto(environment, file);
    }

    /** Parses {@code file} and registers its entries as a property source in {@code environment}. */
    public void loadInto(ConfigurableEnvironment environment, Path file) {
        Objects.requireNonNull(environment, "environment");
        Objects.requireNonNull(file, "file");
        if (!Files.isRegularFile(file)) {
            throw new IllegalStateException("Secret environment file does not exist or is not a regular file: " + file);
        }
        Map<String, Object> entries = parseFile(file);
        environment.getPropertySources().addLast(new SystemEnvironmentPropertySource(PROPERTY_SOURCE_NAME, entries));
    }

    /** Parses a KEY=VALUE environment file into an ordered map; supports blank lines, {@code #} comments, optional {@code export }, and single/double quotes. */
    public Map<String, Object> parseFile(Path file) {
        Objects.requireNonNull(file, "file");
        List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to read secret environment file: " + file, ex);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (int idx = 0; idx < lines.size(); idx++) {
            String raw = lines.get(idx).trim();
            if (raw.isEmpty() || raw.startsWith("#")) {
                continue;
            }
            if (raw.startsWith("export ") || raw.startsWith("export\t")) {
                raw = raw.substring(7).trim();
            }
            int eq = raw.indexOf('=');
            if (eq <= 0) {
                throw new IllegalArgumentException("Malformed entry in secret environment file at line " + (idx + 1) + ": missing '='");
            }
            String key = raw.substring(0, eq).trim();
            if (!isValidKey(key)) {
                throw new IllegalArgumentException("Invalid key syntax in secret environment file at line " + (idx + 1));
            }
            String value = unquote(raw.substring(eq + 1).trim(), idx + 1);
            result.put(key, value);
        }
        return result;
    }

    private static boolean isValidKey(String key) {
        if (key.isEmpty()) {
            return false;
        }
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '.' || c == '-';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private static String unquote(String value, int lineNumber) {
        if (value.length() >= 2 && value.startsWith("'") && value.endsWith("'")) {
            return value.substring(1, value.length() - 1);
        }
        if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            String inner = value.substring(1, value.length() - 1);
            StringBuilder out = new StringBuilder(inner.length());
            for (int i = 0; i < inner.length(); i++) {
                char c = inner.charAt(i);
                if (c == '\\' && i + 1 < inner.length()) {
                    char next = inner.charAt(++i);
                    switch (next) {
                        case 'n' -> out.append('\n');
                        case 'r' -> out.append('\r');
                        case 't' -> out.append('\t');
                        case '"', '\\' -> out.append(next);
                        default -> {
                            out.append('\\');
                            out.append(next);
                        }
                    }
                } else {
                    out.append(c);
                }
            }
            return out.toString();
        }
        if (value.startsWith("'") || value.startsWith("\"")) {
            throw new IllegalArgumentException("Unterminated quote in secret environment file at line " + lineNumber);
        }
        return value;
    }
}
