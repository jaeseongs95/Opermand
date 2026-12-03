package io.github.jaeseongs95.opermand.server.config;

import java.nio.file.Path;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for {@link EnvironmentFileEditor}
 * ({@code opermand.env.enabled}, {@code opermand.env.file}, {@code opermand.env.backup-dir}).
 */
@ConfigurationProperties(prefix = "opermand.env")
public record EnvironmentEditorProperties(Boolean enabled, Path file, Path backupDir) {
}
